package com.taocrypt.micmask

import com.google.flatbuffers.FlatBufferBuilder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * 人声分离（nvs-m-v1）上天玑 NPU：把 ORT 常量折叠后的静态 ONNX 图（[VocalSepNpu.fold] 在手机上生成，结构来自 APK 里的模板、
 * 权重来自用户的 .pte，折叠结果只放 filesDir，不进 APK / 仓库）在手机上直接写成 .tflite，交给 LiteRT + 联发科编译插件以 fp16 跑。
 * 写法照 [MtkHubert]（手写 FlatBuffer，用 [MtkVocoder.G] / [MtkVocoder.write]）。
 *
 * 折叠后的图只有 15 种算子（Reshape Mul Add MatMul Transpose Slice Conv Div Sub Gemm Concat Erf Sqrt Softmax ConvTranspose），
 * 这里逐个映射成 LiteRT 内置算子：
 *  - 布局：每个张量记「物理存放 = 逻辑张量按 q 转置」。ONNX 的 Transpose 只改 q，不出算子；卷积要 NHWC，Reshape / MatMul / Gemm
 *    要原布局，到这些地方才真正插 TRANSPOSE（同一张量同一布局只转一次）。模型的 Transformer 段本来就是 [.., H, W, C]，
 *    所以卷积段和注意力段之间的 NCHW→NHWC 大多被抵掉；
 *  - Conv：普通 → CONV_2D（NHWC，pads 全 0 = VALID，对称 (k-1)/2 = SAME）；depthwise 3×3 → DEPTHWISE_CONV_2D；
 *    分组 1×1（频带切分头尾，group 4–24）→ 原布局 RESHAPE [g, cin/g, H·W] + BATCH_MATMUL（常量权重 [g, cout/g, cin/g] 在左）+ ADD 偏置 + RESHAPE；
 *  - ConvTranspose：1×1 stride 1 → CONV_2D；k = stride、pads 0 → TRANSPOSE_CONV VALID；
 *  - Gemm → FULLY_CONNECTED；MatMul：右边是常量 [K,1] 且全为 1/K（折叠后的 LayerNorm 求均值）→ MEAN(keep_dims)，
 *    右边是其它常量 → （RESHAPE 成二维）FULLY_CONNECTED，两边都是激活 → BATCH_MATMUL；
 *  - Div(x, √2) → Erf → Add 1 → Mul x → Mul 0.5 整段认成内置 GELU（approximate = false），不展开 Erf；
 *    其余 Add / Sub / Mul / Div → ADD / SUB / MUL / DIV（除以常量改乘倒数），常量按张量布局转置后广播；
 *  - Slice → SLICE，Concat → CONCATENATION（轴按布局换算），Softmax → SOFTMAX（只在物理最后一维），Sqrt → SQRT；
 *  - BatchNormalization 在 ORT 折叠时已经并进 Conv（图里不出现）。
 * test9：天玑也用图变体（[VocalSepNpu.MTK_VARIANT]，默认 as）：先由 VocalSepNpuGraph 在 ONNX 上改写 GELU（同骁龙），这里再把改写出的
 * Abs / Exp / Relu / Tanh / Sigmoid / Reciprocal（DIV 1/x）/ Clip（MAXIMUM + MINIMUM）映射成内置算子；原生变体（n）仍是内置 GELU。
 * 沙箱验证（2026-12-27，随机权重 .pte，BN 方差取正；ORT 1.32 折叠出 944 节点；本转换写出 973 个算子：TRANSPOSE 86、GELU 24、MEAN 40）：
 * LiteRT CPU 解释器（ai-edge-litert，fp32）对 ORT CPU fp32 两组合成输入 SNR 128.3 / 128.5 dB；小号合成图（单测里的 mini）165 / 167 dB。
 * fp16 在联发科 NPU 上的精度、编译器能否吃下整图（尤其常量在左的 BATCH_MATMUL、四维广播 DIV、GELU）未经天玑真机验证。
 */
object VocalSepTflite {
    // ---------------------------------------------------------------- 读 ONNX（含外部数据；只读用到的字段）

    /** 常量张量：形状 + 按扁平下标取值（float 或 int64，都按 Double 取） */
    class Cst(val shape: IntArray, val type: Int, private val buf: ByteBuffer?, private val off: Int, private val longs: LongArray? = null,
              private val floats: FloatArray? = null) {
        val size: Int get() = shape.fold(1) { a, b -> a * b }
        fun f(i: Int): Float = when {
            floats != null -> floats[i]
            longs != null -> longs[i].toFloat()
            type == 1 -> buf!!.getFloat(off + 4 * i)
            type == 7 -> buf!!.getLong(off + 8 * i).toFloat()
            type == 6 -> buf!!.getInt(off + 4 * i).toFloat()
            else -> error("不支持的常量类型 $type")
        }
        fun l(i: Int): Long = when {
            longs != null -> longs[i]
            type == 7 -> buf!!.getLong(off + 8 * i)
            type == 6 -> buf!!.getInt(off + 4 * i).toLong()
            else -> f(i).toLong()
        }
        fun longsAll() = LongArray(size) { l(it) }
    }

    class Attr(val name: String, val f: Float? = null, val i: Long? = null, val ints: LongArray? = null, val s: String? = null)
    class Node(val op: String, val inputs: List<String>, val outputs: List<String>, val attrs: Map<String, Attr>, val domain: String) {
        fun i(n: String, d: Long): Long = attrs[n]?.i ?: d
        fun f(n: String, d: Float): Float = attrs[n]?.f ?: d
        fun ints(n: String): LongArray? = attrs[n]?.ints
    }

