#include <jni.h>
#include <mutex>
#include <string>
#include <vector>
#include <cstring>
#include "tinyasr.h"

static std::mutex g_mutex;
static tinyasr_models* g_models = nullptr;
static tinyasr_session* g_session = nullptr;
static std::string g_last_error;

extern "C" JNIEXPORT jboolean JNICALL
Java_app_tinyasr_TinyASRNative_loadModels(JNIEnv* env, jclass, jbyteArray asr, jbyteArray vad) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_session) { tinyasr_session_free(g_session); g_session = nullptr; }
    if (g_models) { tinyasr_free(g_models); g_models = nullptr; }
    g_last_error.clear();
    if (!asr || !vad) {
        g_last_error = "Recognizer or VAD model byte array is null";
        return JNI_FALSE;
    }
    const jsize an = env->GetArrayLength(asr), vn = env->GetArrayLength(vad);
    if (an <= 0 || vn <= 0) {
        g_last_error = "Recognizer or VAD model is empty";
        return JNI_FALSE;
    }

    // Avoid an additional pair of full-size std::vector copies for large models.
    // tinyasr_load copies model data into its own owned structures before returning.
    jbyte* a = env->GetByteArrayElements(asr, nullptr);
    if (!a) {
        g_last_error = "JNI could not access recognizer model bytes";
        return JNI_FALSE;
    }
    jbyte* v = env->GetByteArrayElements(vad, nullptr);
    if (!v) {
        env->ReleaseByteArrayElements(asr, a, JNI_ABORT);
        g_last_error = "JNI could not access VAD model bytes";
        return JNI_FALSE;
    }

    char err[512] = {};
    g_models = tinyasr_load(reinterpret_cast<const uint8_t*>(a), static_cast<size_t>(an),
                            reinterpret_cast<const uint8_t*>(v), static_cast<size_t>(vn),
                            err, sizeof(err));

    // Input arrays are read-only; JNI_ABORT prevents copying modified bytes back.
    env->ReleaseByteArrayElements(vad, v, JNI_ABORT);
    env->ReleaseByteArrayElements(asr, a, JNI_ABORT);
    if (!g_models) g_last_error = err[0] ? err : "Native model loader returned null without a diagnostic";
    return g_models ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_app_tinyasr_TinyASRNative_lastError(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_tinyasr_TinyASRNative_startSession(JNIEnv* env, jclass, jstring language) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_models) return JNI_FALSE;
    if (g_session) { tinyasr_session_free(g_session); g_session = nullptr; }
    const char* lang = language ? env->GetStringUTFChars(language, nullptr) : nullptr;
    g_session = tinyasr_session_new(g_models, lang, lang, nullptr, 2, 1);
    if (language && lang) env->ReleaseStringUTFChars(language, lang);
    return g_session ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_app_tinyasr_TinyASRNative_push(JNIEnv* env, jclass, jfloatArray input) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_session || !input) return env->NewStringUTF("[]");
    const jsize n = env->GetArrayLength(input);
    std::vector<jfloat> pcm((size_t)n);
    env->GetFloatArrayRegion(input, 0, n, pcm.data());
    const char* json = tinyasr_session_push(g_session, pcm.data(), pcm.size());
    return env->NewStringUTF(json ? json : "[]");
}

// Zero-copy PCM entry point for MediaCodec/native file decoding.
// The caller must pass a direct ByteBuffer containing native-order float32 PCM.
extern "C" JNIEXPORT jstring JNICALL
Java_app_tinyasr_TinyASRNative_pushDirect(JNIEnv* env, jclass, jobject input, jint sampleCount) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_session || !input) return env->NewStringUTF("[]");
    auto* pcm = static_cast<const float*>(env->GetDirectBufferAddress(input));
    const jlong bytes = env->GetDirectBufferCapacity(input);
    if (!pcm || bytes <= 0 || bytes % static_cast<jlong>(sizeof(float)) != 0 || sampleCount <= 0)
        return env->NewStringUTF("[]");
    const size_t capacitySamples = static_cast<size_t>(bytes / sizeof(float));
    const size_t samples = static_cast<size_t>(sampleCount);
    if (samples > capacitySamples) return env->NewStringUTF("[]");
    const char* json = tinyasr_session_push(g_session, pcm, samples);
    return env->NewStringUTF(json ? json : "[]");
}

extern "C" JNIEXPORT jstring JNICALL
Java_app_tinyasr_TinyASRNative_finish(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_session) return env->NewStringUTF("[]");
    const char* json = tinyasr_session_finish(g_session);
    jstring result = env->NewStringUTF(json ? json : "[]");
    tinyasr_session_free(g_session);
    g_session = nullptr;
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_app_tinyasr_TinyASRNative_release(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_session) { tinyasr_session_free(g_session); g_session = nullptr; }
    if (g_models) { tinyasr_free(g_models); g_models = nullptr; }
}
