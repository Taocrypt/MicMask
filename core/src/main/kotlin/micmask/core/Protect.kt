package micmask.core

/**
 * 无声段保护（RVC 的 protect），实时变声用；与 [RvcPipeline] 第 6 步同一口径：
 *   w = (f0 > 0) ? 1 : protect；feat = 检索后特征 · w + 原特征 · (1 - w)
 * 只在检索开启（index_rate > 0）且 protect < 0.5 时有意义：清音 / 辅音 / 气声帧少用检索特征，
 * 减少咬字被检索「抹糊」、呼吸声被唱成音高。protect = 0.5 等于关闭（RVC 原版约定）。
 */
object Protect {
    /**
     * 原地改 [phone]（[t] 帧 × [ed] 维，第 i 帧取 [feats0] 第 fOff+i 帧，与 phone 的取法相同）。
     * [f0] 与 phone 逐帧对应（实时里是 f0All[i+1]）。返回被保护（混合）的帧数。
     */
    fun apply(phone: FloatArray, ed: Int, t: Int, feats0: Array<FloatArray>, fOff: Int, f0: FloatArray, protect: Float): Int {
        if (feats0.isEmpty()) return 0
        val w = protect.coerceIn(0f, 0.5f)
        var n = 0
        for (i in 0 until t) {
            if (f0[i] > 0f) continue
            val b = feats0[minOf(fOff + i, feats0.size - 1)]
            val o = i * ed
            val m = minOf(ed, b.size)
            for (j in 0 until m) phone[o + j] = phone[o + j] * w + b[j] * (1f - w)
            n++
        }
        return n
    }

    /**
     * 同 [apply]，但原特征 [raw] 与 [phone] 同为 [t] 帧 × [ed] 维的平铺数组（PR #3 起实时 HuBERT 直接输出对齐后的平铺特征）。
     * 返回被保护（混合）的帧数。
     */
    fun applyFlat(phone: FloatArray, raw: FloatArray, ed: Int, t: Int, f0: FloatArray, protect: Float): Int {
        val w = protect.coerceIn(0f, 0.5f)
        var n = 0
        for (i in 0 until minOf(t, f0.size)) {
            if (f0[i] > 0f) continue
            val o = i * ed
            if (o + ed > phone.size || o + ed > raw.size) break
            for (j in 0 until ed) phone[o + j] = phone[o + j] * w + raw[o + j] * (1f - w)
            n++
        }
        return n
    }

    /**
     * 清辅音保护增强：逐帧清音权重 u = max(f0 == 0 ? 1 : 0, 擦音强度)，擦音强度见 [fricativeWeights]。
     * 移植自 RVC Studio（Mavic-png/rvc-ui-，MIT，见 NOTICE.md）rvc_engine.py 的 protect 擦音加权。
     * [fric] 为 null 或比 [f0] 短时，缺的帧只看 f0。
     */
    fun unvoicedWeights(f0: FloatArray, fric: FloatArray?): FloatArray =
        FloatArray(f0.size) { i ->
            val v = if (f0[i] > 0f) 0f else 1f
            val f = if (fric != null && i < fric.size) fric[i].coerceIn(0f, 1f) else 0f
            maxOf(v, f)
        }

    /**
     * 与 RMVPE 帧对齐的擦音强度，长度 [t]：第 i 个值对应 RMVPE 第 [first]+i 帧（中心在 16 kHz 的 160·k 处，k = first+i），
     * 取 [TransientIndex.fricativeWeights] 第 k−1、k 个 10 ms 帧的平均（以该边界为中心）。
     * 实时 phone 第 i 帧用 f0All[i+1] → first = 1；文件变声 f0 第 i 帧 → first = 0。
     * [x16] 为原始 16 kHz 输入（不经咬字增强）。
     */
    fun fricativeWeights(x16: FloatArray, t: Int, first: Int = 1): FloatArray {
        val fw = TransientIndex.fricativeWeights(x16)
        if (fw.isEmpty()) return FloatArray(t)
        val last = fw.size - 1
        return FloatArray(t) { i ->
            val k = first + i
            val a = fw[(k - 1).coerceIn(0, last)]; val b = fw[k.coerceIn(0, last)]
            0.5f * (a + b)
        }
    }

    /**
     * 同 [applyFlat]，但按逐帧清音权重 [u]（0..1）混合：w = 1 − u · (1 − protect)，
     * feat = 检索后 · w + 原特征 · (1 − w)。u = 1 与 [applyFlat] 的清音帧逐位一致，u = 0 不动。
     * 返回被混合（u > 0）的帧数。
     */
    fun applyFlatWeighted(phone: FloatArray, raw: FloatArray, ed: Int, t: Int, u: FloatArray, protect: Float): Int {
        val p = protect.coerceIn(0f, 0.5f)
        var n = 0
        for (i in 0 until minOf(t, u.size)) {
            val ui = u[i].coerceIn(0f, 1f)
            if (ui <= 0f) continue
            val o = i * ed
            if (o + ed > phone.size || o + ed > raw.size) break
            val w = if (ui >= 1f) p else 1f - ui * (1f - p)
            for (j in 0 until ed) phone[o + j] = phone[o + j] * w + raw[o + j] * (1f - w)
            n++
        }
        return n
    }
}
