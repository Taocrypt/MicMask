package com.taocrypt.micmask

import micmask.core.Fft
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * GPT-SoVITS v2ProPlus 参考音频的端侧前处理（纯 Kotlin，不依赖 Android，可在 JVM 单测）。
 *
 * - [spectrogram]：与上游 `module/mel_processing.spectrogram_torch` 一致：32 kHz，n_fft = win = 2048，hop 640，
 *   两侧各反射补 (2048-640)/2 = 704 点，center=False，周期 Hann 窗，幅度 sqrt(re² + im² + 1e-8)，1025 个频点。
 *   输出按 vits 的 `refer` 输入排成 [1025, T] 行优先。
 * - [trim] / [normalize]：建音色时裁首尾静音、把响度拉到统一水平（上游不做，端侧加上是为了手机录音忽大忽小）。
 */
object GsvRefDsp {
    const val SR = 32000
    const val NFFT = 2048
    const val HOP = 640
    const val BINS = NFFT / 2 + 1
    private const val PAD = (NFFT - HOP) / 2

    /** torch.hann_window(2048) 默认 periodic=True */
    private val window = DoubleArray(NFFT) { 0.5 - 0.5 * cos(2 * PI * it / NFFT) }

    /** 帧数（样本数 n，含两侧反射补点）；n 必须大于 [PAD] 才能做反射 */
    fun frames(n: Int): Int = if (n <= PAD) 0 else (n + 2 * PAD - NFFT) / HOP + 1

    /** 线性幅度谱 [1025 × T]（行优先，频点在外），T = [frames] */
    fun spectrogram(x: FloatArray): FloatArray {
        val n = x.size
        val t = frames(n)
        require(t > 0) { "参考音频太短" }
        val out = FloatArray(BINS * t)
        val re = DoubleArray(NFFT); val im = DoubleArray(NFFT)
        for (f in 0 until t) {
            val start = f * HOP - PAD
            for (k in 0 until NFFT) {
                var j = start + k
                if (j < 0) j = -j else if (j >= n) j = 2 * (n - 1) - j
                re[k] = x[j] * window[k]
                im[k] = 0.0
            }
            Fft.fft(re, im)
            for (b in 0 until BINS) out[b * t + f] = sqrt(re[b] * re[b] + im[b] * im[b] + 1e-8).toFloat()
        }
        return out
    }

    /**
     * 裁掉首尾静音：按 20 ms 分段，低于 max(-50 dBFS, 最响段 - 40 dB) 的段算静音，首尾各留 [marginMs]。
     * 全是静音时原样返回。
     */
    fun trim(x: FloatArray, sr: Int, marginMs: Int = 150): FloatArray {
        val seg = sr / 50
        if (seg <= 0 || x.size < seg * 3) return x
        val n = x.size / seg
        val db = FloatArray(n)
        var top = -200f
        for (s in 0 until n) {
            var e = 0.0
            for (i in s * seg until (s + 1) * seg) e += x[i].toDouble() * x[i]
            db[s] = (10 * log10(e / seg + 1e-12)).toFloat(); if (db[s] > top) top = db[s]
        }
        val th = max(-50f, top - 40f)
        val first = db.indexOfFirst { it >= th }
        val last = db.indexOfLast { it >= th }
        if (first < 0) return x
        val margin = sr * marginMs / 1000
        val a = max(0, first * seg - margin)
        val b = min(x.size, (last + 1) * seg + margin)
        return if (a == 0 && b == x.size) x else x.copyOfRange(a, b)
    }

    /**
     * 响度归一：去直流，有声段（20 ms 段里不低于最响段 -30 dB 的）RMS 拉到 [targetDb] dBFS，
     * 增益上限 [maxGainDb]（防止把底噪放大），峰值不超过 0.95。返回新数组。
     */
    fun normalize(x: FloatArray, sr: Int, targetDb: Float = -20f, maxGainDb: Float = 24f): FloatArray {
        if (x.isEmpty()) return x
        var dc = 0.0; for (v in x) dc += v; dc /= x.size
        val y = FloatArray(x.size) { (x[it] - dc).toFloat() }
        val seg = max(1, sr / 50)
        val n = y.size / seg
        val en = DoubleArray(max(1, n))
        var top = 0.0
        for (s in 0 until n) {
            var e = 0.0
            for (i in s * seg until (s + 1) * seg) e += y[i].toDouble() * y[i]
            en[s] = e / seg; if (en[s] > top) top = en[s]
        }
        var sum = 0.0; var cnt = 0
        for (s in 0 until n) if (en[s] >= top * 1e-3) { sum += en[s]; cnt++ }
        val rms = if (cnt > 0) sqrt(sum / cnt) else 0.0
        var peak = 0f; for (v in y) if (abs(v) > peak) peak = abs(v)
        if (rms < 1e-6 || peak < 1e-6) return y
        val want = Math.pow(10.0, targetDb / 20.0)
        var g = min(want / rms, Math.pow(10.0, maxGainDb / 20.0))
        if (peak * g > 0.95) g = 0.95 / peak
        for (i in y.indices) y[i] = (y[i] * g).toFloat()
        return y
    }

    /** 峰值 dBFS（给界面提示「太小声 / 削波」） */
    fun peakDb(x: FloatArray): Float {
        var p = 0f; for (v in x) if (abs(v) > p) p = abs(v)
        return if (p <= 1e-9f) -120f else (20 * log10(p.toDouble())).toFloat()
    }
}
