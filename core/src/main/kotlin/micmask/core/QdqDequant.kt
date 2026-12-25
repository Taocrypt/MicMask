package micmask.core

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * 从手机导入 .pth 生成的 QDQ 流式合成器（PthImport.build 的输出）反推一份 fp32 合成器，给「导入时还没有文件模式 fp32」的老音色兜底。
 *
 * QDQ 文件 = 模板 tplQdq 的原样字节 + 追加的 initializer（每个都是只含 graph.initializer[0] 的 ModelProto，protobuf 合并语义）。
 * 所以：文件开头与哪个模板逐字节相同，就是用哪个模板 / 配方生成的；追加部分按配方解回 fp32：
 *  - 权重 n：n_quantized（int8，按通道）× n_scale
 *  - 偏置 n：n_quantized（int32）× n_quantized_scale
 *  - 本来就是 fp32 的（配方 F 行）：原样
 * 再按 [PthImport.writeF32] 拼成 fp32 模型。权重精度仍是 int8 的（原 .pth 已不在），但激活不再量化，合成按 fp32 算。
 */
object QdqDequant {

    /** 追加区里的一个 initializer：数据类型、维度、raw_data 在文件里的位置 */
    class Init(val dt: Int, val dims: LongArray, val off: Long, val len: Long)

    /** [f] 是否以 [tpl] 的全部字节开头 */
    fun startsWith(f: File, tpl: ByteArray): Boolean {
        if (f.length() <= tpl.size) return false
        RandomAccessFile(f, "r").use { r ->
            val buf = ByteArray(1 shl 16); var pos = 0
            while (pos < tpl.size) {
                val n = minOf(buf.size, tpl.size - pos)
                r.readFully(buf, 0, n)
                for (i in 0 until n) if (buf[i] != tpl[pos + i]) return false
                pos += n
            }
        }
        return true
    }

    /** 解析 [from] 之后追加的 initializer（只认 ModelProto.graph(7).initializer(5) / graph.output(12)，其他字段跳过） */
    fun index(f: File, from: Long): Map<String, Init> {
        val out = LinkedHashMap<String, Init>()
        RandomAccessFile(f, "r").use { raf ->
            val r = Reader(raf)
            r.seek(from)
            val end = raf.length()
            while (r.pos < end) {
                val (field, wire) = r.tag()
                if (field == 7 && wire == 2) {
                    val gEnd = r.varint() + r.pos
                    while (r.pos < gEnd) {
                        val (gf, gw) = r.tag()
                        if (gf == 5 && gw == 2) {
                            val tEnd = r.varint() + r.pos
                            var dt = 0; val dims = ArrayList<Long>(); var name = ""; var off = -1L; var len = 0L
                            while (r.pos < tEnd) {
                                val (tf, tw) = r.tag()
                                when {
                                    tf == 1 && tw == 0 -> dims += r.varint()
                                    tf == 1 && tw == 2 -> { val e = r.varint() + r.pos; while (r.pos < e) dims += r.varint() }
                                    tf == 2 && tw == 0 -> dt = r.varint().toInt()
                                    tf == 8 && tw == 2 -> name = String(r.bytes(r.varint().toInt()), Charsets.UTF_8)
                                    tf == 9 && tw == 2 -> { len = r.varint(); off = r.pos; r.seek(r.pos + len) }
                                    else -> r.skip(tw)
                                }
                            }
                            r.seek(tEnd)
                            require(name.isNotEmpty() && off >= 0) { "QDQ 追加区格式不对（initializer 缺名字或数据）" }
                            out[name] = Init(dt, dims.toLongArray(), off, len)
                        } else r.skip(gw)
                    }
                    r.seek(gEnd)
                } else r.skip(wire)
            }
        }
        return out
    }

    /** 按配方把追加区解回 fp32 权重（[PthImport.Weights]，按张量读，不整表进堆） */
    class Weights(file: File, private val idx: Map<String, Init>, plan: PthImport.Plan) : PthImport.Weights {
        private val raf = RandomAccessFile(file, "r")
        private val ch: FileChannel = raf.channel
        private val dims = plan.recipe.associate { it.name to it.dims }
        private val axis = plan.w.toMap()
        private val bias = plan.bias.associate { it.first to it }
        private val f32 = plan.f32.toSet()

