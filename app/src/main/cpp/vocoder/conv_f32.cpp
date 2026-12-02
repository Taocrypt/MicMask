// SPDX-License-Identifier: MIT
// Ported from nasuiyile/mobile-rvc (https://github.com/nasuiyile/mobile-rvc),
// android/app/src/main/cpp/engine/conv_f32.cpp — MIT License, Copyright (c) 2026 nasuiyile.
// mobile-rvc in turn ports parts of RVC-Project/Retrieval-based-Voice-Conversion-WebUI
// (MIT License, Copyright (c) 2023 liujing04, 源文雨, Ftps).
// Full license texts: notices/mobile-rvc-MIT.txt, notices/RVC-MIT.txt.
// MicMask supplies the output tile separately for interleaved upsampling.
// fp32 multi-tap conv kernel (NEON on arm64, scalar elsewhere) + helpers.
#include <algorithm>
#include <cstring>

#include "common.hpp"
#include "conv_kernels.hpp"
#include "thread_pool.hpp"

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace mmvoc {

namespace {

constexpr int kTT32 = 12;  // fp32 register tile: 8 co x 12 t

template<int Channels>
void tile_f32(const ConvArgs& a, int cot, int t0, float* y, int ldy) {
  const float* W = static_cast<const float*>(a.w);
  const float* X = static_cast<const float*>(a.x);
  const int Ci = a.Ci, nt = a.ntaps;
#if defined(__aarch64__)
  float32x4_t acc[Channels][3];
  for (int c = 0; c < Channels; ++c)
    for (int k = 0; k < 3; ++k) acc[c][k] = vdupq_n_f32(0.f);
  const float* wp = W + static_cast<size_t>(cot) * Ci * nt * Channels;
  for (int ci = 0; ci < Ci; ++ci) {
    const float* xr = X + static_cast<ptrdiff_t>(ci) * a.ldx + t0;
    for (int tp = 0; tp < nt; ++tp, wp += Channels) {
      const float* xp = xr + a.off[tp];
      float32x4_t x0 = vld1q_f32(xp), x1 = vld1q_f32(xp + 4), x2 = vld1q_f32(xp + 8);
#define RVC_FMA(c, w, l)                                 \
  acc[c][0] = vfmaq_laneq_f32(acc[c][0], x0, w, l);      \
  acc[c][1] = vfmaq_laneq_f32(acc[c][1], x1, w, l);      \
  acc[c][2] = vfmaq_laneq_f32(acc[c][2], x2, w, l);
      if constexpr (Channels == 1) {
        const auto w = vdupq_n_f32(*wp);
        RVC_FMA(0, w, 0)
      } else {
        const auto w0 = vld1q_f32(wp), w1 = vld1q_f32(wp + 4);
        RVC_FMA(0, w0, 0) RVC_FMA(1, w0, 1) RVC_FMA(2, w0, 2) RVC_FMA(3, w0, 3)
        RVC_FMA(4, w1, 0) RVC_FMA(5, w1, 1) RVC_FMA(6, w1, 2) RVC_FMA(7, w1, 3)
      }
#undef RVC_FMA
    }
  }
  for (int c = 0; c < Channels; ++c) {
    int co = cot * Channels + c;
    float* yp = y + static_cast<size_t>(c) * ldy;
    const float* residual = a.residual ? a.residual + static_cast<size_t>(co) * a.ldy + t0 : nullptr;
    float32x4_t b = vdupq_n_f32(a.bias ? a.bias[co] : 0.f);
    for (int k = 0; k < 3; ++k) {
      float32x4_t v = vaddq_f32(acc[c][k], b);
      if (residual) v = vaddq_f32(v, vld1q_f32(residual + 4 * k));
      vst1q_f32(yp + 4 * k, v);
    }
  }
#else
  float acc[Channels][kTT32] = {};
  const float* wp = W + static_cast<size_t>(cot) * Ci * nt * Channels;
  for (int ci = 0; ci < Ci; ++ci) {
    const float* xr = X + static_cast<ptrdiff_t>(ci) * a.ldx + t0;
    for (int tp = 0; tp < nt; ++tp, wp += Channels) {
      const float* xp = xr + a.off[tp];
      for (int c = 0; c < Channels; ++c) {
        float w = wp[c];
        for (int t = 0; t < kTT32; ++t) acc[c][t] += w * xp[t];
      }
    }
  }
  for (int c = 0; c < Channels; ++c) {
    int co = cot * Channels + c;
    float* yp = y + static_cast<size_t>(c) * ldy;
    const float* residual = a.residual ? a.residual + static_cast<size_t>(co) * a.ldy + t0 : nullptr;
    float b = a.bias ? a.bias[co] : 0.f;
    for (int t = 0; t < kTT32; ++t) yp[t] = acc[c][t] + b + (residual ? residual[t] : 0.f);
  }
#endif
}

}  // namespace

void conv_f32(const ConvArgs* phases, int stride, ThreadPool& pool) {
  if (phases->Co == 1) conv_tiles<kTT32, float, tile_f32<1>, 1>(phases, stride, pool);
  else conv_tiles<kTT32, float, tile_f32<8>>(phases, stride, pool);
}

#if !defined(__aarch64__)
bool fp16_supported() { return false; }
void conv_f16(const ConvArgs*, int, ThreadPool&) {}
void activate_row(const float* src, uint16_t* dst, int n, float slope) {
  for (int i = 0; i < n; ++i) dst[i] = float_to_half(src[i] < 0.f ? src[i] * slope : src[i]);
}
#endif

}  // namespace mmvoc
