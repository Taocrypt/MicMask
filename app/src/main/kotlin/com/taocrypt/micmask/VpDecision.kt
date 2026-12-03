package com.taocrypt.micmask

/**
 * 声纹门限的判定状态机（2.1.1-alpha.6，纯 Kotlin，不依赖 Android，可在 JVM 上单测）。
 *
 *  - 分数平滑：最近 [smoothN] 次有效相似度（且距本块不超过 [staleSamples]）取均值；
 *  - 双阈值 + 滞回：平滑分 ≥ [passThr] → 判为本人（放行）；平滑分 < [blockThr] → 判为他人（压低）；
 *    两者之间保持上一判定。单次分数 ≥ passThr + [FAST_MARGIN] 立即放行（本人一开口别被平滑拖慢）；
 *  - 拖尾：最后一个判为本人的窗口之后 [holdSamples]（按音频时间）内一律放行，句尾/换气不被压低；
 *  - 证据过期（一段时间没有新分数，比如停顿后重新开口）：清空平滑窗，判定回到「放行」，宁可漏一点别人的开头也不吃本人的字。
 * 位置单位是样本（SpeakerGate 环形缓冲里的绝对位置）。线程：只在特征线程里调用。
 */
class VpDecision(
    @Volatile var passThr: Float,
    @Volatile var blockThr: Float,
    private val holdSamples: Long,
    private val staleSamples: Long,
    private val smoothN: Int = 2,
) {
    companion object {
        /** 单次分数比放行阈值高出这么多就不等平滑，直接放行 */
        const val FAST_MARGIN = 0.05f
        /** 用户阈值（放行）与拦截阈值之差 */
        const val HYST = 0.07f
        /** 用户滑块值 → (放行, 拦截) */
        fun thresholds(user: Float): Pair<Float, Float> {
            val p = user.coerceIn(0.05f, 0.95f)
            return p to (p - HYST).coerceAtLeast(0.02f)
        }
    }

    enum class Verdict { PASS, HOLD, NO_EVIDENCE, BLOCK }

    private val posH = LongArray(smoothN.coerceAtLeast(1))
    private val simH = FloatArray(smoothN.coerceAtLeast(1))
    private var nH = 0
    /** true = 当前判为本人（放行） */
    var passing = true; private set
    var holdUntil = -1L; private set
    /** 最近一次平滑分（没有为 NaN） */
    var smoothed = Float.NaN; private set
    private var lastPos = -1L

    fun reset() { nH = 0; passing = true; holdUntil = -1L; smoothed = Float.NaN; lastPos = -1L }

    /** 加一次有效分数（[end] = 该窗口结束位置）；返回这次的平滑分 */
    fun add(end: Long, sim: Float): Float {
        if (lastPos >= 0 && end - lastPos > staleSamples) { nH = 0; passing = true }
        // 丢掉过期的历史
        var k = 0
        for (i in 0 until nH) if (end - posH[i] <= staleSamples) { posH[k] = posH[i]; simH[k] = simH[i]; k++ }
        nH = k
        if (nH == posH.size) { System.arraycopy(posH, 1, posH, 0, nH - 1); System.arraycopy(simH, 1, simH, 0, nH - 1); nH-- }
        posH[nH] = end; simH[nH] = sim; nH++
        lastPos = end
        var s = 0f; for (i in 0 until nH) s += simH[i]
        smoothed = s / nH
        val pass = passThr; val block = blockThr
        if (smoothed >= pass || sim >= pass + FAST_MARGIN) passing = true
        else if (smoothed < block) passing = false
        // 仍判为本人（含滞回区保持）的窗口都续拖尾：从最后一个本人窗口算起再放行 holdSamples
        if (passing) holdUntil = maxOf(holdUntil, end + holdSamples)
        return smoothed
    }

    /** 块 [end] 的判定 */
    fun decide(end: Long): Verdict {
        val fresh = lastPos >= 0 && end - lastPos <= staleSamples
        return when {
            !fresh -> if (end <= holdUntil) Verdict.HOLD else Verdict.NO_EVIDENCE
            passing -> Verdict.PASS
            end <= holdUntil -> Verdict.HOLD
            else -> Verdict.BLOCK
        }
    }
}

