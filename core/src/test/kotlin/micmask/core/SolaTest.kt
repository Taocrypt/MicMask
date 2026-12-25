package micmask.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SolaTest {
    private val sr = 48000
    private val search = Sola.samples(20)   // 960
    private val fade = Sola.samples(30)     // 1440

    private fun sine(n: Int, f: Double, phase: Double, amp: Float = 0.5f) =
        FloatArray(n) { i -> (amp * sin(2 * PI * f * i / sr + phase)).toFloat() }

    @Test fun alignsPhaseShiftedSine() {
        val f = 200.0                                  // 周期 240 样本
        val period = sr / f
        for (shift in listOf(0, 37, 120, 200)) {
            val s = Sola(search, fade)
            val phase = 2 * PI * shift / period
            val tail = sine(fade, f, phase)
            val y = sine(fade + search + 100, f, 0.0)
            val o = s.offset(tail, y, f.toFloat())
            // 对齐：o ≡ shift (mod 240)
            val d = ((o - shift) % 240 + 240) % 240
            assertTrue("shift=$shift o=$o", d <= 2 || d >= 238)
            var err = 0.0; for (i in 0 until fade) err = maxOf(err, abs(tail[i] - y[o + i]).toDouble())
            assertTrue("shift=$shift 误差 $err", err < 0.03)
        }
    }

    @Test fun silenceTailGoesToMiddle() {
        val s = Sola(search, fade)
        val y = sine(fade + search, 200.0, 0.0)
        assertEquals(search / 2, s.offset(FloatArray(fade), y))
        assertEquals(search / 2, s.offset(null, y))
        assertEquals(search / 2, s.offset(sine(fade, 200.0, 1.0), FloatArray(10)))   // y 太短
        assertEquals(search / 2, s.offset(sine(10, 200.0, 1.0), y))                  // 尾巴太短
        assertEquals(0, Sola(0, fade).offset(sine(fade, 200.0, 0.0), y))
    }

    @Test fun silentNewBlockStaysNearAnchor() {
        val s = Sola(search, fade)
        val o = s.offset(sine(fade, 200.0, 0.3), FloatArray(fade + search), 200f)
        assertTrue("o=$o", abs(o - search / 2) <= 2)
        for (i in 0 until 2) assertTrue(s.offset(sine(fade, 200.0, 0.3), FloatArray(fade + search), 200f) in 0..search)
    }

    @Test fun unvoicedSearchIsNarrow() {
        // 清音（seamF0 = 0）：只在锚点 ±2 ms（96 样本）里找；白噪声尾巴藏在 +300 样本处也不会跳过去
        val r = java.util.Random(3)
        val y = FloatArray(fade + search + 10) { r.nextFloat() - 0.5f }
        val tail = y.copyOfRange(search / 2 + 300, search / 2 + 300 + fade)
        val s = Sola(search, fade)
        val o = s.offset(tail, y, 0f)
        assertTrue("o=$o", abs(o - search / 2) <= 96)
        // 不知道 F0：±5 ms（240），仍够不着 300
        assertTrue(abs(Sola(search, fade).offset(tail, y, -1f) - search / 2) <= 240)
        // 浊音 65 Hz：±0.68·14.5 ms ≈ 473 样本，找得到
        assertEquals(search / 2 + 300, Sola(search, fade).offset(tail, y, 65f))
    }

    @Test fun streamWithOppositePhaseBlocksHasNoDip() {
        // 每块的波形相位都和上一块差半个周期（最坏情况）：普通交叉淡化在中点几乎抵消，SOLA 对齐后包络不掉
        val f = 180.0; val S = 14400; val xf = Sola.samples(50)
        val s = Sola(search, fade)
        var tail: FloatArray? = null
        var minPeakSola = 1f; var minPeakPlain = 1f
        var plainTail: FloatArray? = null
        val plainFade = Sola.fadeCurve(xf)
        for (k in 0 until 6) {
            val phase = if (k % 2 == 0) 0.0 else PI
            val y = sine(S + xf, f, phase + 2 * PI * f * k * S / sr)
            val (out, nt) = s.splice(tail, y, S, f.toFloat())
            if (k > 0) minPeakSola = minOf(minPeakSola, windowPeakMin(out, 0, fade))
            tail = nt
            val plain = FloatArray(S) { i -> if (i < xf) (plainTail?.get(i) ?: 0f) * (1f - plainFade[i]) + y[i] * plainFade[i] else y[i] }
            if (k > 0) minPeakPlain = minOf(minPeakPlain, windowPeakMin(plain, 0, xf))
            plainTail = y.copyOfRange(S, S + xf)
        }
        assertTrue("普通交叉淡化应抵消 $minPeakPlain", minPeakPlain < 0.1f)
        assertTrue("SOLA 包络 $minPeakSola", minPeakSola > 0.45f)
    }

    @Test fun seamF0Helper() {
        assertEquals(-1f, Sola.seamF0(FloatArray(5), 7, 3), 0f)
        assertEquals(0f, Sola.seamF0(FloatArray(5), 1, 3), 0f)
        assertEquals(150f, Sola.seamF0(floatArrayOf(0f, 100f, 200f, 0f, 900f), 0, 4), 1e-4f)
        assertEquals(1440, Sola.samples(30))
        val c = Sola.fadeCurve(4); assertTrue(c[0] > 0f && c[3] < 1f && c[1] < c[2])
    }

    /** 每 240 样本（一个周期多）的峰值里最小的 */
    private fun windowPeakMin(x: FloatArray, from: Int, to: Int): Float {
        var m = 1f; var i = from
        while (i + 270 <= to) { var p = 0f; for (j in i until i + 270) p = maxOf(p, abs(x[j])); m = minOf(m, p); i += 270 }
        return m
    }
}
