package micmask.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransientIndexTest {
    @get:Rule val temp = TemporaryFolder()
    private val sr = 16000

    private fun vowel(x: FloatArray, from: Int, to: Int, amp: Float) {
        for (i in from until to) { val t = i.toDouble() / sr; var v = 0.0; for (h in 1..6) v += sin(2 * PI * 180 * h * t) / h; x[i] += (amp * v / 2).toFloat() }
    }
    private fun noise(x: FloatArray, from: Int, to: Int, amp: Float, seed: Long) {
        val r = java.util.Random(seed); for (i in from until to) x[i] += amp * (r.nextFloat() * 2f - 1f)
    }
    private fun maxIn(w: FloatArray, from: Int, to: Int) = (from until to).maxOf { w[it] }

    @Test fun silenceAndSteadyVowelGiveZero() {
        assertTrue(TransientIndex.frameWeights(FloatArray(16320)).all { it == 0f })
        val x = FloatArray(16320); vowel(x, 0, 16320, 0.3f)
        val w = TransientIndex.frameWeights(x)
        assertTrue("稳定元音 ${maxIn(w, 5, w.size)}", maxIn(w, 5, w.size) < 0.1f)
    }

    @Test fun fricativeBetweenVowelsIsMarked() {
        val x = FloatArray(16320)
        vowel(x, 0, 8000, 0.3f); noise(x, 8000, 9600, 0.05f, 1); vowel(x, 9600, 16320, 0.3f)   // 「元音-s-元音」
        val w = TransientIndex.frameWeights(x)
        assertTrue("擦音中段 ${maxIn(w, 52, 58)}", maxIn(w, 52, 58) > 0.8f)
        assertTrue("前面的元音 ${maxIn(w, 20, 45)}", maxIn(w, 20, 45) < 0.1f)
    }

    @Test fun steadyHissFloorIsSubtracted() {
        val x = FloatArray(16320); noise(x, 0, 16320, 0.02f, 2)                 // 持续 1 s 的嘶声底噪
        val w = TransientIndex.frameWeights(x)
        // 白噪声 brightness 逐帧抖动：扣底留了 0.2 余量，250 ms 之后应完全为 0
        assertTrue("底噪（250 ms 之后）${maxIn(w, 30, w.size)}", maxIn(w, 30, w.size) < 0.05f)
    }

    @Test fun vowelOnsetAfterSilenceIsMarked() {
        val x = FloatArray(16320); vowel(x, 8000, 16320, 0.3f)
        val w = TransientIndex.frameWeights(x)
        assertTrue("起音 ${maxIn(w, 49, 52)}", maxIn(w, 49, 52) > 0.9f)
        assertTrue("起音 60 ms 后 ${maxIn(w, 57, 70)}", maxIn(w, 57, 70) < 0.1f)
    }

    @Test fun hubertRowsCoverTheirReceptiveField() {
        val x = FloatArray(16320); vowel(x, 0, 8000, 0.3f); noise(x, 8000, 9600, 0.05f, 3); vowel(x, 9600, 16320, 0.3f)
        val rows = (16320 - 400) / 320 + 1
        val w = TransientIndex.hubertRowWeights(x, rows)
        assertEquals(50, w.size)
        assertTrue(w[27] > 0.8f)                                             // 样本 8640..9040，擦音里
        assertTrue(w[15] < 0.1f)
        assertTrue(TransientIndex.hubertRowWeights(FloatArray(100), 3).all { it == 0f })   // 不足一帧
    }

    @Test fun ratesScaleWithDepth() {
        val r = TransientIndex.rates(floatArrayOf(0f, 0.5f, 1f, 2f), 0.8f)
        assertArrayEquals(floatArrayOf(0.8f, 0.5f, 0.2f, 0.2f), r, 1e-6f)
        assertArrayEquals(floatArrayOf(0.8f, 0.8f), TransientIndex.rates(floatArrayOf(0f, 1f), 0.8f, 0f), 0f)
    }

    @Test fun perFrameMixEqualsScalarMixWhenRatesAreEqualAndBlendsOtherwise() {
        val ix = indexOf(1f, 2f, 10f)
        val feats = Array(4) { floatArrayOf(it.toFloat()) }
        val a = ix.mix(feats, 0.6f)
        val b = ix.mix(feats, FloatArray(4) { 0.6f })
        for (i in 0 until 4) assertArrayEquals(a[i], b[i], 0f)
        val c = ix.mix(feats, floatArrayOf(0f, 1f, 0.6f, 0f))
        assertArrayEquals(feats[0], c[0], 0f)                                 // 比例 0 = 原特征
        assertArrayEquals(ix.mix(arrayOf(feats[1]), 1f)[0], c[1], 0f)
        assertArrayEquals(a[2], c[2], 0f)
    }

    private fun indexOf(vararg values: Float): FaissIvfIndex {
        val bytes = ByteBuffer.allocate(32 + 8 * values.size).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("ATRIIDX1".toByteArray()).putInt(1).putInt(1).putInt(values.size)
        bytes.putInt(0).putInt(values.size).putFloat(0f)
        values.indices.forEach { bytes.putInt(it) }
        values.forEach { bytes.putFloat(it) }
        val file = File(temp.root, "t.atriidx"); file.writeBytes(bytes.array())
        return FaissIvfIndex.load(file, 1)
    }
}
