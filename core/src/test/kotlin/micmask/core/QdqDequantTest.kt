package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 老音色补生成 fp32（feat/file-vc）：QDQ = 模板字节 + 追加的 initializer，按配方解回 fp32，
 * 结果与 PthImport.build 的量化公式一致；fp32 文件 = fp32 模板 + 全部 fp32 权重。
 */
class QdqDequantTest {

    private val plan = PthImport.parsePlan(
        "R\tw1\tsrc.w1\tplain\t3,2\n" +
        "R\tb1\tsrc.b1\tplain\t3\n" +
        "R\temb\tsrc.emb\tplain\t2,2\n" +
        "W\tw1\t0\n" +
        "B\tb1\tact0\tw1\n" +
        "F\temb\n" +
        "A\tact0\n")

    private fun i32(a: IntArray) = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asIntBuffer().put(a) }.array()

    private fun tmp(prefix: String) = File.createTempFile(prefix, ".onnx").also { it.deleteOnExit() }

    @Test fun dequantizeMatchesQuantizationFormula() {
        val tplQ = ByteArray(1500) { (it * 7 + 1).toByte() }
        val tplF = ByteArray(900) { (it * 3 + 5).toByte() }
        val w1 = floatArrayOf(0.5f, -0.25f, 1.0f, 0.75f, -2f, 0.1f)          // 3 通道（axis 0）× 2
        val sc = FloatArray(3) { c -> maxOf(Math.abs(w1[c * 2]), Math.abs(w1[c * 2 + 1])) * 2f / 254f }
        val q = ByteArray(6) { k -> Math.rint((w1[k] / sc[k / 2]).toDouble()).toInt().toByte() }
        val actScale = 0.02f
        val b1 = floatArrayOf(0.3f, -0.1f, 0.05f)
        val bs = FloatArray(3) { actScale * sc[it] }
        val bq = IntArray(3) { Math.rint((b1[it] / bs[it]).toDouble()).toInt() }
        val emb = floatArrayOf(1f, 2f, 3f, 4f)

        val qdq = tmp("qdq")
        qdq.outputStream().use { o ->
            o.write(tplQ)
            o.write(PthImport.initMsg("act0_scale", PthImport.FLOAT, LongArray(0), PthImport.f32(floatArrayOf(actScale))))
            o.write(PthImport.initMsg("emb", PthImport.FLOAT, longArrayOf(2, 2), PthImport.f32(emb)))
            o.write(PthImport.initMsg("w1_quantized", PthImport.INT8, longArrayOf(3, 2), q))
            o.write(PthImport.initMsg("w1_scale", PthImport.FLOAT, longArrayOf(3), PthImport.f32(sc)))
            o.write(PthImport.initMsg("w1_zero_point", PthImport.INT8, longArrayOf(3), ByteArray(3)))
            o.write(PthImport.initMsg("b1_quantized", PthImport.INT32, longArrayOf(3), i32(bq)))
            o.write(PthImport.initMsg("b1_quantized_scale", PthImport.FLOAT, longArrayOf(3), PthImport.f32(bs)))
        }
        val tq = tmp("tplq").also { it.writeBytes(tplQ) }
        val tf = tmp("tplf").also { it.writeBytes(tplF) }
        assertTrue(QdqDequant.startsWith(qdq, tplQ))
        assertFalse(QdqDequant.startsWith(qdq, tplF))
        assertFalse(QdqDequant.startsWith(tq, tplQ))     // 只有模板、没有追加部分的不算

        val idx = QdqDequant.index(qdq, tplQ.size.toLong())
        assertEquals(7, idx.size)
        assertArrayEquals(longArrayOf(3, 2), idx.getValue("w1_quantized").dims)
        QdqDequant.Weights(qdq, idx, plan).use { w ->
            val dw = w["w1"]
            for (k in 0 until 6) { assertEquals(q[k] * sc[k / 2], dw[k], 1e-7f); assertEquals(w1[k], dw[k], sc[k / 2] / 2 + 1e-6f) }
            val db = w["b1"]
            for (i in 0 until 3) assertEquals(b1[i], db[i], bs[i] / 2 + 1e-7f)
            assertArrayEquals(emb, w["emb"], 0f)
            assertEquals(24L, w.bytes("w1"))
        }

        // fp32 文件：开头是 fp32 模板，后面三个 fp32 initializer
        val out = tmp("f32")
        QdqDequant.toF32(qdq, tq, tf, plan, out)
        assertTrue(QdqDequant.startsWith(out, tplF))
        val oi = QdqDequant.index(out, tplF.size.toLong())
        assertEquals(setOf("w1", "b1", "emb"), oi.keys)
        assertTrue(oi.values.all { it.dt == PthImport.FLOAT })
        QdqDequant.Weights(out, oi, PthImport.parsePlan("R\tw1\tx\tplain\t3,2\nR\tb1\tx\tplain\t3\nR\temb\tx\tplain\t2,2\nF\tw1\nF\tb1\nF\temb\n")).use { w ->
            for (k in 0 until 6) assertEquals(q[k] * sc[k / 2], w["w1"][k], 1e-7f)
            assertArrayEquals(emb, w["emb"], 0f)
        }
    }

    @Test fun writeF32WithoutActsHasNoExtraOutputs() {
        val tpl = ByteArray(100) { it.toByte() }
        val tf = tmp("tpl").also { it.writeBytes(tpl) }
        val p = PthImport.parsePlan("R\tx\ts\tplain\t2\nF\tx\nA\tact\n")
        val w = PthImport.MemWeights(mapOf("x" to floatArrayOf(1f, 2f)))
        val a = tmp("acts0"); val b = tmp("acts1")
        PthImport.writeF32(p, w, tf, a, withActs = false)
        PthImport.writeF32(p, w, tf, b, withActs = true)
        assertTrue(b.length() > a.length())
        assertEquals(setOf("x"), QdqDequant.index(a, tpl.size.toLong()).keys)
    }
}
