package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseContextTest {
    private val w = 16320; private val adv = 4800; private val near = 6400

    /** 模拟输入流：样本值 = 其全局序号对应的标记（说话段 = 1 + 序号 / 1e6，安静 = 0） */
    private class Stream(val w: Int) {
        val buf = ArrayList<Float>()
        fun push(n: Int, speech: Boolean) { val b = buf.size; repeat(n) { buf += if (speech) 1f + (b + it) / 1e6f else 0f } }
        fun window() = FloatArray(w) { i -> val k = buf.size - w + i; if (k >= 0) buf[k] else 0f }
    }

    @Test fun noPauseReturnsInputUnchanged() {
        val p = PauseContext(); val s = Stream(w)
        repeat(6) { s.push(adv, true); val x = s.window(); assertSame(x, p.speech(x, adv, near)) }
        assertFalse(p.frozen)
    }

    @Test fun shortPauseDoesNotFreeze() {
        val p = PauseContext(); val s = Stream(w)
        repeat(4) { s.push(adv, true); p.speech(s.window(), adv, near) }
        s.push(adv, false); p.quiet(adv)                      // 0.3 s < 0.5 s
        s.push(adv, true); val x = s.window()
        assertSame(x, p.speech(x, adv, near))
    }

    @Test fun longPauseFillsFarWithPrePauseSpeechAndKeepsNear() {
        val p = PauseContext(); val s = Stream(w)
        repeat(4) { s.push(adv, true); p.speech(s.window(), adv, near) }
        val lastSpeech = s.window()
        repeat(4) { s.push(adv, false); p.quiet(adv) }        // 1.2 s 停顿
        assertTrue(p.frozen)
        s.push(adv, true); val x = s.window()
        val y = p.speech(x, adv, near)
        val far = w - near                                    // 9920 < 12800
        assertEquals(far, p.lastReplaced)
        // 远端 = 停顿前最近说话窗口的末尾（交接淡化之前的部分逐位相同）
        for (i in 0 until far - PauseContext.XFADE) assertEquals(lastSpeech[w - far + i], y[i], 0f)
        // 近端保持真实输入
        for (i in far until w) assertEquals(x[i], y[i], 0f)
        // 原数组没被改
        assertTrue(x.sliceArray(0 until far).all { it == 0f })
    }

    @Test fun replacementShrinksThenUnfreezes() {
        val p = PauseContext(); val s = Stream(w)
        repeat(4) { s.push(adv, true); p.speech(s.window(), adv, near) }
        repeat(4) { s.push(adv, false); p.quiet(adv) }
        val got = ArrayList<Int>()
        repeat(5) { s.push(adv, true); val x = s.window(); val y = p.speech(x, adv, near)
            got += p.lastReplaced
            // 停顿后的新输入（窗口末尾 since 个）永远原样
            val since = (it + 1) * adv
            for (i in maxOf(0, w - since) until w) assertEquals(x[i], y[i], 0f)
        }
        assertEquals(listOf(9920, 16320 - 9600, 16320 - 14400, 0, 0), got)
        assertFalse(p.frozen)
    }

    @Test fun veryLongPauseDropsContext() {
        val p = PauseContext(); val s = Stream(w)
        repeat(4) { s.push(adv, true); p.speech(s.window(), adv, near) }
        repeat(30) { p.quiet(adv) }                            // 9 s > 8 s
        assertFalse(p.frozen)
        s.push(adv, true); val x = s.window()
        assertSame(x, p.speech(x, adv, near))
    }

    @Test fun refreezeAfterShortUtteranceUsesNewestSpeech() {
        val p = PauseContext(); val s = Stream(w)
        repeat(4) { s.push(adv, true); p.speech(s.window(), adv, near) }
        repeat(4) { s.push(adv, false); p.quiet(adv) }
        s.push(adv, true); val y1 = p.speech(s.window(), adv, near)   // 说一个短字
        repeat(4) { s.push(adv, false); p.quiet(adv) }                // 又停顿
        assertTrue(p.frozen)
        s.push(adv, true); val y2 = p.speech(s.window(), adv, near)
        val far = w - near
        for (i in 0 until far - PauseContext.XFADE) assertEquals(y1[w - far + i], y2[i], 0f)
    }

    @Test fun silenceOnlyNeverFreezesAndResetClears() {
        val p = PauseContext()
        repeat(10) { p.quiet(adv) }
        assertFalse(p.frozen)
        val x = FloatArray(w) { 0.1f }
        p.speech(x, adv, near); repeat(4) { p.quiet(adv) }
        assertTrue(p.frozen)
        p.reset(); assertFalse(p.frozen)
        val z = FloatArray(w)
        assertArrayEquals(z, p.speech(z, adv, near), 0f)
        // keepNear ≥ 窗口：什么都不换
        repeat(4) { p.quiet(adv) }
        val q = FloatArray(w)
        assertSame(q, p.speech(q, adv, w))
    }
}
