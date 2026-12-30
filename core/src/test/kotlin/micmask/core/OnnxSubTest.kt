package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** test6：「NPU 分离精度诊断」的子图工具（[OnnxSub]） */
class OnnxSubTest {
    // ---- 测试里手写一个小模型：x → Div(c) → Erf → Add(one) → Mul(x) → Mul(half) → Softmax → y，c 走外部数据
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
    private fun vi(name: String) = W().apply { str(1, name); bytes(2, W().apply { bytes(1, W().apply { int(1, 1) }.done()) }.done()) }.done()
    private fun scalar(name: String, ext: Boolean) = W().apply {
        int(1, 1); int(2, 1); str(8, name)
        if (ext) { bytes(13, W().apply { str(1, "location"); str(2, "w.data") }.done()); bytes(13, W().apply { str(1, "offset"); str(2, "4") }.done())
            bytes(13, W().apply { str(1, "length"); str(2, "4") }.done()); int(14, 1) }
        else bytes(9, byteArrayOf(0, 0, 0x80.toByte(), 0x3f))
    }.done()

    private fun tiny(): ByteArray {
        val g = W()
        g.bytes(1, node("/act/Div", "Div", listOf("x", "c"), listOf("d")))
        g.bytes(1, node("/act/Erf", "Erf", listOf("d"), listOf("e")))
        g.bytes(1, node("/act/Add", "Add", listOf("e", "one"), listOf("a")))
        g.bytes(1, node("/act/Mul", "Mul", listOf("a", "x"), listOf("m")))
        g.bytes(1, node("/act/Mul_1", "Mul", listOf("m", "one"), listOf("g")))
        g.bytes(1, node("/sm/Softmax", "Softmax", listOf("g"), listOf("y")))
        g.str(2, "t"); g.bytes(5, scalar("c", true)); g.bytes(5, scalar("one", false))
        g.bytes(11, vi("x")); g.bytes(12, vi("y"))
        return W().apply { int(1, 8); bytes(7, g.done()); bytes(8, W().apply { str(1, ""); int(2, 17) }.done()) }.done()
    }

    @Test fun parseSelectBuild() {
        val m = OnnxSub.parse(tiny())
        assertEquals(6, m.nodes.size)
        assertEquals(listOf("x"), m.inputs.map { it.name }); assertEquals(listOf("y"), m.outputs)
        assertEquals("w.data", m.inits["c"]!!.ext!!.location); assertEquals(4L, m.inits["c"]!!.ext!!.offset)
        val gelu = setOf(0, 1, 2, 3, 4)
        assertEquals(listOf(0, 1), OnnxSub.ancestors(m, listOf("e")))
        // GELU 留 CPU：两段，CPU 段输出 g 给 QNN 段
        val segs = OnnxSub.segments(m) { it.idx in gelu }
        assertEquals(2, segs.size); assertTrue(segs[0].cpu)
        assertEquals(listOf("x"), segs[0].inputs); assertEquals(listOf("g"), segs[0].outputs)
        assertEquals(listOf("g"), segs[1].inputs); assertEquals(listOf("y"), segs[1].outputs)
        // 写出的子图：外部常量被内联（再读一遍不再有 ext），只带用到的常量
        var asked = 0
        val b = OnnxSub.build(m, OnnxSub.ancestors(m, listOf("e")), OnnxSub.graphInputs(m), listOf("e")) { e -> asked++; assertEquals(4L, e.length); byteArrayOf(0, 0, 0, 0x40) }
        val m2 = OnnxSub.parse(b)
        assertEquals(1, asked); assertEquals(2, m2.nodes.size); assertEquals(setOf("c"), m2.inits.keys); assertEquals(null, m2.inits["c"]!!.ext)
        assertEquals(listOf("e"), m2.outputs)
        assertEquals(listOf("/act/Div", "/act/Erf"), m2.nodes.map { it.name }); assertEquals(listOf("d"), m2.nodes[0].outputs)
    }
}
