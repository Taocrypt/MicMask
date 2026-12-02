// Current-thread only. The caller verifies the kernel's effective mask after every change.
#include <jni.h>
#include <sched.h>

extern "C" JNIEXPORT jintArray JNICALL
Java_com_taocrypt_micmask_CpuPin_nGet(JNIEnv* env, jclass) {
  cpu_set_t mask;
  CPU_ZERO(&mask);
  if (sched_getaffinity(0, sizeof(mask), &mask) != 0) return nullptr;
  jint ids[CPU_SETSIZE];
  int count = 0;
  for (int id = 0; id < CPU_SETSIZE; ++id) {
    if (CPU_ISSET(id, &mask)) ids[count++] = id;
  }
  jintArray result = env->NewIntArray(count);
  if (result != nullptr) env->SetIntArrayRegion(result, 0, count, ids);
  return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_taocrypt_micmask_CpuPin_nSet(JNIEnv* env, jclass, jintArray values) {
  if (!values) return JNI_FALSE;
  const jsize count = env->GetArrayLength(values);
  if (count <= 0 || count > CPU_SETSIZE) return JNI_FALSE;
  jint ids[CPU_SETSIZE];
  env->GetIntArrayRegion(values, 0, count, ids);
  if (env->ExceptionCheck()) return JNI_FALSE;
  cpu_set_t mask;
  CPU_ZERO(&mask);
  for (jsize i = 0; i < count; ++i) {
    if (ids[i] < 0 || ids[i] >= CPU_SETSIZE) return JNI_FALSE;
    CPU_SET(ids[i], &mask);
  }
  return sched_setaffinity(0, sizeof(mask), &mask) == 0;
}
