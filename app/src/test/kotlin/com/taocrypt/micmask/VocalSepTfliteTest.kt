package com.taocrypt.micmask

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 人声分离天玑 .tflite 写法（[VocalSepTflite]）。
 *
 * 1. 布局纯函数：Transpose 只改 q、换布局的 perm、常量按布局转置、Reshape 推断；
 * 2. 小号合成 ONNX（这里现写 protobuf，外部数据放在旁边的 .data 文件，同真图的存法）：覆盖 Slice → Reshape → 分组 1×1 Conv、
 *    depthwise 3×3、Conv 2×2 stride 2、GELU 五节点链、LayerNorm（MatMul 1/K 求均值）、Gemm、注意力 MatMul + Softmax、
 *    ConvTranspose 2×2 stride 2、Concat；检查算子映射（GELU 认出、均值认出、没有 Erf、TRANSPOSE 数量）和写出的 FlatBuffer 能读回；
 * 3. 真图导出（MICMASK_VSEP_FOLDED = 沙箱里 ORT 折叠出的 folded.onnx，MICMASK_VSEP_OUT = 输出 .tflite，CI 跳过）：
 *    写出给沙箱 Python（ai-edge-litert CPU 解释器）对 ORT CPU 算 SNR（work/vsnpu/verify.py）。
 */
class VocalSepTfliteTest {

    @Test fun transposeOnlyRelabels() {
        // NCHW 存放，做 perm 0231（NCHW→NHWC）后，物理不动、q 应是 NHWC 的逆 = 原地
        val q = VocalSepTflite.afterTranspose(intArrayOf(0, 1, 2, 3), intArrayOf(0, 2, 3, 1))
        assertArrayEquals(intArrayOf(0, 3, 1, 2), q)
        // 已按 NHWC 存（q=0231）的张量做 0231 → 新逻辑就是物理原样
        assertArrayEquals(intArrayOf(0, 1, 2, 3), VocalSepTflite.afterTranspose(intArrayOf(0, 2, 3, 1), intArrayOf(0, 2, 3, 1)))
        // 换布局：q → t 的 perm 作用在物理形状上应得到目标物理形状
        val shape = intArrayOf(1, 64, 84, 256)
        val qq = intArrayOf(0, 2, 1, 3); val t = intArrayOf(0, 2, 3, 1)
        val p = VocalSepTflite.relayout(qq, t)
        assertArrayEquals(VocalSepTflite.permShape(shape, t), VocalSepTflite.permShape(VocalSepTflite.permShape(shape, qq), p))
    }

    @Test fun permutedConstMatchesNaive() {
        val s = intArrayOf(2, 3, 4); val p = intArrayOf(2, 0, 1)
        val src = FloatArray(24) { it.toFloat() }
        val got = ArrayList<Float>()
        VocalSepTflite.forPermuted(s, p, { src[it] }) { got += it }
        val os = VocalSepTflite.permShape(s, p)
        var k = 0
        for (a in 0 until os[0]) for (b in 0 until os[1]) for (c in 0 until os[2]) {
            val idx = IntArray(3); idx[p[0]] = a; idx[p[1]] = b; idx[p[2]] = c
            assertEquals(src[(idx[0] * 3 + idx[1]) * 4 + idx[2]], got[k++])
        }
        assertArrayEquals(intArrayOf(42, 128, 192), VocalSepTflite.reshapeTo(intArrayOf(5376, 192), longArrayOf(42, -1, 192)))
        assertArrayEquals(intArrayOf(1, 2, 3), VocalSepTflite.bcast(intArrayOf(1, 1, 3), intArrayOf(2, 1)))
    }

    // ------------------------------------------------------------ 迷你 ONNX 写出（protobuf）

