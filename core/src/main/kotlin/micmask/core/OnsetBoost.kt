package micmask.core

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10

/**
 * HuBERT 弱字头增强（实时「咬字增强」）：给内容编码器保留元音前的弱送气、鼻音和短促辅音。
 *
 * 移植自 RVC Studio（Mavic-png/rvc-ui-，MIT，见 NOTICE.md）tools/fast_rtrvc.py 的 _speech_onsets，
 * 逐步对齐其 torch 运算（avg_pool1d count_include_pad=False、max_pool1d、replicate 移位、线性插值 align_corners=False）。
 *
 * 只作用于送进 HuBERT 的输入副本：RMVPE / FCPE、静音门限、响度跟随仍用原始输入。调用方传入原数组，
 * 返回新数组（[amount] ≤ 0 时原样返回同一个数组，不复制）。
 *
 * 判定（16 kHz，5 ms 格点 = 80 样本步长、10 ms 帧长）：
 *   - 比附近 ±75 ms 内最响的帧低 4 dB 起开始提升，低 16 dB 以上满额（weak）；
 *   - 只在有起音（短时电平 20 ms 内上升）、高频爆破（擦音 / 塞音 burst）或低频浊音（鼻音、弱元音头）时提升；
 *   - 平稳底噪（附近没有更响的帧）和远离元音（> 75 ms）的长气口不触发；
 *   - 满额约 1.8 + 5 + 3 = 9.8 dB，再乘 [amount]（0..1）。
 */
object OnsetBoost {
    private const val HOP = 80
    private const val WIN = 160
    private const val PAD = 40
    private val DB_TO_NEPER = ln(10.0) / 20.0

    /** 返回提升后的副本；[gainDbOut] 非空时（长度 ≥ x.size）写入逐样本提升量（dB，未乘 amount，测试 / 日志用） */
    fun apply(x: FloatArray, amount: Float, gainDbOut: FloatArray? = null): FloatArray {
        if (amount <= 0f || x.size < WIN) return x
        val db = gainDb(x)
        if (gainDbOut != null) System.arraycopy(db, 0, gainDbOut, 0, db.size)
        val k = amount.coerceIn(0f, 1f) * DB_TO_NEPER
        return FloatArray(x.size) { i -> val g = db[i]; if (g == 0f) x[i] else (x[i] * exp(g * k)).toFloat() }
    }

    /** 逐样本提升量（dB，amount = 1 时） */
    fun gainDb(x: FloatArray): FloatArray {
        val n = x.size
        val xd = DoubleArray(n) { x[it].toDouble() }
        // 样本级低通：两次居中滑动平均（9 点、7 点）
        val low = boxMean(boxMean(xd, 9), 7)
        val high = DoubleArray(n) { xd[it] - low[it] }
        // 10 ms 帧、5 ms 步长的功率（dB）
        val level = framePowerDb(xd)
        val body = framePowerDb(low)
        val noise = framePowerDb(high)
        val f = level.size
        for (i in 0 until f) if (level[i] < -85.0) level[i] = -85.0
        val smooth = boxMean(level, 3)
        val near = maxPool(smooth, 15)
        val noiseC = DoubleArray(f) { maxOf(noise[it], -85.0) }
        val noiseMean = boxMean(noiseC, 13)
        val attackRaw = DoubleArray(f) { i -> unit((smooth[i] - smooth[maxOf(0, i - 4)] - 2.0) / 13.0) }
        val attack = maxPool(attackRaw, 3)
        val gain = DoubleArray(f) { i ->
            val weak = unit((near[i] - level[i] - 4.0) / 12.0)
            val burst = unit((noise[i] - noiseMean[i] + 0.3) / 6.0) * unit((noise[i] - body[i] + 27.0) / 17.0)
            val voiced = unit((body[i] - noise[i] - 1.0) / 11.0)
            val audible = unit((level[i] + 69.0) / 16.0) * unit((near[i] + 48.0) / 16.0)
            audible * weak * (1.8 * voiced + 5.0 * attack[i] + 3.0 * burst)
        }
        val g = boxMean(gain, 5)
        // 帧 → 样本：F.interpolate(mode="linear", align_corners=False)
        val out = FloatArray(n)
        val scale = f.toDouble() / n
        for (i in 0 until n) {
            var src = (i + 0.5) * scale - 0.5
            if (src < 0.0) src = 0.0
            val i0 = minOf(floor(src).toInt(), f - 1)
            val i1 = minOf(i0 + 1, f - 1)
            val l = src - i0
            out[i] = (g[i0] * (1.0 - l) + g[i1] * l).toFloat()
        }
        return out
    }

    private fun unit(v: Double) = if (v <= 0.0) 0.0 else if (v >= 1.0) 1.0 else v

    /** avg_pool1d(k, stride 1, padding k/2, count_include_pad=False)，k 为奇数：居中、只平均有效点 */
    internal fun boxMean(a: DoubleArray, k: Int): DoubleArray {
        val n = a.size
        val h = k / 2
        val pre = DoubleArray(n + 1)
        for (i in 0 until n) pre[i + 1] = pre[i] + a[i]
        return DoubleArray(n) { i ->
            val lo = maxOf(0, i - h); val hi = minOf(n, i + h + 1)
            (pre[hi] - pre[lo]) / (hi - lo)
        }
    }

    /** max_pool1d(2h+1, stride 1, padding h)：居中滑动最大值（填充为 -inf） */
    internal fun maxPool(a: DoubleArray, h: Int): DoubleArray {
        val n = a.size
        return DoubleArray(n) { i ->
            var m = Double.NEGATIVE_INFINITY
            for (j in maxOf(0, i - h)..minOf(n - 1, i + h)) if (a[j] > m) m = a[j]
            m
        }
    }

    /** avg_pool1d(x², 160, stride 80, padding 40, count_include_pad=False) → 10·log10(p + 1e-11) */
    internal fun framePowerDb(a: DoubleArray): DoubleArray {
        val n = a.size
        val frames = (n + 2 * PAD - WIN) / HOP + 1
        val pre = DoubleArray(n + 1)
        for (i in 0 until n) pre[i + 1] = pre[i] + a[i] * a[i]
        return DoubleArray(frames) { k ->
            val lo = maxOf(0, k * HOP - PAD); val hi = minOf(n, k * HOP - PAD + WIN)
            val p = if (hi > lo) (pre[hi] - pre[lo]) / (hi - lo) else 0.0
            10.0 * log10(maxOf(p, 0.0) + 1e-11)
        }
    }
}