    class Graph(val nodes: List<Node>, val inits: Map<String, Cst>, val inputs: List<Pair<String, IntArray>>, val outputs: List<String>)

    private class Pr(val b: ByteBuffer) {
        var p = 0
        fun varint(): Long { var r = 0L; var sh = 0; while (true) { val x = b.get(p++).toInt() and 0xff; r = r or ((x and 0x7f).toLong() shl sh); if (x < 0x80) return r; sh += 7 } }
        /** 遍历 [from,to) 的字段：f(num, wire, 值起点, 值终点, varint 值) */
        inline fun each(from: Int, to: Int, f: (Int, Int, Int, Int, Long) -> Unit) {
            p = from
            while (p < to) {
                val tag = varint(); val num = (tag ushr 3).toInt(); val w = (tag and 7).toInt()
                when (w) {
                    0 -> { val s = p; val v = varint(); val e = p; f(num, w, s, e, v); p = e }
                    1 -> { val s = p; f(num, w, s, s + 8, 0); p = s + 8 }
                    5 -> { val s = p; f(num, w, s, s + 4, 0); p = s + 4 }
                    2 -> { val len = varint().toInt(); val s = p; f(num, w, s, s + len, 0); p = s + len }
                    else -> error("不支持的 protobuf wire type $w")
                }
            }
        }
        fun str(s: Int, e: Int): String { val a = ByteArray(e - s); for (i in a.indices) a[i] = b.get(s + i); return String(a, Charsets.UTF_8) }
        fun varints(s: Int, e: Int): LongArray { val save = p; p = s; val out = ArrayList<Long>(); while (p < e) out += varint(); p = save; return out.toLongArray() }
    }

    private fun map(f: File): ByteBuffer = java.io.RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
        .order(ByteOrder.LITTLE_ENDIAN)

    /** 读 ONNX；外部数据（location 相对模型所在目录）按文件内存映射，不进 Java 堆 */
    fun read(f: File): Graph {
        val b = map(f)
        val r = Pr(b)
        val ext = HashMap<String, ByteBuffer>()
        var gs = -1; var ge = -1
        r.each(0, b.capacity()) { num, w, s, e, _ -> if (num == 7 && w == 2) { gs = s; ge = e } }
        require(gs >= 0) { "ONNX 里没有 graph" }
        val nodeR = ArrayList<IntArray>(); val initR = ArrayList<IntArray>(); val inR = ArrayList<IntArray>(); val outR = ArrayList<IntArray>()
        r.each(gs, ge) { num, w, s, e, _ -> if (w == 2) when (num) { 1 -> nodeR += intArrayOf(s, e); 5 -> initR += intArrayOf(s, e); 11 -> inR += intArrayOf(s, e); 12 -> outR += intArrayOf(s, e) } }
        val nodes = nodeR.map { (s0, e0) -> readNode(r, s0, e0) }
        val inits = HashMap<String, Cst>()
        for ((s0, e0) in initR.map { it[0] to it[1] }) {
            val dims = ArrayList<Int>(); var type = 0; var name = ""; var rawS = -1; var rawE = -1
            val extKv = HashMap<String, String>(); var loc = 0
            val packedDims = ArrayList<IntArray>(); val fdata = ArrayList<IntArray>(); val i64 = ArrayList<IntArray>(); val i64v = ArrayList<Long>()
            val kvs = ArrayList<IntArray>()
            r.each(s0, e0) { num, w, s, e, v ->
                when {
                    num == 1 && w == 0 -> dims += v.toInt()
                    num == 1 && w == 2 -> packedDims += intArrayOf(s, e)
                    num == 2 && w == 0 -> type = v.toInt()
                    num == 4 && w == 2 -> fdata += intArrayOf(s, e)
                    num == 7 && w == 2 -> i64 += intArrayOf(s, e)
                    num == 7 && w == 0 -> i64v += v
                    num == 8 && w == 2 -> name = r.str(s, e)
                    num == 9 && w == 2 -> { rawS = s; rawE = e }
                    num == 13 && w == 2 -> kvs += intArrayOf(s, e)
                    num == 14 && w == 0 -> loc = v.toInt()
                }
            }
            for (x in packedDims) r.varints(x[0], x[1]).forEach { dims += it.toInt() }
            for (x in kvs) {
                var k = ""; var vv = ""
                val save = r.p
                r.each(x[0], x[1]) { num, w, s, e, _ -> if (w == 2) { if (num == 1) k = r.str(s, e) else if (num == 2) vv = r.str(s, e) } }
                r.p = save
                extKv[k] = vv
            }
            for (x in i64) i64v.addAll(r.varints(x[0], x[1]).toList())
            val shape = dims.toIntArray()
            val c = when {
                loc == 1 -> {
                    val lf = File(f.parentFile, extKv["location"] ?: error("$name 外部数据没有 location"))
                    val eb = ext.getOrPut(lf.path) { map(lf) }
                    Cst(shape, type, eb, (extKv["offset"] ?: "0").toLong().toInt())
                }
                rawS >= 0 -> Cst(shape, type, b, rawS)
                fdata.isNotEmpty() -> { val x = fdata[0]; Cst(shape, type, null, 0, floats = FloatArray((x[1] - x[0]) / 4) { b.getFloat(x[0] + 4 * it) }) }
                i64v.isNotEmpty() -> Cst(shape, type, null, 0, longs = i64v.toLongArray())
                else -> Cst(shape, type, null, 0, floats = FloatArray(0))
            }
            if (name.isNotEmpty()) inits[name] = c
        }
        val inputs = inR.mapNotNull { (s0, e0) -> readVi(r, s0, e0) }.filter { it.first !in inits }
        val outputs = outR.mapNotNull { (s0, e0) -> readVi(r, s0, e0)?.first }
        return Graph(nodes, inits, inputs, outputs)
    }

