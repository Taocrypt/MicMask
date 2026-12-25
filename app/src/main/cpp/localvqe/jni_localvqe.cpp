// MicMask：LocalVQE（localai-org/LocalVQE，Apache-2.0）回声消除的 JNI 封装（实验）。
// 只包 C API（localvqe_api.h）：建上下文、逐 hop（16 kHz、256 样本）处理麦克风 + 参考、重置、释放。
#include <jni.h>
#include <cstdint>
#include "localvqe_api.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_taocrypt_micmask_LocalVqe_nNew(JNIEnv* env, jclass, jstring jpath, jint threads) {
    const char* p = env->GetStringUTFChars(jpath, nullptr);
    localvqe_options_t o = localvqe_options_new();
    localvqe_ctx_t c = 0;
    if (o) {
        localvqe_options_set_model_path(o, p);
        if (threads > 0) localvqe_options_set_threads(o, threads);
        c = localvqe_new_with_options(o);
        localvqe_options_free(o);
    }
    env->ReleaseStringUTFChars(jpath, p);
    return (jlong) (intptr_t) c;
}

JNIEXPORT void JNICALL
Java_com_taocrypt_micmask_LocalVqe_nFree(JNIEnv*, jclass, jlong h) {
    if (h) localvqe_free((localvqe_ctx_t) (intptr_t) h);
}

JNIEXPORT jint JNICALL
Java_com_taocrypt_micmask_LocalVqe_nHop(JNIEnv*, jclass, jlong h) {
    return h ? localvqe_hop_length((localvqe_ctx_t) (intptr_t) h) : -1;
}

JNIEXPORT jint JNICALL
Java_com_taocrypt_micmask_LocalVqe_nRate(JNIEnv*, jclass, jlong h) {
    return h ? localvqe_sample_rate((localvqe_ctx_t) (intptr_t) h) : -1;
}

JNIEXPORT jint JNICALL
Java_com_taocrypt_micmask_LocalVqe_nFrame(JNIEnv* env, jclass, jlong h, jfloatArray mic, jfloatArray ref, jfloatArray out) {
    if (!h) return -100;
    jint n = env->GetArrayLength(mic);
    if (env->GetArrayLength(ref) < n || env->GetArrayLength(out) < n) return -101;
    jfloat* m = env->GetFloatArrayElements(mic, nullptr);
    jfloat* r = env->GetFloatArrayElements(ref, nullptr);
    jfloat* o = env->GetFloatArrayElements(out, nullptr);
    int rc = localvqe_process_frame_f32((localvqe_ctx_t) (intptr_t) h, m, r, n, o);
    env->ReleaseFloatArrayElements(out, o, 0);
    env->ReleaseFloatArrayElements(ref, r, JNI_ABORT);
    env->ReleaseFloatArrayElements(mic, m, JNI_ABORT);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_taocrypt_micmask_LocalVqe_nReset(JNIEnv*, jclass, jlong h) {
    if (h) localvqe_reset((localvqe_ctx_t) (intptr_t) h);
}

JNIEXPORT jstring JNICALL
Java_com_taocrypt_micmask_LocalVqe_nError(JNIEnv* env, jclass, jlong h) {
    const char* e = h ? localvqe_last_error((localvqe_ctx_t) (intptr_t) h) : "no context";
    return env->NewStringUTF(e ? e : "");
}

}
