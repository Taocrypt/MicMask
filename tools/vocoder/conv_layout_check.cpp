// SPDX-License-Identifier: GPL-3.0-or-later
// Compare fused writes with the separate convolution, interleave and activation used by the decoder.
#include "common.hpp"
#include "conv_kernels.hpp"
#include <array>
#include <cstdio>

namespace {
constexpr int ci = 24, co = 16, taps = 5, max_rate = 10;
constexpr int ld(int n) { return (n + 23) / 24 * 24 + 2 * mmvoc::kMargin; }
constexpr int input_stride = ld(55), output_stride = ld(55 * max_rate);
constexpr int weights = co * ci * taps;

template<class Sample> Sample pack(float x);
template<> float pack(float x) { return x; }
template<> uint16_t pack(float x) { return mmvoc::float_to_half(x); }

template<class Sample, auto convolve>
bool compare(int frames, int rate, bool activate, mmvoc::ThreadPool& pool, bool residual = false) {
  static std::array<Sample, ci * input_stride> input;
  static std::array<Sample, max_rate * weights> w;
  static std::array<float, co * input_stride> temporary;
  static std::array<float, co * output_stride> expected, actual;
  static std::array<float, co * input_stride> addend;
  static std::array<Sample, co * output_stride> converted;
  std::array<float, co> bias;
  std::array<mmvoc::ConvArgs, max_rate> phases;
  const int off[taps] = {-6, -3, 0, 3, 6};
  const int pitch = ld(frames * rate);
  input.fill(Sample{}); expected.fill(0.f); actual.fill(9.f); converted.fill(pack<Sample>(9.f));
  if (residual) {
    for (int c = 0; c < co; ++c)
      for (int t = 0; t < frames; ++t) {
        float value = ((c * 19 + t * 3) % 31 - 15) / 17.f;
        temporary[c * input_stride + mmvoc::kMargin + t] = addend[c * pitch + mmvoc::kMargin + t] = value;
      }
  }
  for (int c = 0; c < ci; ++c)
    for (int t = 0; t < frames; ++t)
      input[c * input_stride + mmvoc::kMargin + t] = pack<Sample>(((c * 43 + t * 11) % 53 - 26) / 31.f);
  for (int c = 0; c < co; ++c) bias[c] = (c - 7) / 37.f;
  for (int ph = 0; ph < rate; ++ph) {
    for (int i = 0; i < weights; ++i) w[ph * weights + i] = pack<Sample>(((ph * 17 + i) % 23 - 11) / 245.f);
    auto& a = phases[ph];
    a.Co = co; a.Ci = ci; a.ntaps = taps; a.off = off; a.bias = bias.data();
    a.x = input.data() + mmvoc::kMargin; a.ldx = input_stride; a.w = w.data() + ph * weights;
    a.T = frames; a.y = temporary.data() + mmvoc::kMargin; a.ldy = input_stride;
    a.residual = residual ? a.y : nullptr;
    convolve(&a, 1, pool);
    for (int c = 0; c < co; ++c)
      for (int t = 0; t < frames; ++t)
        expected[c * pitch + mmvoc::kMargin + t * rate + ph] = temporary[c * input_stride + mmvoc::kMargin + t];
    a.y = actual.data() + mmvoc::kMargin; a.ldy = pitch;
    a.residual = residual ? addend.data() + mmvoc::kMargin : nullptr;
    if (activate) {
      if (!residual) a.y = nullptr;
      a.activated = converted.data() + mmvoc::kMargin;
    }
  }
  convolve(phases.data(), rate, pool);
  for (int c = 0; c < co; ++c) {
    if (activate) {
      // Includes both zero margins and the rounded-up columns between adjacent rows.
      for (int i = 0; i < pitch; ++i) {
        float v = expected[c * pitch + i];
        if (converted[c * pitch + i] != pack<Sample>(v < 0.f ? v * 0.1f : v)) return false;
      }
    }
    if ((!activate || residual) && std::memcmp(&actual[c * pitch + mmvoc::kMargin], &expected[c * pitch + mmvoc::kMargin],
                                               frames * rate * sizeof(float)) != 0) return false;
  }
  return true;
}

// Compare the single audio output with lane zero of the old eight-channel convolution.
template<class Sample, auto convolve>
bool compare_mono(int frames, mmvoc::ThreadPool& pool) {
  constexpr int taps = 5, channels = 24, rows = 8;
  const int stride = ld(frames), offsets[taps] = {-6, -3, 0, 3, 6};
  std::array<Sample, channels * input_stride> x{};
  std::array<Sample, channels * taps> weights{};
  std::array<Sample, channels * taps * rows> padded{};
  std::array<float, rows> bias{0.125f};
  std::array<float, rows * input_stride> reference{};
  std::array<float, input_stride + 1> mono{};
  for (int c = 0; c < channels; ++c)
    for (int i = 0; i < frames; ++i)
      x[c * stride + mmvoc::kMargin + i] = pack<Sample>(((c * 31 + i * 7) % 37 - 18) / 23.f);
  for (int i = 0; i < channels * taps; ++i)
    padded[i * rows] = weights[i] = pack<Sample>(((i * 13) % 17 - 8) / 37.f);
  mmvoc::ConvArgs a;
  a.Co = rows; a.Ci = channels; a.ntaps = taps; a.off = offsets; a.bias = bias.data();
  a.x = x.data() + mmvoc::kMargin; a.ldx = stride; a.T = frames; a.ldy = stride;
  a.w = padded.data(); a.y = reference.data();
  convolve(&a, 1, pool);
  a.Co = 1; a.w = weights.data(); a.y = mono.data(); mono[stride] = 123.f;
  convolve(&a, 1, pool);
  return mono[stride] == 123.f && std::equal(mono.begin(), mono.begin() + frames, reference.begin());
}
}

