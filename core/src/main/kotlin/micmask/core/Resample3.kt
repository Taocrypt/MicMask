package micmask.core

import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.sin

/**
 * 流式 3 倍整数重采样（48 kHz ↔ 16 kHz，MeanVC2 实时用）。Kaiser 窗（β=7）sinc 低通，截止 7.3 kHz，
 * [TAPS] 个抽头（48 kHz 侧），群延迟 [GD] 个 48 kHz 样本 ≈ 2 ms。跨调用保留历史，任意长度输入。
 * 频响（计算）：6 kHz 0 dB、7 kHz −0.7 dB、7.5 kHz −15 dB、8 kHz 及以上 ≤ −80 dB（旧 72 抽头 Hann：7 kHz −3.8 dB、8 kHz −25.6 dB、8.5 kHz −44 dB，
 * 内插时 7.5–8 kHz 的内容在 8–8.5 kHz 留下明显镜像）。
 */
class Resample3 {
    companion object {
        const val TAPS = 192                    // 须为 3 的倍数（内插器多相）
        /** 群延迟（48 kHz 样本，取整）。NovaSR 等 16 kHz 输入的高频补全按它对齐到 Up 那一路 */
        const val GD = (TAPS - 1) / 2
        private const val BETA = 7.0
        private fun i0(x: Double): Double {
            var s = 1.0; var t = 1.0
            for (k in 1..40) { t *= (x / 2 / k) * (x / 2 / k); s += t; if (t < 1e-12 * s) break }
            return s
        }
        private val H: FloatArray = FloatArray(TAPS).also { h ->
            val fc = 7300.0 / 48000.0           // 归一化截止（相对采样率）
            val m = (TAPS - 1) / 2.0
            val d = DoubleArray(TAPS)
            var sum = 0.0
            for (i in 0 until TAPS) {
                val x = i - m
                val sinc = if (x == 0.0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
                val r = 2.0 * i / (TAPS - 1) - 1.0
                val w = i0(BETA * sqrt(maxOf(0.0, 1 - r * r))) / i0(BETA)
                d[i] = sinc * w; sum += d[i]
            }
            for (i in 0 until TAPS) h[i] = (d[i] / sum).toFloat()    // 直流增益 1
        }
    }

    /** 48 kHz → 16 kHz 抽取器 */
    class Down {
        private val hist = FloatArray(TAPS - 1)
        private var phase = 0     // 下一个输出对应的输入偏移（0..2）
        fun process(x: FloatArray): FloatArray {
            val buf = FloatArray(hist.size + x.size)
            System.arraycopy(hist, 0, buf, 0, hist.size); System.arraycopy(x, 0, buf, hist.size, x.size)
            val n = (x.size - phase + 2) / 3
            val out = FloatArray(maxOf(0, n))
            var o = 0
            var i = phase
            while (i < x.size) {
                // 输出对齐到新输入第 i 个样本：卷积窗 buf[i .. i+TAPS-1]
                var acc = 0f
                for (k in 0 until TAPS) acc += H[k] * buf[i + k]
                out[o++] = acc
                i += 3
            }
            phase = i - x.size
            System.arraycopy(buf, buf.size - hist.size, hist, 0, hist.size)
            return if (o == out.size) out else out.copyOf(o)
        }
        fun reset() { hist.fill(0f); phase = 0 }
    }

    /** 16 kHz → 48 kHz 内插器（补零 ×3 再低通，增益 ×3） */
    class Up {
        private val hist = FloatArray(TAPS / 3)          // 16 kHz 侧历史（每相 TAPS/3 个抽头）
        fun process(x: FloatArray): FloatArray {
            val p = TAPS / 3
            val buf = FloatArray(hist.size + x.size)
            System.arraycopy(hist, 0, buf, 0, hist.size); System.arraycopy(x, 0, buf, hist.size, x.size)
            val out = FloatArray(x.size * 3)
            for (j in x.indices) for (ph in 0 until 3) {
                // y[3j+ph] = 3 · Σ_k H[3k + (2-ph)] · x[j-p+1+k]（补零序列与 H 卷积的多相形式）
                var acc = 0f
                for (k in 0 until p) acc += H[3 * k + (2 - ph)] * buf[j + 1 + k]
                out[3 * j + ph] = 3f * acc
            }
            System.arraycopy(buf, buf.size - hist.size, hist, 0, hist.size)
            return out
        }
        fun reset() { hist.fill(0f) }
    }
}