    private fun readNode(r: Pr, s0: Int, e0: Int): Node {
        val ins = ArrayList<String>(); val outs = ArrayList<String>(); var op = ""; var dom = ""
        val attrR = ArrayList<IntArray>()
        r.each(s0, e0) { num, w, s, e, _ ->
            if (w == 2) when (num) { 1 -> ins += r.str(s, e); 2 -> outs += r.str(s, e); 4 -> op = r.str(s, e); 5 -> attrR += intArrayOf(s, e); 7 -> dom = r.str(s, e) }
        }
        val attrs = HashMap<String, Attr>()
        for (x in attrR) {
            var name = ""; var fv: Float? = null; var iv: Long? = null; var sv: String? = null
            val ints = ArrayList<Long>(); var hasInts = false
            r.each(x[0], x[1]) { num, w, s, e, v ->
                when {
                    num == 1 && w == 2 -> name = r.str(s, e)
                    num == 2 && w == 5 -> fv = r.b.getFloat(s)
                    num == 3 && w == 0 -> iv = v
                    num == 4 && w == 2 -> sv = r.str(s, e)
                    num == 8 && w == 0 -> { ints += v; hasInts = true }
                    num == 8 && w == 2 -> { ints.addAll(r.varints(s, e).toList()); hasInts = true }
                }
            }
            attrs[name] = Attr(name, fv, iv, if (hasInts) ints.toLongArray() else null, sv)
        }
        return Node(op, ins, outs, attrs, dom)
    }

    private fun readVi(r: Pr, s0: Int, e0: Int): Pair<String, IntArray>? {
        var name = ""; var tS = -1; var tE = -1
        r.each(s0, e0) { num, w, s, e, _ -> if (w == 2) { if (num == 1) name = r.str(s, e) else if (num == 2) { tS = s; tE = e } } }
        if (name.isEmpty()) return null
        val dims = ArrayList<Int>()
        if (tS >= 0) {
            var ttS = -1; var ttE = -1
            r.each(tS, tE) { num, w, s, e, _ -> if (num == 1 && w == 2) { ttS = s; ttE = e } }
            if (ttS >= 0) {
                var shS = -1; var shE = -1
                r.each(ttS, ttE) { num, w, s, e, _ -> if (num == 2 && w == 2) { shS = s; shE = e } }
                if (shS >= 0) {
                    val dimR = ArrayList<IntArray>()
                    r.each(shS, shE) { num, w, s, e, _ -> if (num == 1 && w == 2) dimR += intArrayOf(s, e) }
                    for (d in dimR) { var dv = -1L; r.each(d[0], d[1]) { num, w, _, _, v -> if (num == 1 && w == 0) dv = v }; dims += dv.toInt() }
                }
            }
        }
        return name to dims.toIntArray()
    }

    // ---------------------------------------------------------------- 布局与转置的纯函数（单测覆盖）

    fun inv(p: IntArray): IntArray { val r = IntArray(p.size); for (i in p.indices) r[p[i]] = i; return r }
    fun ident(n: Int) = IntArray(n) { it }
    fun isIdent(p: IntArray) = p.indices.all { p[it] == it }
    fun permShape(s: IntArray, p: IntArray) = IntArray(p.size) { s[p[it]] }
    /** 逻辑张量 L 存成 phys = L.permute(q)；做 ONNX Transpose(perm) 后，同一物理张量对新逻辑张量的 q */
    fun afterTranspose(q: IntArray, perm: IntArray): IntArray { val pi = inv(perm); return IntArray(q.size) { pi[q[it]] } }
    /** 物理从 q 布局换到 t 布局要做的 TRANSPOSE perm */
    fun relayout(q: IntArray, t: IntArray): IntArray { val qi = inv(q); return IntArray(t.size) { qi[t[it]] } }

    /** 把逻辑形状 [shape] 的数据（get(扁平下标)）按 perm 转置后逐个交给 put（行优先） */
    fun forPermuted(shape: IntArray, perm: IntArray, get: (Int) -> Float, put: (Float) -> Unit) {
        val n = shape.size
        if (n == 0) { put(get(0)); return }
        val st = IntArray(n); var acc = 1
        for (i in n - 1 downTo 0) { st[i] = acc; acc *= shape[i] }
        val os = permShape(shape, perm); val ost = IntArray(n) { st[perm[it]] }
        val idx = IntArray(n); var src = 0
        val total = acc
        for (k in 0 until total) {
            put(get(src))
            var d = n - 1
            while (d >= 0) {
                idx[d]++; src += ost[d]
                if (idx[d] < os[d]) break
                src -= ost[d] * os[d]; idx[d] = 0; d--
            }
        }
    }

    /** ONNX 广播形状 */
    fun bcast(a: IntArray, b: IntArray): IntArray {
        val n = maxOf(a.size, b.size)
        return IntArray(n) { i ->
            val x = a.getOrElse(i - (n - a.size)) { 1 }; val y = b.getOrElse(i - (n - b.size)) { 1 }
            require(x == y || x == 1 || y == 1) { "广播形状不合：${a.toList()} 与 ${b.toList()}" }
            maxOf(x, y)
        }
    }

