package micmask.core

import java.nio.FloatBuffer

/**
 * 阶段 B12：离线峰值限制器（前看 + 释放的软限幅），代替 B11 的「整首统一降增益」。
 *
 * 输入 [g] 里先放每个点需要的增益 r(t) = min(1, 阈值 / |y(t)|)（立体声取两路较大值），就地算成平滑后的增益曲线：
 *  1. 前看最小：m(t) = min r[t .. t+L]（L = 前看点数）；
 *  2. 释放：m 变小立刻跟上，变大时按 [releaseMs] 指数回升，得 h(t) ≤ m(t)；
 *  3. 前看窗平均：G(t) = mean h[t−L .. t]。窗里每个 h(s) ≤ m(s) ≤ r(t)，所以 G(t) ≤ r(t)，峰值处一定压到阈值以下，
 *     而且增益在峰值前 L 点就开始平滑下降（不削波、不咔哒）。
 * 没有超过阈值的点时曲线全是 1，原样输出；只有少数峰超标时只压那几处附近（前看 + 释放的时长），整首不再变小。
 */
object PeakLimiter {
    /** 阈值 −1 dBFS */
    val THRESHOLD = Math.pow(10.0, -1.0 / 20).toFloat()
    const val LOOKAHEAD_MS = 5.0
    const val RELEASE_MS = 80.0
    /** 释放回升到离 1 不到这么多就当作 1（约 −0.0001 dB）：1.79 倍的峰约 0.86 s 后完全回到 1 */
    const val SNAP = 1e-5

    class Stats(val overs: Long, val limited: Long, val minGain: Float) {
        val maxAttenDb: Float get() = (-20 * kotlin.math.log10(minGain.toDouble().coerceAtLeast(1e-9))).toFloat()
    }

    fun required(peak: Float, thr: Float = THRESHOLD): Float = if (peak > thr) thr / peak else 1f

    /** 就地把 [g]（[n] 点，内容为 r(t)）算成增益曲线；返回统计 */
    fun smooth(g: FloatBuffer, n: Int, sr: Int, lookMs: Double = LOOKAHEAD_MS, relMs: Double = RELEASE_MS): Stats {
        var overs = 0L
        for (i in 0 until n) if (g.get(i) < 1f) overs++
        if (overs == 0L) return Stats(0, 0, 1f)
        val l = maxOf(1, (lookMs * sr / 1000).toInt())
        // 1. 前看最小（单调队列；写 t 时已经读过 t+L，只覆盖读过的位置）
        val qi = IntArray(l + 2); val qv = FloatArray(l + 2); var qh = 0; var qt = 0; val cap = l + 2
        fun push(i: Int, v: Float) {
            while (qt != qh) { val last = (qt - 1 + cap) % cap; if (qv[last] >= v) qt = last else break }
            qi[qt] = i; qv[qt] = v; qt = (qt + 1) % cap
        }
        for (j in 0 until minOf(n, l)) push(j, g.get(j))
        for (t in 0 until n) {
            val j = t + l
            if (j < n) push(j, g.get(j))
            while (qi[qh] < t) qh = (qh + 1) % cap
            g.put(t, qv[qh])
        }
        // 2 + 3. 释放 + 前看窗平均（double：增益接近 1 时每点回升量小于 float 精度，用 float 会卡在 0.9999 以下回不到 1）
        val a = Math.exp(-1.0 / (relMs * sr / 1000))
        val h0 = g.get(0).toDouble()                       // 开头之前的虚拟值取第一个前看最小，保证开头的峰也压得住
        val ring = DoubleArray(l + 1) { h0 }; var sum = (l + 1) * h0; var ri = 0
        var h = h0; var minG = 1f; var limited = 0L
        for (t in 0 until n) {
            val m = g.get(t).toDouble()
            h = if (m <= h) m else h + (m - h) * (1 - a)
            // 回升到离 1 不到 [SNAP]（−0.0001 dB，听不出）就直接回到 1：指数回升永远差一点到不了 1，B12 单测在峰后 0.93 s 仍是 0.999995
            if (m >= 1.0 && 1 - h < SNAP) h = 1.0
            sum += h - ring[ri]; ring[ri] = h; ri = (ri + 1) % (l + 1)
            val gg = (sum / (l + 1)).coerceAtMost(1.0).toFloat()
            g.put(t, gg)
            if (gg < 0.999f) limited++
            if (gg < minG) minG = gg
        }
        return Stats(overs, limited, minG)
    }
}
