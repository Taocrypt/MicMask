package com.taocrypt.micmask.inject

import com.taocrypt.micmask.kx.KxBackend
import com.taocrypt.micmask.kx.KxStage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** batch34：效果来源互斥的整条编排（FxPipe）：kX 模式全部 App 效果跳过 + 输出过载保护；App 模式 kX 不处理、伴奏直接混入 */
class FxPipeTest {
    private val sr = 48000; private val hop = 480

    /** 假 kX：乘 [g]；带伴奏时把伴奏加进输出（模拟 FX 总线接到输出） */
    private class FakeKx(val g: Float) : KxBackend {
        var calls = 0; var auxCalls = 0; var lastAux: FloatArray? = null
        override val available = true
        override fun create(img: IntArray) = 0x1000L
        override fun free(h: Long) {}
        override fun process(h: Long, buf: FloatArray, n: Int) { calls++; for (i in 0 until n) buf[i] *= g }
        override fun processAux(h: Long, buf: FloatArray, aux: FloatArray, n: Int) { calls++; auxCalls++; lastAux = aux.copyOf(n); for (i in 0 until n) buf[i] = buf[i] * g + aux[i] }
        override fun push(h: Long, cmds: IntArray) = 0
        override fun instr(h: Long) = 1L
        override val auxOk = true
    }
    private class Stages : FxPipe.Stages {
        var jdsp = 0; var aw = 0
        override fun jdsp(x: FloatArray, n: Int) { jdsp++; for (i in 0 until n) x[i] *= 0.7f }
        override fun aw(x: FloatArray, n: Int, ceil: Float) { aw++; for (i in 0 until n) x[i] *= 0.9f }
    }
    private val everything = FxChain.neutral().also {
        it[FxChain.P_GATE] = -60f; it[FxChain.P_LOWCUT] = 120f; it[FxChain.P_AGC] = 1f; it[FxChain.P_OUT] = 6f
        it[FxChain.P_LOW] = 6f; it[FxChain.P_COMP] = 0.5f; it[FxChain.P_REVERB] = 0.5f; it[FxChain.P_DRIVE] = 0.5f
    }
    private class Rig(val kxBe: FakeKx, fxSrcApp: Boolean, mixExtra: (FloatArray) -> Unit = {}) {
        val fx = FxChain(48000); val console = ConsoleMix(48000); val kx = KxStage(kxBe); val st = Stages()
        val pipe = FxPipe(fx, console, kx, st)
        init {
            kx.load(intArrayOf(1)); kx.setOn(true)
            val m = ConsoleMix.defaults()
            m[ConsoleMix.P_FX_SRC] = if (fxSrcApp) 1f else 0f
            m[ConsoleMix.P_ECHO_ON] = 1f; m[ConsoleMix.P_ECHO_AMT] = 1f; m[ConsoleMix.P_ECHO_POS] = EchoRack.POS_FX.toFloat()
            mixExtra(m); console.set(m)
        }
        fun block(voice: FloatArray, acc: FloatArray? = null): Pair<FloatArray, FloatArray> {
            console.accPrepare(acc, acc != null, false, voice.size)
            val mon = FloatArray(voice.size)
            pipe.run(voice, voice.size, FloatArray(voice.size), false, mon)
            return voice to mon
        }
    }
    private fun tone(b: Int, amp: Double) = FloatArray(hop) { i -> (amp * sin(2 * PI * 300.0 * (b * hop + i) / sr)).toFloat() }

    @Test fun kxModeSkipsEveryAppEffect() {
        val be = FakeKx(1f)
        val r = Rig(be, fxSrcApp = false); r.fx.set(everything)
        for (b in 0 until 50) {
            val x = tone(b, 0.5); val want = x.copyOf()
            val (send, mon) = r.block(x)
            // FxChain / 回荡 / JamesDSP / airwindows 全不处理；kX（这里单位增益）之后 −0.3 dBFS 以下逐位直通
            assertArrayEquals(want, send, 0f); assertArrayEquals(want, mon, 0f)
        }
        assertEquals(0, r.st.jdsp); assertEquals(0, r.st.aw); assertEquals(50, be.calls)
        assertTrue(r.pipe.kxOwnsNow)
    }

    @Test fun kxModeOverloadGuardLimitsOnlyNearFullScale() {
        val r = Rig(FakeKx(1f), fxSrcApp = false)
        val x = FloatArray(hop) { i -> if (i % 2 == 0) 0.999f else -0.96f }
        val (send, _) = r.block(x)
        for (i in 0 until hop) {
            if (i % 2 == 0) { assertTrue("满幅附近应被压 ${send[i]}", send[i] < 0.995f && send[i] > KxOutGuard.KNEE) }
            else assertEquals(-0.96f, send[i], 0f)
        }
    }

