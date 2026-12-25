package micmask.core

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 阶段 B8：NPU 合成器输出与 CPU 参考的差异诊断（写进日志，下次真机日志直接定位）。
 * 区分四种情况：
 *  - 整体偏移：互相关最大处不在 0，按延迟对齐后 SNR 明显回升；
 *  - 增益不对：延迟 0、按最小二乘增益校正后 SNR 明显回升；
 *  - 局部错乱：按时间分成 [SEGS] 段，段间 SNR 相差很大（比如后半段全错，像是长度 / 宽度上的越界）；
 *  - 整体噪声：以上都不是（精度不够或数据整体错乱）。
 */
object DecDiag {
    const val SEGS = 8
    const val MAX_LAG = 1024

    class Stats(val mean: Double, val rms: Double, val max: Double) {
        override fun toString() = "均值 %.2e RMS %.4f 最大 %.4f".format(mean, rms, max)
    }

    fun stats(a: FloatArray): Stats {
        if (a.isEmpty()) return Stats(0.0, 0.0, 0.0)
        var s = 0.0; var q = 0.0; var m = 0.0
        for (x in a) { s += x; q += x.toDouble() * x; m = maxOf(m, abs(x.toDouble())) }
        return Stats(s / a.size, sqrt(q / a.size), m)
    }

    /** 10·log10(Σref² / Σ(ref − g·got[i+lag])²)，只算重叠部分 */
    fun snr(ref: FloatArray, got: FloatArray, lag: Int = 0, gain: Double = 1.0, from: Int = 0, to: Int = minOf(ref.size, got.size)): Double {
        var sig = 0.0; var err = 0.0
        for (i in from until to) {
            val j = i + lag
            if (j < 0 || j >= got.size) continue
            val r = ref[i].toDouble(); val d = r - got[j] / gain
            sig += r * r; err += d * d
        }
        return 10 * log10(maxOf(sig, 1e-30) / maxOf(err, 1e-30))
    }

    class Cmp(
        val snr: Double, val lag: Int, val corr: Double, val gain: Double, val alignedSnr: Double,
        val segSnr: DoubleArray, val ref: Stats, val got: Stats,
    ) {
        /** 归类（日志用） */
        val kind: String get() = when {
            snr >= 20 -> "正常"
            got.rms < 1e-6 -> "输出全零"
            !got.max.isFinite() || !got.rms.isFinite() -> "输出含 NaN / Inf"
            lag != 0 && alignedSnr >= snr + 10 -> "整体偏移 $lag 点"
            lag == 0 && abs(20 * log10(maxOf(gain, 1e-9))) > 1 && alignedSnr >= snr + 6 -> "增益不对（%.2f 倍）".format(gain)
            segSnr.max() - segSnr.min() > 15 -> "局部错乱（第 ${segSnr.indices.minBy { segSnr[it] } + 1}/${segSnr.size} 段最差）"
            else -> "整体噪声（精度不够或数据错乱）"
        }

        override fun toString() =
            "SNR %.1f dB；互相关延迟 %d 点（相关 %.3f）增益比 %.3f，对齐后 SNR %.1f dB；分 %d 段 SNR %s；CPU %s；NPU %s；判断：%s".format(
                snr, lag, corr, gain, alignedSnr, segSnr.size, segSnr.joinToString("/") { "%.1f".format(it) }, ref, got, kind)
    }

    /**
     * [ref] = CPU fp32 参考，[got] = NPU 输出（同长）。延迟在 ±[maxLag] 里找归一化互相关最大处（got[i+lag] 对 ref[i]），
     * 增益 = Σref·got / Σref²（got ≈ gain·ref）。
     */
    fun compare(ref: FloatArray, got: FloatArray, maxLag: Int = MAX_LAG, segs: Int = SEGS): Cmp {
        val n = minOf(ref.size, got.size)
        var bestLag = 0; var best = Double.NEGATIVE_INFINITY; var bestDot = 0.0; var bestRR = 0.0
        val ml = minOf(maxLag, n / 4)
        for (lag in -ml..ml) {
            var d = 0.0; var rr = 0.0; var gg = 0.0
            val lo = maxOf(0, -lag); val hi = minOf(n, n - lag)
            for (i in lo until hi) { val r = ref[i].toDouble(); val g = got[i + lag].toDouble(); d += r * g; rr += r * r; gg += g * g }
            val c = d / sqrt(maxOf(rr * gg, 1e-30))
            if (c > best) { best = c; bestLag = lag; bestDot = d; bestRR = rr }
        }
        val gain = if (bestRR > 0) bestDot / bestRR else 1.0
        val g = if (abs(gain) < 1e-6) 1.0 else gain
        val seg = DoubleArray(segs) { k -> snr(ref, got, 0, 1.0, k * n / segs, (k + 1) * n / segs) }
        return Cmp(snr(ref, got), bestLag, if (best.isFinite()) best else 0.0, gain, snr(ref, got, bestLag, g), seg, stats(ref), stats(got))
    }

    /**
     * 阶段 B9：分级诊断的一级（NPU 与 CPU 同一个中间结果）。SNR、增益比（Σref·got / Σref²）、均值差（NPU − CPU）。
     */
    class Stage(val label: String, val snr: Double, val gain: Double, val meanDiff: Double, val ref: Stats, val got: Stats) {
        val bad: Boolean get() = !(snr >= STAGE_OK_DB)
        override fun toString() = "%s：SNR %.1f dB 增益比 %.3f 均值差 %+.2e（CPU 均值 %.2e RMS %.4f；NPU 均值 %.2e RMS %.4f）".format(
            label, snr, gain, meanDiff, ref.mean, ref.rms, got.mean, got.rms)
    }

    /** 分级诊断里「这一级已经明显变差」的门槛（fp16 正常时各级 30 dB 以上，沙箱模拟） */
    const val STAGE_OK_DB = 20.0

    fun stage(label: String, ref: FloatArray, got: FloatArray): Stage {
        val n = minOf(ref.size, got.size)
        var rg = 0.0; var rr = 0.0
        for (i in 0 until n) { val r = ref[i].toDouble(); rg += r * got[i]; rr += r * r }
        val a = stats(ref); val b = stats(got)
        return Stage(label, snr(ref, got), if (rr > 0) rg / rr else 0.0, b.mean - a.mean, a, b)
    }

    /** 第一级变差的（按给定顺序）；都正常时 null */
    fun firstBad(stages: List<Stage>): Stage? = stages.firstOrNull { it.bad }
}
