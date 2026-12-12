package com.taocrypt.micmask

import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.flatbuffers.FlatBufferBuilder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * HuBERT 上天玑 NPU（2.1.4-alpha.7 测试中）。与天玑 NPU 声码器（MtkVocoder）同一做法：不另下载模型，
 * 在手机上按名字从 hubert_dyn8.onnx 取权重（MatMulInteger 的 int8 权重按列 scale / zero point 还原成 fp32），
 * 直接手写 .tflite，交给 LiteRT + 联发科编译插件以 fp16 跑。
 *
 * 图（输入固定 16320 采样 ≈ 1.02 s，输出 50 帧）：
 *  - 输入 source [1,1,3264,5]：就是 16320 个采样原序（conv0 k=10 stride=5 改成多相：5 通道、k=2、stride 1，不用 RESHAPE）
 *  - 特征提取 7 层 CONV_2D（VALID）+ GELU，第 0 层后 GroupNorm(512 组) 用 MEAN/SUB/MUL/SQRT/DIV 写
 *  - LayerNorm → post_extract_proj（FULLY_CONNECTED）→ pos_conv（分组 16、k=128：PAD + 16×SLICE/CONV_2D + CONCATENATION）+ GELU
 *  - 12 层（v1 只到第 9 层再接 final_proj）后归一化 Transformer：FULLY_CONNECTED / RESHAPE / TRANSPOSE / BATCH_MATMUL / SOFTMAX / GELU
 *  - 输出 v2：feat [50,768]；v1：feat9 [50,256]
 * 沙箱原型（work/q9conv/hubert2tfl.py，同样的写法）对 fp32 HuBERT：v2 538 个算子 108 dB，v1 425 个算子 109 dB（LiteRT CPU 解释器）。
 * 只在「HuBERT 用 NPU」打开时使用；首次写图 + 编译后与 CPU 版比余弦，不达标记结论不再试。崩溃保护同 MtkVocoder。
 */
object MtkHubert {
    const val N_IN = 16320
    /** 余弦阈值：fp32 版对 CPU 动态量化版本身就只有 0.98–0.99（沙箱实测），NPU 再 fp16 一次，所以比骁龙 QNN（0.97）放宽 */
    const val CHECK_COS = 0.95

    private const val ADD = 0; private const val CONCAT = 2; private const val CONV = 3; private const val FC = 9; private const val MUL = 18
    private const val RESHAPE = 22; private const val SOFTMAX = 25; private const val PAD = 34; private const val TRANSPOSE = 39
    private const val MEAN = 40; private const val SUB = 41; private const val DIV = 42; private const val SLICE = 65; private const val SQRT = 75
    private const val BMM = 126; private const val GELU = 150

    // ------------------------------------------------------------ 读 ONNX（只读用到的字段；文件内存映射，不进 Java 堆）

    internal class Init(val dims: IntArray, val type: Int, val off: Int, val len: Int, val raw: Boolean, val ints: IntArray? = null)
    internal class Node(val op: String, val inputs: List<String>, val outputs: List<String> = emptyList(), val name: String = "")

    internal class Onnx(f: File) {
        val b: MappedByteBuffer = java.io.RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
            .also { it.order(ByteOrder.LITTLE_ENDIAN) }
        val inits = HashMap<String, Init>()
        val nodes = HashMap<String, Node>()
        /** 图里节点的原始顺序（RMVPE 按顺序遍历用） */
        val order = ArrayList<Node>()
        private var p = 0

