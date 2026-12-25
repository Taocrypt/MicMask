package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.FloatBuffer

/** 阶段 B12：峰值限制器只压超标的峰附近，整首不变小；限幅后不超过阈值 */
class PeakLimiterTest {
    @Test fun onlyPeaksLimited() {
        val sr = 44100; val n = sr * 10
        val r = java.util.Random(1)
        val y = FloatArray(n) { (r.nextGaussian() * 0.15).toFloat().coerceIn(-0.8f, 0.8f) }
        val at = listOf(44100, 200_000, 400_000)
        at.forEach { y[it] = 1.79f; y[it + 3] = -1.5f }
        val g = FloatBuffer.allocate(n)
        for (i in 0 until n) g.put(i, PeakLimiter.required(kotlin.math.abs(y[i])))
        val st = PeakLimiter.smooth(g, n, sr)
        assertEquals(6L, st.overs)
        var mx = 0f
        for (i in 0 until n) mx = maxOf(mx, kotlin.math.abs(y[i] * g.get(i)))
        assertTrue("限幅后峰值 $mx", mx <= PeakLimiter.THRESHOLD + 1e-5f)
        assertEquals(20 * kotlin.math.log10(1.79 / PeakLimiter.THRESHOLD), st.maxAttenDb.toDouble(), 0.3)
        // 只压峰附近（每个峰前 5 ms 到后不到 0.9 s：80 ms 释放回升到离 1 不到 SNAP 为止），远处增益正好是 1（最后一个峰后 0.93 s）
        assertTrue("受影响 ${st.limited}", st.limited < n * 0.25)
        assertEquals(1f, g.get(0), 0f); assertEquals(1f, g.get(300_000), 0f); assertEquals(1f, g.get(n - 1), 0f)
        // 增益平滑：相邻两点变化很小
        var jump = 0f
        for (i in 1 until n) jump = maxOf(jump, kotlin.math.abs(g.get(i) - g.get(i - 1)))
        assertTrue("最大跳变 $jump", jump < 0.01f)
    }

    @Test fun noOversUntouched() {
        val n = 1000
        val g = FloatBuffer.allocate(n); for (i in 0 until n) g.put(i, 1f)
        val st = PeakLimiter.smooth(g, n, 44100)
        assertEquals(0L, st.overs); assertEquals(0f, st.maxAttenDb, 0f)
        for (i in 0 until n) assertEquals(1f, g.get(i), 0f)
    }

    @Test fun peakAtStartAndEnd() {
        val sr = 44100; val n = 5000
        val y = FloatArray(n) { 0.1f }; y[0] = 2f; y[n - 1] = 2f
        val g = FloatBuffer.allocate(n); for (i in 0 until n) g.put(i, PeakLimiter.required(y[i]))
        PeakLimiter.smooth(g, n, sr)
        assertTrue(y[0] * g.get(0) <= PeakLimiter.THRESHOLD + 1e-5f)
        assertTrue(y[n - 1] * g.get(n - 1) <= PeakLimiter.THRESHOLD + 1e-5f)
    }
}
