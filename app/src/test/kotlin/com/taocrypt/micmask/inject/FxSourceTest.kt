package com.taocrypt.micmask.inject

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** batch33 / batch34：效果来源选 kX 时 FxChain 整条不处理；B：伴奏已由 kX 送到输出时发送里不再直接混（去重） */
class FxSourceTest {
    private val sr = 48000; private val hop = 480
    private fun tone(b: Int) = FloatArray(hop) { i -> (0.3 * sin(2 * PI * 300.0 * (b * hop + i) / sr) + 0.05 * sin(2 * PI * 5000.0 * (b * hop + i) / sr)).toFloat() }

    private fun runChain(p: FloatArray, own: Boolean, blocks: Int = 60, ownAt: IntRange? = null): Pair<FloatArray, FloatArray> {
        val c = FxChain(sr); c.set(p)
        val inp = FloatArray(hop * blocks); val out = FloatArray(hop * blocks)
        for (b in 0 until blocks) { c.kxOwns = ownAt?.contains(b) ?: own; val x = tone(b); System.arraycopy(x, 0, inp, b * hop, hop); c.process(x, hop); System.arraycopy(x, 0, out, b * hop, hop) }
        return inp to out
    }
    private val everything = FxChain.neutral().also {
        it[FxChain.P_GATE] = -60f; it[FxChain.P_LOWCUT] = 120f; it[FxChain.P_HUM] = 1f
        it[FxChain.P_AGC] = 1f; it[FxChain.P_OUT] = 3f; it[FxChain.P_SOFTCLIP] = 0.3f; it[FxChain.P_LIM_TH] = -6f
        it[FxChain.P_LOW] = 6f; it[FxChain.P_MID] = -4f; it[FxChain.P_HIGH] = 5f; it[FxChain.P_EQ0 + 7] = 6f
        it[FxChain.P_DRIVE] = 0.6f; it[FxChain.P_COMP] = 0.5f; it[FxChain.P_CHORUS] = 0.4f; it[FxChain.P_ECHO] = 0.5f; it[FxChain.P_REVERB] = 0.5f
        it[FxChain.P_TUBE] = 0.5f; it[FxChain.P_BASS] = 0.5f; it[FxChain.P_DUCK] = 0.5f; it[FxChain.P_CRUSH] = 0.3f; it[FxChain.P_PREAMP] = 12f; it[FxChain.P_DES_AMT] = 0.5f
    }

    /** batch34：选 kX 时 FxChain 一个都不处理（含降噪 / 去嗡 / 门 / 低切 / AGC / 输出增益与限幅），逐位原样 */
    @Test fun kxOwnsSkipsWholeChain() {
        val (inp, out) = runChain(everything, true)
        assertArrayEquals(inp, out, 0f)
        // 选 App（或 kX 没在跑）：照常处理，结果明显不同
        val (inp2, app) = runChain(everything, false)
        var diff = 0.0; for (i in inp2.indices) diff = maxOf(diff, abs(inp2[i] - app[i]).toDouble())
        assertTrue("App 效果应生效 diff=$diff", diff > 0.05)
    }

    @Test fun kxOwnsSwitchMidStream() {
        val (inp, out) = runChain(everything, false, 40, ownAt = 10..19)
        for (v in out) assertTrue(!v.isNaN() && abs(v) <= 1f)
        for (i in 10 * hop until 20 * hop) assertEquals(inp[i], out[i], 0f)
    }

    private fun mixOnce(auxOk: Boolean, took: Boolean): FloatArray {
        val c = ConsoleMix(sr)
        val p = ConsoleMix.defaults(); p[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_SEND)] = 0f; p[ConsoleMix.P_KX_ACC] = 1f
        p[ConsoleMix.P_KX_AUXOK] = if (auxOk) 1f else 0f
        c.set(p)
        val acc = FloatArray(hop) { 0.2f }
        c.accPrepare(acc, true, false, hop)
        val v = FloatArray(hop) { 0.1f }; val mon = FloatArray(hop)
        c.mix(v, FloatArray(hop), false, mon, hop, kxTookAux = took)
        return v
    }

    @Test fun dedupOnlyWhenKxReallyCarriesAccompaniment() {
        assertTrue(ConsoleMix.accViaKx(true, true))
        assertTrue(!ConsoleMix.accViaKx(true, false) && !ConsoleMix.accViaKx(false, true))
        // 判定通且这块伴奏确实进了 kX：发送 = 人声（kX 输出里已含伴奏），不再加一份
        assertEquals(0.1f, mixOnce(auxOk = true, took = true)[hop / 2], 1e-6f)
        // 判定不通 / kX 没收到伴奏（关、旁路、效果来源 App）：照旧直接混伴奏，伴奏不丢
        assertEquals(0.3f, mixOnce(auxOk = false, took = true)[hop / 2], 1e-6f)
        assertEquals(0.3f, mixOnce(auxOk = true, took = false)[hop / 2], 1e-6f)
    }

    @Test fun newMixKeysCompatible() {
        // 旧 25 项参数（旧设置 / 旧预设）补齐：效果来源 = kX、伴奏走法 = 按机架连线、伴奏可达 = 不通
        val old = FloatArray(25) { ConsoleMix.defaults()[it] }
        val q = ConsoleMix.pad(old)
        assertEquals(0f, q[ConsoleMix.P_FX_SRC], 0f); assertEquals(0f, q[ConsoleMix.P_ACC_ROUTE], 0f); assertEquals(0f, q[ConsoleMix.P_KX_AUXOK], 0f)
        // 套用预设的调音台参数时保留当前的效果来源与伴奏可达（效果来源由预设的 kX 段决定），伴奏走法随调音台
        val cur = ConsoleMix.defaults().also { it[ConsoleMix.P_FX_SRC] = 1f; it[ConsoleMix.P_KX_AUXOK] = 1f }
        val next = ConsoleMix.defaults().also { it[ConsoleMix.P_ACC_ROUTE] = 1f }
        val k = ConsoleMix.keepEcho(next, cur)
        assertEquals(1f, k[ConsoleMix.P_FX_SRC], 0f); assertEquals(1f, k[ConsoleMix.P_KX_AUXOK], 0f); assertEquals(1f, k[ConsoleMix.P_ACC_ROUTE], 0f)
        assertTrue(ConsoleMix.diag(k).contains("效果来源=App"))
    }
}
