package micmask.core

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectFricTest {
    private val sr = 16000

    private fun vowel(x: FloatArray, from: Int, to: Int, amp: Float) {
        for (i in from until to) { val t = i.toDouble() / sr; var v = 0.0; for (h in 1..6) v += sin(2 * PI * 180 * h * t) / h; x[i] += (amp * v / 2).toFloat() }
    }
    private fun noise(x: FloatArray, from: Int, to: Int, amp: Float, seed: Long) {
        val r = java.util.Random(seed); for (i in from until to) x[i] += amp * (r.nextFloat() * 2f - 1f)
    }

    private fun rnd(n: Int, seed: Long) = java.util.Random(seed).let { r -> FloatArray(n) { r.nextFloat() * 2f - 1f } }

    @Test fun fullWeightEqualsApplyFlat() {
        val ed = 8; val t = 12
        val phone = rnd(ed * t, 1); val raw = rnd(ed * t, 2)
        val f0 = FloatArray(t) { if (it % 3 == 0) 0f else 120f }
        val a = phone.copyOf(); val b = phone.copyOf()
        val na = Protect.applyFlat(a, raw, ed, t, f0, 0.33f)
        val nb = Protect.applyFlatWeighted(b, raw, ed, t, Protect.unvoicedWeights(f0, null), 0.33f)
        assertEquals(na, nb)
        assertArrayEquals(a, b, 0f)
    }

    @Test fun zeroWeightLeavesFrameAndHalfBlends() {
        val ed = 4; val t = 3
        val phone = FloatArray(ed * t) { 1f }; val raw = FloatArray(ed * t)
        val n = Protect.applyFlatWeighted(phone, raw, ed, t, floatArrayOf(0f, 0.5f, 1f), 0.2f)
        assertEquals(2, n)
        for (j in 0 until ed) {
            assertEquals(1f, phone[j], 0f)                       // u = 0：不动
            assertEquals(1f - 0.5f * 0.8f, phone[ed + j], 1e-6f)  // u = 0.5：w = 1 − 0.5·(1 − 0.2) = 0.6
            assertEquals(0.2f, phone[2 * ed + j], 1e-6f)          // u = 1：w = protect
        }
    }

    @Test fun unvoicedWeightIsMaxOfVoicingAndFricative() {
        val u = Protect.unvoicedWeights(floatArrayOf(0f, 100f, 100f, 0f), floatArrayOf(0.2f, 0.7f, 1.5f))
        assertArrayEquals(floatArrayOf(1f, 0.7f, 1f, 1f), u, 0f)
    }

    @Test fun voicedFricativeGetsProtected() {
        // 「元音-浊擦音（元音 + 噪声）-元音」：f0 全程 > 0，但擦音段应得到较高清音权重，元音段为 0
        val x = FloatArray(16320)
        vowel(x, 0, 16320, 0.05f); noise(x, 8000, 9600, 0.08f, 5)
        val t = 100
        val fw = Protect.fricativeWeights(x, t)
        assertEquals(t, fw.size)
        assertTrue("擦音段 ${(51..57).maxOf { fw[it] }}", (51..57).maxOf { fw[it] } > 0.6f)
        assertTrue("元音段 ${(20..45).maxOf { fw[it] }}", (20..45).maxOf { fw[it] } < 0.1f)
        val u = Protect.unvoicedWeights(FloatArray(t) { 150f }, fw)
        assertTrue(u[54] > 0.6f && u[30] < 0.1f)
    }

    @Test fun frameAlignmentAndShortInput() {
        // 一阶差分很亮的单个 10 ms 帧（第 j = 60 帧）：实时 phone 第 i 帧对应边界 160·(i+1)，峰在 i = 59、60
        val x = FloatArray(16320); noise(x, 60 * 160, 61 * 160, 0.1f, 9)
        val live = Protect.fricativeWeights(x, 100)
        val file = Protect.fricativeWeights(x, 100, first = 0)
        for (i in 0 until 99) assertEquals(live[i], file[i + 1], 0f)
        assertTrue(live.withIndex().maxBy { it.value }.index in 58..61)
        assertArrayEquals(FloatArray(5), Protect.fricativeWeights(FloatArray(100), 5), 0f)
        assertArrayEquals(FloatArray(5), Protect.fricativeWeights(FloatArray(16320), 5), 0f)
    }

    @Test fun frameWeightsUnchangedByRefactor() {
        // frameWeights = max(fricativeWeights, 起音)：擦音强度不会超过总权重
        val x = FloatArray(16320); vowel(x, 4000, 16320, 0.3f); noise(x, 8000, 9600, 0.05f, 1)
        val all = TransientIndex.frameWeights(x); val fr = TransientIndex.fricativeWeights(x)
        assertEquals(all.size, fr.size)
        for (i in all.indices) assertTrue(fr[i] <= all[i])
    }
}