        private fun varint(): Long {
            var r = 0L; var sh = 0
            while (true) { val x = b.get(p++).toInt() and 0xff; r = r or ((x and 0x7f).toLong() shl sh); if (x < 0x80) return r; sh += 7 }
        }
        /** 遍历 [from,to) 的字段：f(num, wire, 值起点, 值终点, varint 值) */
        private inline fun each(from: Int, to: Int, f: (Int, Int, Int, Int, Long) -> Unit) {
            p = from
            while (p < to) {
                val tag = varint(); val num = (tag ushr 3).toInt(); val w = (tag and 7).toInt()
                when (w) {
                    0 -> { val s = p; val v = varint(); val e = p; f(num, w, s, e, v); p = e }
                    1 -> { val s = p; p += 8; f(num, w, s, s + 8, 0); p = s + 8 }
                    5 -> { val s = p; p += 4; f(num, w, s, s + 4, 0); p = s + 4 }
                    2 -> { val len = varint().toInt(); val s = p; f(num, w, s, s + len, 0); p = s + len }
                    else -> error("不支持的 protobuf wire type $w")
                }
            }
        }
        private fun str(s: Int, e: Int): String { val a = ByteArray(e - s); for (i in a.indices) a[i] = b.get(s + i); return String(a, Charsets.UTF_8) }

        init {
            var gs = -1; var ge = -1
            each(0, b.capacity()) { num, w, s, e, _ -> if (num == 7 && w == 2) { gs = s; ge = e } }
            require(gs >= 0) { "ONNX 里没有 graph" }
            val nodeR = ArrayList<IntArray>(); val initR = ArrayList<IntArray>()
            each(gs, ge) { num, w, s, e, _ -> if (w == 2) when (num) { 1 -> nodeR += intArrayOf(s, e); 5 -> initR += intArrayOf(s, e) } }
            for ((s0, e0) in nodeR.map { it[0] to it[1] }) {
                val ins = ArrayList<String>(); val outs = ArrayList<String>(); var name = ""; var op = ""
                val sub = ArrayList<IntArray>()
                each(s0, e0) { num, w, s, e, _ -> if (w == 2 && num in 1..4) sub += intArrayOf(num, s, e) }
                for (x in sub) when (x[0]) { 1 -> ins += str(x[1], x[2]); 2 -> outs += str(x[1], x[2]); 3 -> name = str(x[1], x[2]); 4 -> op = str(x[1], x[2]) }
                val nd = Node(op, ins, outs, name); order += nd
                if (name.isNotEmpty()) nodes[name] = nd
            }
            for ((s0, e0) in initR.map { it[0] to it[1] }) {
                val dims = ArrayList<Int>(); var type = 0; var name = ""; var off = -1; var len = 0; var raw = false
                val strs = ArrayList<IntArray>(); val packed = ArrayList<IntArray>()
                val i32p = ArrayList<IntArray>(); val i32v = ArrayList<Int>()
                each(s0, e0) { num, w, s, e, v ->
                    when {
                        num == 1 && w == 0 -> dims += v.toInt()
                        num == 1 && w == 2 -> packed += intArrayOf(s, e)
                        num == 2 && w == 0 -> type = v.toInt()
                        num == 8 && w == 2 -> strs += intArrayOf(s, e)
                        num == 9 && w == 2 -> { off = s; len = e - s; raw = true }
                        num == 4 && w == 2 && off < 0 -> { off = s; len = e - s }
                        // int8/uint8/int32 小张量（如 zero_point）onnx 常存在 int32_data（字段 5）而不是 raw_data
                        num == 5 && w == 2 -> i32p += intArrayOf(s, e)
                        num == 5 && w == 0 -> i32v += v.toInt()
                    }
                }
                for (x in packed) { val save = p; p = x[0]; while (p < x[1]) dims += varint().toInt(); p = save }
                for (x in strs) name = str(x[0], x[1])
                for (x in i32p) { val save = p; p = x[0]; while (p < x[1]) i32v += varint().toInt(); p = save }
                if (name.isNotEmpty() && off >= 0) inits[name] = Init(dims.toIntArray(), type, off, len, raw)
                else if (name.isNotEmpty() && i32v.isNotEmpty()) inits[name] = Init(dims.toIntArray(), type, -1, 0, false, i32v.toIntArray())
            }
        }

