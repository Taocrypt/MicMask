package com.taocrypt.micmask.inject

import com.taocrypt.micmask.inject.MicNoFrame.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicNoFrameTest {
    /** fb-0612 联想小新 Pad：开局改源 6（原源 7），打开后一帧都没有 → 立即退回 7、本会话标记源 6 坏 */
    @Test fun src6NoFrameRevertsToOriginal() {
        val t = MicNoFrame.Tracker()
        val a = t.onNoFrame(6, 7)
        assertEquals(Kind.REVERT_SRC6, a.kind)
        assertEquals(7, a.src)
        assertTrue(t.src6Dead)
    }

    @Test fun src6UnknownOriginalFallsBackTo7() {
        assertEquals(7, MicNoFrame.Tracker().onNoFrame(6, -1).src)
        assertEquals(7, MicNoFrame.Tracker().onNoFrame(6, 6).src)
        assertEquals(1, MicNoFrame.Tracker().onNoFrame(6, 1).src)
    }

    /** 同一源第 1 次没帧只重试，第 2 次才换；顺序 7 → 1 → 5 → 0，全部失败报错 */
    @Test fun sameSourceTwiceThenSwitchInOrderThenFail() {
        val t = MicNoFrame.Tracker()
        assertEquals(Kind.RETRY, t.onNoFrame(7, -1).kind)
        val s1 = t.onNoFrame(7, -1); assertEquals(Kind.SWITCH, s1.kind); assertEquals(1, s1.src)
        assertEquals(Kind.RETRY, t.onNoFrame(1, -1).kind)
        assertEquals(5, t.onNoFrame(1, -1).src)
        assertEquals(Kind.RETRY, t.onNoFrame(5, -1).kind)
        assertEquals(0, t.onNoFrame(5, -1).src)
        assertEquals(Kind.RETRY, t.onNoFrame(0, -1).kind)
        val f = t.onNoFrame(0, -1)
        assertEquals(Kind.FAIL, f.kind)
        assertEquals(listOf(7, 1, 5, 0), f.tried)
    }

    /** 联想完整序列：源 6 → 退回 7；7 也没帧两次 → 1；之后 1 有数据 → 计数清零 */
    @Test fun lenovoSequenceAndResetOnlyOnData() {
        val t = MicNoFrame.Tracker()
        assertEquals(Kind.REVERT_SRC6, t.onNoFrame(6, 7).kind)
        assertEquals(Kind.RETRY, t.onNoFrame(7, -1).kind)
        val s = t.onNoFrame(7, -1)
        assertEquals(Kind.SWITCH, s.kind); assertEquals(1, s.src)
        assertFalse(5 in t.tried)
        t.onData()
        assertTrue(t.tried.isEmpty())
        // 清零后同一源又没帧：重新从 1 次数起
        assertEquals(Kind.RETRY, t.onNoFrame(1, -1).kind)
        assertTrue(t.src6Dead)   // 源 6 坏的结论不随读到数据清掉
    }

    /** 被强制成别的源（如自动范围固定源 10）时不会在两个源之间无限来回 */
    @Test fun forcedSourceTerminates() {
        val t = MicNoFrame.Tracker()
        var n = 0; var k: Kind
        do { k = t.onNoFrame(10, -1).kind; n++ } while (k != Kind.FAIL && n < 50)
        assertEquals(Kind.FAIL, k)
        assertTrue(n <= 10)
    }

    @Test fun boardKeyIgnoresModelAndMatchesFile() {
        val k = MicNoFrame.boardKey("bengal", "qcom", "bengal")
        assertEquals("bengal|qcom|bengal", k)
        assertEquals("?|qcom|?", MicNoFrame.boardKey(null, " QCOM ", ""))
        assertTrue(MicNoFrame.known("x|y|z sdk=33 a\n$k sdk=35 打开 1500ms 无帧\n", k))
        assertFalse(MicNoFrame.known("bengal|qcom|other sdk=35\n", k))
        assertFalse(MicNoFrame.known(null, k))
    }
}
