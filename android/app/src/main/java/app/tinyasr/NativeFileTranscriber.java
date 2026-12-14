package app.tinyasr;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * Bounded-memory native file transcription pipeline.
 *
 * Decodes with Android MediaCodec on the caller's background thread and feeds
 * mono 16 kHz float PCM to the persistent TinyASR session in direct buffers.
 * Never decodes the complete source file into memory.
 */
final class NativeFileTranscriber {
    interface Listener {
        void onEvent(String json);
        void onProgress(int percent);
        void onComplete(String finalJson);
        void onError(String message);
    }

    private static final int TARGET_RATE = 16000;
    private static final int PUSH_SAMPLES = 16000;
    private static final Object MODEL_LOCK = new Object();
    private static String loadedModel;

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile MediaCodec activeCodec;
    private volatile MediaExtractor activeExtractor;

    NativeFileTranscriber(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    void cancel() {
        cancelled.set(true);
        // Interrupt a codec wait promptly; resources are also released in finally.
        MediaCodec codec = activeCodec;
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
        }
    }

    void transcribe(Uri uri, String language) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        boolean sessionStarted = false;
        try {
            String lang = normalizeLanguage(language);
            String model = ("de".equals(lang) || "fr".equals(lang)) ? "fr-de.tzf.gz" : "en-fa.tzf.gz";
            ensureModel(model);
            if (cancelled.get()) return;
            if (!TinyASRNative.startSession(lang)) throw new IllegalStateException("ساخت نشست تشخیص گفتار ناموفق بود.");
            sessionStarted = true;

            extractor.setDataSource(context, uri, null);
            int track = findAudioTrack(extractor);
            if (track < 0) throw new IllegalArgumentException("فایل دارای مسیر صوتی قابل‌خواندن نیست.");
            extractor.selectTrack(track);
            MediaFormat inputFormat = extractor.getTrackFormat(track);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new IllegalArgumentException("قالب صوتی فایل مشخص نیست.");

            codec = MediaCodec.createDecoderByType(mime);
            activeCodec = codec;
            activeExtractor = extractor;
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputEnded = false, outputEnded = false;
            int sampleRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
            int channels = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int pcmEncoding = 2; // AudioFormat.ENCODING_PCM_16BIT
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : 0L;
            long lastProgressAt = 0;
            float phase = 0f;
            float[] chunk = new float[PUSH_SAMPLES];
            int chunkSize = 0;

            while (!outputEnded && !cancelled.get()) {
                if (!inputEnded) {
                    int inIndex = codec.dequeueInputBuffer(10000);
                    if (inIndex >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIndex);
                        if (in == null) throw new IllegalStateException("ورودی رمزگشا در دسترس نیست.");
                        in.clear();
                        int size = extractor.readSampleData(in, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            long pts = extractor.getSampleTime();
                            codec.queueInputBuffer(inIndex, 0, size, Math.max(0, pts), 0);
                            extractor.advance();
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10000);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = codec.getOutputFormat();
                    if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    if (sampleRate <= 0 || channels <= 0)
                        throw new IllegalArgumentException("مشخصات PCM خروجی رمزگشا نامعتبر است.");
                } else if (outIndex >= 0) {
                    ByteBuffer out = codec.getOutputBuffer(outIndex);
                    if (out != null && info.size > 0) {
                        out.order(ByteOrder.LITTLE_ENDIAN);
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        int bytesPerSample = pcmEncoding == 4 ? 4 : 2; // PCM_FLOAT or PCM_16BIT
                        int frameBytes = bytesPerSample * channels;
                        int frames = info.size / frameBytes;
                        for (int f = 0; f < frames; f++) {
                            float mono = 0f;
                            for (int ch = 0; ch < channels; ch++) {
                                float v;
                                if (pcmEncoding == 4) {
                                    v = out.getFloat();
                                } else {
                                    v = out.getShort() / 32768.0f;
                                }
                                mono += v;
                            }
                            mono /= channels;
                            phase += TARGET_RATE;
                            if (phase >= sampleRate) {
                                phase -= sampleRate;
                                chunk[chunkSize++] = Math.max(-1f, Math.min(1f, mono));
                                if (chunkSize == chunk.length) {
                                    pushChunk(chunk, chunkSize);
                                    chunkSize = 0;
                                    if (cancelled.get()) break;
                                }
                            }
                        }
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outIndex, false);
                    if (durationUs > 0 && SystemClock.elapsedRealtime() - lastProgressAt > 250) {
                        long position = Math.max(0, extractor.getSampleTime());
                        listener.onProgress((int)Math.min(99, position * 100 / durationUs));
                        lastProgressAt = SystemClock.elapsedRealtime();
                    }
                    if (eos) outputEnded = true;
                }
            }

            if (!cancelled.get() && chunkSize > 0) pushChunk(chunk, chunkSize);
            if (!cancelled.get()) {
                String result = TinyASRNative.finish();
                sessionStarted = false;
                listener.onProgress(100);
                listener.onComplete(result == null ? "[]" : result);
            }
        } catch (Exception e) {
            listener.onError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (sessionStarted) {
                try { TinyASRNative.finish(); } catch (Exception ignored) {}
            }
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            try { extractor.release(); } catch (Exception ignored) {}
            activeCodec = null;
            activeExtractor = null;
        }
    }

    private void pushChunk(float[] samples, int count) {
        if (cancelled.get() || count <= 0) return;
        ByteBuffer buffer = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder());
        for (int i = 0; i < count; i++) buffer.putFloat(samples[i]);
        buffer.flip();
        // JNI reads GetDirectBufferCapacity, so pass a sliced view whose capacity
        // is exactly the number of populated samples, not the reusable buffer size.
        ByteBuffer exact = buffer.slice().order(ByteOrder.nativeOrder());
        String events = TinyASRNative.pushDirect(exact);
        if (events != null && !events.isEmpty() && !"[]".equals(events)) listener.onEvent(events);
    }

    private void ensureModel(String file) throws Exception {
        synchronized (MODEL_LOCK) {
            if (file.equals(loadedModel)) return;
            byte[] asr = readGzipAsset("models/" + file);
            byte[] vad = readGzipAsset("models/silero_vad.onnx.gz");
            if (!TinyASRNative.loadModels(asr, vad))
                throw new IllegalStateException("بارگذاری مدل بومی تشخیص گفتار ناموفق بود.");
            loadedModel = file;
        }
    }

    private byte[] readGzipAsset(String path) throws Exception {
        try (InputStream raw = context.getAssets().open(path);
             GZIPInputStream gzip = new GZIPInputStream(raw);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = gzip.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static int findAudioTrack(MediaExtractor extractor) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.toLowerCase(Locale.ROOT).startsWith("audio/")) return i;
        }
        return -1;
    }

    private static String normalizeLanguage(String language) {
        if (language == null) return "en";
        String s = language.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("fa")) return "fa";
        if (s.startsWith("de")) return "de";
        if (s.startsWith("fr")) return "fr";
        return "en";
    }
}
