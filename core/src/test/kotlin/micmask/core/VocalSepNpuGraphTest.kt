package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.FloatBuffer

/** test7：NPU 图变体（[VocalSepNpuGraph]）：每种 GELU 写法改写后用 ORT CPU 跑，和精确 GELU（Erf）比 */
class VocalSepNpuGraphTest {
    private class W {
        val o = ByteArrayOutputStream()
        fun varint(v0: Long) { var v = v0; while (true) { if (v and 0x7fL.inv() == 0L) { o.write(v.toInt()); return }; o.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 } }
        fun tag(n: Int, w: Int) = varint(((n shl 3) or w).toLong())
        fun bytes(n: Int, b: ByteArray) { tag(n, 2); varint(b.size.toLong()); o.write(b) }
        fun str(n: Int, s: String) = bytes(n, s.toByteArray())
        fun int(n: Int, v: Long) { tag(n, 0); varint(v) }
        fun done(): ByteArray = o.toByteArray()
    }
    private fun node(name: String, op: String, ins: List<String>, outs: List<String>) = W().apply {
        ins.forEach { str(1, it) }; outs.forEach { str(2, it) }; str(3, name); str(4, op) }.done()
    private fun vi(name: String, n: Long) = W().apply {
        str(1, name)
        bytes(2, W().apply { bytes(1, W().apply { int(1, 1); bytes(2, W().apply { bytes(1, W().apply { int(1, 1) }.done()); bytes(1, W().apply { int(1, n) }.done()) }.done()) }.done()) }.done())
    }.done()
    private fun scalar(name: String, v: Float) = W().apply {
        int(2, 1); str(8, name); val b = java.lang.Float.floatToRawIntBits(v); bytes(9, ByteArray(4) { (b ushr (8 * it)).toByte() }) }.done()

    private val N = 8001L
    /** x → /mask/act GELU（导出模式 2）→ /mask/fc Mul(·, 1) → y；再接一个 /enc1 区域的 GELU 看区域过滤 */
    private fun tiny(): ByteArray {
        val g = W()
        g.bytes(1, node("/mask/act/Div", "Div", listOf("x", "sq2"), listOf("d")))
        g.bytes(1, node("/mask/act/Erf", "Erf", listOf("d"), listOf("e")))
        g.bytes(1, node("/mask/act/Add", "Add", listOf("e", "one"), listOf("a")))
        g.bytes(1, node("/mask/act/Mul", "Mul", listOf("x", "a"), listOf("m")))
        g.bytes(1, node("/mask/act/Mul_1", "Mul", listOf("m", "half"), listOf("y")))
        g.bytes(1, node("/enc1/act/Div", "Div", listOf("x", "sq2"), listOf("d2")))
        g.bytes(1, node("/enc1/act/Erf", "Erf", listOf("d2"), listOf("e2")))
        g.bytes(1, node("/enc1/act/Add", "Add", listOf("e2", "one"), listOf("a2")))
        g.bytes(1, node("/enc1/act/Mul", "Mul", listOf("x", "a2"), listOf("m2")))
        g.bytes(1, node("/enc1/act/Mul_1", "Mul", listOf("m2", "half"), listOf("y2")))
        g.str(2, "t"); g.bytes(5, scalar("sq2", 1.4142135f)); g.bytes(5, scalar("one", 1f)); g.bytes(5, scalar("half", 0.5f))
        g.bytes(11, vi("x", N)); g.bytes(12, vi("y", N)); g.bytes(12, vi("y2", N))
        return W().apply { int(1, 8); bytes(7, g.done()); bytes(8, W().apply { str(1, ""); int(2, 17) }.done()) }.done()
    }