        fun init(n: String): Init = inits[n] ?: error("ONNX 缺初始值 $n")
        fun node(n: String): Node = nodes[n] ?: error("ONNX 缺节点 $n")
        fun f32(n: String): FloatArray {
            val t = init(n); require(t.type == 1) { "$n 不是 float（${t.type}）" }
            return FloatArray(t.len / 4) { b.getFloat(t.off + it * 4) }
        }
        fun i8(n: String): Init { val t = init(n); require(t.type == 3 && t.raw) { "$n 不是 int8 raw（${t.type}）" }; return t }
        /** int32 张量（QLinearConv 的 bias）：raw_data 或 int32_data */
        fun i32(n: String): IntArray {
            val t = init(n); require(t.type == 6) { "$n 不是 int32（${t.type}）" }
            t.ints?.let { return it }
            require(t.raw) { "$n 不是 int32 raw" }
            return IntArray(t.len / 4) { b.getInt(t.off + it * 4) }
        }
        /** int8 权重原值（raw_data 或 int32_data） */
        fun i8arr(n: String): ByteArray {
            val t = init(n); require(t.type == 3) { "$n 不是 int8（${t.type}）" }
            t.ints?.let { a -> return ByteArray(a.size) { a[it].toByte() } }
            require(t.raw) { "$n 不是 int8 raw" }
            return ByteArray(t.len) { b.get(t.off + it) }
        }
        fun has(n: String) = n in inits
        /** int8 零点：raw_data 或 int32_data 两种存法都认 */
        fun zp(n: String): FloatArray {
            val t = init(n); require(t.type == 3) { "$n 不是 int8（${t.type}）" }
            t.ints?.let { a -> return FloatArray(a.size) { a[it].toByte().toFloat() } }
            require(t.raw) { "$n 不是 int8 raw" }
            return FloatArray(t.len) { b.get(t.off + it).toFloat() }
        }
        /** 某节点输入里第一个初始值的名字 */
        fun initIn(node: String): String = node(node).inputs.firstOrNull { it in inits } ?: error("$node 没有初始值输入")
    }

    /** 量化线性层：W[in][out] = (q - zp[out]) · scale[out] */
    internal class Lin(val o: Onnx, val q: Init, val zp: FloatArray, val sc: FloatArray, val bias: FloatArray) {
        val nIn = q.dims[0]; val nOut = q.dims[1]
        /** 按 FULLY_CONNECTED 要的 [out][in] 写，整体再乘 k */
        fun fill(bb: ByteBuffer, k: Float) {
            for (oo in 0 until nOut) { val s = sc[oo] * k; val z = zp[oo]; for (i in 0 until nIn) bb.putFloat((o.b.get(q.off + i * nOut + oo) - z) * s) }
        }
    }
    internal fun lin(o: Onnx, base: String, mm: String = "MatMul", add: String = "Add"): Lin {
        val n = o.node("$base/${mm}_quant")
        val q = o.i8(n.inputs[1]); val zp = o.zp(n.inputs[3])
        val sc = o.f32(o.initIn("$base/${mm}_quant_scales_mul"))
        val bias = o.f32(o.initIn("$base/$add"))
        require(q.dims.size == 2 && sc.size == q.dims[1] && zp.size == q.dims[1] && bias.size == q.dims[1]) { "$base 形状不对 ${q.dims.toList()}" }
        return Lin(o, q, zp, sc, bias)
    }

    // ------------------------------------------------------------ 建图（在 MtkVocoder.G 上加 HuBERT 用的算子）

    private class B(val g: MtkVocoder.G) {
        fun shp(x: Int) = g.ts[x].shape
        fun i32(p: String, xs: IntArray, shape: IntArray = intArrayOf(xs.size)) =
            g.add(MtkVocoder.Tn("${p}_${g.n++}", shape, 2, xs.size * 4) { bb -> xs.forEach { bb.putInt(it) } })
        fun fl(p: String, a: FloatArray, shape: IntArray = intArrayOf(a.size)) = g.floats(p, shape, a.size) { bb -> a.forEach { bb.putFloat(it) } }
        fun scalar(p: String, v: Float) = g.floats(p, IntArray(0), 1) { it.putFloat(v) }
        private fun op(code: Int, ins: IntArray, shape: IntArray, optType: Int = 0, opt: ((FlatBufferBuilder) -> Int)? = null): Int {
            val y = g.act("t", shape); g.ops += MtkVocoder.Op(code, ins, intArrayOf(y), optType, opt); return y
        }
        private val empty1: (FlatBufferBuilder) -> Int = { fb -> fb.startTable(1); fb.endTable() }
        private val empty2: (FlatBufferBuilder) -> Int = { fb -> fb.startTable(2); fb.endTable() }

