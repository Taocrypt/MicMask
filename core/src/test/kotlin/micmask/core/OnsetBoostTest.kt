package micmask.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OnsetBoostTest {
    private val sr = 16000
    private val win = 16320                       // 实时 1.02 s HuBERT 窗口

    private fun rms(a: FloatArray, from: Int, to: Int): Double {
        var s = 0.0; for (i in from until to) s += a[i].toDouble() * a[i]; return sqrt(s / (to - from))
    }
    private fun gainDb(before: FloatArray, after: FloatArray, from: Int, to: Int) = 20 * log10(rms(after, from, to) / rms(before, from, to))

    /** 元音：200 Hz 谐波叠加，振幅 [amp] */
    private fun vowel(out: FloatArray, from: Int, to: Int, amp: Float) {
        for (i in from until to) {
            val t = i.toDouble() / sr
            var v = 0.0
            for (h in 1..8) v += sin(2 * PI * 200 * h * t) / h
            out[i] += (amp * v / 2.0).toFloat()
        }
    }
    private fun noise(out: FloatArray, from: Int, to: Int, amp: Float, seed: Long) {
        val r = java.util.Random(seed)
        for (i in from until to) out[i] += amp * (r.nextFloat() * 2f - 1f)
    }

    @Test fun zeroAmountReturnsSameArray() {
        val x = FloatArray(win) { 0.1f }
        assertSame(x, OnsetBoost.apply(x, 0f))
    }

    @Test fun silenceIsUntouched() {
        val x = FloatArray(win)
        val g = OnsetBoost.gainDb(x)
        assertTrue(g.all { it == 0f })
        val y = OnsetBoost.apply(x, 1f)
        assertTrue(y.all { it == 0f })
    }

    @Test fun steadyNoiseFloorIsNotBoosted() {
        val x = FloatArray(win); noise(x, 0, win, 0.01f, 1)
        val g = OnsetBoost.gainDb(x)
        assertTrue("平稳底噪最大提升 ${g.max()} dB", g.max() < 1.0f)
    }

    @Test fun weakBurstBeforeVowelIsBoostedAndVowelIsNot() {
        val x = FloatArray(win)
        // 0.40–0.43 s：比元音低约 30 dB 的短促擦音（送气）；0.43–0.80 s：元音
        noise(x, 6400, 6880, 0.008f, 2)
        vowel(x, 6880, 12800, 0.3f)
        val y = OnsetBoost.apply(x, 1f)
        val onset = gainDb(x, y, 6500, 6800)
        val body = gainDb(x, y, 8000, 12000)
        assertTrue("字头提升 $onset dB", onset > 4.0)
        assertTrue("字头提升不超过约 10 dB：$onset", onset <= 10.5)
        assertTrue("元音主体不变：$body dB", abs(body) < 0.3)
    }

    @Test fun amountScalesGainLinearlyInDb() {
        val x = FloatArray(win)
        noise(x, 6400, 6880, 0.008f, 3); vowel(x, 6880, 12800, 0.3f)
        val full = gainDb(x, OnsetBoost.apply(x, 1f), 6500, 6800)
        val half = gainDb(x, OnsetBoost.apply(x, 0.5f), 6500, 6800)
        assertEquals(full / 2, half, 0.3)
    }

    @Test fun longBreathFarFromVowelIsNotBoosted() {
        val x = FloatArray(win)
        // 0.05–0.45 s 长气口（低电平噪声），0.70 s 起元音：气口中段距元音 > 75 ms
        noise(x, 800, 7200, 0.004f, 4)
        vowel(x, 11200, win, 0.3f)
        val y = OnsetBoost.apply(x, 1f)
        val mid = gainDb(x, y, 2000, 6000)
        assertTrue("长气口中段 $mid dB", abs(mid) < 0.5)
    }

    @Test fun outputIsFiniteAndSameLengthForShortAndOddSizes() {
        for (n in listOf(160, 161, 999, 4800, win + 7)) {
            val x = FloatArray(n); noise(x, 0, n, 0.2f, n.toLong()); vowel(x, n / 2, n, 0.2f)
            val y = OnsetBoost.apply(x, 1f)
            assertEquals(n, y.size)
            assertTrue(y.all { it.isFinite() })
        }
        val tiny = FloatArray(100) { 0.1f }
        assertSame(tiny, OnsetBoost.apply(tiny, 1f))       // 不足一帧：不处理
    }

    @Test fun maxGainBoundedForWorstCase() {
        // 很多段弱爆破紧挨元音：任何样本的提升都不超过 9.8 dB
        val x = FloatArray(win)
        var p = 0
        var s = 5L
        while (p + 2400 < win) { noise(x, p, p + 320, 0.006f, s++); vowel(x, p + 320, p + 2400, 0.4f); p += 2400 }
        val g = OnsetBoost.gainDb(x)
        assertTrue("最大 ${g.max()}", g.max() <= 9.81f)
        assertTrue(g.min() >= 0f)
    }

    @Test fun framePowerMatchesTorchPoolingShape() {
        // avg_pool1d(160, 80, padding 40, count_include_pad=False)：16320 样本 → 204 帧；首帧只平均 120 个有效样本
        val a = DoubleArray(win) { 1.0 }
        val p = OnsetBoost.framePowerDb(a)
        assertEquals(204, p.size)
        assertEquals(0.0, p[0], 1e-6)
        assertEquals(0.0, p[203], 1e-6)
    }

    /** 与 tools/rvcstudio_onset_golden.py 的 signal() 逐样本相同：弱擦音字头 + 元音 + 气口 + 弱鼻音尾 */
    private fun goldenSignal(n: Int = win): FloatArray {
        var seed = 12345L
        fun rnd(): Double { seed = (seed * 1103515245L + 12345L) % 2147483648L; return seed / 2147483648.0 * 2 - 1 }
        return FloatArray(n) { i ->
            val t = i / 16000.0; var v = 0.0
            if (i in 3200 until 3520 || i in 9000 until 9300) v += 0.008 * rnd()
            if (i in 3520 until 7000 || i in 9300 until 14000) for (h in 1..6) v += 0.15 * sin(2 * PI * 180 * h * t) / h
            if (i in 7000 until 9000) v += 0.002 * rnd()
            if (i in 14000 until 14600) v += 0.03 * sin(2 * PI * 250 * t)
            v.toFloat()
        }
    }

    /** 1.02 s 窗口单次耗时（JVM 预热后），打印出来供对照块预算；宽松上限只防明显退化 */
    @Test fun timingPerWindow() {
        val x = goldenSignal()
        repeat(30) { OnsetBoost.apply(x, 1f) }
        val n = 100; val t0 = System.nanoTime()
        repeat(n) { OnsetBoost.apply(x, 1f) }
        val ms = (System.nanoTime() - t0) / 1e6 / n
        println("OnsetBoost 16320 样本：%.2f ms/窗".format(ms))
        assertTrue("$ms ms", ms < 20.0)
    }

    /** 与 RVC Studio 原实现（torch，float32）逐点对齐：每 8 个样本取一点，误差 < 0.05 dB */
    @Test fun matchesTorchReference() {
        val ref = javaClass.getResourceAsStream("/onset_golden.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.toFloat() }
        val db = OnsetBoost.gainDb(goldenSignal())
        assertEquals((win + 7) / 8, ref.size)
        var worst = 0f; var at = -1
        for (k in ref.indices) { val d = abs(db[k * 8] - ref[k]); if (d > worst) { worst = d; at = k * 8 } }
        assertTrue("与 torch 参考最大偏差 $worst dB（样本 $at）", worst < 0.05f)
        assertTrue("参考里应有提升", ref.max() > 3f)
    }
}