// Also callable by an AArch64 instruction emulator. The target owns no audio device.
extern "C" int check_layout(int fp16, int threads) {
  mmvoc::ThreadPool pool(threads);
  for (int frames : {1, 12, 23, 24, 25, 35, 55}) {
    if (!(fp16 ? compare_mono<uint16_t, mmvoc::conv_f16>(frames, pool)
               : compare_mono<float, mmvoc::conv_f32>(frames, pool))) return 100 * frames + 98;
    for (int rate : {1, 2, 3, 10}) {
      bool ok = fp16 ? compare<uint16_t, mmvoc::conv_f16>(frames, rate, false, pool)
                     : compare<float, mmvoc::conv_f32>(frames, rate, false, pool);
      if (!ok) return 100 * frames + rate;
    }
    bool ok = fp16 ? compare<uint16_t, mmvoc::conv_f16>(frames, 1, true, pool)
                   : compare<float, mmvoc::conv_f32>(frames, 1, true, pool);
    if (!ok) return 100 * frames;
    ok = fp16 ? compare<uint16_t, mmvoc::conv_f16>(frames, 1, false, pool, true)
              : compare<float, mmvoc::conv_f32>(frames, 1, false, pool, true);
    if (!ok) return 100 * frames + 99;
    ok = fp16 ? compare<uint16_t, mmvoc::conv_f16>(frames, 1, true, pool, true)
              : compare<float, mmvoc::conv_f32>(frames, 1, true, pool, true);
    if (!ok) return 100 * frames + 97;
  }
  return 0;
}

int main() {
  for (int fp = 0; fp <= int(mmvoc::fp16_supported()); ++fp)
    for (int threads : {1, 5}) {
      int result = check_layout(fp, threads);
      if (result) { std::fprintf(stderr, "layout mismatch %d, fp16=%d threads=%d\n", result, fp, threads); return 1; }
      std::printf("PASS 56 layout/mono/residual cases fp16=%d threads=%d\n", fp, threads);
    }
  return 0;
}
