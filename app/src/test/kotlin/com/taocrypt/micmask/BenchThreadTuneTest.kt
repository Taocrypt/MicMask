package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchThreadTuneTest {
    @Test fun candidatesRespectLimitAndSkipCurrent() {
        assertEquals(listOf(1 to 2, 2 to 2, 1 to 3), BenchThreadTune.candidates(4, 3, 4))
        // 当前 2/2 在上限内：基线本身不再试
        assertEquals(listOf(1 to 2, 1 to 3), BenchThreadTune.candidates(4, 2, 2))
        // 8 核不绑大核：全部 9 组，去掉当前默认 3/4
        assertEquals(8, BenchThreadTune.candidates(8, 3, 4).size)
        assertFalse(BenchThreadTune.candidates(8, 3, 4).contains(3 to 4))
        // 上限太小：没有候选（不进入后台寻优）
        assertTrue(BenchThreadTune.candidates(2, 3, 4).isEmpty())
    }

    @Test fun normalRunNoPendingStart() {
        val t = BenchThreadTune()
        assertTrue(t.begin())
        assertTrue(t.isActive)
        assertFalse(t.begin())   // 同时只跑一轮
        assertFalse(t.shouldStop())
        assertFalse(t.finish())
        assertFalse(t.isActive)
        assertTrue(t.begin())    // 结束后可再测
        t.finish()
    }

    @Test fun startDuringTuningIsDeferredAndReplayedOnce() {
        val t = BenchThreadTune()
        t.begin()
        assertTrue(t.deferStart())
        assertTrue(t.shouldStop())
        assertTrue(t.deferStart())   // 连点两次也只补一次
        assertTrue(t.finish())
        assertFalse(t.isActive)
        assertFalse(t.deferStart())  // 寻优结束后点开始 = 直接开始
    }

    @Test fun cancelStopsWithoutStart() {
        val t = BenchThreadTune()
        assertFalse(t.deferStart())
        t.cancel()                   // 没在跑：无影响
        assertFalse(t.shouldStop())
        t.begin(); t.cancel()
        assertTrue(t.shouldStop())
        assertFalse(t.finish())
        t.begin()
        assertFalse(t.shouldStop())  // 新一轮不带上一轮的取消
        t.finish()
    }

    @Test fun userChangedThreads() {
        assertFalse(BenchThreadTune.userChanged(3, 4, 3, 4))
        assertTrue(BenchThreadTune.userChanged(3, 4, 2, 4))
        assertTrue(BenchThreadTune.userChanged(3, 4, 3, 3))
    }
}