/**
 * 声纹门限的建议放行阈值（after-211，纯 Kotlin，可单测）。
 *
 * 背景（kadun-0000）：用户把放行阈值设在 0.7，而本人在实时链路上的相似度只有 0.4–0.6，一晚上把本人的声音压低了 165 块。
 * 这里用「录入之后本人说话时实测的相似度」（[VpCalib] 收集）给一个建议值：
 *   建议放行阈值 = 本人相似度第 [PCT_PERMILLE]‰ 分位（P10）− 余量 [MARGIN]，按滑块步长 [STEP] 向下取整，夹在 [LO]–[HI]。
 *  - 用低分位而不是均值：本人偶尔偏低的分数也要放行；判定是两次平滑 + 拦截阈值（放行 − 0.07），所以 P10 − 0.05 时
 *    本人只有在连续两次都低于 P10 − 0.12 时才会被压低；
 *  - 下限 [LO]=0.25（拦截 0.18）：再低基本拦不住旁人（MT6896 上旁人最高到 0.46），到下限时界面建议重新录入；
 *  - 上限 [HI]=0.70：滑块最大值；
 *  - 至少 [MIN_SAMPLES] 次有效分数才给建议。只建议、不自动改用户设的阈值（界面一键采用）。
 */
object VpSuggest {
    const val MIN_SAMPLES = 20
    const val MAX_SAMPLES = 120
    const val PCT_PERMILLE = 100
    const val MARGIN = 0.05f
    const val LO = 0.25f
    const val HI = 0.70f
    const val STEP = 0.05f

    /** [clamp]：-1 到了下限，1 到了上限，0 没夹 */
    data class Result(val thr: Float, val low: Float, val median: Float, val n: Int, val clamp: Int)

    fun percentile(sorted: List<Float>, permille: Int): Float {
        require(sorted.isNotEmpty())
        val i = ((sorted.size - 1) * permille.toLong() / 1000).toInt().coerceIn(0, sorted.size - 1)
        return sorted[i]
    }

    fun suggest(sims: List<Float>): Result? {
        val v = sims.filter { it.isFinite() }.sorted()
        if (v.size < MIN_SAMPLES) return null
        val low = percentile(v, PCT_PERMILLE)
        val med = percentile(v, 500)
        val raw = low - MARGIN
        // 向下取到滑块步长（0.05）：宁可略低也不比算出来的高；+1e-4 防浮点把 0.35 算成 0.3499
        val stepped = Math.floor((raw + 1e-4) / STEP).toFloat() * STEP
        val clamp = when { stepped < LO -> -1; stepped > HI -> 1; else -> 0 }
        val thr = (Math.round(stepped.coerceIn(LO, HI) * 100f) / 100f)
        return Result(thr, low, med, v.size, clamp)
    }
}

/**
 * 收集当前声纹的实测相似度（shell 进程里一份，跨引擎重建保留；after-211）。[key] = 声纹嵌入的指纹，换了声纹（重新录入）就清空重来；
 * 只留换声纹之后的前 [cap] 个有效分数（录入后的这段时间默认是本人在说话）。线程安全。
 */
class VpCalib(private val cap: Int = VpSuggest.MAX_SAMPLES) {
    private var key = 0
    private var have = false
    private val sims = ArrayList<Float>()

    /** 记一个分数；返回记下后的个数（没记返回 0，已满也返回 0） */
    @Synchronized fun note(k: Int, sim: Float): Int {
        if (!have || k != key) { key = k; have = true; sims.clear() }
        if (!sim.isFinite() || sims.size >= cap) return 0
        sims += sim
        return sims.size
    }

    @Synchronized fun snapshot(k: Int): List<Float> = if (have && k == key) sims.toList() else emptyList()

    companion object {
        /** 声纹指纹：嵌入按 1e-4 量化后的哈希（App 与 shell 两边各自归一化，末位可能不同） */
        fun keyOf(emb: FloatArray): Int {
            var h = 17
            for (x in emb) h = h * 31 + Math.round(x * 10000f)
            return h
        }
    }
}
