package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneUpsampleTest {
    /** MicMask 19774ec 的 packHubertPhone 原样（最近邻），用来确认默认模式逐位不变 */
    private fun oldPack(flat: FloatArray, channels: Int, frames: Int, width: Int, retrieved: Array<FloatArray>? = null): FloatArray {
        val rows = flat.size / channels
        val phone = FloatArray(frames * width)
        val start = maxOf(0, 2 * rows - frames)
        for (i in 0 until frames) {
            val row = minOf((start + i) / 2, rows - 1)
            if (retrieved == null) System.arraycopy(flat, row * channels, phone, i * width, minOf(channels, width))
            else { val m = retrieved[row]; System.arraycopy(m, 0, phone, i * width, minOf(m.size, width)) }
        }
        return phone
    }

    private fun rnd(n: Int, seed: Long) = java.util.Random(seed).let { r -> FloatArray(n) { r.nextFloat() * 2f - 1f } }

    @Test fun nearestModeIsBitIdenticalToOldPack() {
        for ((rows, ch, frames, width) in listOf(listOf(50, 768, 100, 768), listOf(50, 256, 100, 768), listOf(3, 4, 10, 2), listOf(51, 8, 100, 8))) {
            val flat = rnd(rows * ch, rows.toLong())
            assertArrayEquals(oldPack(flat, ch, frames, width), PhoneUpsample.pack(flat, ch, frames, width), 0f)
            val ret = Array(rows) { rnd(ch, it + 100L) }
            assertArrayEquals(oldPack(flat, ch, frames, width, ret), PhoneUpsample.pack(flat, ch, frames, width, ret), 0f)
        }
    }

    @Test fun linearMatchesTorchInterpolate() {
        // torch.nn.functional.interpolate(x[None, :, None].T, scale_factor=2, mode="linear", align_corners=False)
        // 对 [0, 4, 8, 4] 的结果：[0, 1, 3, 5, 7, 7, 5, 4]
        val x = arrayOf(floatArrayOf(0f), floatArrayOf(4f), floatArrayOf(8f), floatArrayOf(4f))
        val y = PhoneUpsample.linearUp2(x).map { it[0] }.toFloatArray()
        assertArrayEquals(floatArrayOf(0f, 1f, 3f, 5f, 7f, 7f, 5f, 4f), y, 1e-6f)
    }

    @Test fun linearPackTakesTrailingFramesAndPads() {
        val flat = floatArrayOf(0f, 10f, 4f, 20f, 8f, 30f, 4f, 40f)        // 4 行 × 2 维
        val p = PhoneUpsample.pack(flat, 2, 6, 3, linear = true)           // 取 8 帧里的最后 6 帧，补到 3 维
        val ch0 = FloatArray(6) { p[it * 3] }; val ch1 = FloatArray(6) { p[it * 3 + 1] }
        assertArrayEquals(floatArrayOf(3f, 5f, 7f, 7f, 5f, 4f), ch0, 1e-6f)
        assertArrayEquals(floatArrayOf(17.5f, 22.5f, 27.5f, 32.5f, 37.5f, 40f), ch1, 1e-5f)
        for (i in 0 until 6) assertEquals(0f, p[i * 3 + 2])
        // frames 多于 2·rows：从第 0 帧起，超出的尾帧按最后一行（与最近邻模式同样的对齐）
        val q = PhoneUpsample.pack(flat, 2, 10, 2, linear = true)
        assertEquals(10 * 2, q.size)
        assertEquals(0f, q[0]); assertEquals(4f, q[(10 - 1) * 2], 1e-6f)
    }

    @Test fun linearUsesRetrievedRows() {
        val flat = FloatArray(3 * 2)
        val ret = arrayOf(floatArrayOf(0f, 0f), floatArrayOf(4f, 4f), floatArrayOf(8f, 8f))
        val p = PhoneUpsample.pack(flat, 2, 6, 2, ret, linear = true)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 1f, 3f, 3f, 5f, 5f, 7f, 7f, 8f, 8f), p, 1e-6f)
    }

    @Test fun constantFeaturesStayConstant() {
        val flat = FloatArray(50 * 4) { 0.3f }
        val p = PhoneUpsample.pack(flat, 4, 100, 4, linear = true)
        assertArrayEquals(FloatArray(400) { 0.3f }, p, 1e-6f)
        assertEquals(0, PhoneUpsample.linearUp2(emptyArray()).size)
    }
}