    /** Reshape 目标形状（0 = 照抄，-1 = 推断） */
    fun reshapeTo(src: IntArray, t: LongArray): IntArray {
        val total = src.fold(1L) { a, b -> a * b }
        val out = IntArray(t.size) { i -> when (val v = t[i]) { 0L -> src[i]; -1L -> -1; else -> v.toInt() } }
        val neg = out.indexOf(-1)
        if (neg >= 0) { val known = out.filter { it != -1 }.fold(1L) { a, b -> a * b }; out[neg] = (total / known).toInt() }
        require(out.fold(1L) { a, b -> a * b } == total) { "Reshape ${src.toList()} → ${t.toList()} 元素数不符" }
        return out
    }

    // ---------------------------------------------------------------- 转换

    private const val ADD = 0; private const val CONCAT = 2; private const val CONV = 3; private const val DWCONV = 4; private const val FC = 9
    private const val MUL = 18; private const val RESHAPE = 22; private const val SOFTMAX = 25; private const val TRANSPOSE = 39; private const val MEAN = 40
    private const val SUB = 41; private const val DIV = 42; private const val SLICE = 65; private const val TCONV = 67; private const val SQRT = 75
    private const val BMM = 126; private const val GELU = 150
    // test9：图变体（VocalSepNpuGraph 改写过的 GELU）用到的一元 / 截断算子
    private const val LOGISTIC = 14; private const val RELU = 19; private const val TANH = 28; private const val EXP = 47
    private const val MAXIMUM = 55; private const val MINIMUM = 57; private const val ABS = 101

    /** 激活值：G 里的张量序号 + 逻辑形状 + 布局 q（phys = logical.permute(q)） */
    private class V(val t: Int, val shape: IntArray, val q: IntArray) {
        val rank get() = shape.size
        val physShape get() = permShape(shape, q)
    }

    class Stats(val ops: Int, val transposes: Int, val byOp: Map<String, Int>, val gelu: Int, val mean: Int)

    private class Conv(val g: MtkVocoder.G, val gr: Graph) {
        val vals = HashMap<String, V>()
        val consumers = HashMap<String, MutableList<Node>>()
        val done = HashSet<Node>()
        /** 同一张量换布局只转一次 */
        private val relaid = HashMap<String, V>()
        var transposes = 0; var gelus = 0; var means = 0
        val byOp = HashMap<String, Int>()

        fun cst(n: String): Cst? = gr.inits[n]
        fun v(n: String): V = vals[n] ?: error("张量 $n 还没算出（或是常量）")
        private fun opCode(code: Int, ins: IntArray, physShape: IntArray, optType: Int = 0, opt: ((FlatBufferBuilder) -> Int)? = null): Int {
            val y = g.act("t", physShape); g.ops += MtkVocoder.Op(code, ins, intArrayOf(y), optType, opt); return y
        }
        private val empty1: (FlatBufferBuilder) -> Int = { fb -> fb.startTable(1); fb.endTable() }
        private val empty2: (FlatBufferBuilder) -> Int = { fb -> fb.startTable(2); fb.endTable() }
        fun i32(xs: IntArray, shape: IntArray = intArrayOf(xs.size)) =
            g.add(MtkVocoder.Tn("c_${g.n++}", shape, 2, xs.size * 4) { bb -> xs.forEach { bb.putInt(it) } })
        fun floats(shape: IntArray, count: Int, fill: (ByteBuffer) -> Unit) = g.floats("w", shape, count, fill)

        /** 换到布局 t（同一张量同一布局缓存） */
        fun lay(name: String, x: V, t: IntArray): V {
            if (x.q.contentEquals(t)) return x
            val key = name + "@" + t.joinToString(",")
            relaid[key]?.let { return it }
            val p = relayout(x.q, t)
            val y = opCode(TRANSPOSE, intArrayOf(x.t, i32(p)), permShape(x.physShape, p))
            transposes++
            return V(y, x.shape, t).also { relaid[key] = it }
        }
        fun std(name: String) = v(name).let { lay(name, it, ident(it.rank)) }
        fun nhwc(name: String) = v(name).let { require(it.rank == 4) { "$name 不是四维" }; lay(name, it, intArrayOf(0, 2, 3, 1)) }

        /** 常量按逻辑形状广播到 rank 维、再按 q 转置，写成 G 里的 float 张量；标量写成 [] */
        fun constFor(c: Cst, rank: Int, q: IntArray, k: Float = 1f, recip: Boolean = false): Int {
            val tr: (Float) -> Float = { x -> (if (recip) 1f / x else x) * k }
            if (c.size == 1) return g.floats("s", IntArray(0), 1) { it.putFloat(tr(c.f(0))) }
            require(c.shape.size <= rank) { "常量 ${c.shape.toList()} 比激活维数 $rank 多" }
            val s = IntArray(rank) { i -> c.shape.getOrElse(i - (rank - c.shape.size)) { 1 } }
            return g.floats("k", permShape(s, q), c.size) { bb -> forPermuted(s, q, { c.f(it) }) { bb.putFloat(tr(it)) } }
        }

        fun set(name: String, x: V) { vals[name] = x }