        /** CONV_2D VALID，时间维 stride；w 按 [co][1][k][ci] 填 */
        fun conv(x: Int, co: Int, k: Int, stride: Int, bias: FloatArray?, p: String, wFill: (ByteBuffer) -> Unit): Int {
            val s = shp(x); val ci = s[3]; val lo = (s[2] - k) / stride + 1
            val w = g.floats("${p}_w", intArrayOf(co, 1, k, ci), co * k * ci, wFill)
            val b = g.floats("${p}_b", intArrayOf(co), co) { bb -> for (i in 0 until co) bb.putFloat(bias?.get(i) ?: 0f) }
            return op(CONV, intArrayOf(x, w, b), intArrayOf(1, 1, lo, co), 1) { fb ->
                fb.startTable(7); fb.addByte(0, 1.toByte(), 0); fb.addInt(1, stride, 0); fb.addInt(2, 1, 0); fb.endTable()
            }
        }
        fun fc(x: Int, l: Lin, k: Float, p: String): Int {
            val s = shp(x); require(s.size == 2 && s[1] == l.nIn) { "$p：输入 ${s.toList()} 与 ${l.nIn} 不符" }
            val w = g.floats("${p}_w", intArrayOf(l.nOut, l.nIn), l.nOut * l.nIn) { bb -> l.fill(bb, k) }
            val b = fl("${p}_b", FloatArray(l.nOut) { l.bias[it] * k })
            return op(FC, intArrayOf(x, w, b), intArrayOf(s[0], l.nOut), 8) { fb -> fb.startTable(5); fb.endTable() }
        }
        fun fcDense(x: Int, wOutIn: FloatArray, nOut: Int, bias: FloatArray, p: String): Int {
            val s = shp(x); val nIn = s[1]
            val w = fl("${p}_w", wOutIn, intArrayOf(nOut, nIn)); val b = fl("${p}_b", bias)
            return op(FC, intArrayOf(x, w, b), intArrayOf(s[0], nOut), 8) { fb -> fb.startTable(5); fb.endTable() }
        }
        private fun bshape(a: IntArray, b: IntArray): IntArray {
            val n = maxOf(a.size, b.size)
            return IntArray(n) { i -> val x = a.getOrElse(i - (n - a.size)) { 1 }; val y = b.getOrElse(i - (n - b.size)) { 1 }; maxOf(x, y) }
        }
        fun add(a: Int, b: Int) = op(ADD, intArrayOf(a, b), bshape(shp(a), shp(b)), 11, empty2)
        fun mul(a: Int, b: Int) = op(MUL, intArrayOf(a, b), bshape(shp(a), shp(b)), 21, empty1)
        fun sub(a: Int, b: Int) = op(SUB, intArrayOf(a, b), bshape(shp(a), shp(b)), 28, empty2)
        fun div(a: Int, b: Int) = op(DIV, intArrayOf(a, b), bshape(shp(a), shp(b)), 29, empty1)
        fun sqrt(x: Int) = op(SQRT, intArrayOf(x), shp(x))
        fun gelu(x: Int) = op(GELU, intArrayOf(x), shp(x), 116, empty1)
        fun softmax(x: Int) = op(SOFTMAX, intArrayOf(x), shp(x), 9) { fb -> fb.startTable(1); fb.addFloat(0, 1f, 0.0); fb.endTable() }
        fun mean(x: Int, ax: Int): Int {
            val s = shp(x).copyOf(); s[ax] = 1
            return op(MEAN, intArrayOf(x, i32("ax", intArrayOf(ax))), s, 27) { fb -> fb.startTable(1); fb.addBoolean(0, true, false); fb.endTable() }
        }
        fun reshape(x: Int, s: IntArray) = op(RESHAPE, intArrayOf(x, i32("shape", s)), s)
        fun transpose(x: Int, perm: IntArray): Int { val s = shp(x); return op(TRANSPOSE, intArrayOf(x, i32("perm", perm)), IntArray(perm.size) { s[perm[it]] }) }
        fun slice(x: Int, begin: IntArray, size: IntArray) = op(SLICE, intArrayOf(x, i32("b", begin), i32("s", size)), size)
        fun pad(x: Int, pads: IntArray): Int {   // pads：每维 (前, 后)
            val s = shp(x); return op(PAD, intArrayOf(x, i32("pads", pads, intArrayOf(s.size, 2))), IntArray(s.size) { s[it] + pads[2 * it] + pads[2 * it + 1] })
        }
        fun concat(xs: IntArray, ax: Int): Int {
            val s = shp(xs[0]).copyOf(); s[ax] = xs.sumOf { shp(it)[ax] }
            return op(CONCAT, xs, s, 10) { fb -> fb.startTable(2); fb.addInt(0, ax, 0); fb.endTable() }
        }
        fun bmm(a: Int, b: Int, adjY: Boolean): Int {
            val sa = shp(a); val sb = shp(b)
            return op(BMM, intArrayOf(a, b), intArrayOf(sa[0], sa[1], if (adjY) sb[1] else sb[2]), 101) { fb -> fb.startTable(3); fb.addBoolean(1, adjY, false); fb.endTable() }
        }
        /** (x - mean) / sqrt(var + eps) · γ + β，沿 ax 归一化 */
        fun norm(x: Int, ax: Int, gamma: FloatArray, beta: FloatArray, p: String): Int {
            val d = sub(x, mean(x, ax)); val v = mean(mul(d, d), ax)
            val n = div(d, sqrt(add(v, scalar("${p}_eps", 1e-5f))))
            return add(mul(n, fl("${p}_g", gamma)), fl("${p}_b", beta))
        }
    }

