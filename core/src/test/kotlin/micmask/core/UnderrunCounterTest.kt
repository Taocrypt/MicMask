package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnderrunCounterTest {
    @Test fun consecutiveMissingFramesCountOnce() {
        val c = UnderrunCounter()
        val pattern = "..xxx...x..xx.".map { it == 'x' }
        val starts = pattern.map { c.appFrame(it) }
        assertEquals(3L, c.app)
        assertEquals(6L, c.appMissingFrames)
        assertEquals(listOf(2, 8, 11), starts.withIndex().filter { it.value }.map { it.index })
    }

    @Test fun noMissingNoCount() {
        val c = UnderrunCounter()
        repeat(100) { assertFalse(c.appFrame(false)) }
        assertEquals(0L, c.app); assertEquals(0L, c.appMissingFrames); assertFalse(c.inRun)
    }

    @Test fun longRunIsOneEvent() {
        val c = UnderrunCounter()
        assertTrue(c.appFrame(true)); repeat(500) { assertFalse(c.appFrame(true)) }
        assertEquals(1L, c.app); assertEquals(501L, c.appMissingFrames); assertTrue(c.inRun)
    }

    @Test fun deviceUnknownUntilFirstSample() {
        val c = UnderrunCounter()
        assertEquals(-1L, c.device)
        c.deviceSample(1, -1)                 // 读不到
        assertEquals(-1L, c.device)
        assertEquals("应用 0 / 设备 —", c.label())
        c.deviceSample(1, 7)                  // 第一次只取基准
        assertEquals(0L, c.device)
        assertEquals("应用 0 / 设备 0", c.label())
    }

    @Test fun deviceDeltasTrackRebuildAndReset() {
        val c = UnderrunCounter()
        c.deviceSample(1, 10)
        assertEquals(2L, c.deviceSample(1, 12))
        assertEquals(0L, c.deviceSample(1, 12))
        assertEquals(3L, c.deviceSample(2, 3))    // 换轨道：新轨道从 0 起算
        assertEquals(0L, c.deviceSample(2, 1))    // 回退：重新取基准
        assertEquals(1L, c.deviceSample(2, 2))
        c.deviceGone()
        assertEquals(0L, c.deviceSample(2, 9))    // 同一轨道断开后回来：只取基准
        assertEquals(1L, c.deviceSample(2, 10))
        c.deviceGone()
        assertEquals(4L, c.deviceSample(3, 4))    // 断开后换了新轨道
        assertEquals(11L, c.device)
    }

    @Test fun appAndDeviceAreIndependent() {
        val c = UnderrunCounter()
        c.appFrame(true); c.appFrame(false); c.deviceSample(5, 0); c.deviceSample(5, 4)
        assertEquals(1L, c.app); assertEquals(4L, c.device)
        assertEquals("应用 1 / 设备 4", UnderrunCounter.label(c.app, c.device))
    }
}