        fun binary(n: Node, code: Int, optType: Int, opt: (FlatBufferBuilder) -> Int) {
            val a = n.inputs[0]; val b = n.inputs[1]
            val ca = cst(a); val cb = cst(b)
            val out = when {
                ca == null && cb == null -> {
                    var x = v(a); var y = v(b)
                    if (x.rank != y.rank || !x.q.contentEquals(y.q)) {
                        // 同维数时把第二个换成第一个的布局，否则都回原布局再广播
                        if (x.rank == y.rank) y = lay(b, y, x.q) else { x = std(a); y = std(b) }
                    }
                    val sh = bcast(x.shape, y.shape)
                    V(opCode(code, intArrayOf(x.t, y.t), permShape(sh, x.q), optType, opt), sh, x.q)
                }
                cb != null -> {
                    val x = v(a)
                    val sh = bcast(x.shape, cb.shape); require(sh.size == x.rank) { "常量 ${cb.shape.toList()} 比激活 ${x.shape.toList()} 维数多" }
                    val (cc, oc, oo) = if (code == DIV) Triple(constFor(cb, x.rank, x.q, recip = true), MUL, 21) else Triple(constFor(cb, x.rank, x.q), code, optType)
                    V(opCode(oc, intArrayOf(x.t, cc), permShape(sh, x.q), oo, if (oc == MUL) empty1 else opt), sh, x.q)
                }
                else -> {
                    val y = v(b)
                    val sh = bcast(ca!!.shape, y.shape); require(sh.size == y.rank) { "常量 ${ca.shape.toList()} 比激活维数多" }
                    V(opCode(code, intArrayOf(constFor(ca, y.rank, y.q), y.t), permShape(sh, y.q), optType, opt), sh, y.q)
                }
            }
            set(n.outputs[0], out)
        }

        private fun only(name: String): Node? = consumers[name]?.singleOrNull()
        private fun isC(name: String, value: Float, tol: Float = 1e-4f) = cst(name)?.let { it.size == 1 && kotlin.math.abs(it.f(0) - value) <= tol * maxOf(1f, kotlin.math.abs(value)) } == true

        /** Div(x, √2) → Erf → Add(·, 1) → Mul(x, ·) → Mul(·, 0.5)：返回最后一个 Mul，认不出为 null */
        fun geluChain(div: Node): List<Node>? {
            if (div.op != "Div" || !isC(div.inputs[1], 1.4142135f)) return null
            val x = div.inputs[0]
            val erf = only(div.outputs[0])?.takeIf { it.op == "Erf" } ?: return null
            val add = only(erf.outputs[0])?.takeIf { it.op == "Add" && (isC(it.inputs[1], 1f) || isC(it.inputs[0], 1f)) } ?: return null
            val m1 = only(add.outputs[0])?.takeIf { it.op == "Mul" && (it.inputs[0] == x || it.inputs[1] == x) } ?: return null
            val m2 = only(m1.outputs[0])?.takeIf { it.op == "Mul" && (isC(it.inputs[1], 0.5f) || isC(it.inputs[0], 0.5f)) } ?: return null
            return listOf(div, erf, add, m1, m2)
        }