    private fun run(model: ByteArray, x: FloatArray): Pair<FloatArray, FloatArray> {
        val env = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { so ->
            so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            env.createSession(model, so).use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, N)).use { t ->
                    s.run(mapOf("x" to t)).use { r ->
                        fun get(n: String): FloatArray { val fb = (r.get(n).get() as OnnxTensor).floatBuffer; return FloatArray(fb.remaining()).also { fb.get(it) } }
                        return get("y") to get("y2")
                    }
                }
            }
        }
    }

    @Test fun variantsMatchGelu() {
        val src = tiny()
        val m = OnnxSub.parse(src)
        val gs = VocalSepNpuGraph.gelus(m)
        assertEquals(2, gs.size); assertEquals(listOf("mask", "enc"), gs.map { it.region })
        val x = FloatArray(N.toInt()) { -20f + 40f * it / (N - 1) }
        val (ref, ref2) = run(src, x)
        // 最大允许绝对误差：fp32 下各写法自身的近似误差（沙箱 fnerr.py：SIG5 2.6e-5、tanh 4.7e-4、A&S 2.1e-7、1.702 2.0e-2）
        val tol = mapOf(VocalSepNpuGraph.Gelu.SIG5 to 4e-5, VocalSepNpuGraph.Gelu.SIGTANH to 6e-4, VocalSepNpuGraph.Gelu.TANH to 6e-4,
            VocalSepNpuGraph.Gelu.SIG1702 to 2.5e-2, VocalSepNpuGraph.Gelu.AS_SPLIT to 3e-6, VocalSepNpuGraph.Gelu.AS_SIGN to 3e-6, VocalSepNpuGraph.Gelu.BRK to 3e-6)
        for ((k, t) in tol) {
            val r = VocalSepNpuGraph.apply(m, VocalSepNpuGraph.Variant(k))
            assertEquals(2, r.count)
            val names = r.model.nodes.map { it.op }
            if (k != VocalSepNpuGraph.Gelu.BRK) assertTrue("$k 不应再有 Erf", "Erf" !in names)
            val b = OnnxSub.build(r.model, r.model.nodes.indices.toList(), OnnxSub.graphInputs(r.model), r.model.outputs, null)
            val (y, y2) = run(b, x)
            var e = 0.0; for (i in x.indices) e = maxOf(e, kotlin.math.abs((y[i] - ref[i]).toDouble()), kotlin.math.abs((y2[i] - ref2[i]).toDouble()))
            println("$k：节点 ${r.model.nodes.size}（+${r.added}），最大绝对误差 %.3e".format(e))
            assertTrue("$k 误差 $e > $t", e <= t)
            assertTrue(y.all { it.isFinite() })
            // 改写后的图里不再有 gelu_fusion 能匹配的模式（Div→Erf→Add）
            assertEquals(0, VocalSepNpuGraph.gelus(r.model).size)
        }
        // 只改 mask 区域：enc1 的 GELU 原样保留
        val only = VocalSepNpuGraph.apply(m, VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.SIG5, setOf("mask")))
        assertEquals(1, only.count); assertEquals(listOf("enc"), VocalSepNpuGraph.gelus(only.model).map { it.region })
        assertEquals("s5-mask", only.model.let { VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.SIG5, setOf("mask")).tag })
        assertEquals(m, VocalSepNpuGraph.apply(m, VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.NATIVE)).model)
        // test8 混合变体：mask 用 as、enc 用 tanh；两处都改，误差按较粗的 tanh
        val mix = VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.AS_SPLIT, setOf("mask"), VocalSepNpuGraph.Gelu.TANH)
        assertEquals("as-mask+t", mix.tag)
        assertEquals("as-mask", VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.AS_SPLIT, setOf("mask")).tag)
        val rm = VocalSepNpuGraph.apply(m, mix)
        assertEquals(2, rm.count); assertEquals(0, VocalSepNpuGraph.gelus(rm.model).size)
        val ops = rm.model.nodes.map { it.op }
        assertTrue("Relu" in ops && "Tanh" in ops && "Erf" !in ops)
        val (y, y2) = run(OnnxSub.build(rm.model, rm.model.nodes.indices.toList(), OnnxSub.graphInputs(rm.model), rm.model.outputs, null), x)
        var e1 = 0.0; var e2 = 0.0
        for (i in x.indices) { e1 = maxOf(e1, kotlin.math.abs((y[i] - ref[i]).toDouble())); e2 = maxOf(e2, kotlin.math.abs((y2[i] - ref2[i]).toDouble())) }
        assertTrue("mask(as) $e1", e1 <= 3e-6); assertTrue("enc(tanh) $e2", e2 <= 6e-4)
        // 节点名 / 输出名不重复
        val outs = rm.model.nodes.flatMap { it.outputs }; assertEquals(outs.size, outs.toSet().size)
        // rest 只在指定了 only 时有意义；全原生
        assertTrue(VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.NATIVE, setOf("mask")).isNative)
        assertEquals(VocalSepNpuGraph.Gelu.SIG5, VocalSepNpuGraph.DEFAULT.gelu); assertEquals("s5-mask", VocalSepNpuGraph.DEFAULT.tag)
        assertEquals("as-mask", VocalSepNpuGraph.FALLBACK.tag)
        assertEquals("s5-mask_g161", VocalSepNpuGraph.QNN_PRIMARY.tag); assertEquals("16=1", VocalSepNpuGraph.QNN_PRIMARY.cfg)
        assertEquals("as-mask", VocalSepNpuGraph.QNN_FALLBACK.tag); assertEquals(null, VocalSepNpuGraph.QNN_FALLBACK.cfg)
        assertEquals("", VocalSepNpuGraph.cfgTag(null)); assertEquals("_g150-161", VocalSepNpuGraph.cfgTag("15=0, 16=1"))
        assertEquals("as", VocalSepNpuGraph.MTK_DEFAULT.tag)
        assertEquals(listOf("n", "as-mask", "as", "t"), VocalSepNpuGraph.DIAG.map { it.tag })
    }

    @Test fun complexMul() {
        val q = 3; val mask = FloatArray(4 * q) { 0.1f * (it + 1) }; val spec = FloatArray(4 * q) { 1f - 0.2f * it }
        val o = VocalSepNpuGraph.complexMul(mask, spec)
        for (i in 0 until 2 * q) {
            assertEquals(mask[i] * spec[i] - mask[i + 2 * q] * spec[i + 2 * q], o[i], 0f)
            assertEquals(mask[i] * spec[i + 2 * q] + mask[i + 2 * q] * spec[i], o[i + 2 * q], 0f)
        }
    }

    /** 真实折叠图（MICMASK_FOLDED）：各变体写到 MICMASK_SUB_OUT（外部数据引用保留，和 folded.onnx.data 同目录），沙箱用 Python ORT 对照。默认跳过 */
    @Test fun realFolded() {
        val p = System.getenv("MICMASK_FOLDED") ?: return
        val m = OnnxSub.parse(File(p).readBytes())
        val gs = VocalSepNpuGraph.gelus(m)
        println("GELU ${gs.size} 处：" + gs.groupingBy { it.region }.eachCount())
        assertEquals(24, gs.size); assertEquals(6, gs.count { it.region == "mask" })
        assertTrue(VocalSepNpuGraph.maskTensor(m)!!.startsWith("/mask/"))
        val out = System.getenv("MICMASK_SUB_OUT")?.let { File(it).apply { mkdirs() } } ?: return
        for (k in VocalSepNpuGraph.Gelu.values()) {
            val r = VocalSepNpuGraph.apply(m, VocalSepNpuGraph.Variant(k))
            File(out, "v_${k.tag}.onnx").writeBytes(OnnxSub.build(r.model, r.model.nodes.indices.toList(), OnnxSub.graphInputs(r.model), r.model.outputs, null))
            println("$k：${r.count} 处，节点 ${r.model.nodes.size}")
        }
    }
}
