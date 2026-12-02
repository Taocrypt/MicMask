// SPDX-License-Identifier: MIT
// Ported from nasuiyile/mobile-rvc (https://github.com/nasuiyile/mobile-rvc),
// android/app/src/main/cpp/engine/conv_f16.cpp — MIT License, Copyright (c) 2026 nasuiyile.
// mobile-rvc in turn ports parts of RVC-Project/Retrieval-based-Voice-Conversion-WebUI
// (MIT License, Copyright (c) 2023 liujing04, 源文雨, Ftps).
// Full license texts: notices/mobile-rvc-MIT.txt, notices/RVC-MIT.txt.
// MicMask supplies the output tile separately for interleaved upsampling.
// fp16 multi-tap conv kernel. Compiled with -march=armv8.2-a+fp16 and only used after a
// runtime check, so the library still loads on ARMv8.0 CPUs.
#if defined(__aarch64__)

#include <arm_neon.h>

#include <algorithm>
#include <cstring>

#include "conv_kernels.hpp"
#include "thread_pool.hpp"

#if defined(__ANDROID__) || defined(__linux__)
#include <sys/auxv.h>
#ifndef HWCAP_ASIMDHP
#define HWCAP_ASIMDHP (1 << 10)
#endif
#ifndef HWCAP_FPHP
#define HWCAP_FPHP (1 << 9)
#endif
#elif defined(__APPLE__)
#include <sys/sysctl.h>
#endif

namespace mmvoc {

bool fp16_supported() {
#if defined(__ANDROID__) || defined(__linux__)
  unsigned long hw = getauxval(AT_HWCAP);
  return (hw & HWCAP_ASIMDHP) && (hw & HWCAP_FPHP);
#elif defined(__APPLE__)
  int v = 0;
  size_t n = sizeof v;
  return sysctlbyname("hw.optional.arm.FEAT_FP16", &v, &n, nullptr, 0) == 0 && v == 1;
#else
  return false;
#endif
}

void activate_row(const float* src, uint16_t* dst, int n, float slope) {
  int i = 0;
  for (; i + 8 <= n; i += 8) {
    float32x4_t lo = vld1q_f32(src + i), hi = vld1q_f32(src + i + 4);
    if (slope != 1.f) {
      lo = vbslq_f32(vcltq_f32(lo, vdupq_n_f32(0.f)), vmulq_n_f32(lo, slope), lo);
      hi = vbslq_f32(vcltq_f32(hi, vdupq_n_f32(0.f)), vmulq_n_f32(hi, slope), hi);
    }
    float16x8_t h = vcombine_f16(vcvt_f16_f32(lo), vcvt_f16_f32(hi));
    vst1q_u16(dst + i, vreinterpretq_u16_f16(h));
  }
  for (; i < n; ++i) {
    __fp16 h = static_cast<__fp16>(src[i] < 0.f ? src[i] * slope : src[i]);
    memcpy(dst + i, &h, 2);
  }
}

namespace {

constexpr int kTT16 = 24;  // 8 co x 24 t (3 x float16x8)
constexpr int kFlushTerms = 64;  // fp16 terms per fp32 flush: decoder SNR ~55 dB vs fp32

template<int Channels>
__attribute__((always_inline)) inline void flush(float* y, int ldy, float16x8_t (&acc)[Channels][3], bool first,
                                                const ConvArgs& a, int cot, int t0) {
#pragma unroll
  for (int c = 0; c < Channels; ++c) {
    int co = cot * Channels + c;
    float* yp = y + static_cast<size_t>(c) * ldy;
    float b = (first && a.bias) ? a.bias[co] : 0.f;
    float32x4_t bv = vdupq_n_f32(b);
    // Add the residual only on the first chunk. Later chunks accumulate into this tile's FP32 output.
    const float* previous = yp;
    if (first) previous = a.residual ? a.residual + static_cast<size_t>(co) * a.ldy + t0 : nullptr;
#pragma unroll
    for (int k = 0; k < 3; ++k) {
      float32x4_t lo = vaddq_f32(vcvt_f32_f16(vget_low_f16(acc[c][k])), bv);
      float32x4_t hi = vaddq_f32(vcvt_high_f32_f16(acc[c][k]), bv);
      if (previous) {
        lo = vaddq_f32(lo, vld1q_f32(previous + 8 * k));
        hi = vaddq_f32(hi, vld1q_f32(previous + 8 * k + 4));
      }
      vst1q_f32(yp + 8 * k, lo);
      vst1q_f32(yp + 8 * k + 4, hi);
      acc[c][k] = vdupq_n_f16(0);
    }
  }
}

template<int Channels>
void tile_f16(const ConvArgs& a, int cot, int t0, float* y, int ldy) {
  const __fp16* W = static_cast<const __fp16*>(a.w);
  const __fp16* X = static_cast<const __fp16*>(a.x);
  const int Ci = a.Ci, nt = a.ntaps;
  const int ci_chunk = std::max(1, kFlushTerms / std::max(1, nt));
  float16x8_t acc[Channels][3];
#pragma unroll
  for (int c = 0; c < Channels; ++c)
#pragma unroll
    for (int k = 0; k < 3; ++k) acc[c][k] = vdupq_n_f16(0);
  const __fp16* wp = W + static_cast<size_t>(cot) * Ci * nt * Channels;
  bool first = true;
  for (int c0 = 0; c0 < Ci; c0 += ci_chunk) {
    int c1 = std::min(Ci, c0 + ci_chunk);
    for (int ci = c0; ci < c1; ++ci) {
      const __fp16* xr = X + static_cast<ptrdiff_t>(ci) * a.ldx + t0;
      for (int tp = 0; tp < nt; ++tp, wp += Channels) {
        const __fp16* xp = xr + a.off[tp];
        float16x8_t x0 = vld1q_f16(xp), x1 = vld1q_f16(xp + 8), x2 = vld1q_f16(xp + 16);
#define RVC_FMA(l)                                          \
  acc[l][0] = vfmaq_laneq_f16(acc[l][0], x0, w, l);         \
  acc[l][1] = vfmaq_laneq_f16(acc[l][1], x1, w, l);         \
  acc[l][2] = vfmaq_laneq_f16(acc[l][2], x2, w, l);
        if constexpr (Channels == 1) {
          const auto w = vdupq_n_f16(*wp);
          RVC_FMA(0)
        } else {
          const auto w = vld1q_f16(wp);
          RVC_FMA(0) RVC_FMA(1) RVC_FMA(2) RVC_FMA(3) RVC_FMA(4) RVC_FMA(5) RVC_FMA(6) RVC_FMA(7)
        }
#undef RVC_FMA
      }
    }
    flush(y, ldy, acc, first, a, cot, t0);
    first = false;
  }
}

}  // namespace

void conv_f16(const ConvArgs* phases, int stride, ThreadPool& pool) {
  if (phases->Co == 1) conv_tiles<kTT16, uint16_t, tile_f16<1>, 1>(phases, stride, pool);
  else conv_tiles<kTT16, uint16_t, tile_f16<8>>(phases, stride, pool);
}

}  // namespace mmvoc

#endif  // __aarch64__
