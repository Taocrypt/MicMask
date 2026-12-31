package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 跨段续写的提示拼装（不需要模型） */
class M5ContinuationTest {
    private val cb = M5Engine.CODEBOOKS
    /** 帧 f 的 16 个码都等于 f（好认） */
    private fun codes(frames: Int) = IntArray(frames * cb) { it / cb }

    @Test fun wholePrevWhenShort() {
        val base = M5Engine.Voice(IntArray(38 * cb) { 2000 }, "诶，你今天有空吗？")
        val v = M5Continuation.voice(base, "那年冬天，我去了北方。", codes(120))!!
        assertEquals(38 + 120, v.frames)
        assertEquals("诶，你今天有空吗？那年冬天，我去了北方。", v.refText)
        // 参考码在前、上一段的码按原顺序接在后面
        assertArrayEquals(base.codes, v.codes.copyOfRange(0, 38 * cb))
        assertArrayEquals(codes(120), v.codes.copyOfRange(38 * cb, v.codes.size))
    }

    @Test fun tailCutsAtPunctuationProportionally() {
        // 30 个可读字、300 帧，上限 120 帧：从前往后找第一个帧数 ≤120 的小句尾巴
        val text = "一二三四五六七八九十，一二三四五六七八九十，一二三四五六七八九十。"
        val (t, c) = M5Continuation.tail(text, codes(300), maxFrames = 120)!!
        assertEquals("一二三四五六七八九十。", t)
        assertEquals(100, c.size / cb)                         // 10/30 × 300
        assertEquals(200, c[0]); assertEquals(299, c.last())   // 取的是最后 100 帧
        // 上限放宽到 200：两个小句
        val (t2, c2) = M5Continuation.tail(text, codes(300), maxFrames = 200)!!
        assertEquals("一二三四五六七八九十，一二三四五六七八九十。", t2); assertEquals(200, c2.size / cb)
    }

    @Test fun tailGivesUpWithoutUsableClause() {
        assertNull("没有标点", M5Continuation.tail("一二三四五六七八九十一二三四五六七八九十", codes(300), 120))
        assertNull("尾巴太短", M5Continuation.tail("一二三四五六七八九十一二三四五六七八九十，好的。", codes(300), 120))
        assertNull("空文字", M5Continuation.tail("  ", codes(10), 120))
        assertNull("没有码", M5Continuation.tail("你好。", IntArray(0), 120))
        assertNotNull(M5Continuation.tail("你好。", codes(10), 120))
    }

    @Test fun joinAddsSpaceOnlyBetweenLatin() {
        assertEquals("诶，你好吗？那年冬天", M5Continuation.join("诶，你好吗？", "那年冬天"))
        assertEquals("over the hills. The wind", M5Continuation.join("over the hills.", "The wind"))
        assertEquals("hello world", M5Continuation.join("hello", "world"))
        assertEquals("你好。Hello", M5Continuation.join("你好。", "Hello"))
        assertEquals("Hello，你好", M5Continuation.join("Hello", "，你好"))
        assertEquals("abc", M5Continuation.join("", "abc"))
    }

    @Test fun budget() {
        assertTrue(M5Continuation.fits(M5Engine.MAX_SEQUENCE - M5Engine.MAX_FRAMES))
        assertTrue(!M5Continuation.fits(M5Engine.MAX_SEQUENCE - M5Engine.MAX_FRAMES + 1))
        // 最坏情况：用户音色 10 s（125 帧）+ 上一段上限 + 三段文字各约 200 token，仍够生成满 500 帧
        assertTrue(M5Continuation.fits(125 + M5Continuation.MAX_PREV_FRAMES + 3 * 200))
    }

    @Test fun units() {
        assertEquals(4, M5Continuation.units("你好，世界。"))
        assertEquals(10, M5Continuation.units("Hello, world!"))
    }
}
