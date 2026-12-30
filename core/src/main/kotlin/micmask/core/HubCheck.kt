package micmask.core

/**
 * 阶段 B12：HuBERT 两组逐帧特征的余弦统计（NPU 对 CPU 校验的日志用）。
 * 平均、最低（帧位置）、5% 分位、低于 0.9 的帧数，以及每 [block] 帧（50 帧 = 1 s）一块的平均，方便以后看偏差落在哪一段。
 */
class HubCheck(val each: DoubleArray, val block: Int = 50) {
    val mean = each.average().takeIf { !it.isNaN() } ?: 0.0
    val minIdx = each.indices.minByOrNull { each[it] } ?: -1
    val min = if (minIdx >= 0) each[minIdx] else 0.0
    val p5 = if (each.isEmpty()) 0.0 else each.sorted()[(each.size * 0.05).toInt().coerceAtMost(each.size - 1)]
    val below = each.count { it < 0.9 }
    val blocks: List<Double> = (each.indices step block).map { s -> each.copyOfRange(s, minOf(each.size, s + block)).average() }

    fun desc(): String = "平均 ${"%.4f".format(mean)} 最低 ${"%.4f".format(min)}（第 $minIdx 帧） 5%分位 ${"%.4f".format(p5)} " +
        "低于0.9 ${below}/${each.size} 帧 每${block}帧块平均 " + blocks.withIndex().joinToString(" ") { (i, v) -> "${i * block}:${"%.3f".format(v)}" } +
        " 最差3帧 " + worstDesc()

    /**
     * 阶段 B15：只用于日志，不影响通过判定。[x] = 送进 HuBERT 的 16 kHz 音频（有的话写那一帧的响度），[padSec] = 开头补的静音（写「人声里的时间」）。
     */
    var x: FloatArray? = null
    var padSec: Double = 0.0
    /** feat/qnn-shim：整段对 CPU 的 SNR（dB，10·log10(Σref² / Σ(ref−got)²)，按共同帧），[of] 算；只用于日志 */
    var snr: Double? = null

    /** 最差 [k] 帧（从低到高）：帧号、余弦、在送入音频里的时间（帧 × 20 ms），有 [padSec] 时再写减去静音后的时间，有 [x] 时写响度 dBFS */
    fun worst(k: Int = 3): List<Int> = each.indices.sortedBy { each[it] }.take(k)

    fun worstDesc(k: Int = 3): String = worst(k).joinToString("；") { i ->
        val t = i * FRAME_SEC
        val sb = StringBuilder("第${i}帧 ${"%.4f".format(each[i])} @${"%.2f".format(t)}s")
        if (padSec > 0) sb.append("（人声 ${"%.2f".format(t - padSec)}s）")
        x?.let { sb.append(" ${"%.1f".format(frameDb(it, i))}dB") }
        sb.toString()
    }

    companion object {
        /** HuBERT 一帧 = 320 个 16 kHz 采样 = 20 ms */
        const val FRAME_SEC = 0.02
        /** 第 [i] 帧（[i]·320 起 400 个采样，前端第一层卷积看到的范围）的均方根响度，dBFS */
        fun frameDb(x: FloatArray, i: Int): Double {
            val a = (i * 320).coerceIn(0, x.size); val b = (a + 400).coerceAtMost(x.size)
            if (b <= a) return -120.0
            var e = 0.0; for (j in a until b) e += x[j].toDouble() * x[j]
            return 10 * kotlin.math.log10(e / (b - a) + 1e-12)
        }
        fun cos(a: FloatArray, b: FloatArray): Double {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (j in a.indices) { val x = a[j].toDouble(); val y = b[j].toDouble(); ab += x * y; aa += x * x; bb += y * y }
            return ab / kotlin.math.sqrt(aa * bb + 1e-30)
        }
        fun of(ref: Array<FloatArray>, got: Array<FloatArray>, block: Int = 50): HubCheck {
            val n = minOf(ref.size, got.size)
            var sig = 0.0; var err = 0.0
            for (i in 0 until n) { val a = ref[i]; val b = got[i]; for (j in 0 until minOf(a.size, b.size)) { val r = a[j].toDouble(); val d = r - b[j]; sig += r * r; err += d * d } }
            return HubCheck(DoubleArray(n) { cos(ref[it], got[it]) }, block).also { it.snr = if (err <= 0.0) 200.0 else 10 * kotlin.math.log10(sig / err) }
        }
    }
}
