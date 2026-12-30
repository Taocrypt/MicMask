package micmask.core

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * F0 后处理（100 帧/秒，Hz，0 = 清音），实时与文件变声共用。
 *
 * 移植自 RVC Studio（Mavic-png/rvc-ui-，MIT，见 NOTICE.md）tools/fast_rtrvc.py：
 *   [gateByConf]          ← FastRVC._gate_rmvpe_f0_by_conf（preserve_unvoiced = True 分支）
 *   [bridgeShortUnvoiced] ← FastRVC._bridge_short_unvoiced
 *   [cleanSpikes]         ← FastRVC._clean_f0_spikes
 * 阈值与原实现一致；三步都原地改数组，返回改动的帧数（日志用）。
 *
 * 顺序：RMVPE 先 [gateByConf]（需要逐帧峰值置信度，见 [Rmvpe.decode] 的 conf 参数），再桥接、再清毛刺；
 * FCPE 没有可比的置信度，只做后两步（[fcpe]）。AstraF0 的峰值概率口径也和 RMVPE salience 不同（门控阈值没按它标定），同样只做后两步（[astraF0]）。
 */
object F0Cleanup {

    /** 置信度门控的高 / 低置信度阈值（RMVPE salience 峰值） */
    const val CONF_HI = 0.12f
    const val CONF_LO = 0.10f
    const val CONF_VERY_LO = 0.05f
    /** 浊音内部可桥接的最长 0 值缺口（帧，10 ms/帧） */
    const val MAX_GAP = 3

    /**
     * 跨块状态：参考音高（半音，log2 尺度 ×12）与它连续多少块没被刷新。
     * 实时每个引擎一份；文件变声每次转换新建一份。超过 [STALE_BLOCKS] 块没有高置信度帧就作废，
     * 避免换人 / 长停顿后拿旧参考把正常的低音判掉。
     */
    class GateState {
        var refSemi: Double = Double.NaN
        var staleBlocks: Int = 0
        fun reset() { refSemi = Double.NaN; staleBlocks = 0 }
    }
    const val STALE_BLOCKS = 8

    private val LOG2 = ln(2.0)
    private fun semi(hz: Float): Double = 12.0 * ln(max(hz.toDouble(), 1.0)) / LOG2
    private fun hz(semi: Double): Float = 2.0.pow(semi / 12.0).toFloat()

    /**
     * 置信度门控：抑制弱音 / 气声段的半频塌陷。只看 [from, to) 这段（实时传整个窗口，文件按约 1 s 一段）。
     * 参考音高 = 本段高置信度（≥ 0.12 且 > 50 Hz）浊音帧的半音中位数；
     * 低置信度（< 0.10）浊音帧满足任一条即置 0（保留真清音，不填参考值）：
     *   比参考低 5.8 半音以上；偏离参考 8.5 半音以上；置信度 < 0.05 且偏离 5 半音以上。
     */
    fun gateByConf(f0: FloatArray, conf: FloatArray, state: GateState, from: Int = 0, to: Int = f0.size): Int {
        val end = minOf(to, f0.size, conf.size)
        if (end <= from) return 0
        val hi = DoubleArray(end - from)
        var nHi = 0
        for (i in from until end) if (f0[i] > 50f && conf[i] >= CONF_HI) hi[nHi++] = semi(f0[i])
        if (nHi > 0) {
            state.refSemi = median(hi, nHi)
            state.staleBlocks = 0
        } else {
            state.staleBlocks++
            if (state.staleBlocks > STALE_BLOCKS) state.refSemi = Double.NaN
        }
        val ref = state.refSemi
        if (ref.isNaN()) return 0
        var gated = 0
        for (i in from until end) {
            val f = f0[i]
            if (f <= 0f) continue
            val c = conf[i]
            if (c >= CONF_LO) continue
            val diff = semi(f) - ref
            if (diff < -5.8 || abs(diff) > 8.5 || (c < CONF_VERY_LO && abs(diff) > 5.0)) {
                f0[i] = 0f
                gated++
            }
        }
        return gated
    }

    /**
     * 只桥接浊音内部 ≤ [maxGap] 帧（30 ms）的 0 值微断层：两端都 > 20 Hz 且相差 ≤ 5 半音时按 Hz 线性插值。
     * 碰到数组两端的缺口、长缺口（真清辅音 / 气口）保持 0。
     */
    fun bridgeShortUnvoiced(f0: FloatArray, maxGap: Int = MAX_GAP): Int {
        val n = f0.size
        if (n < 3) return 0
        var filled = 0
        var i = 0
        while (i < n) {
            if (f0[i] > 0f) { i++; continue }
            var j = i
            while (j < n && f0[j] <= 0f) j++
            val gap = j - i
            if (i > 0 && j < n && gap <= maxGap) {
                val l = f0[i - 1]; val r = f0[j]
                if (l > 20f && r > 20f && abs(12.0 * ln(r.toDouble() / l) / LOG2) <= 5.0) {
                    for (k in 0 until gap) {
                        val a = (k + 1f) / (gap + 1f)
                        f0[i + k] = l + a * (r - l)
                    }
                    filled += gap
                }
            }
            i = j
        }
        return filled
    }