    /** 写 HuBERT 图；v1 = 输出第 9 层 + final_proj（256 维），否则第 12 层（768 维）。返回 算子数 */
    fun writeTflite(src: File, v1: Boolean, out: File): Int {
        val o = Onnx(src)
        val g = MtkVocoder.G(); val b = B(g)
        var x = g.input("source", intArrayOf(1, 1, N_IN / 5, 5))
        for (i in 0 until 7) {
            val wn = "hubert.feature_extractor.conv_layers.$i.0.weight"
            val t = o.init(wn); val co = t.dims[0]; val ci = t.dims[1]; val k = t.dims[2]
            val w = o.f32(wn)
            if (i == 0) {
                require(ci == 1 && k == 10) { "conv0 形状 ${t.dims.toList()} 不是 [512,1,10]" }
                // k=10 stride=5 → 多相：w'[o][0][j][p] = W[o][0][5j+p]，输入 [1,1,3264,5]，k=2 stride 1
                x = b.conv(x, co, 2, 1, null, "c0") { bb -> for (oo in 0 until co) for (j in 0 until 2) for (p in 0 until 5) bb.putFloat(w[oo * 10 + j * 5 + p]) }
                val gm = o.f32(o.initIn("/feature_extractor/conv_layers.0/conv_layers.0.2/Mul"))
                val bt = o.f32(o.initIn("/feature_extractor/conv_layers.0/conv_layers.0.2/Add"))
                x = b.norm(x, 2, gm, bt, "gn")
            } else {
                val st = o.node("/feature_extractor/conv_layers.$i/conv_layers.$i.0/Conv").let { 2 }   // 1–6 层都是 stride 2
                x = b.conv(x, co, k, st, null, "c$i") { bb -> for (oo in 0 until co) for (kk in 0 until k) for (ii in 0 until ci) bb.putFloat(w[(oo * ci + ii) * k + kk]) }
            }
            x = b.gelu(x)
        }
        val tt = b.shp(x)[2]; val c = b.shp(x)[3]
        require(tt == 50 && c == 512) { "特征提取输出 ${b.shp(x).toList()} 不是 [1,1,50,512]" }
        x = b.reshape(x, intArrayOf(tt, c))
        x = b.norm(x, 1, o.f32("hubert.layer_norm.weight"), o.f32("hubert.layer_norm.bias"), "ln0")
        x = b.fc(x, lin(o, "/post_extract_proj"), 1f, "proj")
        val d = 768
        // pos_conv：分组 16、k=128、两侧各补 64，去掉最后一帧
        val pt = o.init("hubert.encoder.pos_conv.0.weight"); require(pt.dims.toList() == listOf(768, 48, 128)) { "pos_conv 形状 ${pt.dims.toList()}" }
        val pw = o.f32("hubert.encoder.pos_conv.0.weight"); val pb = o.f32("hubert.encoder.pos_conv.0.bias")
        val xp = b.pad(b.reshape(x, intArrayOf(1, 1, tt, d)), intArrayOf(0, 0, 0, 0, 64, 64, 0, 0))
        val parts = IntArray(16) { gi ->
            val xs = b.slice(xp, intArrayOf(0, 0, 0, 48 * gi), intArrayOf(1, 1, tt + 128, 48))
            b.conv(xs, 48, 128, 1, FloatArray(48) { pb[48 * gi + it] }, "pos$gi") { bb ->
                for (oo in 0 until 48) for (kk in 0 until 128) for (ii in 0 until 48) bb.putFloat(pw[((48 * gi + oo) * 48 + ii) * 128 + kk])
            }
        }
        val pc = b.slice(b.concat(parts, 3), intArrayOf(0, 0, 0, 0), intArrayOf(1, 1, tt, d))
        x = b.add(x, b.reshape(b.gelu(pc), intArrayOf(tt, d)))
        x = b.norm(x, 1, o.f32("hubert.encoder.layer_norm.weight"), o.f32("hubert.encoder.layer_norm.bias"), "lnE")
        val h = 12; val dh = 64; val sc = 1f / kotlin.math.sqrt(dh.toFloat())
        fun heads(y: Int) = b.transpose(b.reshape(y, intArrayOf(tt, h, dh)), intArrayOf(1, 0, 2))
        for (l in 0 until (if (v1) 9 else 12)) {
            val p = "/encoder/layers.$l"; val pre = "hubert.encoder.layers.$l."
            val q = heads(b.fc(x, lin(o, "$p/self_attn", "MatMul", "Add"), sc, "q$l"))
            val k = heads(b.fc(x, lin(o, "$p/self_attn", "MatMul_1", "Add_1"), 1f, "k$l"))
            val v = heads(b.fc(x, lin(o, "$p/self_attn", "MatMul_2", "Add_2"), 1f, "v$l"))
            val a = b.softmax(b.bmm(q, k, true))
            val ctx = b.reshape(b.transpose(b.bmm(a, v, false), intArrayOf(1, 0, 2)), intArrayOf(tt, d))
            x = b.add(x, b.fc(ctx, lin(o, "$p/self_attn", "Gemm_MatMul", "Gemm_Add"), 1f, "o$l"))
            x = b.norm(x, 1, o.f32(pre + "self_attn_layer_norm.weight"), o.f32(pre + "self_attn_layer_norm.bias"), "ln${l}a")
            val f = b.fc(b.gelu(b.fc(x, lin(o, "$p/fc1"), 1f, "f1_$l")), lin(o, "$p/fc2"), 1f, "f2_$l")
            x = b.norm(b.add(x, f), 1, o.f32(pre + "final_layer_norm.weight"), o.f32(pre + "final_layer_norm.bias"), "ln${l}b")
        }
        if (v1) {
            val wt = o.init("final_proj_wT"); require(wt.dims.toList() == listOf(768, 256)) { "final_proj 形状 ${wt.dims.toList()}" }
            val w = o.f32("final_proj_wT")   // [768][256] → [256][768]
            x = b.fcDense(x, FloatArray(256 * 768) { val oo = it / 768; val ii = it % 768; w[ii * 256 + oo] }, 256, o.f32("final_proj_b"), "fproj")
        }
        MtkVocoder.write(g, x, out, "micmask_hubert")
        return g.ops.size
    }

