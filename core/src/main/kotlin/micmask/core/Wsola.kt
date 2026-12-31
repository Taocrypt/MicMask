package micmask.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * WSOLA 变速不变调（2026-12-31：TTS 页「语速」滑块之前没有接到任何后端，现在统一在合成后做，GSV / M5 / 远程都生效）。
 * 可流式：[process] 喂一块出一块（延迟约一帧 30 ms + 搜索窗），最后 [flush]。同样的输入不论怎么分块，输出逐样本相同。
 * 帧长 30 ms、Hann 窗 50% 重叠（输出跳步 15 ms），输入跳步 = 15 ms × [speed]，在 ±10 ms 内找与上一帧自然延续最像的位置。
 * 纯 Kotlin，ART 可用。[speed] > 1 变快（变短），< 1 变慢。
 */
class Wsola(sampleRate: Int, val speed: Double) {
    private val n = (sampleRate * 0.030).roundToInt().let { it + (it and 1) }.coerceAtLeast(16)
    private val hs = n / 2
    private val ha = hs * speed
    private val tol = (sampleRate * 0.010).roundToInt().coerceAtLeast(1)
    private val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() } // 周期 Hann：错开 n/2 相加恒为 1
    private val lead = tol + hs                       // 开头补的静音（输入域），让第一帧也能左右搜、首样本拿到满权重

    private var buf = FloatArray(4 * n)
    private var bufLen = 0
    private var base = 0L                              // buf[0] 的绝对位置
    private var total = 0L                             // 已收到（含开头静音）的样本数
    private var realIn = 0L                            // 用户喂进来的样本数
    private var k = 0L
    private var prev = -1L
    private val ola = FloatArray(n)
    private var emitted = 0L
    private val dropLead = (lead / speed).roundToLong()
    private var flushed = false

    init { append(FloatArray(lead)) }

    private fun append(x: FloatArray) {
        if (bufLen + x.size > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, bufLen + x.size))
        System.arraycopy(x, 0, buf, bufLen, x.size); bufLen += x.size; total += x.size
    }

    private fun at(abs: Long): Float { val i = (abs - base).toInt(); return if (i in 0 until bufLen) buf[i] else 0f }

    fun process(x: FloatArray): FloatArray {
        check(!flushed) { "flushed" }
        realIn += x.size
        append(x)
        return run(false)
    }

    /** 收尾：补静音把剩下的帧做完，总长对齐到 输入 ÷ speed */
    fun flush(): FloatArray {
        if (flushed) return FloatArray(0)
        flushed = true
        append(FloatArray(n + 2 * tol + hs + (ha.toInt() + 1) * 2))
        return run(true)
    }

    private fun run(final: Boolean): FloatArray {
        val want = (realIn / speed).roundToLong()
        val out = FloatArrayBuilder()
        while (true) {
            if (final && emitted >= dropLead + want) break
            val nominal = tol + (k * ha).roundToLong()
            if (nominal + tol + n > total) break
            val c = if (prev < 0) nominal else best(nominal, prev + hs)
            for (i in 0 until n) ola[i] += at(c + i) * win[i]
            for (i in 0 until hs) {
                if (emitted >= dropLead && (!final || emitted < dropLead + want)) out.add(ola[i])
                else if (emitted >= dropLead && final) { /* 超出目标长度的尾巴丢掉 */ }
                emitted++
            }
            System.arraycopy(ola, hs, ola, 0, n - hs); java.util.Arrays.fill(ola, n - hs, n, 0f)
            prev = c; k++
            // 丢掉以后用不到的输入
            val keepFrom = minOf(tol + (k * ha).roundToLong() - tol, prev + hs)
            val drop = (keepFrom - base).toInt()
            if (drop > n) { System.arraycopy(buf, drop, buf, 0, bufLen - drop); bufLen -= drop; base += drop }
        }
        return out.toArray()
    }

    /** 在 nominal±tol 里找与 target 起的一帧归一化互相关最大的位置（隔 2 个样本算，够用且快一倍） */
    private fun best(nominal: Long, target: Long): Long {
        var bestPos = nominal; var bestScore = Double.NEGATIVE_INFINITY
        var d = -tol
        while (d <= tol) {
            val c = nominal + d
            var xy = 0.0; var yy = 0.0
            var i = 0
            while (i < n) { val a = at(target + i); val b = at(c + i); xy += a * b; yy += b * b; i += 2 }
            val score = if (yy > 1e-12) xy / sqrt(yy) else 0.0
            if (score > bestScore + 1e-12 || (abs(score - bestScore) <= 1e-12 && abs(d) < abs(bestPos - nominal))) { bestScore = score; bestPos = c }
            d++
        }
        return bestPos
    }

    private class FloatArrayBuilder {
        private var a = FloatArray(1024); private var len = 0
        fun add(v: Float) { if (len == a.size) a = a.copyOf(a.size * 2); a[len++] = v }
        fun toArray(): FloatArray = a.copyOf(len)
    }

    companion object {
        /** 速度和 1 差不到这么多就不处理 */
        const val EPS = 0.01

        /** 整段一次变速（结果与同样数据流式处理逐样本相同） */
        fun stretch(x: FloatArray, sampleRate: Int, speed: Double): FloatArray {
            if (abs(speed - 1.0) < EPS || x.isEmpty()) return x
            val w = Wsola(sampleRate, speed)
            val a = w.process(x); val b = w.flush()
            return a + b
        }
    }
}