        fun run(): Pair<Int, Stats> {
            for (n in gr.nodes) for (i in n.inputs) consumers.getOrPut(i) { ArrayList() } += n
            for ((name, shape) in gr.inputs) set(name, V(g.input(name, shape), shape, ident(shape.size)))
            for (n in gr.nodes) {
                if (n in done) continue
                require(n.domain.isEmpty() || n.domain == "ai.onnx") { "不支持的算子域 ${n.domain}（${n.op}）" }
                byOp[n.op] = (byOp[n.op] ?: 0) + 1
                when (n.op) {
                    "Identity" -> set(n.outputs[0], v(n.inputs[0]))
                    "Transpose" -> {
                        val x = v(n.inputs[0]); val p = n.ints("perm")?.map { it.toInt() }?.toIntArray() ?: IntArray(x.rank) { x.rank - 1 - it }
                        set(n.outputs[0], V(x.t, permShape(x.shape, p), afterTranspose(x.q, p)))
                    }
                    "Reshape" -> {
                        val x = std(n.inputs[0]); val t = cst(n.inputs[1])?.longsAll() ?: error("Reshape 的形状不是常量")
                        val s = reshapeTo(x.shape, t)
                        set(n.outputs[0], V(opCode(RESHAPE, intArrayOf(x.t, i32(s)), s), s, ident(s.size)))
                    }
                    "Slice" -> {
                        val x = v(n.inputs[0])
                        val st = cst(n.inputs[1])!!.longsAll(); val en = cst(n.inputs[2])!!.longsAll()
                        val ax = n.inputs.getOrNull(3)?.takeIf { it.isNotEmpty() }?.let { cst(it)!!.longsAll() } ?: LongArray(st.size) { it.toLong() }
                        val sp = n.inputs.getOrNull(4)?.takeIf { it.isNotEmpty() }?.let { cst(it)!!.longsAll() } ?: LongArray(st.size) { 1 }
                        val begin = IntArray(x.rank); val size = x.shape.copyOf()
                        for (k in st.indices) {
                            require(sp[k] == 1L) { "Slice 步长 ${sp[k]} 不支持" }
                            val a = ((ax[k] + x.rank) % x.rank).toInt(); val d = x.shape[a].toLong()
                            fun norm(v: Long) = (if (v < 0) v + d else v).coerceIn(0, d)
                            val b0 = norm(st[k]); val e0 = norm(en[k]); require(e0 > b0) { "Slice 结果为空" }
                            begin[a] = b0.toInt(); size[a] = (e0 - b0).toInt()
                        }
                        val pb = permShape(begin, x.q); val ps = permShape(size, x.q)
                        set(n.outputs[0], V(opCode(SLICE, intArrayOf(x.t, i32(pb), i32(ps)), ps), size, x.q))
                    }
                    "Concat" -> {
                        val ins = n.inputs.map { v(it) }
                        val ax = ((n.i("axis", 0) + ins[0].rank) % ins[0].rank).toInt()
                        val same = ins.all { it.q.contentEquals(ins[0].q) }
                        val xs = if (same) ins else n.inputs.map { std(it) }
                        val q = xs[0].q
                        val s = xs[0].shape.copyOf(); s[ax] = xs.sumOf { it.shape[ax] }
                        val pax = inv(q)[ax]
                        set(n.outputs[0], V(opCode(CONCAT, xs.map { it.t }.toIntArray(), permShape(s, q), 10) { fb -> fb.startTable(2); fb.addInt(0, pax, 0); fb.endTable() }, s, q))
                    }
                    "Div" -> {
                        val ch = geluChain(n)
                        if (ch != null) {
                            val x = v(n.inputs[0])
                            set(ch.last().outputs[0], V(opCode(GELU, intArrayOf(x.t), x.physShape, 116, empty1), x.shape, x.q))
                            done += ch; gelus++
                        } else binary(n, DIV, 29, empty1)
                    }
                    "Add" -> binary(n, ADD, 11, empty2)
                    "Sub" -> binary(n, SUB, 28, empty2)
                    "Mul" -> binary(n, MUL, 21, empty1)
                    "Sqrt" -> { val x = v(n.inputs[0]); set(n.outputs[0], V(opCode(SQRT, intArrayOf(x.t), x.physShape), x.shape, x.q)) }
                    "Erf" -> error("Erf 不在 GELU 结构里，LiteRT 没有内置 Erf")
                    // test9：GELU 改写后的算子（A&S relu 拆分 / tanh / sigmoid 写法，见 VocalSepNpuGraph），逐个对应内置算子
                    "Abs" -> unary(n, ABS)
                    "Exp" -> unary(n, EXP)
                    "Relu" -> unary(n, RELU)
                    "Tanh" -> unary(n, TANH)
                    "Sigmoid" -> unary(n, LOGISTIC)
                    "Reciprocal" -> {
                        // 1 / x：DIV（常量 1 在左，标量广播）；LiteRT 没有单独的倒数算子
                        val x = v(n.inputs[0])
                        val one = constFor(Cst(IntArray(0), 1, null, 0, floats = floatArrayOf(1f)), x.rank, x.q)
                        set(n.outputs[0], V(opCode(DIV, intArrayOf(one, x.t), x.physShape, 29, empty1), x.shape, x.q))
                    }
                    "Clip" -> {
                        // Clip(x, min, max)（min / max 是常量标量，可省）→ MAXIMUM 再 MINIMUM
                        var x = v(n.inputs[0])
                        for ((k, code) in listOf(1 to MAXIMUM, 2 to MINIMUM)) {
                            val nm = n.inputs.getOrNull(k)?.takeIf { it.isNotEmpty() } ?: continue
                            val c = cst(nm) ?: error("Clip 的界不是常量")
                            require(c.size == 1) { "Clip 的界不是标量" }
                            x = V(opCode(code, intArrayOf(x.t, constFor(c, x.rank, x.q)), x.physShape), x.shape, x.q)
                        }
                        set(n.outputs[0], x)
                    }
                    "Softmax" -> {
                        var x = v(n.inputs[0]); val a = ((n.i("axis", -1) + x.rank) % x.rank).toInt()
                        if (inv(x.q)[a] != x.rank - 1) x = std(n.inputs[0])
                        require(inv(x.q)[a] == x.rank - 1) { "Softmax 轴 $a 不是最后一维" }
                        set(n.outputs[0], V(opCode(SOFTMAX, intArrayOf(x.t), x.physShape, 9) { fb -> fb.startTable(1); fb.addFloat(0, 1f, 0.0); fb.endTable() }, x.shape, x.q))
                    }
                    "MatMul" -> matmul(n)
                    "Gemm" -> gemm(n)
                    "Conv" -> conv(n)
                    "ConvTranspose" -> convT(n)
                    else -> error("不支持的算子 ${n.op}")
                }
            }
            val outName = gr.outputs.single()
            val y = std(outName)
            return y.t to Stats(g.ops.size, transposes, byOp, gelus, means)
        }

        private fun unary(n: Node, code: Int) { val x = v(n.inputs[0]); set(n.outputs[0], V(opCode(code, intArrayOf(x.t), x.physShape), x.shape, x.q)) }

        private fun fcOpt(): (FlatBufferBuilder) -> Int = { fb -> fb.startTable(5); fb.endTable() }

        /** x 二维 [M,K]（原布局）→ FULLY_CONNECTED，权重 w(out,in) */
        private fun fc(x: V, nOut: Int, w: (Int, Int) -> Float, bias: (Int) -> Float): V {
            val k = x.shape[1]
            val wt = floats(intArrayOf(nOut, k), nOut * k) { bb -> for (o in 0 until nOut) for (i in 0 until k) bb.putFloat(w(o, i)) }
            val bt = floats(intArrayOf(nOut), nOut) { bb -> for (o in 0 until nOut) bb.putFloat(bias(o)) }
            val s = intArrayOf(x.shape[0], nOut)
            return V(opCode(FC, intArrayOf(x.t, wt, bt), s, 8, fcOpt()), s, ident(2))
        }

        private fun reshape(x: V, s: IntArray): V {
            require(isIdent(x.q))
            if (x.shape.contentEquals(s)) return x
            return V(opCode(RESHAPE, intArrayOf(x.t, i32(s)), s), s, ident(s.size))
        }

