package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DecDiagTest {
    private fun sig(n: Int, seed: Long = 1): FloatArray {
        val r = java.util.Random(seed)
        var p = 0.0
        return FloatArray(n) { i -> p += 0.03 + 0.02 * kotlin.math.sin(i / 900.0); (0.3 * kotlin.math.sin(p * 6.283) + 0.05 * r.nextGaussian()).toFloat() }
    }

    @Test fun identical() {
        val a = sig(20000); val c = DecDiag.compare(a, a.copyOf())
        assertTrue(c.snr > 100); assertEquals(0, c.lag); assertEquals("正常", c.kind)
    }

    @Test fun shift() {
        val a = sig(20000); val b = FloatArray(a.size) { i -> if (i >= 7) a[i - 7] else 0f }
        val c = DecDiag.compare(a, b)
        assertEquals(7, c.lag); assertTrue(c.snr < 10); assertTrue(c.alignedSnr > 30); assertTrue(c.kind, c.kind.startsWith("整体偏移"))
    }

    @Test fun gain() {
        val a = sig(20000); val b = FloatArray(a.size) { a[it] * 0.5f }
        val c = DecDiag.compare(a, b)
        assertEquals(0, c.lag); assertEquals(0.5, c.gain, 1e-6); assertTrue(c.alignedSnr > 60); assertTrue(c.kind, c.kind.startsWith("增益不对"))
    }

    @Test fun localGarbage() {
        val a = sig(20000); val rn = java.util.Random(9); val noise = FloatArray(20000) { (0.3 * rn.nextGaussian()).toFloat() }
        val b = FloatArray(a.size) { i -> if (i >= 15000) noise[i] else a[i] }
        val c = DecDiag.compare(a, b)
        assertTrue(c.segSnr[0] > 60); assertTrue(c.segSnr[7] < 5); assertTrue(c.kind, c.kind.startsWith("局部错乱"))
    }

    @Test fun uniformNoise() {
        val a = sig(20000); val r = java.util.Random(3)
        val b = FloatArray(a.size) { a[it] + (0.15 * r.nextGaussian()).toFloat() }
        val c = DecDiag.compare(a, b)
        assertEquals(0, c.lag); assertTrue(c.snr < 15); assertTrue(c.kind, c.kind.startsWith("整体噪声"))
        assertEquals(c.ref.rms, DecDiag.stats(a).rms, 1e-9)
    }
}

class SvcNpuWinTest {
    @Test fun npuWinKeepsLengthsBelow64k() {
        assertEquals(120, SvcSplit.npuWin(512))
        assertTrue(SvcSplit.npuWin(512) * 512 <= SvcSplit.NPU_MAX_LEN)
        assertEquals(SvcSplit.WIN, SvcSplit.npuWin(200))
        assertTrue(SvcDecChunks.count(1000, SvcSplit.npuWin(512), SvcSplit.CTX, SvcSplit.XF) > 0)
    }
}