    // ------------------------------------------------------------ 运行

    private class CacheCtx(private val dir: File) : android.content.ContextWrapper(null) {
        override fun getCacheDir(): File = dir
    }

    class Hub internal constructor(private val env: Environment, private val m: CompiledModel, val dim: Int, var desc: String) : java.io.Closeable {
        val n = N_IN
        private val ins = m.createInputBuffers()
        private val outs = m.createOutputBuffers()
        /** x[16320] → [50·dim]（帧优先，与 ORT 的 [1,50,dim] 展平相同） */
        @Synchronized fun run(x: FloatArray): FloatArray {
            require(x.size == n) { "HuBERT NPU 输入 ${x.size} ≠ $n" }
            ins[0].writeFloat(x); MtkVocoder.infer { m.run(ins, outs) }; return outs[0].readFloat()
        }
        override fun close() {
            ins.forEach { runCatching { it.close() } }; outs.forEach { runCatching { it.close() } }
            runCatching { m.close() }; runCatching { env.close() }
        }
    }

    private fun cosine(a: FloatArray, b: FloatArray, dim: Int): Double {
        val t = minOf(a.size, b.size) / dim; var sum = 0.0
        for (i in 0 until t) {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (j in 0 until dim) { val x = a[i * dim + j].toDouble(); val y = b[i * dim + j].toDouble(); ab += x * y; aa += x * x; bb += y * y }
            sum += ab / kotlin.math.sqrt(aa * bb + 1e-30)
        }
        return sum / maxOf(t, 1)
    }

