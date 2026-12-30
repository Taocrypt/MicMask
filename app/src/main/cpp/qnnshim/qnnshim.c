/*
 * MicMask QNN HTP 后端垫片（libmicmask_qnnshim.so，feat/qnn-shim，原型来自 eval/ort-qnn-fusion tools/qnn-shim）。
 *
 * ORT QNN EP 的 backend_path 指向本库（App 把它复制到用户下载的 QNN 库同一目录，ORT 按 backend_path 同目录找 libQnnSystem.so），
 * 本库加载真正的 libQnnHtp.so（用户下载，不随 APK 分发），在其 QnnInterface_t 里把 graphCreate 换成包装函数，
 * 给每个新建的图追加 HTP 自定义图配置（例如 QNN_HTP_GRAPH_CONFIG_OPTION_ADVANCED_ACTIVATION_FUSION=15 置 false、
 * HIGH_PRECISION_SIGMOID=16 置 true），再调用原函数。
 * 不复制 QnnInterface_t（其函数表长度随 QNN API 版本变化），而是 mprotect 后就地改 graphCreate 指针（函数表前 16 项在 QNN 2.x 中固定）。
 * 就地改的是真库的静态提供者表：之后同进程里直接以真库为 backend_path 的会话拿到的也是包装函数——不设 MM_QNN_GCFG 时原样转调。
 * 不包含高通头文件；只声明用到的少数类型。思路参考 zoompilot/jetlink android/qnn/htp_no_activation_fusion.c（MIT），代码为重写。
 *
 * 配置：
 *  - 真库路径：Java 侧 QnnShim.nProbe(绝对路径) 先调（推荐），否则环境变量 MM_QNN_HTP_REAL，再否则本库同目录 libQnnHtp.so；
 *  - MM_QNN_GCFG（如 "15=0,16=1"）在每次 graphCreate 时读，不设则原样调用。App 侧在进程级锁里「设变量 → 建会话 → 清变量」。
 * 只在首次编译（graphCreate）时起作用；从 EP 上下文缓存加载不经过这里。
 * JNI（com.taocrypt.micmask.QnnShim）：nProbe 加载真库并打补丁，返回说明；nStatus 返回计数（补丁、带配置的图、最近一次状态）。
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MicMaskQnnShim", __VA_ARGS__)
#else
#define LOGI(...) do { fprintf(stderr, "[qnnshim] " __VA_ARGS__); fputc('\n', stderr); } while (0)
#endif

#define EXPORT __attribute__((visibility("default")))

typedef uint64_t Qnn_ErrorHandle_t;
typedef struct { uint32_t major, minor, patch; } Qnn_Version_t;
typedef struct { Qnn_Version_t coreApiVersion, backendApiVersion; } Qnn_ApiVersion_t;
typedef struct { uint32_t backendId; const char *providerName; Qnn_ApiVersion_t apiVersion; void *fns[16]; } QnnInterfaceHead_t;
typedef struct { uint32_t option; union { void *customConfig; uint64_t pad; }; } QnnGraph_Config_t;
typedef struct { uint32_t option; union { bool b; uint64_t pad[8]; }; } QnnHtpGraph_CustomConfig_t;
typedef Qnn_ErrorHandle_t (*GraphCreateFn)(void *, const char *, const QnnGraph_Config_t **, void **);
typedef Qnn_ErrorHandle_t (*GetProvidersFn)(const QnnInterfaceHead_t ***, uint32_t *);
#define IDX_GRAPH_CREATE 15
#define QNN_BACKEND_ID_HTP 6
#define QNN_GRAPH_CONFIG_OPTION_CUSTOM 0
#define MAXC 8

EXPORT Qnn_ErrorHandle_t QnnInterface_getProviders(const QnnInterfaceHead_t ***providers, uint32_t *num);

static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static GetProvidersFn real_get = NULL;
static GraphCreateFn real_create = NULL;
static char real_path[1024];
static char init_err[256];
/* 状态计数（nStatus）：打过补丁的提供者数、graphCreate 总次数、带配置的次数、最近一次配置与返回码 */
static int n_patched = 0, n_create = 0, n_cfg = 0;
static char last_cfg[128];
static unsigned long long last_status = 0;

/* 每次 graphCreate 时读 MM_QNN_GCFG：同一进程里别的模型编译时不设它就不受影响。
 * 配置数组 QNN 只在 graphCreate 内读（inferred），为保险每次新分配且不释放（每次编译几十字节）。 */