        fun matmul(n: Node) {
            val cb = cst(n.inputs[1]); require(cst(n.inputs[0]) == null) { "MatMul 左边是常量，不支持" }
            if (cb != null) {
                require(cb.shape.size == 2) { "MatMul 常量 ${cb.shape.toList()} 不是二维" }
                val kk = cb.shape[0]; val nn = cb.shape[1]
                val x0 = v(n.inputs[0]); require(x0.shape.last() == kk) { "MatMul 形状 ${x0.shape.toList()} × ${cb.shape.toList()}" }
                if (nn == 1 && (0 until kk).all { kotlin.math.abs(cb.f(it) - 1f / kk) <= 1e-6f / kk + 1e-7f }) {
                    // 折叠后的 LayerNorm：x · (1/K) 列向量 = 沿最后一维求均值
                    val pa = inv(x0.q)[x0.rank - 1]
                    val s = x0.shape.copyOf(); s[s.size - 1] = 1
                    set(n.outputs[0], V(opCode(MEAN, intArrayOf(x0.t, i32(intArrayOf(pa))), permShape(s, x0.q), 27) { fb ->
                        fb.startTable(1); fb.addBoolean(0, true, false); fb.endTable() }, s, x0.q))
                    means++
                    return
                }
                val x = std(n.inputs[0])
                val m = x.shape.fold(1) { a, b -> a * b } / kk
                val y = fc(reshape(x, intArrayOf(m, kk)), nn, { o, i -> cb.f(i * nn + o) }, { 0f })
                val s = x.shape.copyOf(); s[s.size - 1] = nn
                set(n.outputs[0], reshape(y, s))
                return
            }
            val a = std(n.inputs[0]); val b = std(n.inputs[1])
            require(a.rank == 3 && b.rank == 3 && a.shape[0] == b.shape[0] && a.shape[2] == b.shape[1]) { "MatMul ${a.shape.toList()} × ${b.shape.toList()} 不支持" }
            val s = intArrayOf(a.shape[0], a.shape[1], b.shape[2])
            set(n.outputs[0], V(opCode(BMM, intArrayOf(a.t, b.t), s, 101) { fb -> fb.startTable(3); fb.endTable() }, s, ident(3)))
        }

        fun gemm(n: Node) {
            require(n.f("alpha", 1f) == 1f && n.f("beta", 1f) == 1f && n.i("transA", 0) == 0L) { "Gemm 参数不支持" }
            val x = std(n.inputs[0]); require(x.rank == 2)
            val w = cst(n.inputs[1]) ?: error("Gemm 权重不是常量")
            val tb = n.i("transB", 0) == 1L
            val kk = x.shape[1]; val nn = if (tb) w.shape[0] else w.shape[1]
            require((if (tb) w.shape[1] else w.shape[0]) == kk) { "Gemm 形状不符" }
            val c = n.inputs.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { cst(it) ?: error("Gemm 偏置不是常量") }
            require(c == null || c.size == nn || c.size == 1) { "Gemm 偏置形状 ${c?.shape?.toList()}" }
            set(n.outputs[0], fc(x, nn, { o, i -> if (tb) w.f(o * kk + i) else w.f(i * nn + o) }, { o -> c?.f(if (c.size == 1) 0 else o) ?: 0f }))
        }

        private fun convOpt(code: Int, same: Boolean, sw: Int, sh: Int): (FlatBufferBuilder) -> Int = if (code == DWCONV) { fb ->
            fb.startTable(7); fb.addByte(0, (if (same) 0 else 1).toByte(), 0); fb.addInt(1, sw, 0); fb.addInt(2, sh, 0); fb.addInt(3, 1, 0); fb.endTable()
        } else { fb ->
            fb.startTable(7); fb.addByte(0, (if (same) 0 else 1).toByte(), 0); fb.addInt(1, sw, 0); fb.addInt(2, sh, 0); fb.endTable()
        }

        private fun padMode(pads: LongArray?, kh: Int, kw: Int, sh: Int, sw: Int): Boolean {
            val p = pads ?: LongArray(4)
            if (p.all { it == 0L }) return false
            require(sh == 1 && sw == 1 && kh % 2 == 1 && kw % 2 == 1 && p[0] == (kh - 1) / 2L && p[2] == (kh - 1) / 2L && p[1] == (kw - 1) / 2L && p[3] == (kw - 1) / 2L) {
                "卷积填充 ${p.toList()}（k=${kh}×$kw s=${sh}×$sw）不是 VALID / SAME"
            }
            return true
        }

