// SPDX-License-Identifier: MIT
// Ported from nasuiyile/mobile-rvc (https://github.com/nasuiyile/mobile-rvc),
// android/app/src/main/cpp/engine/conv_kernels.hpp — MIT License, Copyright (c) 2026 nasuiyile.
// mobile-rvc in turn ports parts of RVC-Project/Retrieval-based-Voice-Conversion-WebUI
// (MIT License, Copyright (c) 2023 liujing04, 源文雨, Ftps).
// Full license texts: notices/mobile-rvc-MIT.txt, notices/RVC-MIT.txt.
// MicMask also schedules all phases of a transposed convolution in one batch.
// Multi-tap 1-D convolution kernels used by the native NSF-HiFiGAN decoder.
//
//   Y[co][t] (+)= bias[co] + sum_ci sum_tap W[co][ci][tap] * X[ci][t + off[tap]]
//
// X is channel-major with zero margins (X[ci*ldx + t], t may be negative).  Ordinary,
// dilated, transposed (one call per polyphase component) and strided (input split into
// polyphase channels) convolutions all reduce to this form.  Co is either the final mono channel or a multiple of eight.
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include "thread_pool.hpp"

namespace mmvoc {

constexpr int kConvCoTile = 8;
constexpr int kMargin = 64;  // zero columns on both sides of a convolution input row

struct ConvArgs {
  int Co = 0, Ci = 0, ntaps = 0;
  const int* off = nullptr;     // ntaps offsets
  const void* w = nullptr;      // packed output tiles of 8, or a single lane for mono
  const float* bias = nullptr;  // Co or null
  const void* x = nullptr;      // float or fp16, see above
  int ldx = 0;
  int T = 0;                    // outputs per channel (computed up to round_up(T, tile))
  float* y = nullptr;
  int ldy = 0;
  const float* residual = nullptr;  // optional addend, with stride ldy; may alias y
  void* activated = nullptr;    // optional next layer input, column 0, with stride ldy
};

// Output columns are produced in tiles; buffers must have this many spare columns.
constexpr int kConvTileT = 24;

inline void activate_row(const float* src, float* dst, int n, float slope) {
  if (slope == 1.f) std::copy_n(src, n, dst);
  else for (int i = 0; i < n; ++i) dst[i] = src[i] < 0.f ? src[i] * slope : src[i];
}
void activate_row(const float* src, uint16_t* dst, int n, float slope);

// Each job owns whole output-channel/time tiles. For stride > 1 it computes every
// phase for those samples before returning, so no intermediate feature map or phase barrier is needed.
template<int Width, typename Sample, auto kernel, int Lanes = kConvCoTile>
void conv_tiles(const ConvArgs* phases, int stride, ThreadPool& pool) {
  const ConvArgs& a = phases[0];
  const int cotiles = a.Co / Lanes;
  const int ttiles = (a.T + Width - 1) / Width;
  const int target = pool.size() * 4;
  const int tiles_per_chunk = std::clamp(ttiles / target, 1, 8);
  const int tchunks = (ttiles + tiles_per_chunk - 1) / tiles_per_chunk;
  int groups = 1;
  while (tchunks * groups < target && groups < cotiles) groups *= 2;
  groups = std::min(groups, cotiles);
  const int co_per_group = (cotiles + groups - 1) / groups;
  const int jobs = tchunks * ((cotiles + co_per_group - 1) / co_per_group);
  pool.parallel_for(jobs, [&](int job) {
    const int tbegin = job % tchunks * tiles_per_chunk * Width;
    const int tend = std::min(a.T, tbegin + tiles_per_chunk * Width);
    const int cbegin = job / tchunks * co_per_group;
    const int cend = std::min(cotiles, cbegin + co_per_group);
    for (int cot = cbegin; cot < cend; ++cot) {
      const size_t base = static_cast<size_t>(cot) * Lanes * a.ldy;
      for (int t = tbegin; t < tend; t += Width) {
        alignas(16) float tile[kConvCoTile * Width];
        const int valid = std::min(Width, tend - t);
        if (a.activated) {
          // Keep a residual's FP32 result when needed, and pack the next layer's input on this worker.
          float* out = a.y ? a.y + base + t : tile;
          const int ld = a.y ? a.ldy : Width;
          kernel(a, cot, t, out, ld);
          for (int c = 0; c < Lanes; ++c) {
            Sample* row = static_cast<Sample*>(a.activated) + base + static_cast<size_t>(c) * a.ldy;
            activate_row(out + static_cast<size_t>(c) * ld, row + t, valid, 0.1f);
            if (t == 0) std::fill_n(row - kMargin, kMargin, Sample{});
            if (t + valid == a.T) std::fill_n(row + a.T, a.ldy - kMargin - a.T, Sample{});
          }
        } else if (stride == 1) {
          kernel(a, cot, t, a.y + base + t, a.ldy);
        } else {
          for (int ph = 0; ph < stride; ++ph) {
            kernel(phases[ph], cot, t, tile, Width);
            for (int c = 0; c < Lanes; ++c) {
              float* dest = a.y + base + static_cast<size_t>(c) * a.ldy + t * stride + ph;
              for (int i = 0; i < valid; ++i) dest[i * stride] = tile[c * Width + i];
            }
          }
        }
      }
    }
  });
}

void conv_f32(const ConvArgs* phases, int stride, ThreadPool& pool);
// fp16 storage + fp16 FMA (ARMv8.2-A FP16), periodic fp32 flush. Only call if fp16_supported().
void conv_f16(const ConvArgs* phases, int stride, ThreadPool& pool);
bool fp16_supported();

}  // namespace mmvoc