static int parse(const char *spec, QnnHtpGraph_CustomConfig_t **custom_out, QnnGraph_Config_t **gcfg_out) {
  if (!spec || !*spec) return 0;
  QnnHtpGraph_CustomConfig_t *custom = calloc(MAXC, sizeof *custom);
  QnnGraph_Config_t *gcfg = calloc(MAXC, sizeof *gcfg);
  if (!custom || !gcfg) { free(custom); free(gcfg); return 0; }
  char buf[256]; strncpy(buf, spec, sizeof buf - 1); buf[sizeof buf - 1] = 0;
  int n = 0; char *save = NULL;
  for (char *t = strtok_r(buf, ",", &save); t && n < MAXC; t = strtok_r(NULL, ",", &save)) {
    unsigned opt; int val;
    if (sscanf(t, "%u=%d", &opt, &val) != 2) continue;
    custom[n].option = opt; custom[n].b = val != 0;
    gcfg[n].option = QNN_GRAPH_CONFIG_OPTION_CUSTOM; gcfg[n].customConfig = &custom[n];
    ++n;
  }
  if (n == 0) { free(custom); free(gcfg); return 0; }
  *custom_out = custom; *gcfg_out = gcfg;
  return n;
}

static Qnn_ErrorHandle_t graph_create(void *ctx, const char *name, const QnnGraph_Config_t **orig, void **graph) {
  QnnHtpGraph_CustomConfig_t *custom = NULL; QnnGraph_Config_t *gcfg = NULL;
  pthread_mutex_lock(&mu);
  const char *spec = getenv("MM_QNN_GCFG");
  int ncfg = parse(spec, &custom, &gcfg);
  n_create++;
  if (ncfg > 0) { n_cfg++; strncpy(last_cfg, spec, sizeof last_cfg - 1); last_cfg[sizeof last_cfg - 1] = 0; }
  pthread_mutex_unlock(&mu);
  if (ncfg == 0) return real_create(ctx, name, orig, graph);
  size_t n = 0;
  if (orig) while (n < 256 && orig[n]) ++n;
  const QnnGraph_Config_t **all = calloc(n + ncfg + 1, sizeof(*all));
  if (!all) return 1002;
  for (size_t i = 0; i < n; ++i) all[i] = orig[i];
  for (int i = 0; i < ncfg; ++i) { all[n + i] = &gcfg[i]; LOGI("graphCreate %s: + HTP custom option %u = %d", name ? name : "?", custom[i].option, custom[i].b); }
  Qnn_ErrorHandle_t st = real_create(ctx, name, all, graph);
  pthread_mutex_lock(&mu); last_status = (unsigned long long)st; pthread_mutex_unlock(&mu);
  LOGI("graphCreate %s: status %llu", name ? name : "?", (unsigned long long)st);
  return st;
}

/* 调用方持有 mu。path 为 NULL 时按 MM_QNN_HTP_REAL / 同目录 libQnnHtp.so */
static void init_locked(const char *path) {
  if (real_get) return;
  char guess[1024];
  const char *real = path && *path ? path : getenv("MM_QNN_HTP_REAL");
  if (!real || !*real) {
    Dl_info di;
    if (dladdr((void *)init_locked, &di) && di.dli_fname) {
      strncpy(guess, di.dli_fname, sizeof guess - 32); guess[sizeof guess - 32] = 0;
      char *s = strrchr(guess, '/'); strcpy(s ? s + 1 : guess, "libQnnHtp.so"); real = guess;
    }
  }
  if (!real) { snprintf(init_err, sizeof init_err, "no real backend path"); return; }
  void *h = dlopen(real, RTLD_NOW | RTLD_GLOBAL);
  if (!h) { const char *e = dlerror(); snprintf(init_err, sizeof init_err, "dlopen %s failed: %s", real, e ? e : "?"); LOGI("%s", init_err); return; }
  GetProvidersFn g = (GetProvidersFn)dlsym(h, "QnnInterface_getProviders");
  if (!g) { snprintf(init_err, sizeof init_err, "no QnnInterface_getProviders in %s", real); LOGI("%s", init_err); return; }
  if ((void *)g == (void *)&QnnInterface_getProviders) { snprintf(init_err, sizeof init_err, "real backend resolves to the shim itself: %s", real); return; }
  strncpy(real_path, real, sizeof real_path - 1);
  real_get = g; init_err[0] = 0;
  LOGI("real backend %s, getProviders %p", real, (void *)real_get);
}