        fun conv(n: Node) {
            val w = cst(n.inputs[1]) ?: error("Conv 权重不是常量")
            val b = n.inputs.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { cst(it) }
            val co = w.shape[0]; val cig = w.shape[1]; val kh = w.shape[2]; val kw = w.shape[3]
            val grp = n.i("group", 1).toInt()
            val st = n.ints("strides") ?: longArrayOf(1, 1); val sh = st[0].toInt(); val sw = st[1].toInt()
            require((n.ints("dilations") ?: longArrayOf(1, 1)).all { it == 1L }) { "Conv 膨胀不支持" }
            val x0 = v(n.inputs[0]); val ci = x0.shape[1]; val hh = x0.shape[2]; val ww = x0.shape[3]
            require(cig * grp == ci) { "Conv 通道不符：输入 $ci，权重 ${w.shape.toList()}，group $grp" }
            if (grp > 1 && !(grp == ci && cig == 1 && co == ci)) {
                // 分组 1×1：原布局 [g, cin/g, H·W]，常量权重在左做 BATCH_MATMUL
                require(kh == 1 && kw == 1 && sh == 1 && sw == 1) { "分组卷积只支持 1×1" }
                val cog = co / grp
                val x = reshape(std(n.inputs[0]), intArrayOf(grp, cig, hh * ww))
                val wt = floats(intArrayOf(grp, cog, cig), co * cig) { bb -> for (i in 0 until co * cig) bb.putFloat(w.f(i)) }
                var y = V(opCode(BMM, intArrayOf(wt, x.t), intArrayOf(grp, cog, hh * ww), 101) { fb -> fb.startTable(3); fb.endTable() }, intArrayOf(grp, cog, hh * ww), ident(3))
                if (b != null) {
                    val bt = floats(intArrayOf(grp, cog, 1), co) { bb -> for (i in 0 until co) bb.putFloat(b.f(i)) }
                    y = V(opCode(ADD, intArrayOf(y.t, bt), y.shape, 11, empty2), y.shape, ident(3))
                }
                set(n.outputs[0], reshape(y, intArrayOf(1, co, hh, ww)))
                return
            }
            val same = padMode(n.ints("pads"), kh, kw, sh, sw)
            val x = nhwc(n.inputs[0])
            val oh = if (same) hh else (hh - kh) / sh + 1; val ow = if (same) ww else (ww - kw) / sw + 1
            val dw = grp > 1
            val wt = if (dw) floats(intArrayOf(1, kh, kw, co), co * kh * kw) { bb -> for (y in 0 until kh) for (xx in 0 until kw) for (c in 0 until co) bb.putFloat(w.f((c * kh + y) * kw + xx)) }
                else floats(intArrayOf(co, kh, kw, ci), co * kh * kw * ci) { bb -> for (o in 0 until co) for (y in 0 until kh) for (xx in 0 until kw) for (i in 0 until ci) bb.putFloat(w.f(((o * ci + i) * kh + y) * kw + xx)) }
            val bt = floats(intArrayOf(co), co) { bb -> for (o in 0 until co) bb.putFloat(b?.f(o) ?: 0f) }
            val code = if (dw) DWCONV else CONV
            val s = intArrayOf(1, co, oh, ow); val q = intArrayOf(0, 2, 3, 1)
            set(n.outputs[0], V(opCode(code, intArrayOf(x.t, wt, bt), permShape(s, q), if (dw) 2 else 1, convOpt(code, same, sw, sh)), s, q))
        }

        fun convT(n: Node) {
            val w = cst(n.inputs[1]) ?: error("ConvTranspose 权重不是常量")
            val b = n.inputs.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { cst(it) }
            require(n.i("group", 1) == 1L) { "分组反卷积不支持" }
            val ci = w.shape[0]; val co = w.shape[1]; val kh = w.shape[2]; val kw = w.shape[3]
            val st = n.ints("strides") ?: longArrayOf(1, 1); val sh = st[0].toInt(); val sw = st[1].toInt()
            require((n.ints("pads") ?: LongArray(4)).all { it == 0L } && (n.ints("output_padding") ?: LongArray(2)).all { it == 0L }) { "反卷积填充不支持" }
            require((n.ints("dilations") ?: longArrayOf(1, 1)).all { it == 1L }) { "反卷积膨胀不支持" }
            val x = nhwc(n.inputs[0]); require(x.shape[1] == ci) { "反卷积通道不符" }
            val hh = x.shape[2]; val ww = x.shape[3]
            // 权重 [ci][co][kh][kw] → TFLite [co][kh][kw][ci]
            val wt = floats(intArrayOf(co, kh, kw, ci), co * kh * kw * ci) { bb -> for (o in 0 until co) for (y in 0 until kh) for (xx in 0 until kw) for (i in 0 until ci) bb.putFloat(w.f(((i * co + o) * kh + y) * kw + xx)) }
            val bt = floats(intArrayOf(co), co) { bb -> for (o in 0 until co) bb.putFloat(b?.f(o) ?: 0f) }
            val q = intArrayOf(0, 2, 3, 1)
            if (kh == 1 && kw == 1 && sh == 1 && sw == 1) {
                val s = intArrayOf(1, co, hh, ww)
                set(n.outputs[0], V(opCode(CONV, intArrayOf(x.t, wt, bt), permShape(s, q), 1, convOpt(CONV, false, 1, 1)), s, q))
                return
            }
            require(kh == sh && kw == sw) { "反卷积 k=${kh}×$kw stride=${sh}×$sw 不支持（只支持 k = stride）" }
            val s = intArrayOf(1, co, hh * sh, ww * sw)
            val os = i32(permShape(s, q))
            set(n.outputs[0], V(opCode(TCONV, intArrayOf(os, wt, x.t, bt), permShape(s, q), 49) { fb ->
                fb.startTable(4); fb.addByte(0, 1.toByte(), 0); fb.addInt(1, sw, 0); fb.addInt(2, sh, 0); fb.endTable() }, s, q))
        }
    }

    /** 转换折叠后的图；返回（G、输出张量序号、统计） */
    internal fun convert(gr: Graph): Triple<MtkVocoder.G, Int, Stats> {
        val g = MtkVocoder.G()
        val c = Conv(g, gr)
        val (y, st) = c.run()
        return Triple(g, y, st)
    }

    /** 读折叠后的 [src] 写 .tflite 到 [out]；返回统计 */
    fun write(src: File, out: File): Stats {
        val gr = read(src)
        require(gr.inputs.size == 1 && gr.outputs.size == 1) { "分离图应为 1 进 1 出（${gr.inputs.size} / ${gr.outputs.size}）" }
        val (g, y, st) = convert(gr)
        MtkVocoder.write(g, y, out, "micmask_vocalsep")
        return st
    }

    fun Stats.line(): String = "$ops 个算子（TRANSPOSE $transposes，内置 GELU $gelu，均值 $mean" +
        (listOf("Exp", "Tanh", "Sigmoid").mapNotNull { k -> byOp[k]?.let { "$k $it" } }.takeIf { it.isNotEmpty() }?.joinToString("，", "，") ?: "") + "）"
}
