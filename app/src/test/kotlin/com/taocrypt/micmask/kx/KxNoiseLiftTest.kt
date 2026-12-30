package com.taocrypt.micmask.kx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch31 D（fb-1239）：kX 机架静音段底噪抬高的判定 */
class KxNoiseLiftTest {
    private fun a(db: Float) = Math.pow(10.0, db / 20.0).toFloat()

    @Test fun silentBlockRange() {
        assertTrue(KxNoiseLift.silent(a(-49f)))
        assertFalse(KxNoiseLift.silent(a(-35f)))     // 说话
        assertFalse(KxNoiseLift.silent(0f))          // 数字静音
    }

    @Test fun showsAtTenDb() {
        val l = KxNoiseLift()
        assertTrue(l.feed(200, a(-49f), a(-34f)))      // fb-1239 实测 in -49 → out -34（+15 dB）
        assertEquals(15, l.hintDb)
        val g = KxNoiseLift(); g.feed(200, a(-49f), a(-40f))   // +9 dB 不提示
        assertEquals(0, g.hintDb)
        val h = KxNoiseLift(); h.feed(200, a(-49f), a(-70f))   // 门型机架压低底噪，不提示
        assertEquals(0, h.hintDb)
    }

    @Test fun needsEnoughSilenceAndHysteresis() {
        val l = KxNoiseLift()
        assertFalse(l.feed(KxNoiseLift.MIN_BLOCKS - 1, a(-49f), a(-30f)))   // 静音段太短不判定
        assertEquals(0, l.hintDb)
        l.feed(200, a(-50f), a(-38f)); assertEquals(12, l.hintDb)
        l.feed(0, 0f, 0f); assertEquals(12, l.hintDb)                         // 没有静音段：保持
        l.feed(200, a(-50f), a(-42f)); assertEquals(12, l.hintDb)             // +8：在 7–10 之间保持
        l.feed(200, a(-50f), a(-48f)); assertEquals(12, l.hintDb)             // +2：第一次低
        l.feed(200, a(-50f), a(-48f)); assertEquals(0, l.hintDb)              // 连续两次低才撤
        l.feed(200, a(-50f), a(-30f)); assertTrue(l.reset()); assertEquals(0, l.hintDb)
    }

    /** 接进 KxStage：假机架把信号放大 4 倍（+12 dB），静音块足够时 diag 后给出提示；kX 关掉后撤 */
    @Test fun stageIntegration() {
        val be = object : KxBackend {
            var next = 0xB400_0000_0000_1000uL.toLong()
            override val available = true
            override fun create(img: IntArray): Long { next += 0x40; return next }
            override fun free(h: Long) {}
            override fun process(h: Long, buf: FloatArray, n: Int) { for (i in 0 until n) buf[i] *= 4f }
            override fun push(h: Long, cmds: IntArray) = 0
            override fun instr(h: Long) = 1L
        }
        val st = KxStage(be); st.load(intArrayOf(1)); st.setOn(true)
        repeat(100) { st.process(FloatArray(480) { a(-50f) }, 480) }
        val d = st.diag()!!
        assertEquals(12, st.noiseLiftDb)
        assertTrue(d, d.contains("静音段 100 块") && d.contains("已在 kX 卡提示抬高 12 dB"))
        st.setOn(false); st.process(FloatArray(480), 480); st.diag()
        assertEquals(0, st.noiseLiftDb)
    }
}
