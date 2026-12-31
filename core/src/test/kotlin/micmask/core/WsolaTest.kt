package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class WsolaTest {
    private fun sine(sr: Int, hz: Double, sec: Double) = FloatArray((sr * sec).toInt()) { (0.5 * sin(2 * PI * hz * it / sr)).toFloat() }
    private fun crossings(x: FloatArray, from: Int, to: Int): Int { var c = 0; for (i in from + 1 until to) if ((x[i - 1] < 0) != (x[i] < 0)) c++; return c }

    @Test fun lengthAndPitch() {
        val sr = 24000
        val x = sine(sr, 220.0, 2.0)
        for (sp in listOf(0.5, 0.75, 1.25, 1.5, 2.0)) {
            val y = Wsola.stretch(x, sr, sp)
            val want = x.size / sp
            assertEquals("len @$sp", want, y.size.toDouble(), want * 0.01)
            // 中间一段的过零率（音高）不变
            val a = crossings(x, x.size / 4, x.size / 4 + sr / 4).toDouble()
            val b = crossings(y, y.size / 4, y.size / 4 + sr / 4).toDouble()
            assertEquals("pitch @$sp", a, b, a * 0.04)
            assertTrue(y.all { it.isFinite() && kotlin.math.abs(it) < 0.8f })
        }
    }

    @Test fun chunkingInvariant() {
        val sr = 32000
        val x = FloatArray(sr * 3) { (0.3 * sin(2 * PI * 180 * it / sr) + 0.2 * sin(2 * PI * 911 * it / sr * (1 + it / 3e5))).toFloat() }
        val whole = Wsola.stretch(x, sr, 1.3)
        val w = Wsola(sr, 1.3); val r = java.util.Random(7); var off = 0; var out = FloatArray(0)
        while (off < x.size) { val m = minOf(x.size - off, 50 + r.nextInt(4000)); out += w.process(x.copyOfRange(off, off + m)); off += m }
        out += w.flush()
        assertArrayEquals(whole, out, 0f)
    }

    @Test fun unityIsIdentity() {
        val x = sine(24000, 300.0, 0.5)
        assertTrue(Wsola.stretch(x, 24000, 1.0) === x)
    }
}