    /**
     * 抑制 1–2 帧孤立八度劈叉：
     *   单帧：左右邻域（各取 1–2 帧均值）相差 ≤ 3.5 半音，而本帧偏离两者均值 ≥ 5.5 半音 → 回填均值；
     *   两帧：前后锚点相差 ≤ 3.5 半音，两帧都偏离锚点均值 ≥ 6 半音 → 在锚点之间按半音线性回填。
     * 有效帧少于 5 帧时不动。
     */
    fun cleanSpikes(f0: FloatArray): Int {
        val n = f0.size
        if (n < 5) return 0
        val valid = BooleanArray(n) { f0[it] > 20f }
        if (valid.count { it } < 5) return 0
        val s = DoubleArray(n) { if (valid[it]) semi(f0[it]) else 0.0 }
        var fixed = 0
        for (i in 2 until n - 2) {
            if (!(valid[i - 1] && valid[i] && valid[i + 1])) continue
            val left = if (valid[i - 2]) 0.5 * (s[i - 2] + s[i - 1]) else s[i - 1]
            val right = if (valid[i + 2]) 0.5 * (s[i + 1] + s[i + 2]) else s[i + 1]
            if (abs(left - right) <= 3.5) {
                val ref = 0.5 * (left + right)
                if (abs(s[i] - ref) >= 5.5) { s[i] = ref; f0[i] = hz(ref); fixed++ }
            }
        }
        for (i in 1 until n - 3) {
            if (!(valid[i - 1] && valid[i] && valid[i + 1] && valid[i + 2])) continue
            if (abs(s[i - 1] - s[i + 2]) <= 3.5) {
                val ref = 0.5 * (s[i - 1] + s[i + 2])
                if (abs(s[i] - ref) >= 6.0 && abs(s[i + 1] - ref) >= 6.0) {
                    val s1 = s[i - 1] + (s[i + 2] - s[i - 1]) / 3.0
                    val s2 = s[i - 1] + 2.0 * (s[i + 2] - s[i - 1]) / 3.0
                    s[i] = s1; s[i + 1] = s2
                    f0[i] = hz(s1); f0[i + 1] = hz(s2)
                    fixed += 2
                }
            }
        }
        return fixed
    }

    /** 各步改动的帧数 */
    data class Stats(val gated: Int, val bridged: Int, val despiked: Int)

    /** RMVPE 一个窗口：门控（[conf] 为 null 时跳过）→ 桥接 → 清毛刺，原地改 [f0] */
    fun rmvpe(f0: FloatArray, conf: FloatArray?, state: GateState): Stats {
        val g = if (conf != null) gateByConf(f0, conf, state) else 0
        return Stats(g, bridgeShortUnvoiced(f0), cleanSpikes(f0))
    }

    /** FCPE：只桥接 + 清毛刺 */
    fun fcpe(f0: FloatArray): Stats = Stats(0, bridgeShortUnvoiced(f0), cleanSpikes(f0))

    /** AstraF0：同 FCPE，只桥接 + 清毛刺（不做置信度门控） */
    fun astraF0(f0: FloatArray): Stats = fcpe(f0)

    /**
     * 文件变声整段：门控按 [segment] 帧（默认 1 s，与实时窗口同量级）分段取参考、状态跨段延续，
     * 避免整段一个中位数（音域宽的歌、多人对话）误判；桥接与清毛刺整段做。
     */
    fun wholeFile(f0: FloatArray, conf: FloatArray?, segment: Int = 100): Stats {
        var g = 0
        if (conf != null) {
            val st = GateState()
            var a = 0
            while (a < f0.size) { val b = minOf(f0.size, a + segment); g += gateByConf(f0, conf, st, a, b); a = b }
        }
        return Stats(g, bridgeShortUnvoiced(f0), cleanSpikes(f0))
    }

    /** numpy.median 口径：偶数个取中间两个的均值 */
    private fun median(a: DoubleArray, n: Int): Double {
        val b = a.copyOf(n); b.sort()
        return if (n % 2 == 1) b[n / 2] else 0.5 * (b[n / 2 - 1] + b[n / 2])
    }
}