    @Test fun appModeKxNotRunAccMixedDirectly() {
        val be = FakeKx(0.5f)
        val r = Rig(be, fxSrcApp = true) { m ->
            m[ConsoleMix.P_ECHO_ON] = 0f
            m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_SEND)] = 0f
            m[ConsoleMix.P_KX_ACC] = 1f; m[ConsoleMix.P_KX_AUXOK] = 1f   // 即使「伴奏送入 kX」开着、判定通，App 模式也不送
        }
        val v = FloatArray(hop) { 0.1f }; val acc = FloatArray(hop) { 0.2f }
        val (send, _) = r.block(v, acc)
        assertEquals(0, be.calls); assertEquals(0, be.auxCalls)
        assertTrue(!r.pipe.kxOwnsNow)
        assertEquals(1, r.st.jdsp); assertEquals(1, r.st.aw)
        // 人声（JamesDSP ×0.7、airwindows ×0.9）+ 伴奏直接混入（未经 kX）
        assertEquals(0.1f * 0.7f * 0.9f + 0.2f, send[hop / 2], 1e-5f)
        assertTrue(!r.console.accViaKxNow)
    }

    @Test fun kxModeAccGoesThroughKxOnce() {
        val be = FakeKx(1f)
        val r = Rig(be, fxSrcApp = false) { m ->
            m[ConsoleMix.P_ECHO_ON] = 0f
            m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_SEND)] = 0f
            m[ConsoleMix.P_KX_ACC] = 1f; m[ConsoleMix.P_KX_AUXOK] = 1f
        }
        // 第一块建立平滑起点后看稳态
        r.block(FloatArray(hop) { 0.1f }, FloatArray(hop) { 0.2f })
        val (send, _) = r.block(FloatArray(hop) { 0.1f }, FloatArray(hop) { 0.2f })
        assertEquals(1, be.auxCalls.coerceAtMost(1))
        assertEquals(0.3f, send[hop - 1], 1e-5f)   // 伴奏只经 kX 一份
    }

    @Test fun guardIsIdentityBelowKnee() {
        for (k in 0..20000) {
            val v = (k / 20000f) * KxOutGuard.KNEE
            assertEquals(v, KxOutGuard.soft(v), 0f); assertEquals(-v, KxOutGuard.soft(-v), 0f)
        }
        assertTrue(KxOutGuard.soft(1f) < 0.995f && KxOutGuard.soft(1f) > KxOutGuard.KNEE)
        assertTrue(KxOutGuard.soft(5f) <= 1f)
        assertTrue(abs(KxOutGuard.soft(KxOutGuard.KNEE + 1e-4f) - (KxOutGuard.KNEE + 1e-4f)) < 1e-5f)   // 拐点处连续
    }

    /** batch34 追加：FX 总线只接收调音台送来的伴奏 —— 伴奏没在放或「伴奏送入 kX」关时不送 aux（原生每个样本把 KX_FX(0/1) 写 0），在放时送的就是调音台伴奏发送（已乘伴奏推子） */
    @Test fun fxBusFedOnlyByConsoleAccompaniment() {
        // 伴奏没在放：不送
        val be = FakeKx(1f)
        val r = Rig(be, fxSrcApp = false) { m -> m[ConsoleMix.P_ECHO_ON] = 0f; m[ConsoleMix.P_KX_ACC] = 1f }
        repeat(5) { r.block(FloatArray(hop) { 0.3f }) }
        assertEquals(0, be.auxCalls); assertEquals(5, be.calls)
        // 「伴奏送入 kX」关：伴奏在放也不送
        val be2 = FakeKx(1f)
        val r2 = Rig(be2, fxSrcApp = false) { m -> m[ConsoleMix.P_ECHO_ON] = 0f; m[ConsoleMix.P_KX_ACC] = 0f }
        repeat(5) { r2.block(FloatArray(hop) { 0.3f }, FloatArray(hop) { 0.2f }) }
        assertEquals(0, be2.auxCalls)
        // 在放且开着：送的 = 调音台伴奏发送（伴奏推子 -6 dB）
        val be3 = FakeKx(1f)
        val r3 = Rig(be3, fxSrcApp = false) { m -> m[ConsoleMix.P_ECHO_ON] = 0f; m[ConsoleMix.P_KX_ACC] = 1f; m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_FADER)] = -6f }
        r3.block(FloatArray(hop) { 0.3f }, FloatArray(hop) { 0.2f })
        val a = be3.lastAux!!
        val g = ConsoleMix.gain(-6f)
        for (i in 0 until hop) assertEquals(0.2f * g, a[i], 1e-6f)
        assertArrayEquals(r3.console.accSend.copyOf(hop), a, 0f)
    }
}
