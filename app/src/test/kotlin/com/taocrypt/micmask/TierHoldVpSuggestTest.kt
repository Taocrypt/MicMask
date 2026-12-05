package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** after-211：降档试用「证据不足」保留 / 会话内沿用降档 / 声纹建议阈值 */
class TierHoldVpSuggestTest {

    /** kadun-0000 的夜间场景：300 ms 档关键路径 p50≈330–340 ms，大多数块超预算 → 证据不足也保留 500 ms */
    @Test fun overloadedStandardHoldsLargerTier() {
        val o = RvcTierOverload()
        var t = 1_000_000L
        val works = listOf(313, 372, 342, 349, 280, 376, 332, 328, 337, 335, 310, 324, 260, 361, 347, 307, 285, 341)
        for (w in works) { t += 300; o.block(t, 300, w.toLong()) }
        val s = o.snapshot(t, 300)
        assertEquals(works.size, s.samples)
        assertTrue(s.overBudget * 2 >= s.samples)
        assertTrue(s.workP50 > 300)
        assertTrue(s.overloaded)
        assertTrue(RvcTierOverload.hold(RvcTierOverload.INSUFFICIENT, s))
        // 其他撤回原因（更慢 / 没收益 / 断流变多）照常撤回
        assertFalse(RvcTierOverload.hold("slower", s))
        assertFalse(RvcTierOverload.hold("no-clear-gain", s))
        assertFalse(RvcTierOverload.hold("capture-loss-increased", s))
        assertFalse(RvcTierOverload.hold(RvcTierOverload.INSUFFICIENT, null))
    }

    @Test fun healthyOrSparseStandardStillRestores() {
        val o = RvcTierOverload()
        var t = 0L
        // 偶发尖峰：20 块里 3 块超预算，没有断流 → 不算持续超预算
        repeat(20) { i -> t += 300; o.block(t, 300, if (i % 7 == 0) 340L else 250L) }
        val healthy = o.snapshot(t, 300)
        assertFalse(healthy.overloaded)
        assertFalse(RvcTierOverload.hold(RvcTierOverload.INSUFFICIENT, healthy))
        // 样本不足 8 块：即使全部超预算也不保留
        val few = RvcTierOverload()
        repeat(7) { i -> few.block(i * 300L, 300, 400) }
        assertFalse(few.snapshot(7 * 300L, 300).overloaded)
        // 其他块长的块（之前试用的 500 ms 块）不算进 300 ms 原档
        val mixed = RvcTierOverload()
        repeat(10) { i -> mixed.block(i * 300L, 500, 600) }
        assertEquals(0, mixed.snapshot(3000L, 300).samples)
        // 超过 120 s 的旧块不算
        val old = RvcTierOverload()
        repeat(10) { i -> old.block(i * 300L, 300, 400) }
        assertEquals(0, old.snapshot(200_000L, 300).samples)
    }

    @Test fun troublesLowerTheOverBudgetBar() {
        val o = RvcTierOverload()
        var t = 0L
        // 20 块里 6 块（30%）超预算：单看占比不够 50%
        repeat(20) { i -> t += 300; o.block(t, 300, if (i % 10 < 3) 330L else 280L) }
        assertFalse(o.snapshot(t, 300).overloaded)
        // 近 60 s 断流 / 丢块 ≥ 3 次且超预算占比 ≥ 25% → 持续超预算
        repeat(3) { o.trouble(t - it * 1000L) }
        val s = o.snapshot(t, 300)
        assertEquals(3, s.troubles)
        assertTrue(s.overloaded)
        // 60 s 以前的断流不算
        assertEquals(0, o.snapshot(t + 120_000L, 300).troubles)
        o.clear()
        assertEquals(0, o.snapshot(t, 300).samples)
    }

    @Test fun largerTierNeedsMoreThanTheFiveSlowBlocksFromTheD3Trace() {
        val stable = RvcTierOverload()
        val overloaded = RvcTierOverload()
        val stableWork = listOf(
            235, 223, 210, 205, 254, 219, 178, 188, 186, 188, 184, 201, 196, 205, 197,
            195, 209, 187, 191, 172, 184, 374, 359, 362, 370, 302, 290, 340, 364, 422)
        val overloadedWork = listOf(
            318, 315, 254, 219, 181, 174, 170, 186, 173, 183, 212, 185, 197, 196, 287,
            268, 243, 209, 363, 246, 338, 601, 462, 640, 497, 558, 602, 402, 457, 375)
        stableWork.forEachIndexed { i, work -> stable.block((i + 1) * 300L, 300, work.toLong()) }
        overloadedWork.forEachIndexed { i, work -> overloaded.block((i + 1) * 300L, 300, work.toLong()) }
        for (t in listOf(7160L, 7859L, 9000L)) overloaded.trouble(t)
        assertEquals(8, stable.snapshot(9000, 300).overBudget)
        assertEquals(13, overloaded.snapshot(9000, 300).overBudget)
        assertFalse(stable.canTryLarger(9000, 300, captureGrowing = false))
        assertTrue(stable.canTryLarger(9000, 300, captureGrowing = true))
        assertTrue(overloaded.canTryLarger(9000, 300, captureGrowing = false))
    }

