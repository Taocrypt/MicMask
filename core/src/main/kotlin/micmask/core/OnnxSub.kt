package micmask.core

import java.io.ByteArrayOutputStream

/**
 * test6（用户 12-28 17:10，真机 test5 新模板仍只有 15.3 / 16.6 dB）：「NPU 分离精度诊断」用的 ONNX 子图工具。纯 Kotlin，不依赖 Android / ORT，
 * JVM 单测 OnnxSubTest（环境变量 MICMASK_FOLDED 给出真实折叠图时还会对真实图做结构检查）。
 *
 * 只读写诊断需要的 protobuf 字段，其余原样拷贝：
 *  - [parse]：读 ModelProto（graph 以外的字段原样留着）、GraphProto 的 node / initializer / input / output / value_info；
 *  - [ancestors]：某些张量的全部上游节点（「输入 → 第 k 块输出」的前缀子图）；
 *  - [segments]：按「这个节点要不要强制留 CPU」把拓扑序切成连续的段（多分区：QNN 段、CPU 段交替，诊断时依次跑、在 Kotlin 里传张量）；
 *  - [build]：用选出的节点写一个独立的 ModelProto：外部数据（folded.onnx.data）里的权重**内联**进 raw_data，所以子图不依赖文件位置，
 *    可以从内存直接建会话，不写任何文件（权重来自用户的 .pte，子图只在内存 / 临时目录里，用完即删）。
 * 折叠图来自 ORT（BASIC 级别）存出的 folded.onnx，节点名保留了 PyTorch 导出时的模块路径（/split/…、/dual.0/time/attn/…、/mask/…），据此找块边界。
 */
object OnnxSub {
    class Ext(val location: String, val offset: Long, val length: Long)
    class Node(val idx: Int, val name: String, val op: String, val inputs: List<String>, val outputs: List<String>, val raw: ByteArray)
    class Init(val name: String, val raw: ByteArray, val ext: Ext?)
    class Vi(val name: String, val elemType: Int, val shape: LongArray?)
    class Model(
        val head: ByteArray,
        val graphName: String,
        /** 拓扑序 */
        val nodes: List<Node>,
        val inits: Map<String, Init>,
        val inputs: List<Vi>,
        val outputs: List<String>,
        val valueInfo: Map<String, ByteArray>,
    ) {
        private val byOut: Map<String, Node> by lazy { HashMap<String, Node>().also { m -> nodes.forEach { n -> n.outputs.forEach { if (it.isNotEmpty()) m[it] = n } } } }
        private val consumers: Map<String, List<Node>> by lazy {
            HashMap<String, MutableList<Node>>().also { m -> nodes.forEach { n -> n.inputs.forEach { if (it.isNotEmpty()) m.getOrPut(it) { ArrayList() } += n } } }
        }
        fun producer(t: String): Node? = byOut[t]
        fun consumersOf(t: String): List<Node> = consumers[t].orEmpty()
        fun node(name: String): Node? = nodes.firstOrNull { it.name == name }
    }

    // ---------------------------------------------------------------- protobuf 读

    private class F(val num: Int, val wire: Int, val start: Int, val vStart: Int, val vEnd: Int, val v: Long)

    private fun fields(b: ByteArray, from: Int, to: Int): List<F> {
        val r = ArrayList<F>()
        var p = from
        fun varint(): Long { var x = 0L; var sh = 0; while (true) { val c = b[p++].toInt() and 0xff; x = x or ((c and 0x7f).toLong() shl sh); if (c < 0x80) return x; sh += 7 } }
        while (p < to) {
            val s = p
            val tag = varint(); val num = (tag ushr 3).toInt(); val w = (tag and 7).toInt()
            when (w) {
                0 -> { val vs = p; val v = varint(); r += F(num, w, s, vs, p, v) }
                1 -> { r += F(num, w, s, p, p + 8, 0); p += 8 }
                5 -> { r += F(num, w, s, p, p + 4, 0); p += 4 }
                2 -> { val len = varint().toInt(); r += F(num, w, s, p, p + len, 0); p += len }
                else -> error("不支持的 protobuf wire type $w")
            }
        }
        return r
    }
    private fun str(b: ByteArray, f: F) = String(b, f.vStart, f.vEnd - f.vStart, Charsets.UTF_8)

