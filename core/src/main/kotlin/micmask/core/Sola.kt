package micmask.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * SOLA 拼接（实时变声块与块之间）：交叉淡化之前，在新块开头 [0, search] 范围里找一个偏移，
 * 让新块头部与上一块留下的尾巴波形对齐，再做 [fade] 样本的交叉淡化，减少接缝处的相位抵消（「嗡」「咔哒」、字音发虚）。
 *
 * 移植自 RVC Studio（Mavic-png/rvc-ui-，MIT，见 NOTICE.md）rvc_engine.py 的 _compute_sola_offset，Kotlin 重写：
 * - 能量一致相似度 2⟨a,b⟩ / (‖a‖² + ‖b‖²)：拒绝把前字衰减的尾音对齐到后字响亮的起音
 * - 锚定上一块的偏移，按拼接处 F0 收窄搜索半径（浊音 ±0.68 个基音周期，清音 ±2 ms，不知道 F0 时 ±5 ms）；
 *   离上次偏移、离中点越远略扣分，防止跨周期误对齐（叠词口胡、吞字）
 * - 尾巴几乎无声时回到中点
 *
 * 用法（MicMask LiveRvc.emit）：每块输出 y 的长度 = 块长 S + 重叠 XF；取 o = [offset]，送出 y[o, o+S)，前 [fade] 个与尾巴交叉淡化，
 * 下一块的尾巴 = y[o+S, o+S+fade)。要求 search + fade ≤ XF。送出的是 y 里更靠后的内容，所以不增加延迟（平均反而提前 search/2），
 * 代价是交叉淡化从 XF 缩到 fade、接缝处时间轴有最多 search 的伸缩。
 */
class Sola(val search: Int, val fade: Int, val sampleRate: Int = 48000) {
    init { require(search >= 0 && fade > 0) }

    /** 上一块选中的偏移（锚点） */
    var prevOffset = search / 2; private set

    /** 交叉淡化曲线（升余弦，0→1），长度 [fade] */
    val fadeIn = fadeCurve(fade)

    fun reset() { prevOffset = search / 2 }

    /**
     * 在 [y] 的 [0, search] 里找与 [tail] 前 [fade] 个样本最像的位置。
     * [tail] 为空 / 太短 / 几乎无声，或 [y] 太短时返回中点。
     * [seamF0]：拼接处的平均浊音 F0（Hz）；0 = 清音，< 0 = 不知道。
     */
    fun offset(tail: FloatArray?, y: FloatArray, seamF0: Float = -1f): Int {
        val sf = search; val bf = fade
        val mid = sf / 2
        if (sf <= 0) { prevOffset = 0; return 0 }
        if (tail == null || tail.size < bf || y.size < bf + sf) { prevOffset = mid; return mid }
        var bufE = 0.0
        for (i in 0 until bf) bufE += tail[i].toDouble() * tail[i]
        if (bufE < 0.003 * 0.003 * bf) { prevOffset = mid; return mid }

        val sr = sampleRate.toDouble()
        val halfWin: Double; val minSpan: Double
        if (seamF0 > 0f) {
            val f = seamF0.toDouble().coerceIn(65.0, 600.0)
            val t0 = (1.0 / f).coerceIn(0.0032, 0.0145)
            halfWin = Math.round(0.68 * t0 * sr).toDouble()
            minSpan = Math.round(minOf(1.08 * t0, 0.016) * sr).toDouble()
        } else if (seamF0 == 0f) {
            halfWin = Math.round(0.0020 * sr).toDouble(); minSpan = halfWin
        } else {
            halfWin = Math.round(0.0050 * sr).toDouble(); minSpan = Math.round(0.0080 * sr).toDouble()
        }
        val prev = prevOffset.coerceIn(0, sf).toDouble()
        var lo = maxOf(prev - halfWin, 0.0)
        var hi = minOf(prev + halfWin, sf.toDouble())
        if (hi - lo < minSpan) {
            if (lo <= 0.5) hi = minOf(lo + minSpan, sf.toDouble()) else lo = maxOf(hi - minSpan, 0.0)
        }
        val a = maxOf(0, Math.ceil(lo - 0.5).toInt()); val b = minOf(sf, Math.floor(hi + 0.5).toInt())
        val hw = maxOf(halfWin, 1.0)
        var best = prevOffset.coerceIn(0, sf); var bestScore = Double.NEGATIVE_INFINITY
        // 候选能量用滑动和：E(o+1) = E(o) − y[o]² + y[o+bf]²
        var candE = 0.0
        for (i in a until a + bf) candE += y[i].toDouble() * y[i]
        for (o in a..b) {
            if (o > a) { val u = y[o - 1].toDouble(); val v = y[o + bf - 1].toDouble(); candE += v * v - u * u; if (candE < 0.0) candE = 0.0 }
            var cor = 0.0
            for (i in 0 until bf) cor += tail[i].toDouble() * y[o + i]
            val sim = 2.0 * cor / (bufE + candE + 1e-8)
            val dp = (o - prev) / hw
            val dm = (o - 0.5 * sf) / maxOf(1, sf)
            val score = sim - 0.04 * dp * dp - 0.015 * dm * dm
            if (score > bestScore) { bestScore = score; best = o }
        }
        prevOffset = best
        return best
    }

    /**
     * 一次完整拼接（与 LiveRvc.emit 同一口径，单测与离线用）：[y] 长度 = [samples] + 重叠（≥ search + fade），
     * 返回送出的 [samples] 个样本与下一块用的尾巴（长度 fade）。
     */
    fun splice(tail: FloatArray?, y: FloatArray, samples: Int, seamF0: Float = -1f): Pair<FloatArray, FloatArray> {
        require(y.size >= samples + search + fade && samples >= fade)
        val o = offset(tail, y, seamF0)
        val out = FloatArray(samples) { i ->
            val v = y[o + i]
            if (i < fade) { val p = if (tail != null && i < tail.size) tail[i] else 0f; p * (1f - fadeIn[i]) + v * fadeIn[i] } else v
        }
        return out to y.copyOfRange(o + samples, o + samples + fade)
    }

    companion object {
        /** 升余弦淡入曲线：0.5 − 0.5·cos(π(i+0.5)/n)，与 LiveRvc 原交叉淡化同一公式 */
        fun fadeCurve(n: Int): FloatArray = FloatArray(n) { i -> (0.5 - 0.5 * cos(PI * (i + 0.5) / n)).toFloat() }

        /**
         * 拼接处 F0：[pitchf] 第 [from] 帧起 [frames] 帧里浊音（> 40 Hz）的平均；全清音 = 0，范围无效 = −1。
         */
        fun seamF0(pitchf: FloatArray, from: Int, frames: Int): Float {
            if (from < 0 || frames <= 0 || from >= pitchf.size) return -1f
            var s = 0.0; var n = 0
            for (i in from until minOf(pitchf.size, from + frames)) { val f = pitchf[i]; if (f > 40f) { s += f; n++ } }
            return if (n == 0) 0f else (s / n).toFloat()
        }

        /** 毫秒 → 样本数 */
        fun samples(ms: Int, sampleRate: Int = 48000): Int = (ms * sampleRate / 1000.0).roundToInt()
    }
}