    @Test fun sessionTierAppliesOnlyToAutoReloadOfSameGraph() {
        val st = RvcSessionTier("atri48_stream_qdq.onnx", "atri48_stream_b50_qdq.onnx", 500)
        assertTrue(st.applies("atri48_stream_qdq.onnx", tier = 0, fixedProfile = false, force = false, toAvailable = true))
        assertFalse(st.applies("atri48_stream_fp32.onnx", 0, false, false, true))   // 测速选了别的合成器
        assertFalse(st.applies("atri48_stream_qdq.onnx", 1, false, false, true))    // 手动标准档
        assertFalse(st.applies("atri48_stream_qdq.onnx", 0, true, false, true))     // 有测速配置
        assertFalse(st.applies("atri48_stream_qdq.onnx", 0, false, true, true))     // 性能测试
        assertFalse(st.applies("atri48_stream_qdq.onnx", 0, false, false, false))   // 降后的合成器文件没了
        assertFalse(st.applies(null, 0, false, false, true))
    }

    /** kadun-0000：本人实测相似度 0.4–0.6，放行阈值设在 0.7 → 建议 0.35 */
    @Test fun suggestsThresholdFromOwnScores() {
        assertNull(VpSuggest.suggest(List(VpSuggest.MIN_SAMPLES - 1) { 0.5f }))
        val sims = listOf(0.45f, 0.43f, 0.41f, 0.43f, 0.44f, 0.50f, 0.59f, 0.45f, 0.45f, 0.38f,
            0.52f, 0.48f, 0.55f, 0.60f, 0.42f, 0.47f, 0.51f, 0.44f, 0.49f, 0.53f)
        val r = VpSuggest.suggest(sims)!!
        assertEquals(20, r.n)
        assertEquals(0.41f, r.low, 1e-6f)
        assertEquals(0.35f, r.thr, 1e-6f)
        assertEquals(0, r.clamp)
        // 放行 0.35 / 拦截 0.28：本人分数都在拦截阈值以上
        assertTrue(sims.all { it >= VpDecision.thresholds(r.thr).second })
        // 本人分数很低 → 夹在下限 0.25，并标记
        val low = VpSuggest.suggest(List(30) { 0.15f + it * 0.005f })!!
        assertEquals(VpSuggest.LO, low.thr, 1e-6f)
        assertEquals(-1, low.clamp)
        // 很高 → 上限 0.70
        val high = VpSuggest.suggest(List(30) { 0.9f })!!
        assertEquals(VpSuggest.HI, high.thr, 1e-6f)
        assertEquals(1, high.clamp)
        // 向下取到 0.05 步长：P10=0.4299 → 0.3799 → 0.35
        val stepped = VpSuggest.suggest(List(30) { 0.4299f })!!
        assertEquals(0.35f, stepped.thr, 1e-6f)
        // 正好在步长上：P10=0.45 → 0.40
        assertEquals(0.40f, VpSuggest.suggest(List(30) { 0.45f })!!.thr, 1e-6f)
    }

    @Test fun calibrationResetsOnNewVoiceprintAndCaps() {
        val c = VpCalib(cap = 5)
        val a = VpCalib.keyOf(FloatArray(4) { 0.5f })
        val b = VpCalib.keyOf(FloatArray(4) { -0.5f })
        assertTrue(a != b)
        // 归一化末位差异不改指纹
        assertEquals(a, VpCalib.keyOf(FloatArray(4) { 0.50000006f }))
        repeat(7) { c.note(a, 0.4f + it * 0.01f) }
        assertEquals(5, c.snapshot(a).size)          // 只留录入后的前 cap 个
        assertEquals(0, c.note(a, 0.9f))
        assertEquals(0, c.snapshot(b).size)
        assertEquals(1, c.note(b, 0.6f))             // 换了声纹：清空重来
        assertEquals(listOf(0.6f), c.snapshot(b))
        assertEquals(0, c.snapshot(a).size)
        assertEquals(0, c.note(b, Float.NaN))
    }
}
