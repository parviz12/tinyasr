package app.tinyasr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/** Records 16 kHz mono audio and feeds the native Rust streaming recognizer. */
public class TinyASRRecordingService extends Service {
    private static final String TAG = "TinyASR";
    private static final String CHANNEL = "tinyasr_recording";
    private static final int NOTIFICATION_ID = 7301;
    private static final String ACTION_TOGGLE = "app.tinyasr.TOGGLE";
    private volatile boolean recording;
    private AudioRecord audioRecord;
    private Thread worker;
    // Mirrors web/index.html's paras/openW/tail reducer and wordsText()/transcriptText().
    // One canonical text snapshot is sent to the in-app/external output path.
    private final ArrayList<JSONObject> committedWords = new ArrayList<>();
    private final ArrayList<JSONObject> openWords = new ArrayList<>();
    private final ArrayList<JSONObject> tailWords = new ArrayList<>();

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_TOGGLE.equals(intent.getAction()) && recording) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (worker != null && worker.isAlive()) return START_NOT_STICKY;
        if (recording) return START_NOT_STICKY;
        createChannel();
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (SecurityException denied) {
            notifyFailure("برای ضبط، اجازهٔ میکروفن را در تنظیمات TinyASR فعال کنید.");
            stopSelf();
            return START_NOT_STICKY;
        }
        recording = true;
        worker = new Thread(this::recordLoop, "TinyASR-Audio");
        worker.start();
        return START_NOT_STICKY;
    }

    private void recordLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        boolean failed = false;
        try {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifyFailure("اجازهٔ میکروفن داده نشده است.");
                stopSelf();
                return;
            }
            String lang = getSharedPreferences("tinyasr", MODE_PRIVATE).getString("language", "fa");
            String modelFile = ("de".equals(lang) || "fr".equals(lang))
                    ? "models/fr-de.tzf" : "models/en-fa.tzf";
            byte[] asr = readModelAsset(modelFile);
            byte[] vad = readModelAsset("models/silero_vad.onnx");
            if (!TinyASRNative.loadModels(asr, vad)) throw new IllegalStateException("بارگذاری مدل بومی ناموفق بود.");
            if (!TinyASRNative.startSession(lang)) throw new IllegalStateException("ساخت نشست تشخیص گفتار ناموفق بود.");
            if (!recording) return;

            int sampleRate = 16000;
            int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException("AudioRecord buffer unavailable: " + min);
            int bufferSize = Math.max(min * 2, 4096);
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize);
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException("میکروفن قابل راه‌اندازی نیست.");
            if (!recording) return;
            audioRecord.startRecording();
            committedWords.clear();
            openWords.clear();
            tailWords.clear();
            TinyASRAccessibilityService.beginLiveDictation();
            TinyASRAccessibilityService.setBubbleStatus("●", android.graphics.Color.rgb(190, 45, 45));
            short[] shorts = new short[1024];
            float[] pcm = new float[1024];
            while (recording) {
                int n = audioRecord.read(shorts, 0, shorts.length, AudioRecord.READ_BLOCKING);
                if (n <= 0) continue;
                for (int i = 0; i < n; i++) pcm[i] = shorts[i] / 32768.0f;
                consume(TinyASRNative.push(java.util.Arrays.copyOf(pcm, n)));
            }
        } catch (Exception | LinkageError e) {
            failed = true;
            Log.e(TAG, "Recording failed", e);
            notifyFailure(e.getMessage() == null ? "خطا در ضبط یا تشخیص گفتار" : e.getMessage());
        } finally {
            if (audioRecord != null) {
                try { if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) audioRecord.stop(); } catch (Exception ignored) {}
                audioRecord.release();
                audioRecord = null;
            }
            try { consume(TinyASRNative.finish()); } catch (Throwable ignored) {}
            try { TinyASRNative.release(); } catch (Throwable ignored) {}
            TinyASRAccessibilityService.endLiveDictation(transcriptText());
            TinyASRAccessibilityService.setBubbleStatus(failed ? "!" : "T",
                    failed ? android.graphics.Color.rgb(190, 70, 30) : android.graphics.Color.rgb(38, 91, 170));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void consume(String json) {
        if (json == null || json.isEmpty()) return;
        try {
            JSONArray events = new JSONArray(json);
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.getJSONObject(i);
                String type = event.optString("type");
                if ("commit".equals(type)) {
                    appendEventWords(committedWords, event.optJSONArray("words"));
                    openWords.clear();
                    tailWords.clear();
                } else if ("replace".equals(type)) {
                    // Same semantics as the web UI: replace the current paragraph,
                    // not append a guessed suffix and not retain the old partial.
                    committedWords.clear();
                    appendEventWords(committedWords, event.optJSONArray("words"));
                    openWords.clear();
                    tailWords.clear();
                } else if ("partial".equals(type)) {
                    openWords.clear();
                    tailWords.clear();
                    appendEventWords(openWords, event.optJSONArray("open"));
                    appendEventWords(tailWords, event.optJSONArray("tail"));
                }
            }
            TinyASRAccessibilityService.updateLiveDictation(transcriptText());
        } catch (Exception e) {
            Log.w(TAG, "Bad native event JSON", e);
        }
    }

    private void appendEventWords(List<JSONObject> target, JSONArray words) throws Exception {
        if (words == null) return;
        for (int i = 0; i < words.length(); i++) {
            JSONObject word = words.getJSONObject(i);
            if (!word.optString("text", "").isEmpty()) target.add(word);
        }
    }

    // Equivalent to web/index.html wordsText(ws).
    private String wordsText(List<JSONObject> words) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            JSONObject word = words.get(i);
            if (i > 0 && !word.optBoolean("join", false)) out.append(' ');
            out.append(word.optString("text", ""));
        }
        return out.toString();
    }

    // Equivalent to web/index.html transcriptText() for a single recording paragraph.
    private String transcriptText() {
        String committed = wordsText(committedWords);
        ArrayList<JSONObject> live = new ArrayList<>(openWords.size() + tailWords.size());
        live.addAll(openWords);
        live.addAll(tailWords);
        String current = wordsText(live);
        if (!current.isEmpty()) {
            if (!committed.isEmpty()) {
                if (!live.isEmpty() && !live.get(0).optBoolean("join", false)) committed += " ";
                committed += current;
            } else {
                committed = current;
            }
        }
        return committed.trim();
    }

    private byte[] readModelAsset(String rawName) throws Exception {
        try (InputStream raw = getAssets().open(rawName);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[65536];
            int n;
            while ((n = raw.read(buffer)) != -1) out.write(buffer, 0, n);
            return out.toByteArray();
        } catch (IOException missingRawAsset) {
            return readGzipAsset(rawName + ".gz");
        }
    }

    private byte[] readGzipAsset(String name) throws Exception {
        try (InputStream raw = getAssets().open(name);
             GZIPInputStream gzip = new GZIPInputStream(raw);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[65536];
            int n;
            while ((n = gzip.read(buffer)) != -1) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }

    private void stopRecording() {
        recording = false;
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) {}
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "TinyASR recording",
                    NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent stop = new Intent(this, TinyASRRecordingService.class).setAction(ACTION_TOGGLE);
        PendingIntent pending = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("TinyASR")
                .setContentText("در حال ضبط آفلاین؛ برای توقف لمس کنید")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_pause, "توقف", pending).build())
                .build();
    }

    private void notifyFailure(String message) {
        TinyASRAccessibilityService.setBubbleStatus("!", android.graphics.Color.rgb(190, 70, 30));
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(getApplicationContext(), "TinyASR: " + message, Toast.LENGTH_LONG).show());
        createChannel();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        nm.notify(NOTIFICATION_ID + 1, b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("TinyASR").setContentText(message).build());
    }

    @Override public void onDestroy() {
        stopRecording();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

}
