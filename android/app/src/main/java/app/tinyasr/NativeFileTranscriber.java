package app.tinyasr;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.SystemClock;
import android.os.Debug;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.Arrays;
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
        void onStage(String stage);
        void onComplete(String finalJson);
        void onError(String message);
    }

    private static final int TARGET_RATE = 16000;
    private static final int PUSH_SAMPLES = 16000;
    private static final String TAG = "TinyASR-Monitor";
    private static final Object MODEL_LOCK = new Object();
    private static String loadedModel;

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    // Reused for every PCM chunk; one transcriber owns this buffer on one worker thread.
    private final ByteBuffer directPcm = ByteBuffer.allocateDirect(PUSH_SAMPLES * Float.BYTES)
            .order(ByteOrder.nativeOrder());

    NativeFileTranscriber(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    void cancel() {
        // Cancellation is cooperative. Only the decoder owner thread may stop/release
        // MediaCodec; cross-thread stop() races with dequeue/get/release operations.
        cancelled.set(true);
    }

    void transcribe(Uri uri, String language) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        boolean sessionStarted = false;
        PcmChunkQueue pcmQueue = null;
        final long startedAt = SystemClock.elapsedRealtime();
        long decodedFrames = 0L;
        long submittedSamples = 0L;
        long modelLoadMs = 0L;
        long peakJavaHeapBytes = 0L;
        long peakNativeHeapBytes = 0L;
        int maxCodecFrameSamples = 0;
        long inputPackets = 0L;
        long outputBuffers = 0L;
        long lastOutputPtsUs = -1L;
        String currentStage = "initializing";
        String codecMime = "unknown";
        long nextMemorySampleAt = startedAt;
        try {
            if (cancelled.get()) {
                listener.onComplete("[]");
                return;
            }
            long[] initialMemory = sampleMemory();
            peakJavaHeapBytes = initialMemory[0];
            peakNativeHeapBytes = initialMemory[1];
            currentStage = "loading_model";
            listener.onStage(currentStage);
            String lang = normalizeLanguage(language);
            String model = ("de".equals(lang) || "fr".equals(lang)) ? "fr-de.tzf.bin" : "en-fa.tzf.bin";
            long modelLoadStartedAt = SystemClock.elapsedRealtime();
            ensureModel(model);
            modelLoadMs = Math.max(0L, SystemClock.elapsedRealtime() - modelLoadStartedAt);
            long[] afterModelMemory = sampleMemory();
            peakJavaHeapBytes = Math.max(peakJavaHeapBytes, afterModelMemory[0]);
            peakNativeHeapBytes = Math.max(peakNativeHeapBytes, afterModelMemory[1]);
            if (cancelled.get()) {
                listener.onComplete("[]");
                return;
            }
            currentStage = "starting_session";
            listener.onStage(currentStage);
            if (!TinyASRNative.startSession(lang)) throw new IllegalStateException("ساخت نشست تشخیص گفتار ناموفق بود.");
            sessionStarted = true;
            // Decode and ASR now run on separate workers. The queue is bounded to
            // four reusable PCM blocks, so decoder throughput cannot grow RAM usage.
            pcmQueue = new PcmChunkQueue(4, PUSH_SAMPLES, this::pushChunk);
            pcmQueue.start();

            currentStage = "opening_media";
            listener.onStage(currentStage);
            extractor.setDataSource(context, uri, null);
            currentStage = "finding_audio_track";
            listener.onStage(currentStage);
            int track = findAudioTrack(extractor);
            if (track < 0) throw new IllegalArgumentException("فایل دارای مسیر صوتی قابل‌خواندن نیست.");
            extractor.selectTrack(track);
            MediaFormat inputFormat = extractor.getTrackFormat(track);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            codecMime = mime == null ? "unknown" : mime;
            if (mime == null) throw new IllegalArgumentException("قالب صوتی فایل مشخص نیست.");

            currentStage = "configuring_decoder";
            listener.onStage(currentStage);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();
            currentStage = "decoding_audio";
            listener.onStage(currentStage);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputEnded = false, outputEnded = false;
            int sampleRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
            int channels = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
            validatePcmFormat(sampleRate, channels, pcmEncoding);
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : 0L;
            // Some container/codec combinations omit KEY_DURATION from the selected
            // track format. Query the container metadata as a fallback; otherwise the
            // decoder can run normally while the UI remains stuck at 0%.
            if (durationUs <= 0L) durationUs = readDurationUs(uri);
            // Unknown duration is not a decoding failure: ask the UI to show an
            // indeterminate progress indicator instead of a misleading fixed 0%.
            if (durationUs <= 0L) listener.onProgress(-1);
            long lastProgressAt = 0;
            int lastProgressPercent = 0;
            StreamingPcmResampler resampler = new StreamingPcmResampler(sampleRate, TARGET_RATE);
            float[] resampled = new float[2];
            float[] chunk = new float[PUSH_SAMPLES];
            float[] decodedMono = new float[4096];
            int chunkSize = 0;
            boolean pcmOutputStarted = false;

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
                            inputPackets++;
                            codec.queueInputBuffer(inIndex, 0, size, Math.max(0, pts), 0);
                            extractor.advance();
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10000);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = codec.getOutputFormat();
                    int reportedRate = outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    int reportedChannels = outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                            ? outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
                    int reportedEncoding = outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) : pcmEncoding;
                    validatePcmFormat(reportedRate, reportedChannels, reportedEncoding);
                    if (pcmOutputStarted && (reportedRate != sampleRate
                            || reportedChannels != channels || reportedEncoding != pcmEncoding))
                        throw new IllegalStateException("قالب صدای خروجی رمزگشا در میانه پردازش تغییر کرد.");
                    if (reportedRate != sampleRate) {
                        sampleRate = reportedRate;
                        resampler = new StreamingPcmResampler(sampleRate, TARGET_RATE);
                    }
                    channels = reportedChannels;
                    pcmEncoding = reportedEncoding;
                } else if (outIndex >= 0) {
                    outputBuffers++;
                    // BufferInfo is reused by the next dequeueOutputBuffer call.
                    // Snapshot the timestamp before releasing this output buffer.
                    final long outputPtsUs = info.presentationTimeUs;
                    if (outputPtsUs >= 0) lastOutputPtsUs = outputPtsUs;
                    // Convert the codec-owned output into a reusable mono scratch array,
                    // then release the codec buffer BEFORE running inference. Holding a
                    // MediaCodec output buffer while ASR runs can starve the decoder.
                    int frames = 0;
                    ByteBuffer out = codec.getOutputBuffer(outIndex);
                    if (out != null && info.size > 0) {
                        int bytesPerSample = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                                ? Float.BYTES : Short.BYTES;
                        int frameBytes = bytesPerSample * channels;
                        if (info.offset < 0 || info.size < 0 || info.offset > out.capacity()
                                || info.size > out.capacity() - info.offset || info.size % frameBytes != 0)
                            throw new IllegalStateException("بافر صوتی رمزگشا اندازه یا محدوده نامعتبر دارد.");
                        out.order(ByteOrder.LITTLE_ENDIAN);
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        frames = info.size / frameBytes;
                        decodedFrames += frames;
                        if (frames > maxCodecFrameSamples) maxCodecFrameSamples = frames;
                        if (frames > 0) pcmOutputStarted = true;
                        if (frames > decodedMono.length)
                            decodedMono = Arrays.copyOf(decodedMono, frames);
                        for (int f = 0; f < frames; f++) {
                            float mono = 0f;
                            for (int ch = 0; ch < channels; ch++) {
                                float v = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                                        ? out.getFloat()
                                        : out.getShort() / 32768.0f;
                                mono += v;
                            }
                            decodedMono[f] = Math.max(-1f, Math.min(1f, mono / channels));
                        }
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outIndex, false);

                    // Inference is deliberately outside the codec-buffer ownership window.
                    for (int f = 0; f < frames && !cancelled.get(); f++) {
                        int produced = resampler.process(decodedMono[f], resampled);
                        for (int r = 0; r < produced; r++) {
                            chunk[chunkSize++] = resampled[r];
                            if (chunkSize == chunk.length) {
                                pcmQueue.submit(chunk, chunkSize);
                                submittedSamples += chunkSize;
                                chunkSize = 0;
                            }
                        }
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (now >= nextMemorySampleAt) {
                        long[] memory = sampleMemory();
                        peakJavaHeapBytes = Math.max(peakJavaHeapBytes, memory[0]);
                        peakNativeHeapBytes = Math.max(peakNativeHeapBytes, memory[1]);
                        nextMemorySampleAt = now + 2000L;
                    }
                    if (durationUs > 0 && now - lastProgressAt > 250) {
                        // extractor.getSampleTime() describes the NEXT compressed input
                        // packet. It commonly becomes -1 as soon as all input has been
                        // queued, even while MediaCodec is still decoding buffered output.
                        // Use the decoded output timestamp instead, falling back only
                        // when the codec does not provide one.
                        long positionUs = outputPtsUs >= 0
                                ? outputPtsUs : extractor.getSampleTime();
                        if (positionUs >= 0) {
                            int percent = (int)Math.min(99L, positionUs * 100L / durationUs);
                            lastProgressPercent = Math.max(lastProgressPercent, percent);
                            listener.onProgress(lastProgressPercent);
                        }
                        lastProgressAt = now;
                    }
                    if (eos) outputEnded = true;
                }
            }

            if (!cancelled.get() && chunkSize > 0) {
                pcmQueue.submit(chunk, chunkSize);
                submittedSamples += chunkSize;
            }
            currentStage = "finalizing_transcript";
            listener.onStage(currentStage);
            pcmQueue.closeAndJoin();
            if (sessionStarted) {
                // Finish on the ASR owner thread for both normal completion and
                // cooperative cancellation, so the UI can persist the partial text.
                String result = TinyASRNative.finish();
                sessionStarted = false;
                if (!cancelled.get()) listener.onProgress(100);
                listener.onComplete(result == null ? "[]" : result);
            }
        } catch (Exception e) {
            // Drain every PCM block already accepted by the bounded queue before
            // finishing the session. Otherwise an error could discard queued audio
            // and the final uncommitted words would never reach the UI for saving.
            if (pcmQueue != null) {
                try { pcmQueue.closeAndJoin(); } catch (Exception ignored) {}
            }
            if (sessionStarted) {
                try {
                    String partialFinal = TinyASRNative.finish();
                    if (partialFinal != null && !partialFinal.isEmpty() && !"[]".equals(partialFinal))
                        listener.onEvent(partialFinal);
                } catch (Exception ignored) {
                } finally {
                    sessionStarted = false;
                }
            }
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            Log.e(TAG, "pipeline_error stage=" + currentStage + " mime=" + codecMime
                    + " input_packets=" + inputPackets + " output_buffers=" + outputBuffers
                    + " decoded_frames=" + decodedFrames + " last_output_pts_us=" + lastOutputPtsUs, e);
            listener.onError("مرحله " + currentStage + ": " + detail);
        } finally {
            if (pcmQueue != null) {
                try { pcmQueue.closeAndJoin(); } catch (Exception ignored) {}
            }
            long[] finalMemory = sampleMemory();
            peakJavaHeapBytes = Math.max(peakJavaHeapBytes, finalMemory[0]);
            peakNativeHeapBytes = Math.max(peakNativeHeapBytes, finalMemory[1]);
            long elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - startedAt);
            Log.i(TAG, "file_pipeline model_load_ms=" + modelLoadMs + " elapsed_ms=" + elapsedMs
                    + " decoded_frames=" + decodedFrames
                    + " input_packets=" + inputPackets
                    + " output_buffers=" + outputBuffers
                    + " last_output_pts_us=" + lastOutputPtsUs
                    + " codec_mime=" + codecMime
                    + " submitted_pcm_samples=" + submittedSamples
                    + " max_codec_frame_samples=" + maxCodecFrameSamples
                    + " java_heap_used_peak_mb=" + (peakJavaHeapBytes / (1024L * 1024L))
                    + " native_heap_allocated_peak_mb=" + (peakNativeHeapBytes / (1024L * 1024L))
                    + " queue_max_depth=" + (pcmQueue == null ? 0 : pcmQueue.maxReadyDepth())
                    + " queue_submitted_blocks=" + (pcmQueue == null ? 0 : pcmQueue.submittedBlocks())
                    + " queue_consumed_blocks=" + (pcmQueue == null ? 0 : pcmQueue.consumedBlocks())
                    + " queue_producer_wait_ms=" + (pcmQueue == null ? 0 : pcmQueue.producerWaitMillis())
                    + " cancelled=" + cancelled.get());
            if (sessionStarted) {
                try { TinyASRNative.finish(); } catch (Exception ignored) {}
            }
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            try { extractor.release(); } catch (Exception ignored) {}
        }
    }

    private long readDurationUs(Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (durationMs == null) return 0L;
            long value = Long.parseLong(durationMs);
            return value > 0L ? value * 1000L : 0L;
        } catch (Exception ignored) {
            // Metadata extraction is best-effort. Decoding must still proceed.
            return 0L;
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
    }

    private static long[] sampleMemory() {
        Runtime runtime = Runtime.getRuntime();
        long javaUsed = runtime.totalMemory() - runtime.freeMemory();
        long nativeAllocated = Debug.getNativeHeapAllocatedSize();
        return new long[]{javaUsed, nativeAllocated};
    }

    private void pushChunk(float[] samples, int count) {
        // The decoder stops producing new audio after cancellation, but chunks
        // already accepted by PcmChunkQueue must still reach ASR before finish().
        if (count <= 0) return;
        if (count > PUSH_SAMPLES) throw new IllegalArgumentException("PCM chunk exceeds reusable buffer");
        directPcm.clear();
        for (int i = 0; i < count; i++) directPcm.putFloat(samples[i]);
        directPcm.flip();
        // JNI receives the reusable direct buffer plus the valid sample count.
        // No per-chunk native-buffer allocation or Java float[] copy is required.
        String events = TinyASRNative.pushDirect(directPcm, count);
        if (events != null && !events.isEmpty() && !"[]".equals(events)) listener.onEvent(events);
    }

    private void ensureModel(String file) throws Exception {
        synchronized (MODEL_LOCK) {
            if (file.equals(loadedModel)) return;
            byte[] asr = readGzipAsset("models/" + file);
            byte[] vad = readGzipAsset("models/silero_vad.onnx.bin");
            if (!TinyASRNative.loadModels(asr, vad)) {
                String nativeError = TinyASRNative.lastError();
                throw new IllegalStateException("بارگذاری مدل بومی تشخیص گفتار ناموفق بود: "
                        + (nativeError == null || nativeError.isEmpty()
                        ? "علت نامشخص از موتور Native" : nativeError));
            }
            loadedModel = file;
        }
    }

    private byte[] readGzipAsset(String path) throws Exception {
        final InputStream asset;
        try {
            asset = context.getAssets().open(path);
        } catch (FileNotFoundException e) {
            String[] available;
            try {
                available = context.getAssets().list("models");
            } catch (Exception listError) {
                available = new String[] { "unable to list model assets: " + listError.getClass().getSimpleName() };
            }
            throw new FileNotFoundException("مدل در APK پیدا نشد: " + path
                    + "؛ فایل‌های موجود در assets/models: " + Arrays.toString(available));
        }
        try (InputStream raw = asset;
             GZIPInputStream gzip = new GZIPInputStream(raw);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = gzip.read(buf)) != -1) out.write(buf, 0, n);
            byte[] result = out.toByteArray();
            if (result.length == 0) throw new IOException("مدل خالی است: " + path);
            return result;
        } catch (Exception e) {
            throw new IOException("خواندن/استخراج مدل ناموفق بود: " + path
                    + "؛ علت: " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    private static void validatePcmFormat(int sampleRate, int channels, int encoding) {
        if (sampleRate < 8000 || sampleRate > 192000 || channels < 1 || channels > 8)
            throw new IllegalArgumentException("مشخصات نرخ نمونه‌برداری یا تعداد کانال‌های صوتی پشتیبانی نمی‌شود.");
        if (encoding != AudioFormat.ENCODING_PCM_16BIT
                && encoding != AudioFormat.ENCODING_PCM_FLOAT)
            throw new IllegalArgumentException("رمزگشای دستگاه قالب PCM پشتیبانی‌نشده‌ای تولید کرده است.");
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
