package app.tinyasr;

/** JNI bridge to the native Rust TinyASR engine. */
final class TinyASRNative {
    static {
        System.loadLibrary("tinyasr_jni");
    }
    private TinyASRNative() {}
    static native boolean loadModels(byte[] asr, byte[] vad);
    static native boolean startSession(String language);
    static native String push(float[] samples);
    static native String finish();
    static native void release();
}
