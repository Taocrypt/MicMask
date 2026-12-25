package micmask.core

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class F0CleanupTest {
    private fun semiDiff(a: Float, b: Float) = abs(12.0 * ln(a.toDouble() / b) / ln(2.0))
    private fun flat(n: Int, hz: Float) = FloatArray(n) { hz }

    // ---------------- 短断层桥接 ----------------

    @Test fun bridgesGapUpToThreeFramesInsideVoicing() {
        val f0 = floatArrayOf(200f, 200f, 0f, 0f, 0f, 220f, 220f)
        assertEquals(3, F0Cleanup.bridgeShortUnvoiced(f0))
        assertEquals(205f, f0[2], 1e-3f); assertEquals(210f, f0[3], 1e-3f); assertEquals(215f, f0[4], 1e-3f)
    }

    @Test fun keepsLongGapAndEdgeGapsUnvoiced() {
        val long = floatArrayOf(200f, 0f, 0f, 0f, 0f, 200f)          // 40 ms：真清辅音
        assertEquals(0, F0Cleanup.bridgeShortUnvoiced(long))
        assertEquals(0f, long[1])
        val edges = floatArrayOf(0f, 0f, 200f, 200f, 0f)            // 碰到窗口两端：不知道另一侧，不桥接
        assertEquals(0, F0Cleanup.bridgeShortUnvoiced(edges))
        assertArrayEquals(floatArrayOf(0f, 0f, 200f, 200f, 0f), edges, 0f)
    }

    @Test fun doesNotBridgeAcrossLargePitchJump() {
        val f0 = floatArrayOf(200f, 0f, 300f)                        // ≈ 7 半音 > 5
        assertEquals(0, F0Cleanup.bridgeShortUnvoiced(f0))
        assertEquals(0f, f0[1])
    }

    @Test fun allSilenceStaysSilence() {
        val f0 = FloatArray(103)
        val conf = FloatArray(103) { 0.01f }
        val st = F0Cleanup.rmvpe(f0, conf, F0Cleanup.GateState())
        assertEquals(F0Cleanup.Stats(0, 0, 0), st)
        assertTrue(f0.all { it == 0f })
    }

    // ---------------- 孤立八度跳变 ----------------

    @Test fun singleFrameOctaveSpikeIsRefilled() {
        val f0 = flat(9, 200f); f0[4] = 400f
        assertEquals(1, F0Cleanup.cleanSpikes(f0))
        assertEquals(200f, f0[4], 0.01f)
        val down = flat(9, 200f); down[4] = 100f                     // 半频劈叉同样处理
        assertEquals(1, F0Cleanup.cleanSpikes(down))
        assertEquals(200f, down[4], 0.01f)
    }

    @Test fun twoFrameSpikeIsInterpolatedBetweenAnchors() {
        val f0 = floatArrayOf(200f, 200f, 200f, 400f, 400f, 220f, 220f, 220f)
        val n = F0Cleanup.cleanSpikes(f0)
        assertEquals(2, n)
        assertTrue(semiDiff(f0[3], 200f) < 1.0 && semiDiff(f0[4], 220f) < 1.0)
        assertTrue(f0[3] < f0[4])
    }

    @Test fun realOctaveStepAndSmallVibratoAreKept() {
        val step = floatArrayOf(200f, 200f, 200f, 200f, 400f, 400f, 400f, 400f)   // 真的跳八度：两侧不一致，不动
        val before = step.copyOf()
        assertEquals(0, F0Cleanup.cleanSpikes(step))
        assertArrayEquals(before, step, 0f)
        val vib = FloatArray(40) { 200f * 2f.pow(0.5f * kotlin.math.sin(it * 0.6f) / 12f) }   // ±0.5 半音颤音
        val v0 = vib.copyOf()
        assertEquals(0, F0Cleanup.cleanSpikes(vib))
        assertArrayEquals(v0, vib, 0f)
    }

    @Test fun tooFewVoicedFramesIsNoop() {
        val f0 = floatArrayOf(0f, 200f, 400f, 200f, 0f, 0f)
        assertEquals(0, F0Cleanup.cleanSpikes(f0))
        assertEquals(400f, f0[2])
    }

    // ---------------- 置信度门控 ----------------

    @Test fun lowConfidenceHalfFrequencyCollapseIsGated() {
        val f0 = flat(30, 220f); val conf = FloatArray(30) { 0.6f }
        for (i in 10 until 20) { f0[i] = 110f; conf[i] = 0.07f }       // 气声段塌到半频
        val g = F0Cleanup.gateByConf(f0, conf, F0Cleanup.GateState())
        assertEquals(10, g)
        for (i in 10 until 20) assertEquals(0f, f0[i])
        assertEquals(220f, f0[0])
    }

    @Test fun lowConfidenceNearReferenceIsKept() {
        val f0 = flat(30, 220f); val conf = FloatArray(30) { 0.6f }
        for (i in 10 until 20) { f0[i] = 200f; conf[i] = 0.08f }       // 低置信度但音高合理（-1.6 半音）
        assertEquals(0, F0Cleanup.gateByConf(f0, conf, F0Cleanup.GateState()))
        assertEquals(200f, f0[15])
    }

    @Test fun highConfidenceLowNoteIsKept() {
        val f0 = flat(30, 220f); val conf = FloatArray(30) { 0.6f }
        for (i in 10 until 20) f0[i] = 100f                             // 高置信度的真低音不动
        assertEquals(0, F0Cleanup.gateByConf(f0, conf, F0Cleanup.GateState()))
    }

    @Test fun veryLowConfidenceUsesTighterBound() {
        val f0 = flat(30, 220f); val conf = FloatArray(30) { 0.6f }
        f0[12] = 160f; conf[12] = 0.04f                                 // -5.5 半音，置信度 < 0.05 → 判掉
        f0[18] = 160f; conf[18] = 0.08f                                 // 同音高，置信度 0.08 → 保留
        assertEquals(1, F0Cleanup.gateByConf(f0, conf, F0Cleanup.GateState()))
        assertEquals(0f, f0[12]); assertEquals(160f, f0[18])
    }

    @Test fun referenceCarriesAcrossBlocksThenExpires() {
        val st = F0Cleanup.GateState()
        F0Cleanup.gateByConf(flat(20, 220f), FloatArray(20) { 0.6f }, st)
        // 下一块整块低置信度：沿用上一块参考
        val weak = flat(20, 110f); val wc = FloatArray(20) { 0.07f }
        assertEquals(20, F0Cleanup.gateByConf(weak, wc, st))
        // 连续超过 STALE_BLOCKS 块没有高置信度帧：参考作废，不再门控
        repeat(F0Cleanup.STALE_BLOCKS) { F0Cleanup.gateByConf(FloatArray(20), FloatArray(20), st) }
        val later = flat(20, 110f)
        assertEquals(0, F0Cleanup.gateByConf(later, wc, st))
        assertTrue(st.refSemi.isNaN())
    }

    @Test fun noReferenceMeansNoGating() {
        val f0 = flat(20, 110f); val conf = FloatArray(20) { 0.05f }
        assertEquals(0, F0Cleanup.gateByConf(f0, conf, F0Cleanup.GateState()))
    }

    @Test fun pureNoiseInputIsStable() {
        val r = java.util.Random(3)
        val f0 = FloatArray(200) { if (r.nextFloat() < 0.5f) 0f else 50f + 400f * r.nextFloat() }
        val conf = FloatArray(200) { r.nextFloat() * 0.2f }
        F0Cleanup.rmvpe(f0, conf, F0Cleanup.GateState())
        assertTrue(f0.all { it.isFinite() && it >= 0f })
    }

    // ---------------- 块边界：实时窗口与整段一致 ----------------

    @Test fun sliceAtWindowEdgeNeverFillsAcrossBoundary() {
        // 窗口末尾刚进入 2 帧缺口：实时只看到左侧，不能凭空填
        val win = floatArrayOf(200f, 200f, 200f, 200f, 200f, 0f, 0f)
        F0Cleanup.fcpe(win)
        assertEquals(0f, win[5]); assertEquals(0f, win[6])
    }

    @Test fun wholeFileSegmentsUseLocalReference() {
        // 前 1 s 在 300 Hz，后 1 s 在 120 Hz（音域宽的歌）：整段中位数会误判后半，分段不会
        val f0 = FloatArray(200) { if (it < 100) 300f else 120f }
        val conf = FloatArray(200) { 0.6f }
        for (i in 150 until 160) conf[i] = 0.08f
        val st = F0Cleanup.wholeFile(f0, conf)
        assertEquals(0, st.gated)
        assertEquals(120f, f0[155])
    }

    // ---------------- RMVPE 置信度输出 ----------------

    @Test fun rmvpeDecodeReportsPeakWithoutChangingF0() {
        val frames = 4; val stride = 360
        val flat = FloatArray(frames * stride)
        val peaks = floatArrayOf(0.9f, 0.02f, 0.11f, 0.5f)
        for (f in 0 until frames) flat[f * stride + 100 + f * 10] = peaks[f]
        val conf = FloatArray(frames)
        val a = Rmvpe.decode(flat, frames, stride)
        val b = Rmvpe.decode(flat, frames, stride, conf = conf)
        assertArrayEquals(a, b, 0f)
        assertArrayEquals(peaks, conf, 0f)
        assertEquals(0f, b[1])                                          // ≤ 0.03 仍判清音
    }

    // ---------------- 与 RVC Studio 原实现（numpy）对齐 ----------------

    /** 与 tools/rvcstudio_f0_golden.py 的 blocks() 相同的 LCG 序列 */
    private fun goldenBlocks(nblk: Int = 40, n: Int = 103): List<Pair<FloatArray, FloatArray>> {
        var seed = 777L
        fun r(): Double { seed = (seed * 1103515245L + 12345L) % 2147483648L; return seed / 2147483648.0 }
        return List(nblk) {
            val base = 120.0 + 200.0 * r()
            val f0 = FloatArray(n); val conf = FloatArray(n)
            val silent = r() < 0.15
            for (i in 0 until n) {
                val u = r()
                if (silent) { f0[i] = 0f; conf[i] = (0.02 * u).toFloat(); continue }
                var f = base * (1.0 + 0.03 * (r() - 0.5)); var c = 0.2 + 0.7 * r()
                when {
                    u < 0.10 -> { f = 0.0; c = 0.02 }
                    u < 0.14 -> f *= 2.0
                    u < 0.18 -> f *= 0.5
                    u < 0.26 -> { f *= 0.5; c = 0.03 + 0.08 * r() }
                    u < 0.30 -> c = 0.03 + 0.08 * r()
                }
                f0[i] = f.toFloat(); conf[i] = c.toFloat()
            }
            f0 to conf
        }
    }

    @Test fun matchesNumpyReferenceAcrossBlocks() {
        val ref = javaClass.getResourceAsStream("/f0_golden.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.toFloat() }
        val st = F0Cleanup.GateState()
        val mine = goldenBlocks().flatMap { (f0, conf) -> F0Cleanup.rmvpe(f0, conf, st); f0.toList() }
        assertEquals(ref.size, mine.size)
        var bad = 0; var worst = 0f
        for (k in ref.indices) {
            val d = abs(ref[k] - mine[k])
            if ((ref[k] == 0f) != (mine[k] == 0f) || d > 0.02f) bad++
            if (d > worst) worst = d
        }
        assertEquals("与 numpy 参考不一致的帧数（最大偏差 $worst Hz）", 0, bad)
        assertTrue(ref.count { it == 0f } > 100)                  // 参考里确实有门控 / 清音
    }
}