/* 调用方持有 mu */
static Qnn_ErrorHandle_t get_and_patch_locked(const QnnInterfaceHead_t ***providers, uint32_t *num) {
  if (!real_get) return 1000;
  Qnn_ErrorHandle_t st = real_get(providers, num);
  if (st != 0 || !providers || !*providers) return st;
  long pg = sysconf(_SC_PAGESIZE);
  for (uint32_t i = 0; i < *num; ++i) {
    QnnInterfaceHead_t *p = (QnnInterfaceHead_t *)(*providers)[i];
    if (!p || p->backendId != QNN_BACKEND_ID_HTP || p->fns[IDX_GRAPH_CREATE] == (void *)graph_create) continue;
    uintptr_t a = (uintptr_t)&p->fns[IDX_GRAPH_CREATE] & ~(uintptr_t)(pg - 1);
    /* 8 字节对齐的指针不会跨页 */
    if (mprotect((void *)a, (size_t)pg, PROT_READ | PROT_WRITE) != 0) { LOGI("mprotect failed"); continue; }   /* 不恢复：页可能本来就是 .data 可写 */
    if (!real_create) real_create = (GraphCreateFn)p->fns[IDX_GRAPH_CREATE];
    p->fns[IDX_GRAPH_CREATE] = (void *)graph_create;
    n_patched++;
    LOGI("patched provider %s api %u.%u.%u", p->providerName ? p->providerName : "?", p->apiVersion.backendApiVersion.major,
         p->apiVersion.backendApiVersion.minor, p->apiVersion.backendApiVersion.patch);
  }
  return st;
}

EXPORT Qnn_ErrorHandle_t QnnInterface_getProviders(const QnnInterfaceHead_t ***providers, uint32_t *num) {
  pthread_mutex_lock(&mu);
  init_locked(NULL);
  Qnn_ErrorHandle_t st = get_and_patch_locked(providers, num);
  pthread_mutex_unlock(&mu);
  return st;
}

static jstring jstr(JNIEnv *env, const char *s) { return (*env)->NewStringUTF(env, s); }

/* 加载真库并打补丁（不建任何 QNN 对象）。返回 "ok ..." 或 "err ..." */
EXPORT jstring Java_com_taocrypt_micmask_QnnShim_nProbe(JNIEnv *env, jclass cls, jstring jreal) {
  (void)cls;
  const char *real = jreal ? (*env)->GetStringUTFChars(env, jreal, NULL) : NULL;
  char out[512];
  pthread_mutex_lock(&mu);
  init_locked(real);
  if (!real_get) snprintf(out, sizeof out, "err %s", init_err[0] ? init_err : "init failed");
  else {
    const QnnInterfaceHead_t **pp = NULL; uint32_t n = 0;
    Qnn_ErrorHandle_t st = get_and_patch_locked(&pp, &n);
    unsigned htp = 0; unsigned ma = 0, mi = 0, pa = 0; bool patched = false;
    for (uint32_t i = 0; st == 0 && pp && i < n; ++i) if (pp[i] && pp[i]->backendId == QNN_BACKEND_ID_HTP) {
      htp++; ma = pp[i]->apiVersion.backendApiVersion.major; mi = pp[i]->apiVersion.backendApiVersion.minor; pa = pp[i]->apiVersion.backendApiVersion.patch;
      if (pp[i]->fns[IDX_GRAPH_CREATE] == (void *)graph_create) patched = true;
    }
    if (st != 0) snprintf(out, sizeof out, "err getProviders status %llu", (unsigned long long)st);
    else if (!patched) snprintf(out, sizeof out, "err graphCreate not patched (providers %u, htp %u)", n, htp);
    else snprintf(out, sizeof out, "ok real %s, providers %u, htp backend api %u.%u.%u, graphCreate patched", real_path, n, ma, mi, pa);
  }
  pthread_mutex_unlock(&mu);
  if (real) (*env)->ReleaseStringUTFChars(env, jreal, real);
  return jstr(env, out);
}

EXPORT jstring Java_com_taocrypt_micmask_QnnShim_nStatus(JNIEnv *env, jclass cls) {
  (void)cls;
  char out[512];
  pthread_mutex_lock(&mu);
  snprintf(out, sizeof out, "patched=%d creates=%d withCfg=%d lastCfg=%s lastStatus=%llu real=%s%s%s", n_patched, n_create, n_cfg,
           last_cfg[0] ? last_cfg : "-", last_status, real_path[0] ? real_path : "-", init_err[0] ? " err=" : "", init_err);
  pthread_mutex_unlock(&mu);
  return jstr(env, out);
}
