/* 沙箱用 ORT C API 驱动：drv <model.onnx> <out.bin> <cpu|qnn> [in1.f32 ...]；QNN 模式读环境变量 QNN_PLUGIN、QNN_BACKEND、QNN_OPTS("k=v;k=v") */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "onnxruntime_c_api.h"
static const OrtApi *A;
#define CK(x) do { OrtStatus *s_ = (x); if (s_) { fprintf(stderr, "ORT error %s: %s\n", #x, A->GetErrorMessage(s_)); exit(2); } } while (0)
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec * 1e-9; }
int main(int argc, char **argv) {
  if (argc < 4) return 1;
  A = OrtGetApiBase()->GetApi(ORT_API_VERSION);
  OrtEnv *env; CK(A->CreateEnv(getenv("ORT_VERBOSE") ? ORT_LOGGING_LEVEL_VERBOSE : ORT_LOGGING_LEVEL_WARNING, "drv", &env));
  OrtSessionOptions *so; CK(A->CreateSessionOptions(&so));
  CK(A->SetIntraOpNumThreads(so, 2));
  if (!strcmp(argv[3], "qnn")) {
    CK(A->RegisterExecutionProviderLibrary(env, "QNN", getenv("QNN_PLUGIN")));
    const OrtEpDevice *const *devs; size_t nd; CK(A->GetEpDevices(env, &devs, &nd));
    const OrtEpDevice *pick = NULL;
    for (size_t i = 0; i < nd; ++i) {
      const char *en = A->EpDevice_EpName(devs[i]);
      const OrtHardwareDevice *hw = A->EpDevice_Device(devs[i]);
      fprintf(stderr, "ep device %zu: %s type %d vendor %s\n", i, en, (int)A->HardwareDevice_Type(hw), A->HardwareDevice_Vendor(hw));
      if (strstr(en, "QNN") && !pick) pick = devs[i];
    }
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
  }
  double t0 = now();
  OrtSession *se; CK(A->CreateSession(env, argv[1], so, &se));
  fprintf(stderr, "session created in %.1f s\n", now() - t0);
  OrtAllocator *al; CK(A->GetAllocatorWithDefaultOptions(&al));
  size_t ni, no; CK(A->SessionGetInputCount(se, &ni)); CK(A->SessionGetOutputCount(se, &no));
  char *in_names[8], *out_names[8]; OrtValue *ins[8] = {0}, *outs[8] = {0};
  OrtMemoryInfo *mi; CK(A->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &mi));
  for (size_t i = 0; i < ni; ++i) {
    CK(A->SessionGetInputName(se, i, al, &in_names[i]));
    OrtTypeInfo *ti; CK(A->SessionGetInputTypeInfo(se, i, &ti)); const OrtTensorTypeAndShapeInfo *tsi; CK(A->CastTypeInfoToTensorInfo(ti, &tsi));
    size_t nd; CK(A->GetDimensionsCount(tsi, &nd)); int64_t dims[8]; CK(A->GetDimensions(tsi, dims, nd));
    size_t cnt = 1; for (size_t d = 0; d < nd; ++d) { if (dims[d] < 1) dims[d] = 1; cnt *= dims[d]; }
    float *data = malloc(cnt * 4); FILE *f = fopen(argv[4 + i], "rb"); if (!f || fread(data, 4, cnt, f) != cnt) { fprintf(stderr, "input %zu read fail (%zu floats)\n", i, cnt); return 4; } fclose(f);
    CK(A->CreateTensorWithDataAsOrtValue(mi, data, cnt * 4, dims, nd, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &ins[i]));
  }
  for (size_t i = 0; i < no; ++i) CK(A->SessionGetOutputName(se, i, al, &out_names[i]));
  int reps = getenv("REPS") ? atoi(getenv("REPS")) : 1;
  for (int r = 0; r < reps; ++r) {
    for (size_t i = 0; i < no; ++i) if (outs[i]) { A->ReleaseValue(outs[i]); outs[i] = NULL; }
    double t1 = now();
    CK(A->Run(se, NULL, (const char *const *)in_names, (const OrtValue *const *)ins, ni, (const char *const *)out_names, no, outs));
    fprintf(stderr, "run %d: %.3f s\n", r, now() - t1);
  }
  FILE *fo = fopen(argv[2], "wb");
  for (size_t i = 0; i < no; ++i) {
    OrtTensorTypeAndShapeInfo *oi; CK(A->GetTensorTypeAndShape(outs[i], &oi)); size_t c; CK(A->GetTensorShapeElementCount(oi, &c));
    float *p; CK(A->GetTensorMutableData(outs[i], (void **)&p)); fwrite(p, 4, c, fo);
    fprintf(stderr, "output %s: %zu floats\n", out_names[i], c);
  }
  fclose(fo); return 0;
}
