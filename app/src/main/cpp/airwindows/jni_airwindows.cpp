// MicMask：airwindows 效果的 JNI 封装（自写，GPL-3.0 随本项目）。Kotlin 侧见 inject/Airwindows.kt。
// 线程约定：nCreate / nFree 只在非音频线程调用（会分配 / 释放内存）；nProcess / nSetParam 在音频线程调用，不分配。
// 参数名 / 显示文本给界面用（App 进程里另建一个探针实例查询，不碰注入进程里的实例）。
#include <jni.h>

#include <cstdio>
#include <cstring>

#include "aw_core.h"

#define FN(n) Java_com_taocrypt_micmask_inject_Airwindows_##n

namespace {
struct Handle {
    mmaw::Mono mono;
    int np;
    Handle(AirwinConsolidatedBase *f, int block, int n) : mono(f, block), np(n) {}
};

inline Handle *H(jlong h) { return reinterpret_cast<Handle *>(h); }

Handle *make(const char *name, float sr, int block)
{
    AirwinConsolidatedBase *f = mmaw::create(name, sr);
    if (!f)
        return nullptr;
    return new Handle(f, block > 0 ? block : 480, mmaw::numParams(name));
}

jstring str(JNIEnv *env, const char *s)
{
    // 插件文本按 ASCII 处理：把非 ASCII 字节换成 '?'，免得 NewStringUTF 遇到非法 Modified UTF-8 直接中止进程
    char b[kVstMaxParamStrLen * 2 + 8];
    size_t i = 0;
    for (; s && s[i] && i < sizeof(b) - 1; i++)
        b[i] = (static_cast<unsigned char>(s[i]) < 0x80) ? s[i] : '?';
    b[i] = 0;
    return env->NewStringUTF(b);
}
} // namespace

extern "C" {

JNIEXPORT jobjectArray JNICALL FN(nNames)(JNIEnv *env, jclass)
{
    int n = 0;
    for (auto p = mmaw::names(); *p; ++p)
        n++;
    jclass sc = env->FindClass("java/lang/String");
    jobjectArray a = env->NewObjectArray(n, sc, nullptr);
    int i = 0;
    for (auto p = mmaw::names(); *p; ++p) {
        jstring s = env->NewStringUTF(*p);
        env->SetObjectArrayElement(a, i++, s);
        env->DeleteLocalRef(s);
    }
    return a;
}

JNIEXPORT jlong JNICALL FN(nCreate)(JNIEnv *env, jclass, jstring name, jint sr, jint block)
{
    if (!name)
        return 0;
    const char *nm = env->GetStringUTFChars(name, nullptr);
    if (!nm)
        return 0;
    Handle *h = make(nm, static_cast<float>(sr), block);
    env->ReleaseStringUTFChars(name, nm);
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT void JNICALL FN(nFree)(JNIEnv *, jclass, jlong h) { delete H(h); }

JNIEXPORT jint JNICALL FN(nNumParams)(JNIEnv *, jclass, jlong h) { return h ? H(h)->np : 0; }

JNIEXPORT jfloat JNICALL FN(nGetParam)(JNIEnv *, jclass, jlong h, jint i)
{
    if (!h || i < 0 || i >= H(h)->np)
        return 0.f;
    return H(h)->mono.fx->getParameter(i);
}

JNIEXPORT void JNICALL FN(nSetParam)(JNIEnv *, jclass, jlong h, jint i, jfloat v)
{
    if (!h || i < 0 || i >= H(h)->np)
        return;
    if (!(v == v))
        v = 0.f;
    v = v < 0.f ? 0.f : (v > 1.f ? 1.f : v);
    H(h)->mono.fx->setParameter(i, v);
}

JNIEXPORT jstring JNICALL FN(nParamName)(JNIEnv *env, jclass, jlong h, jint i)
{
    char t[kVstMaxParamStrLen * 2 + 8] = {0};
    if (h && i >= 0 && i < H(h)->np)
        H(h)->mono.fx->getParameterName(i, t);
    return str(env, t);
}

JNIEXPORT jstring JNICALL FN(nParamDisplay)(JNIEnv *env, jclass, jlong h, jint i)
{
    char t[kVstMaxParamStrLen * 2 + 8] = {0};
    if (h && i >= 0 && i < H(h)->np)
        H(h)->mono.fx->getParameterDisplay(i, t);
    return str(env, t);
}

JNIEXPORT jstring JNICALL FN(nParamLabel)(JNIEnv *env, jclass, jlong h, jint i)
{
    char t[kVstMaxParamStrLen * 2 + 8] = {0};
    if (h && i >= 0 && i < H(h)->np)
        H(h)->mono.fx->getParameterLabel(i, t);
    return str(env, t);
}

// 原地处理一块单声道 float；返回被置零的非法样本数（NaN / Inf）
JNIEXPORT jint JNICALL FN(nProcess)(JNIEnv *env, jclass, jlong h, jfloatArray buf, jint n)
{
    if (!h || !buf || n <= 0)
        return 0;
    if (n > env->GetArrayLength(buf))
        n = env->GetArrayLength(buf);
    float *x = static_cast<float *>(env->GetPrimitiveArrayCritical(buf, nullptr));
    if (!x)
        return 0;
    int bad = H(h)->mono.process(x, n);
    env->ReleasePrimitiveArrayCritical(buf, x, 0);
    return bad;
}

// ---- 沙箱测试入口（无 JNI；awtest 通过 dlopen 调用）----
__attribute__((visibility("default"))) void *mmaw_test_create(const char *name, float sr, int block) { return make(name, sr, block); }
__attribute__((visibility("default"))) void mmaw_test_free(void *h) { delete static_cast<Handle *>(h); }
__attribute__((visibility("default"))) int mmaw_test_process(void *h, float *x, int n) { return static_cast<Handle *>(h)->mono.process(x, n); }
__attribute__((visibility("default"))) int mmaw_test_nparams(void *h) { return static_cast<Handle *>(h)->np; }
__attribute__((visibility("default"))) void mmaw_test_set(void *h, int i, float v)
{
    auto *p = static_cast<Handle *>(h);
    if (i >= 0 && i < p->np)
        p->mono.fx->setParameter(i, v);
}
__attribute__((visibility("default"))) const char *const *mmaw_test_names() { return mmaw::names(); }

} // extern "C"
