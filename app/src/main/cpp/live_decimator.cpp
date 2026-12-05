#include <arm_neon.h>
#include <jni.h>

// Process only the requested output span. The caller retains existing overlap reuse.
static void decimate97(const float* input, int size, const float* weights,
                           float* output, int first, int last) {
    constexpr int half = 48;
    constexpr int taps = 2 * half + 1;
    int i = first;
    const auto scalar = [&](int index) {
        const int start = index * 3 - half;
        const int firstTap = start < 0 ? -start : 0;
        const int lastTap = size - start < taps ? size - start : taps;
        float sum = 0.0f;
        for (int tap = firstTap; tap < lastTap; ++tap) {
            sum += input[start + tap] * weights[tap];
        }
        output[index] = sum;
    };

    for (; i < last && i * 3 < half; ++i) scalar(i);
    // LD3 gathers four stride-three samples, reading two unused floats past its fourth lane.
    for (; i + 4 <= last && (i + 3) * 3 + half + 2 < size; i += 4) {
        const float* x = input + i * 3 - half;
        float32x4_t sum = vdupq_n_f32(0.0f);
        for (int tap = 0; tap < taps; ++tap) {
            sum = vaddq_f32(sum, vmulq_n_f32(vld3q_f32(x + tap).val[0], weights[tap]));
        }
        vst1q_f32(output + i, sum);
    }
    for (; i < last; ++i) scalar(i);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_taocrypt_micmask_LiveDecimator_runNative(JNIEnv* env, jobject, jfloatArray input,
                                                 jfloatArray weights, jfloatArray output,
                                                 jint leftEnd, jint rightStart) {
    const auto size = env->GetArrayLength(input);
    const auto frames = env->GetArrayLength(output);
    if (frames != size / 3 || env->GetArrayLength(weights) != 97 ||
        leftEnd < 0 || rightStart < leftEnd || rightStart > frames) return JNI_FALSE;
    float kernel[97];
    env->GetFloatArrayRegion(weights, 0, 97, kernel);
    if (env->ExceptionCheck()) return JNI_FALSE;
    auto* x = env->GetFloatArrayElements(input, nullptr);
    if (!x) return JNI_FALSE;
    auto* y = env->GetFloatArrayElements(output, nullptr);
    if (!y) {
        env->ReleaseFloatArrayElements(input, x, JNI_ABORT);
        return JNI_FALSE;
    }
    decimate97(x, size, kernel, y, 0, leftEnd);
    decimate97(x, size, kernel, y, rightStart, frames);
    env->ReleaseFloatArrayElements(output, y, 0);
    env->ReleaseFloatArrayElements(input, x, JNI_ABORT);
    return JNI_TRUE;
}
