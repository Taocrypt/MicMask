package com.taocrypt.micmask.kx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch32 A（fb-1415）：kX 输入有声、输出连续 2 窗低于 -90 dBFS 判「压没了」；门型机架静音段（输入也低）不报 */
class KxMuteTest {
    private fun a(db: Float) = Math.pow(10.0, db / 20.0).toFloat()

    @Test fun twoMutedWindowsThenRecover() {
        val m = KxMute()
        assertFalse(m.feed(400, a(-14f), a(-122.3f))); assertFalse(m.on)          // 第一窗只记一次
        assertTrue(m.feed(400, a(-20f), a(-122.3f))); assertTrue(m.on)
        assertEquals("-20/-122", m.status())
        assertEquals(-20 to -122, KxMute.parse(m.status()))
        assertTrue(m.feed(400, a(-18f), a(-40f))); assertFalse(m.on)               // 输出恢复：一窗即撤
        assertEquals("", m.status()); assertNull(KxMute.parse(""))
    }

    @Test fun gateRackSilenceNotReported() {
        val m = KxMute()
        // 门型机架：不说话时输入只有 -70 dB 底噪，输出被门关成 0 —— 输入不算有声，不判定
        repeat(5) { assertFalse(m.feed(0, a(-70f), 0f)) }
        assertFalse(m.on)
        // 有声块太少（< MIN_BLOCKS）也不判定
        repeat(5) { m.feed(KxMute.MIN_BLOCKS - 1, a(-30f), 0f) }
        assertFalse(m.on)
        // 说话时门打开、输出正常
        repeat(3) { m.feed(300, a(-20f), a(-22f)) }
        assertFalse(m.on)
    }

    @Test fun silentWindowsHoldState() {
        val m = KxMute()
        m.feed(300, a(-20f), 0f)
        m.feed(0, 0f, 0f)                 // 中间一窗不说话：不打断也不计数
        assertTrue(m.feed(300, a(-25f), 0f))
        assertEquals("-25/${KxMute.NO_OUT}", m.status())
        repeat(3) { assertFalse(m.feed(0, a(-80f), 0f)) }   // 不说话：保持提示
        assertTrue(m.on)
        assertTrue(m.reset()); assertFalse(m.on)
    }

    /** 离线回放 fb-1415 日志 12:45:01–12:46:32 的 19 个 5 s 窗口（输入峰值，输出恒 -122.3 dB；有声块数日志里没有，按窗口峰值 > -60 dB 假定足够） */
    @Test fun replayFb1415() {
        val ins = floatArrayOf(-13.7f, -50.6f, -50.7f, -47.1f, -31.1f, -12.5f, -39.0f, -12.5f, -24.9f, -12.5f, -48.9f, -62.1f, Float.NEGATIVE_INFINITY, -96.3f, -57.3f, -39.7f, -46.3f, -53.2f, -42.8f)
        val m = KxMute(); val on = ArrayList<Boolean>()
        for (d in ins) { val pk = if (d.isInfinite()) 0f else a(d); m.feed(if (KxMute.voiced(pk)) 200 else 0, pk, a(-122.3f)); on += m.on }
        assertFalse(on[0]); assertTrue(on[1])          // 第 2 个窗口（12:45:06，开 kX 约 10 s）就提示
        assertTrue(on.drop(1).all { it })              // 之后一直保持（-62 / -inf / -96 dB 的不说话窗口不撤）
        assertEquals("-43/-122", m.status())
    }

    private class Zero(val gain: Float) : KxBackend {
        override val available = true
        private var n = 0x1000L
        override fun create(img: IntArray) = ++n
        override fun free(h: Long) {}
        override fun process(h: Long, buf: FloatArray, n: Int) { for (i in 0 until n) buf[i] *= gain }
        override fun push(h: Long, cmds: IntArray) = 0
        override fun instr(h: Long) = 1L
    }

    private fun window(st: KxStage, amp: Float, blocks: Int = 100): String? {
        repeat(blocks) { st.process(FloatArray(480) { if (it % 2 == 0) amp else -amp }, 480) }
        return st.diag()
    }

    @Test fun stageReportsMutedRack() {
        val st = KxStage(Zero(0f)); st.load(intArrayOf(1)); st.setOn(true)
        window(st, 0.2f)                                      // 换机架后第一窗被 reset 吃掉
        window(st, 0.2f); assertEquals("", st.muteStatus)    // 第 1 个有效窗
        val d = window(st, 0.2f)!!
        assertEquals("-14/${KxMute.NO_OUT}", st.muteStatus)
        assertTrue(d, d.contains("已在 kX 卡提示压没了"))
        st.setOn(false); assertEquals("", st.muteStatus)    // 关 kX 立即不报
        st.setOn(true); assertEquals("", st.muteStatus)
        window(st, 0.2f); window(st, 0.2f); assertEquals("", st.muteStatus)   // 重新开：从头数
        window(st, 0.2f); assertTrue(st.muteStatus.isNotEmpty())
    }

    @Test fun stageGateNotReported() {
        // 门型机架：输入 -70 dB 时输出 0；说话时正常
        val st = KxStage(Zero(0f)); st.load(intArrayOf(1)); st.setOn(true)
        repeat(4) { window(st, a(-70f)) }
        assertEquals("", st.muteStatus)
        val ok = KxStage(Zero(1f)); ok.load(intArrayOf(1)); ok.setOn(true)
        repeat(4) { window(ok, 0.2f) }
        assertEquals("", ok.muteStatus)
    }
}