        private fun map(i: Init): ByteBuffer = ch.map(FileChannel.MapMode.READ_ONLY, i.off, i.len).order(ByteOrder.LITTLE_ENDIAN)
        private fun need(n: String) = idx[n] ?: throw IllegalArgumentException("QDQ 模型缺少 $n")
        private fun floats(n: String): FloatArray { val i = need(n); require(i.dt == PthImport.FLOAT) { "$n 不是 float" }
            return FloatArray((i.len / 4).toInt()).also { map(i).asFloatBuffer().get(it) } }

        override fun get(name: String): FloatArray {
            val d = dims[name] ?: throw NoSuchElementException(name)
            val n = d.fold(1L) { a, b -> a * b }.toInt()
            val a: FloatArray = when {
                name in f32 -> floats(name)
                name in axis -> {
                    val q = need(name + "_quantized"); require(q.dt == PthImport.INT8) { "$name 权重不是 int8" }
                    val sc = floats(name + "_scale")
                    val ax = axis.getValue(name); val dd = d.map { it.toInt() }
                    val chn = dd[ax]; val inner = dd.drop(ax + 1).fold(1) { x, y -> x * y }; val outer = dd.take(ax).fold(1) { x, y -> x * y }
                    require(sc.size == chn) { "$name 的通道数不对（${sc.size} ≠ $chn）" }
                    val b = map(q); val o = FloatArray(n)
                    for (oi in 0 until outer) for (c in 0 until chn) for (ii in 0 until inner) { val k = (oi * chn + c) * inner + ii; o[k] = b.get(k) * sc[c] }
                    o
                }
                name in bias -> {
                    val q = need(name + "_quantized"); require(q.dt == PthImport.INT32) { "$name 偏置不是 int32" }
                    val bs = floats(name + "_quantized_scale")
                    val ib = map(q).asIntBuffer()
                    FloatArray(n) { ib.get(it) * bs[it] }
                }
                else -> throw IllegalArgumentException("配方里的 $name 在 QDQ 模型里找不到对应项")
            }
            require(a.size == n) { "$name 长度不符（${a.size} ≠ $n）" }
            return a
        }

        override fun bytes(name: String): Long = (dims[name] ?: throw NoSuchElementException(name)).fold(4L) { a, b -> a * b }

        override fun writeRaw(name: String, o: OutputStream) {
            val a = get(name)
            val bb = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < a.size) { bb.clear(); val k = minOf(a.size - i, bb.capacity() / 4); bb.asFloatBuffer().put(a, i, k); o.write(bb.array(), 0, k * 4); i += k }
        }

        override fun close() { runCatching { raf.close() } }
    }

    /**
     * 反推 fp32：[qdq] 必须以 [tplQdq] 开头（调用方先用 [startsWith] 认模板），[tplF32] 是同一档的 fp32 模板。
     * 写到 [out]（调用方负责先写临时文件再改名）。
     */
    fun toF32(qdq: File, tplQdq: File, tplF32: File, plan: PthImport.Plan, out: File) {
        val idx = index(qdq, tplQdq.length())
        Weights(qdq, idx, plan).use { w -> PthImport.writeF32(plan, w, tplF32, out) }
    }

    private class Reader(private val raf: RandomAccessFile) {
        private val buf = ByteArray(1 shl 16)
        private var bufStart = 0L
        private var bufLen = 0
        var pos = 0L; private set
        fun seek(p: Long) { pos = p }
        private fun byte(): Int {
            if (pos < bufStart || pos >= bufStart + bufLen) {
                raf.seek(pos); bufStart = pos; bufLen = maxOf(0, raf.read(buf))
                if (bufLen <= 0) throw java.io.EOFException("QDQ 文件意外结束")
            }
            return buf[(pos++ - bufStart).toInt()].toInt() and 0xff
        }
        fun varint(): Long { var s = 0; var v = 0L; while (true) { val b = byte(); v = v or ((b and 0x7f).toLong() shl s); if (b and 0x80 == 0) return v; s += 7; require(s < 64) { "varint 过长" } } }
        fun tag(): Pair<Int, Int> { val t = varint(); return (t ushr 3).toInt() to (t and 7).toInt() }
        fun bytes(n: Int): ByteArray = ByteArray(n) { byte().toByte() }
        fun skip(wire: Int) { when (wire) { 0 -> varint(); 1 -> pos += 8; 2 -> { val n = varint(); pos += n }; 5 -> pos += 4; else -> throw IllegalArgumentException("不支持的 wire type $wire") } }
    }
}