    private fun parseVi(b: ByteArray, f: F): Vi {
        val fs = fields(b, f.vStart, f.vEnd)
        val name = fs.firstOrNull { it.num == 1 }?.let { str(b, it) } ?: ""
        var et = 0; var shape: LongArray? = null
        fs.firstOrNull { it.num == 2 && it.wire == 2 }?.let { tp ->
            fields(b, tp.vStart, tp.vEnd).firstOrNull { it.num == 1 && it.wire == 2 }?.let { tt ->
                for (x in fields(b, tt.vStart, tt.vEnd)) {
                    if (x.num == 1 && x.wire == 0) et = x.v.toInt()
                    if (x.num == 2 && x.wire == 2) shape = fields(b, x.vStart, x.vEnd).filter { it.num == 1 && it.wire == 2 }.map { d ->
                        fields(b, d.vStart, d.vEnd).firstOrNull { it.num == 1 && it.wire == 0 }?.v ?: -1L
                    }.toLongArray()
                }
            }
        }
        return Vi(name, et, shape)
    }

    fun parse(b: ByteArray): Model {
        val top = fields(b, 0, b.size)
        val g = top.firstOrNull { it.num == 7 && it.wire == 2 } ?: error("没有 graph")
        val head = ByteArrayOutputStream().apply { top.filter { it !== g }.forEach { write(b, it.start, it.vEnd - it.start) } }.toByteArray()
        var gName = "g"
        val nodes = ArrayList<Node>(); val inits = LinkedHashMap<String, Init>(); val ins = ArrayList<Vi>(); val outs = ArrayList<String>()
        val vis = HashMap<String, ByteArray>()
        for (x in fields(b, g.vStart, g.vEnd)) when (x.num) {
            1 -> {
                val fs = fields(b, x.vStart, x.vEnd)
                nodes += Node(nodes.size, fs.firstOrNull { it.num == 3 }?.let { str(b, it) } ?: "", fs.firstOrNull { it.num == 4 }?.let { str(b, it) } ?: "",
                    fs.filter { it.num == 1 }.map { str(b, it) }, fs.filter { it.num == 2 }.map { str(b, it) }, b.copyOfRange(x.vStart, x.vEnd))
            }
            2 -> gName = str(b, x)
            5 -> {
                val fs = fields(b, x.vStart, x.vEnd)
                val name = fs.firstOrNull { it.num == 8 }?.let { str(b, it) } ?: ""
                val external = fs.any { it.num == 14 && it.wire == 0 && it.v == 1L }
                var ext: Ext? = null
                if (external) {
                    var loc = ""; var off = 0L; var len = -1L
                    for (e in fs.filter { it.num == 13 && it.wire == 2 }) {
                        val kv = fields(b, e.vStart, e.vEnd)
                        val k = kv.firstOrNull { it.num == 1 }?.let { str(b, it) }; val v = kv.firstOrNull { it.num == 2 }?.let { str(b, it) } ?: ""
                        when (k) { "location" -> loc = v; "offset" -> off = v.toLong(); "length" -> len = v.toLong() }
                    }
                    ext = Ext(loc, off, len)
                }
                inits[name] = Init(name, b.copyOfRange(x.vStart, x.vEnd), ext)
            }
            11 -> ins += parseVi(b, x)
            12 -> outs += parseVi(b, x).name
            13 -> { val vi = parseVi(b, x); vis[vi.name] = b.copyOfRange(x.vStart, x.vEnd) }
        }
        // 图输入里也列了常量的（老格式）去掉
        val realIns = ins.filter { it.name !in inits }
        return Model(head, gName, topo(nodes, inits.keys + realIns.map { it.name }.toSet()), inits, realIns, outs, vis)
    }

