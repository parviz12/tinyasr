package app.tinyasr;

import java.nio.ByteBuffer;

/** JNI bridge to the native Rust TinyASR engine. */
final class TinyASRNative {
    static {
        System.loadLibrary("tinyasr_jni");
    }
    private TinyASRNative() {}
    static native boolean loadModels(byte[] asr, byte[] vad);
    static native String lastError();
    static native boolean startSession(String language);
    static native String push(float[] samples);
    /** Zero-copy input. Buffer must be direct and contain native-order float32 PCM. */
    static native String pushDirect(ByteBuffer samples, int sampleCount);
    static native String finish();
    static native void release();
}