    /**
     * 打开天玑 NPU 版 HuBERT。dim = 256（v1）或 768（v2）；samples = 校验用的 16320 采样输入；ref = CPU 版输出（同布局）。
     * 文件放在 hubert 文件旁：<stem>.mtkhub2_v1|v2_（mtkhub2：修 int32_data 零点后改名，旧失败记录自动作废）<VERSION>.tflite / .cache/ / .json
     */
    private fun baseOf(src: File, dim: Int) = File(src.parentFile, src.name.removeSuffix(".onnx") + ".mtkhub2_${if (dim == 256) "v1" else "v2"}_${MtkVocoder.VERSION}")

    /** 这个维度已编译（缓存完整）且校验通过（热切换音色时只在这种情况下当场换 NPU，不当场编译） */
    fun ready(src: File, dim: Int): Boolean {
        if (!MtkVocoder.supported) return false
        val base = baseOf(src, dim)
        val meta = File(base.path + ".json"); val cache = File(base.path + ".cache")
        return File(base.path + ".tflite").isFile && File(cache.path + ".ok").isFile && meta.isFile &&
            runCatching { org.json.JSONObject(meta.readText()).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun open(src: File, dim: Int, samples: List<FloatArray>, ref: (FloatArray) -> FloatArray): Hub? {
        if (!MtkVocoder.supported) return null
        val base = baseOf(src, dim)
        val meta = File(base.path + ".json")
        if (!MtkVocoder.crashEnter(base, meta, "天玑 NPU HuBERT")) return null
        try { return openBody(src, dim, base, meta, samples, ref) } finally { MtkVocoder.crashExit(base) }
    }

    private fun openBody(src: File, dim: Int, base: File, meta: File, samples: List<FloatArray>, ref: (FloatArray) -> FloatArray): Hub? {
        val lib = MtkVocoder.libDir() ?: run { L.w("天玑 NPU HuBERT：找不到 LiteRT 联发科库"); return null }
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        if (mj?.optBoolean("ok", true) == false) { L.w("天玑 NPU HuBERT：之前判定不可用（${mj.optString("why")}）；删除 ${meta.name} 可重试"); return null }
        val soc = MtkVocoder.soc()
        val tfl = File(base.path + ".tflite"); val cache = File(base.path + ".cache")
        fun bad(why: String, e: Throwable? = null): Hub? {
            if (e != null) L.e("天玑 NPU HuBERT：$why", e) else L.w("天玑 NPU HuBERT：$why")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", false).put("why", why + (e?.message?.take(160)?.let { "：$it" } ?: "")).put("soc", soc).toString()) }
            return null
        }
        var writeMs = 0L
        if (!tfl.isFile || tfl.length() == 0L) {
            val t0 = System.nanoTime()
            val nOps = try { writeTflite(src, dim == 256, tfl) } catch (e: Throwable) { tfl.delete(); return bad("写图失败", e) }
            writeMs = (System.nanoTime() - t0) / 1_000_000
            L.i("天玑 NPU HuBERT：已写出 ${tfl.name}（${tfl.length() shr 20} MB，$nOps 个算子，${writeMs}ms）")
            cache.deleteRecursively()
        }
        MtkVocoder.cacheGuard(cache, "天玑 NPU HuBERT")
        cache.mkdirs()
        val fresh = cache.listFiles().isNullOrEmpty()
        runCatching { android.system.Os.setenv("TMPDIR", File(cache.parentFile, ".npu_tmp").apply { mkdirs() }.absolutePath, true) }
        val t1 = System.nanoTime()
        val held = MtkVocoder.loadGate(fresh, "天玑 NPU HuBERT")
        val opts = mapOf(Environment.Option.DispatchLibraryDir to lib, Environment.Option.CompilerPluginLibraryDir to lib)
        val env = try { Environment.create(CacheCtx(cache), opts, true) } catch (e: Throwable) { MtkVocoder.unloadGate(held); L.e("天玑 NPU HuBERT：LiteRT 环境创建失败", e); return null }
        val m = try { CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env) } catch (e: Throwable) { MtkVocoder.unloadGate(held);
            runCatching { env.close() }; cache.deleteRecursively(); return bad("建模型失败（$soc）", e)
        }
        MtkVocoder.unloadGate(held)
        val loadMs = (System.nanoTime() - t1) / 1_000_000
        val cacheMb = (cache.walkTopDown().filter { it.isFile }.sumOf { it.length() } shr 20)
        val hub = try { Hub(env, m, dim, "") } catch (e: Throwable) { runCatching { m.close() }; runCatching { env.close() }; return bad("建输入输出缓冲失败", e) }
        val runMs = try {
            val x = samples.first(); hub.run(x)
            List(3) { val a = System.nanoTime(); hub.run(x); (System.nanoTime() - a) / 1e6 }.sorted()[1]
        } catch (e: Throwable) { hub.close(); cache.deleteRecursively(); return bad("试跑失败（$soc）", e) }
        hub.desc = "天玑 NPU（LiteRT ${MtkVocoder.VERSION.substringAfter('-')}）fp16 · $soc · ${if (dim == 256) "v1" else "v2"} · " +
            (if (fresh) "首次编译 ${loadMs}ms" else "从缓存加载 ${loadMs}ms") + " · 缓存 $cacheMb MB · 单次 %.1fms".format(runMs) +
            (if (writeMs > 0) " · 写图 ${writeMs}ms" else "")
        L.i("天玑 NPU HuBERT：${hub.desc}")
        if (mj == null) {
            val each = ArrayList<String>()
            val cos = try {
                samples.map { x -> cosine(ref(x), hub.run(x), dim).also { each += "%.4f".format(it) } }.average()
            } catch (e: Throwable) { hub.close(); return bad("校验出错", e) }
            val ok = cos >= CHECK_COS
            val why = "与 CPU 版平均余弦 ${"%.4f".format(cos)}（${samples.size} 组 ${each.joinToString("/")}，阈值 $CHECK_COS）"
            L.i("天玑 NPU HuBERT 校验：$why → ${if (ok) "通过" else "不通过"}")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("cos", cos).put("soc", soc).put("runMs", runMs).toString()) }
            if (!ok) { hub.close(); cache.deleteRecursively(); tfl.delete(); return null }
        }
        MtkVocoder.cacheOk(cache)
        return hub
    }
}