    private class Pb {
        val o = ByteArrayOutputStream()
        fun v(x: Long) { var y = x; while (true) { if (y and 0x7f.inv().toLong() == 0L) { o.write(y.toInt()); return }; o.write(((y and 0x7f) or 0x80).toInt()); y = y ushr 7 } }
        fun tag(n: Int, w: Int) = v(((n shl 3) or w).toLong())
        fun int(n: Int, x: Long) { tag(n, 0); v(x) }
        fun bytes(n: Int, b: ByteArray) { tag(n, 2); v(b.size.toLong()); o.write(b) }
        fun str(n: Int, s: String) = bytes(n, s.toByteArray())
        fun msg(n: Int, f: Pb.() -> Unit) = bytes(n, Pb().apply(f).o.toByteArray())
        fun f32(n: Int, x: Float) { tag(n, 5); val b = java.lang.Float.floatToIntBits(x); for (i in 0 until 4) o.write((b ushr (8 * i)) and 0xff) }
    }

    private class Mini(val dir: File) {
        val nodes = Pb(); val inits = Pb(); val data = ByteArrayOutputStream()
        var k = 0
        val r = java.util.Random(7)
        fun nm(p: String) = "${p}_${++k}"
        fun w(p: String, dims: IntArray, sc: Double = 0.3, gen: ((Int) -> Float)? = null): String {
            val name = nm(p); val n = dims.fold(1) { a, b -> a * b }
            val off = data.size()
            val bb = ByteBuffer.allocate(4 * n).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) bb.putFloat(gen?.invoke(i) ?: (r.nextGaussian() * sc).toFloat())
            data.write(bb.array())
            inits.msg(5) {
                dims.forEach { int(1, it.toLong()) }; int(2, 1); str(8, name)
                msg(13) { str(1, "location"); str(2, "mini.onnx.data") }
                msg(13) { str(1, "offset"); str(2, off.toString()) }
                msg(13) { str(1, "length"); str(2, (4 * n).toString()) }
                int(14, 1)
            }
            return name
        }
        fun scalar(x: Float): String { val name = nm("s"); val bb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(x)
            inits.msg(5) { int(2, 1); str(8, name); bytes(9, bb.array()) }; return name }
        fun i64(xs: LongArray): String { val name = nm("i"); val bb = ByteBuffer.allocate(8 * xs.size).order(ByteOrder.LITTLE_ENDIAN); xs.forEach { bb.putLong(it) }
            inits.msg(5) { int(1, xs.size.toLong()); int(2, 7); str(8, name); bytes(9, bb.array()) }; return name }
        fun node(op: String, ins: List<String>, attrs: Pb.() -> Unit = {}): String { val y = nm(op.lowercase()); nodes.msg(1) { ins.forEach { str(1, it) }; str(2, y); str(4, op); attrs() }; return y }
        fun ints(p: Pb, name: String, xs: IntArray) = p.msg(5) { str(1, name); xs.forEach { int(8, it.toLong()) }; int(20, 7) }
        fun i1(p: Pb, name: String, x: Long) = p.msg(5) { str(1, name); int(3, x); int(20, 2) }
        fun gelu(x: String): String {
            val d = node("Div", listOf(x, scalar(1.4142135f))); val e = node("Erf", listOf(d)); val a = node("Add", listOf(e, scalar(1f)))
            val m = node("Mul", listOf(x, a)); return node("Mul", listOf(m, scalar(0.5f)))
        }
        fun save(input: String, inShape: IntArray, output: String, outShape: IntArray): File {
            File(dir, "mini.onnx.data").writeBytes(data.toByteArray())
            fun vi(p: Pb, num: Int, name: String, dims: IntArray) = p.msg(num) { str(1, name); msg(2) { msg(1) { int(1, 1); msg(2) { dims.forEach { d -> msg(1) { int(1, d.toLong()) } } } } } }
            val m = Pb().apply {
                int(1, 8)
                msg(7) { o.write(nodes.o.toByteArray()); str(2, "mini"); o.write(inits.o.toByteArray()); vi(this, 11, input, inShape); vi(this, 12, output, outShape) }
                msg(8) { str(1, ""); int(2, 17) }
            }
            return File(dir, "mini.onnx").also { it.writeBytes(m.o.toByteArray()) }
        }
    }

    /** 与真图同一套结构的小号版：输入 [1,4,64,16]（4 平面、64 bin、16 帧） */
    private fun mini(dir: File): File {
        val m = Mini(dir)
        val x = "spec"
        // 频带头：Slice bin 32..64 → Reshape/Transpose/Reshape → 分组 1×1（group 4）→ Reshape
        val sl = m.node("Slice", listOf(x, m.i64(longArrayOf(32)), m.i64(longArrayOf(64)), m.i64(longArrayOf(2)), m.i64(longArrayOf(1))))
        val r1 = m.node("Reshape", listOf(sl, m.i64(longArrayOf(1, 4, 4, 128))))
        val t1 = m.node("Transpose", listOf(r1)) { m.ints(this, "perm", intArrayOf(0, 2, 1, 3)) }
        val r2 = m.node("Reshape", listOf(t1, m.i64(longArrayOf(1, 128, 1, 16))))
        val g1 = m.node("Conv", listOf(r2, m.w("gw", intArrayOf(32, 32, 1, 1)), m.w("gb", intArrayOf(32), 0.05))) {
            m.ints(this, "kernel_shape", intArrayOf(1, 1)); m.i1(this, "group", 4)
        }
        val r3 = m.node("Reshape", listOf(g1, m.i64(longArrayOf(1, 4, 8, 16))))       // [1, 4 带, 8 通道, 16 帧]
        val t2 = m.node("Transpose", listOf(r3)) { m.ints(this, "perm", intArrayOf(0, 2, 1, 3)) } // [1, 8, 4, 16] = NCHW C=8 H=4 W=16
        // 卷积块：dw3×3 → 1×1 → GELU → 1×1 + 残差
        val dw = m.node("Conv", listOf(t2, m.w("dw", intArrayOf(8, 1, 3, 3)), m.w("db", intArrayOf(8), 0.05))) {
            m.ints(this, "kernel_shape", intArrayOf(3, 3)); m.ints(this, "pads", intArrayOf(1, 1, 1, 1)); m.i1(this, "group", 8)
        }
        val p1 = m.node("Conv", listOf(dw, m.w("p1", intArrayOf(24, 8, 1, 1)), m.w("p1b", intArrayOf(24), 0.05))) { m.ints(this, "kernel_shape", intArrayOf(1, 1)) }
        val p2 = m.node("Conv", listOf(m.gelu(p1), m.w("p2", intArrayOf(8, 24, 1, 1)), m.w("p2b", intArrayOf(8), 0.05))) { m.ints(this, "kernel_shape", intArrayOf(1, 1)) }
        val res = m.node("Add", listOf(p2, t2))
        // 下采样 2×2 stride 2 → [1,16,2,8]
        val dn = m.node("Conv", listOf(res, m.w("dn", intArrayOf(16, 8, 2, 2)), m.w("dnb", intArrayOf(16), 0.05))) {
            m.ints(this, "kernel_shape", intArrayOf(2, 2)); m.ints(this, "strides", intArrayOf(2, 2))
        }
        // Transformer 段：NCHW → [1,H,W,C] → [H,W,C] 上 LayerNorm + 注意力 + FFN
        val tt = m.node("Transpose", listOf(dn)) { m.ints(this, "perm", intArrayOf(0, 2, 3, 1)) }
        val hw = m.node("Reshape", listOf(tt, m.i64(longArrayOf(2, 8, 16))))
        val inv = m.w("mean", intArrayOf(16, 1)) { 1f / 16 }
        val mu = m.node("MatMul", listOf(hw, inv)); val d = m.node("Sub", listOf(hw, mu))
        val va = m.node("MatMul", listOf(m.node("Mul", listOf(d, d)), inv))
        val ln = m.node("Add", listOf(m.node("Mul", listOf(m.node("Div", listOf(d, m.node("Sqrt", listOf(m.node("Add", listOf(va, m.scalar(1e-5f))))))), m.w("lg", intArrayOf(16), 0.1) { 1f })), m.w("lb", intArrayOf(16), 0.05)))
        val qq = m.node("MatMul", listOf(ln, m.w("wq", intArrayOf(16, 16))))
        val kk = m.node("Transpose", listOf(m.node("MatMul", listOf(ln, m.w("wk", intArrayOf(16, 16)))))) { m.ints(this, "perm", intArrayOf(0, 2, 1)) }
        val vv = m.node("MatMul", listOf(ln, m.w("wv", intArrayOf(16, 16))))
        val att = m.node("Softmax", listOf(m.node("Mul", listOf(m.node("MatMul", listOf(qq, kk)), m.scalar(0.25f))))) { m.i1(this, "axis", -1) }
        val ctx = m.node("MatMul", listOf(att, vv))
        val flat = m.node("Reshape", listOf(ctx, m.i64(longArrayOf(16, 16))))
        val go = m.node("Gemm", listOf(flat, m.w("wo", intArrayOf(16, 16)), m.w("bo", intArrayOf(16), 0.05)))
        val ff = m.node("Gemm", listOf(m.gelu(m.node("Gemm", listOf(go, m.w("w1", intArrayOf(16, 32)), m.w("b1", intArrayOf(32), 0.05)))), m.w("w2", intArrayOf(32, 16)), m.w("b2", intArrayOf(16), 0.05)))
        val back = m.node("Reshape", listOf(m.node("Add", listOf(m.node("Reshape", listOf(ff, m.i64(longArrayOf(2, 8, 16)))), hw)), m.i64(longArrayOf(1, 2, 8, 16))))
        val nchw = m.node("Transpose", listOf(back)) { m.ints(this, "perm", intArrayOf(0, 3, 1, 2)) }  // [1,16,2,8]
        // 上采样 ConvTranspose 2×2 stride 2 → [1,8,4,16]，与跳连 Concat → 1×1
        val up = m.node("ConvTranspose", listOf(nchw, m.w("up", intArrayOf(16, 8, 2, 2)), m.w("upb", intArrayOf(8), 0.05))) {
            m.ints(this, "kernel_shape", intArrayOf(2, 2)); m.ints(this, "strides", intArrayOf(2, 2))
        }
        val cat = m.node("Concat", listOf(up, res)) { m.i1(this, "axis", 1) }
        val fuse = m.node("Conv", listOf(cat, m.w("fu", intArrayOf(8, 16, 1, 1)), m.w("fub", intArrayOf(8), 0.05))) { m.ints(this, "kernel_shape", intArrayOf(1, 1)) }
        // 频带尾：→ [1,4,8,16] → 分组 1×1 回 128 通道 → [1,4,32,16]；再 Concat 低频原样，得到 [1,4,64,16] 的掩码，与输入做复数乘
        val tb = m.node("Transpose", listOf(fuse)) { m.ints(this, "perm", intArrayOf(0, 2, 1, 3)) }
        val rb = m.node("Reshape", listOf(tb, m.i64(longArrayOf(1, 32, 1, 16))))
        val g2 = m.node("Conv", listOf(rb, m.w("g2", intArrayOf(128, 8, 1, 1)), m.w("g2b", intArrayOf(128), 0.05))) {
            m.ints(this, "kernel_shape", intArrayOf(1, 1)); m.i1(this, "group", 4)
        }
        val hi = m.node("Reshape", listOf(g2, m.i64(longArrayOf(1, 4, 32, 16))))
        val lo = m.node("Slice", listOf(x, m.i64(longArrayOf(0)), m.i64(longArrayOf(32)), m.i64(longArrayOf(2)), m.i64(longArrayOf(1))))
        val mask = m.node("Concat", listOf(lo, hi)) { m.i1(this, "axis", 2) }
        val mr = m.node("Slice", listOf(mask, m.i64(longArrayOf(0)), m.i64(longArrayOf(2)), m.i64(longArrayOf(1)), m.i64(longArrayOf(1))))
        val mi = m.node("Slice", listOf(mask, m.i64(longArrayOf(2)), m.i64(longArrayOf(Long.MAX_VALUE)), m.i64(longArrayOf(1)), m.i64(longArrayOf(1))))
        val xr = m.node("Slice", listOf(x, m.i64(longArrayOf(0)), m.i64(longArrayOf(2)), m.i64(longArrayOf(1)), m.i64(longArrayOf(1))))
        val xi = m.node("Slice", listOf(x, m.i64(longArrayOf(2)), m.i64(longArrayOf(Long.MAX_VALUE)), m.i64(longArrayOf(1)), m.i64(longArrayOf(1))))
        val yr = m.node("Sub", listOf(m.node("Mul", listOf(mr, xr)), m.node("Mul", listOf(mi, xi))))
        val yi = m.node("Add", listOf(m.node("Mul", listOf(mr, xi)), m.node("Mul", listOf(mi, xr))))
        val y = m.node("Concat", listOf(yr, yi)) { m.i1(this, "axis", 1) }
        return m.save(x, intArrayOf(1, 4, 64, 16), y, intArrayOf(1, 4, 64, 16))
    }

    @Test fun miniGraphMapsToBuiltins() {
        val dir = kotlin.io.path.createTempDirectory("vsep").toFile()
        try {
            val f = mini(dir)
            val gr = VocalSepTflite.read(f)
            assertEquals(listOf("spec"), gr.inputs.map { it.first })
            assertArrayEquals(intArrayOf(1, 4, 64, 16), gr.inputs[0].second)
            val (g, y, st) = VocalSepTflite.convert(gr)
            assertEquals(2, st.gelu)
            assertEquals(2, st.mean)
            val codes = g.ops.map { it.code }.toSet()
            // 只用这些内置算子；没有 Erf（LiteRT 没有），GELU（150）、MEAN（40）、BMM（126）、DEPTHWISE（4）、TRANSPOSE_CONV（67）都出现
            assertTrue("算子 $codes", codes.all { it in setOf(0, 2, 3, 4, 9, 18, 22, 25, 39, 40, 41, 42, 65, 67, 75, 126, 150) })
            for (c in listOf(150, 40, 126, 4, 67, 3, 9, 25)) assertTrue("缺算子 $c（$codes）", c in codes)
            // 卷积段 ↔ Transformer 段的 NCHW/NHWC 转换应被 Transpose 改标签抵掉一部分：TRANSPOSE 远少于 ONNX 的 Transpose + 卷积前后各一
            val onnxT = gr.nodes.count { it.op == "Transpose" }
            val convs = gr.nodes.count { it.op == "Conv" || it.op == "ConvTranspose" }
            assertTrue("TRANSPOSE ${st.transposes} 个（ONNX Transpose $onnxT、卷积 $convs）", st.transposes < onnxT + 2 * convs)
            assertArrayEquals(intArrayOf(1, 4, 64, 16), g.ts[y].shape)
            // 写出能被 FlatBuffer 读回：文件标识 TFL3，子图里有输入 spec 和输出 y
            val out = File(dir, "mini.tflite")
            MtkVocoder.write(g, y, out, "micmask_vocalsep")
            val b = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("TFL3", String(out.readBytes(), 4, 4, Charsets.US_ASCII))
            assertTrue(b.capacity() > 1000)
            System.getenv("MICMASK_VSEP_MINI_OUT")?.let { d -> f.copyTo(File(d, "mini.onnx"), true); File(dir, "mini.onnx.data").copyTo(File(d, "mini.onnx.data"), true); out.copyTo(File(d, "mini.tflite"), true) }
        } finally { dir.deleteRecursively() }
    }

    /** test9：天玑也用图变体——ONNX 上先改写 GELU（VocalSepNpuGraph，同骁龙），改写出的算子都映射成内置算子，不再有内置 GELU */
    @Test fun miniVariantsMapToBuiltins() {
        val dir = kotlin.io.path.createTempDirectory("vsep").toFile()
        try {
            val f = mini(dir)
            val m = micmask.core.OnnxSub.parse(f.readBytes())
            val want = mapOf("as" to setOf(101, 47, 19, 55, 57, 42), "as-mask" to setOf(150), "t" to setOf(28), "n" to setOf(150))
            for (v in micmask.core.VocalSepNpuGraph.DIAG) {
                val r = micmask.core.VocalSepNpuGraph.apply(m, v)
                val vf = File(dir, "v_${v.tag}.onnx")   // 同目录：外部数据仍按相对路径 mini.onnx.data 读
                vf.writeBytes(micmask.core.OnnxSub.build(r.model, r.model.nodes.indices.toList(), micmask.core.OnnxSub.graphInputs(r.model), r.model.outputs, null))
                val (g, y, st) = VocalSepTflite.convert(VocalSepTflite.read(vf))
                val codes = g.ops.map { it.code }.toSet()
                for (c in want.getValue(v.tag)) assertTrue("${v.tag} 缺算子 $c（$codes）", c in codes)
                // mini 的节点没有模块名（区域 null）：as-mask 不改任何一处，仍是 2 个内置 GELU
                assertEquals("${v.tag} 内置 GELU", if (v.tag == "as" || v.tag == "t") 0 else 2, st.gelu)
                assertArrayEquals(intArrayOf(1, 4, 64, 16), g.ts[y].shape)
                System.getenv("MICMASK_VSEP_MINI_OUT")?.let { d -> MtkVocoder.write(g, y, File(d, "mini_${v.tag}.tflite"), "micmask_vocalsep") }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun unsupportedErfFails() {
        val dir = kotlin.io.path.createTempDirectory("vsep").toFile()
        try {
            val m = Mini(dir)
            val e = m.node("Erf", listOf("spec"))
            val f = m.save("spec", intArrayOf(1, 4), e, intArrayOf(1, 4))
            val r = runCatching { VocalSepTflite.convert(VocalSepTflite.read(f)) }
            assertTrue(r.isFailure && (r.exceptionOrNull()?.message ?: "").contains("Erf"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun exportRealFolded() {
        val src = System.getenv("MICMASK_VSEP_FOLDED")
        val out = System.getenv("MICMASK_VSEP_OUT")
        assumeTrue(src != null && out != null && File(src).isFile)
        // test9：MICMASK_VSEP_VARIANT = 图变体标签（as / as-mask / t / n），先改写再写图（改写图放在折叠图同目录，外部数据相对路径不变）
        val tag = System.getenv("MICMASK_VSEP_VARIANT") ?: "n"
        val v = micmask.core.VocalSepNpuGraph.DIAG.first { it.tag == tag }
        val folded = File(src!!)
        val inp = if (v.isNative) folded else File(folded.parentFile, "npu_${v.tag}.onnx").also { vf ->
            val r = micmask.core.VocalSepNpuGraph.apply(micmask.core.OnnxSub.parse(folded.readBytes()), v)
            vf.writeBytes(micmask.core.OnnxSub.build(r.model, r.model.nodes.indices.toList(), micmask.core.OnnxSub.graphInputs(r.model), r.model.outputs, null))
        }
        val st = VocalSepTflite.write(inp, File(out!!))
        println("VSEP_TFLITE ${v.tag} ${st.ops} ops transposes=${st.transposes} gelu=${st.gelu} mean=${st.mean} byOp=${st.byOp}")
        assertTrue(st.mean == 40 && st.gelu == when (v.tag) { "n" -> 24; "as-mask" -> 18; else -> 0 })
    }
}