    /** Kahn 拓扑排序，同层按原顺序（ORT 存出的图本来就是拓扑序，这里只是保险） */
    private fun topo(nodes: List<Node>, avail0: Set<String>): List<Node> {
        val produced = HashSet<String>(); nodes.forEach { n -> produced += n.outputs }
        val avail = HashSet<String>(avail0)
        val left = ArrayList(nodes); val out = ArrayList<Node>(nodes.size)
        while (left.isNotEmpty()) {
            val it = left.iterator(); var moved = false
            while (it.hasNext()) {
                val n = it.next()
                if (n.inputs.all { i -> i.isEmpty() || i in avail || i !in produced }) { out += n; avail += n.outputs; it.remove(); moved = true }
            }
            if (!moved) error("图里有环或缺输入（剩 ${left.size} 个节点，第一个 ${left.first().name}）")
        }
        return out.mapIndexed { i, n -> Node(i, n.name, n.op, n.inputs, n.outputs, n.raw) }
    }

    // ---------------------------------------------------------------- 选节点

    /** [targets] 的全部上游节点（拓扑序下标） */
    fun ancestors(m: Model, targets: Collection<String>): List<Int> {
        val keep = HashSet<Int>(); val stack = ArrayDeque(targets.toList())
        while (stack.isNotEmpty()) {
            val t = stack.removeLast()
            val n = m.producer(t) ?: continue
            if (keep.add(n.idx)) n.inputs.forEach { if (it.isNotEmpty()) stack.addLast(it) }
        }
        return keep.sorted()
    }

    class Seg(val cpu: Boolean, val nodes: List<Int>, val inputs: List<String>, val outputs: List<String>)

    /** 按 [cpu]（节点下标 → 是否强制留 CPU）把拓扑序切成连续段；每段的输入 = 段外产生（或图输入）的张量，输出 = 后面的段或图输出要用的张量 */
    fun segments(m: Model, cpu: (Node) -> Boolean): List<Seg> {
        val groups = ArrayList<Pair<Boolean, MutableList<Int>>>()
        for (n in m.nodes) { val c = cpu(n); if (groups.isEmpty() || groups.last().first != c) groups += c to ArrayList(); groups.last().second += n.idx }
        val segOf = IntArray(m.nodes.size); groups.forEachIndexed { gi, g -> g.second.forEach { segOf[it] = gi } }
        val graphOut = m.outputs.toSet()
        return groups.mapIndexed { gi, (c, idx) ->
            val inSeg = HashSet<String>(); idx.forEach { inSeg += m.nodes[it].outputs }
            val ins = LinkedHashSet<String>()
            idx.forEach { i -> m.nodes[i].inputs.forEach { t -> if (t.isNotEmpty() && t !in inSeg && t !in m.inits) ins += t } }
            val outs = LinkedHashSet<String>()
            idx.forEach { i -> m.nodes[i].outputs.forEach { t ->
                if (t.isNotEmpty() && (t in graphOut || m.consumersOf(t).any { segOf[it.idx] != gi })) outs += t
            } }
            Seg(c, idx, ins.toList(), outs.toList())
        }
    }

    // ---------------------------------------------------------------- protobuf 写

    private class W {
        val o = ByteArrayOutputStream()
        fun varint(v0: Long) { var v = v0; while (true) { if (v and 0x7fL.inv() == 0L) { o.write(v.toInt()); return }; o.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 } }
        fun tag(num: Int, w: Int) = varint(((num shl 3) or w).toLong())
        fun bytes(num: Int, b: ByteArray) { tag(num, 2); varint(b.size.toLong()); o.write(b) }
        fun bytes(num: Int, b: ByteArray, off: Int, len: Int) { tag(num, 2); varint(len.toLong()); o.write(b, off, len) }
        fun str(num: Int, s: String) = bytes(num, s.toByteArray(Charsets.UTF_8))
        fun int(num: Int, v: Long) { tag(num, 0); varint(v) }
        fun raw(b: ByteArray) = o.write(b)
        fun done(): ByteArray = o.toByteArray()
    }

