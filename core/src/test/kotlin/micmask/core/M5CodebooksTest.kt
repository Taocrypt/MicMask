package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 天玑 M5 codec 的 CPU 侧码本查表（[M5Codebooks]）与 numpy 参照一致。夹具 m5_codebooks_fixture.json 由 tools/m5mtk_fixture.py 生成：
 *  - 小表（16×8×4，fp16 位）+ 码 [16,4] → q_first / q_rest（[t][c]，fp32 依次累加 1..15 本）——应逐位相同；
 *  - 真表（m5_codebooks_16x2048x256.f16）上 zh_long 第 20–23 帧的码对原图 front.onnx（fp32 表）的输出——相对误差 < 1e-3
 *    （只在 M5MTK_DIR 指向含真表的目录时跑，如 /workspace/work/mtknpu/m5）。
 */
class M5CodebooksTest {
    @Suppress("UNCHECKED_CAST")
    private val fx = MiniJson.parse(javaClass.getResource("/m5_codebooks_fixture.json")!!.readText()) as Map<String, Any?>
    private fun ints(k: String) = (fx[k] as List<Number>).map { it.toInt() }.toIntArray()
    private fun floats(k: String) = (fx[k] as List<Number>).map { it.toFloat() }.toFloatArray()

    /** 码 [16,4]（本优先）→ 帧优先 */
    private fun frameMajor(c: IntArray, books: Int = 16, frames: Int = 4) = IntArray(books * frames) { i -> c[(i % books) * frames + i / books] }

    @Test fun smallTableMatchesNumpyBitExact() {
        val bits = ints("small_table_f16_bits").map { it.toShort() }.toShortArray()
        val v = (fx["vocab"] as Number).toInt(); val d = (fx["dim"] as Number).toInt()
        val cb = M5Codebooks(bits, 16, v, d)
        val qf = FloatArray(4 * d); val qr = FloatArray(4 * d)
        cb.lookup(frameMajor(ints("small_codes")), 0, 4, 4, qf, qr)
        assertTrue(qf.contentEquals(floats("small_q_first")))
        assertTrue(qr.contentEquals(floats("small_q_rest")))
    }

    @Test fun partialLastChunkUsesCodeZero() {
        val bits = ints("small_table_f16_bits").map { it.toShort() }.toShortArray()
        val cb = M5Codebooks(bits, 16, 8, 4)
        val codes = frameMajor(ints("small_codes"))
        val qf = FloatArray(16); val qr = FloatArray(16)
        cb.lookup(codes, 0, 2, 4, qf, qr)
        val z = IntArray(64).also { System.arraycopy(codes, 0, it, 0, 32) }
        val qf2 = FloatArray(16); val qr2 = FloatArray(16)
        cb.lookup(z, 0, 4, 4, qf2, qr2)
        assertTrue(qf.contentEquals(qf2)); assertTrue(qr.contentEquals(qr2))
    }

    @Test fun halfToFloat() {
        assertEquals(1f, M5Codebooks.halfToFloat(0x3c00), 0f)
        assertEquals(-2f, M5Codebooks.halfToFloat(0xc000), 0f)
        assertEquals(65504f, M5Codebooks.halfToFloat(0x7bff), 0f)
        assertEquals(5.9604645e-8f, M5Codebooks.halfToFloat(0x0001), 0f)
        assertEquals(6.1035156e-5f, M5Codebooks.halfToFloat(0x0400), 0f)
        assertTrue(M5Codebooks.halfToFloat(0x7c00).isInfinite())
        assertTrue(M5Codebooks.halfToFloat(0x7e00).isNaN())
    }

    @Test fun realTableMatchesFrontOnnx() {
        val dir = System.getenv("M5MTK_DIR")
        assumeTrue("M5MTK_DIR 未设置", dir != null)
        val f = File(dir, "m5_codebooks_16x2048x256.f16"); assumeTrue(f.isFile)
        val cb = M5Codebooks.load(f)
        val qf = FloatArray(1024); val qr = FloatArray(1024)
        cb.lookup(frameMajor(ints("real_codes")), 0, 4, 4, qf, qr)
        fun rel(a: FloatArray, b: FloatArray): Double { var m = 0.0; var e = 0.0; for (i in a.indices) { m = maxOf(m, Math.abs(b[i].toDouble())); e = maxOf(e, Math.abs((a[i] - b[i]).toDouble())) }; return e / m }
        assertTrue(rel(qf, floats("real_q_first")) < 1e-3)
        assertTrue(rel(qr, floats("real_q_rest")) < 1e-3)
    }
}
