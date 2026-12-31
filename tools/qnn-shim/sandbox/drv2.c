/* drv2 <model.onnx> <outprefix> <cpu|qnn> <indir>：输入从 <indir>/<输入名>.bin 读（按会话给的类型与形状，float32 / int64 / float16），
   输出写 <outprefix>.<i>.bin（原类型）。QNN 模式读环境变量 QNN_PLUGIN、QNN_BACKEND、QNN_OPTS("k=v;k=v")、ALLOW_CPU、REPS、ORT_VERBOSE。
   比 drv.c 多：任意个输入输出（≤64）、int64 输入（M5 codec 的 codes / offset）。 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "onnxruntime_c_api.h"
static const OrtApi *A;
#define CK(x) do { OrtStatus *s_ = (x); if (s_) { fprintf(stderr, "ORT error %s: %s\n", #x, A->GetErrorMessage(s_)); exit(2); } } while (0)
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec * 1e-9; }
static size_t esz(ONNXTensorElementDataType t) { return t == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 || t == ONNX_TENSOR_ELEMENT_DATA_TYPE_DOUBLE ? 8 : t == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16 ? 2 : t == ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL || t == ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8 ? 1 : 4; }
int main(int argc, char **argv) {
  if (argc < 5) return 1;
  A = OrtGetApiBase()->GetApi(ORT_API_VERSION);
  OrtEnv *env; CK(A->CreateEnv(getenv("ORT_VERBOSE") ? ORT_LOGGING_LEVEL_VERBOSE : ORT_LOGGING_LEVEL_WARNING, "drv2", &env));
  OrtSessionOptions *so; CK(A->CreateSessionOptions(&so));
  CK(A->SetIntraOpNumThreads(so, 2));
  if (!strcmp(argv[3], "qnn")) {
    CK(A->RegisterExecutionProviderLibrary(env, "QNN", getenv("QNN_PLUGIN")));
    const OrtEpDevice *const *devs; size_t nd; CK(A->GetEpDevices(env, &devs, &nd));
    const OrtEpDevice *pick = NULL;
    for (size_t i = 0; i < nd; ++i) { const char *en = A->EpDevice_EpName(devs[i]); if (strstr(en, "QNN") && !pick) pick = devs[i]; }
    if (!pick) { fprintf(stderr, "no QNN device\n"); return 3; }
    const char *keys[32], *vals[32]; int nk = 0; static char buf[4096];
    keys[nk] = "backend_path"; vals[nk++] = getenv("QNN_BACKEND");
    if (getenv("QNN_OPTS")) {
      strncpy(buf, getenv("QNN_OPTS"), sizeof buf - 1);
      for (char *t = strtok(buf, ";"); t && nk < 31; t = strtok(NULL, ";")) { char *e = strchr(t, '='); if (!e) continue; *e = 0; keys[nk] = t; vals[nk++] = e + 1; }
    }
    for (int i = 0; i < nk; ++i) fprintf(stderr, "opt %s=%s\n", keys[i], vals[i]);
    CK(A->SessionOptionsAppendExecutionProvider_V2(so, env, &pick, 1, keys, vals, nk));
    CK(A->AddSessionConfigEntry(so, "session.disable_cpu_ep_fallback", getenv("ALLOW_CPU") ? "0" : "1"));
    if (getenv("CTX_OUT")) { CK(A->AddSessionConfigEntry(so, "ep.context_enable", "1")); CK(A->AddSessionConfigEntry(so, "ep.context_file_path", getenv("CTX_OUT"))); CK(A->AddSessionConfigEntry(so, "ep.context_embed_mode", "0")); }
  }
  double t0 = now();
  OrtSession *se; CK(A->CreateSession(env, argv[1], so, &se));
  fprintf(stderr, "session created in %.1f s\n", now() - t0);
  if (getenv("CREATE_ONLY")) return 0;
  OrtAllocator *al; CK(A->GetAllocatorWithDefaultOptions(&al));
  size_t ni, no; CK(A->SessionGetInputCount(se, &ni)); CK(A->SessionGetOutputCount(se, &no));
  char *in_names[64], *out_names[64]; OrtValue *ins[64] = {0}, *outs[64] = {0};
  OrtMemoryInfo *mi; CK(A->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &mi));
  for (size_t i = 0; i < ni; ++i) {
    CK(A->SessionGetInputName(se, i, al, &in_names[i]));
    OrtTypeInfo *ti; CK(A->SessionGetInputTypeInfo(se, i, &ti)); const OrtTensorTypeAndShapeInfo *tsi; CK(A->CastTypeInfoToTensorInfo(ti, &tsi));
    ONNXTensorElementDataType ty; CK(A->GetTensorElementType(tsi, &ty));
    size_t nd; CK(A->GetDimensionsCount(tsi, &nd)); int64_t dims[8]; CK(A->GetDimensions(tsi, dims, nd));
    size_t cnt = 1; for (size_t d = 0; d < nd; ++d) { if (dims[d] < 1) dims[d] = 1; cnt *= dims[d]; }
    size_t bytes = cnt * esz(ty); void *data = malloc(bytes);
    char path[1024]; snprintf(path, sizeof path, "%s/%s.bin", argv[4], in_names[i]);
    FILE *f = fopen(path, "rb"); if (!f || fread(data, 1, bytes, f) != bytes) { fprintf(stderr, "input %s read fail (%zu bytes)\n", path, bytes); return 4; } fclose(f);
    CK(A->CreateTensorWithDataAsOrtValue(mi, data, bytes, dims, nd, ty, &ins[i]));
  }
  for (size_t i = 0; i < no; ++i) CK(A->SessionGetOutputName(se, i, al, &out_names[i]));
  int reps = getenv("REPS") ? atoi(getenv("REPS")) : 1;
  for (int r = 0; r < reps; ++r) {
    for (size_t i = 0; i < no; ++i) if (outs[i]) { A->ReleaseValue(outs[i]); outs[i] = NULL; }
    double t1 = now();
    CK(A->Run(se, NULL, (const char *const *)in_names, (const OrtValue *const *)ins, ni, (const char *const *)out_names, no, outs));
    fprintf(stderr, "run %d: %.3f s\n", r, now() - t1);
  }
  for (size_t i = 0; i < no; ++i) {
    OrtTensorTypeAndShapeInfo *oi; CK(A->GetTensorTypeAndShape(outs[i], &oi)); size_t c; CK(A->GetTensorShapeElementCount(oi, &c));
    ONNXTensorElementDataType ty; CK(A->GetTensorElementType(oi, &ty));
    void *p; CK(A->GetTensorMutableData(outs[i], &p));
    char path[1024]; snprintf(path, sizeof path, "%s.%zu.bin", argv[2], i); FILE *fo = fopen(path, "wb"); fwrite(p, esz(ty), c, fo); fclose(fo);
    fprintf(stderr, "output %s: %zu elems\n", out_names[i], c);
  }
  return 0;
}