    private fun valueInfo(name: String, elemType: Int, shape: LongArray?): ByteArray {
        val tt = W().apply {
            int(1, elemType.toLong())
            if (shape != null) bytes(2, W().apply { shape.forEach { d -> bytes(1, W().apply { int(1, d) }.done()) } }.done())
        }.done()
        return W().apply { str(1, name); bytes(2, W().apply { bytes(1, tt) }.done()) }.done()
    }

    /** 外部数据的常量内联：去掉 external_data(13) / data_location(14)，补 raw_data(9) */
    private fun inline(i: Init, data: (Ext) -> ByteArray): ByteArray {
        val e = i.ext ?: return i.raw
        val w = W()
        for (f in fields(i.raw, 0, i.raw.size)) if (f.num != 13 && f.num != 14) w.raw(i.raw.copyOfRange(f.start, f.vEnd))
        w.bytes(9, data(e))
        return w.done()
    }

    class In(val name: String, val elemType: Int, val shape: LongArray?)

    // ---------------------------------------------------------------- test7：改写用的新节点 / 常量

    /** NodeProto：input(1) / output(2) / name(3) / op_type(4)，无属性（改写只用不需要属性的算子；Clip 的上下限走输入） */
    fun nodeBytes(name: String, op: String, inputs: List<String>, outputs: List<String>): ByteArray =
        W().apply { inputs.forEach { str(1, it) }; outputs.forEach { str(2, it) }; str(3, name); str(4, op) }.done()

    /** float 标量常量（TensorProto：无 dims、data_type 1、name、raw_data 4 字节小端） */
    fun scalarInit(name: String, v: Float): Init {
        val bits = java.lang.Float.floatToRawIntBits(v)
        val raw = ByteArray(4) { (bits ushr (8 * it)).toByte() }
        return Init(name, W().apply { int(2, 1); str(8, name); bytes(9, raw) }.done(), null)
    }

    /**
     * 用 [nodeIdx] 这些节点写一个独立模型：图输入 [inputs]（类型 / 形状；形状为 null = 不写，让 ORT 推），图输出 [outputs]（float，形状交给 ORT 推），
     * 只带用到的常量（外部数据用 [data] 读出来内联；[data] 为 null 时保留外部数据引用），value_info 只留用到的张量。
     */
    fun build(m: Model, nodeIdx: List<Int>, inputs: List<In>, outputs: List<String>, data: ((Ext) -> ByteArray)?): ByteArray {
        val ns = nodeIdx.sorted().map { m.nodes[it] }
        val used = HashSet<String>(); ns.forEach { n -> used += n.inputs; used += n.outputs }
        val g = W()
        ns.forEach { g.bytes(1, it.raw) }
        g.str(2, m.graphName + "_sub")
        // data = null：外部数据原样保留（test7 正常路径写 NPU 图变体，和 folded.onnx.data 放同一目录，按相对路径读）
        for ((k, i) in m.inits) if (k in used) g.bytes(5, if (data == null) i.raw else inline(i, data))
        inputs.forEach { g.bytes(11, valueInfo(it.name, it.elemType, it.shape)) }
        outputs.forEach { g.bytes(12, valueInfo(it, 1, null)) }
        val ioNames = inputs.map { it.name }.toSet() + outputs
        for ((k, v) in m.valueInfo) if (k in used && k !in ioNames) g.bytes(13, v)
        return W().apply { raw(m.head); bytes(7, g.done()) }.done()
    }

    /** 图输入在原图里的类型 / 形状（前缀子图的输入就是原图输入） */
    fun graphInputs(m: Model): List<In> = m.inputs.map { In(it.name, it.elemType, it.shape) }
}
