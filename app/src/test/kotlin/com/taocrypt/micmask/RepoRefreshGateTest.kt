package com.taocrypt.micmask

import com.taocrypt.micmask.repo.RepoRefreshGate
import com.taocrypt.micmask.repo.RepoRefreshGate.Decision
import com.taocrypt.micmask.repo.RepoRefreshGate.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoRefreshGateTest {
    @Test fun firstManualStarts() = assertEquals(Decision.Start, RepoRefreshGate().request(1_000, Kind.MANUAL))

    @Test fun busyWhileRunning() {
        val g = RepoRefreshGate()
        assertEquals(Decision.Start, g.request(0, Kind.MANUAL))
        assertEquals(Decision.Busy, g.request(100, Kind.MANUAL))
        assertEquals(Decision.Busy, g.request(100, Kind.AUTO))
        assertFalse(g.finish(500))
    }

    @Test fun manualCooldown() {
        val g = RepoRefreshGate(10_000)
        g.request(0, Kind.MANUAL); g.finish(1_000)
        assertEquals(Decision.Cooldown(10), g.request(1_000, Kind.MANUAL))
        assertEquals(Decision.Cooldown(8), g.request(3_500, Kind.MANUAL))  // 剩 7.5 s 向上取整
        assertEquals(Decision.Cooldown(1), g.request(10_999, Kind.MANUAL))
        assertEquals(Decision.Start, g.request(11_000, Kind.MANUAL))
    }

    @Test fun autoAndForceIgnoreCooldown() {
        val g = RepoRefreshGate(10_000)
        g.request(0, Kind.MANUAL); g.finish(1_000)
        assertEquals(Decision.Start, g.request(2_000, Kind.FORCE)); g.finish(3_000)
        assertEquals(Decision.Start, g.request(4_000, Kind.AUTO)); g.finish(5_000)
        // 自动 / 强制刷新完成后也计入冷却
        assertEquals(Decision.Cooldown(10), g.request(5_000, Kind.MANUAL))
    }

    @Test fun forceWhileRunningIsQueuedOnce() {
        val g = RepoRefreshGate()
        g.request(0, Kind.AUTO)
        assertEquals(Decision.Queued, g.request(10, Kind.FORCE))
        assertEquals(Decision.Queued, g.request(20, Kind.FORCE))
        assertTrue(g.finish(100))          // 结束时提示再刷一次
        assertEquals(Decision.Start, g.request(100, Kind.FORCE))
        assertFalse(g.finish(200))         // 合并为一次
    }

    @Test fun clockBackwardsDoesNotBlock() {
        val g = RepoRefreshGate(10_000)
        g.request(5_000, Kind.MANUAL); g.finish(5_000)
        assertEquals(Decision.Start, g.request(1_000, Kind.MANUAL))
    }
}
