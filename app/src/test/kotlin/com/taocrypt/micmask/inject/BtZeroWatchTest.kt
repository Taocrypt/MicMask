package com.taocrypt.micmask.inject

import com.taocrypt.micmask.inject.BtZeroWatch.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** r303b 第 2 项：蓝牙 WAIT / LIVE 段、目标在录时连续全 0 满 8 s 提示一键改机身麦 */
class BtZeroWatchTest {
    @Test fun firesAfter8sOnlyWhileTargetRecords() {
        val w = BtZeroWatch()
        assertEquals(Act.NONE, w.onBlock(0, true, true, false))
        assertEquals(Act.NONE, w.onBlock(7990, true, true, false))
        assertEquals(Act.SHOW, w.onBlock(8000, true, true, false))
        assertTrue(w.shown)
        assertEquals(Act.NONE, w.onBlock(9000, true, true, false))   // 只出一次
        assertEquals(Act.CLEAR, w.onBlock(9010, true, true, true))   // 读到非零即撤
        assertFalse(w.shown)
    }

    @Test fun targetNotRecordingDoesNotCount() {
        val w = BtZeroWatch()
        assertEquals(Act.NONE, w.onBlock(0, true, true, false))
        assertEquals(Act.NONE, w.onBlock(5000, true, false, false))  // 目标停录：清零
        assertEquals(Act.NONE, w.onBlock(6000, true, true, false))   // 重新计时
        assertEquals(Act.NONE, w.onBlock(13000, true, true, false))
        assertEquals(Act.SHOW, w.onBlock(14000, true, true, false))
        assertEquals(Act.CLEAR, w.onBlock(14010, true, false, false)) // 目标停录：撤提示
        // 目标一直没在录：永远不提示
        val n = BtZeroWatch()
        for (t in 0L..20_000L step 10) assertEquals(Act.NONE, n.onBlock(t, true, false, false))
    }

    @Test fun offBtPathNeverFires() {
        val w = BtZeroWatch()
        for (t in 0L..20_000L step 10) assertEquals(Act.NONE, w.onBlock(t, false, true, false))
        assertEquals(0L, w.zeroMs(20_000))
        w.onBlock(0, true, true, false); assertEquals(500L, w.zeroMs(500))
        w.reset(); assertFalse(w.shown); assertEquals(0L, w.zeroMs(600))
    }

    @Test fun hintField() {
        assertEquals("0", BtHintField.encode(false, false))
        assertEquals("3", BtHintField.encode(true, true))
        assertEquals(true to false, BtHintField.parse("1"))
        assertEquals(false to true, BtHintField.parse("2"))
        assertEquals(false to false, BtHintField.parse(null))   // 旧注入进程没有这一项
        assertEquals(false to false, BtHintField.parse("x"))
    }
}

/** r303b 第 6 项：共用通话录音提示——锁定下才提示、每次变声一次、点了撤掉不再出 */
class BtShareHintTest {
    @Test fun oncePerSession() {
        val h = BtShareHint()
        assertFalse(h.onConflict(false)); assertFalse(h.shown)      // 没锁定（非蓝牙路径）不提示
        assertTrue(h.onConflict(true)); assertTrue(h.shown)
        assertFalse(h.onConflict(true))                              // 同一次变声不再提示
        h.hide(); assertFalse(h.shown)
        assertFalse(h.onConflict(true)); assertFalse(h.shown)        // 用户点了改用机身麦之后不再出
        h.reset()
        assertTrue(h.onConflict(true))                               // 下一次变声可以再提示一次
        assertEquals(BtHintField.SHARE.toString(), BtHintField.encode(false, h.shown))
        assertTrue(BtShareHint.why(2).contains("源 7"))
    }
}
