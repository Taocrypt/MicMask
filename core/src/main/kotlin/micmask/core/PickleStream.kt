package micmask.core

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 流式 pickle 解释器（协议 2–5，feat/file-vc 阶段 B4）：从 InputStream 一条条读指令，不把整个 pickle 读进内存。
 *
 * 和 [PthImport] 里的小解释器同一套指令表，多两样东西：
 *  - 大块字节 / 字符串（≥ [bigBytes]，例如 kmeans_10000.pt 里内联的 numpy 数组、feature_and_index.pkl 里 faiss 索引的序列化字节）
 *    不进内存，交给 [big] 回调边读边处理（回调必须正好读完 len 字节），回调返回的对象放进栈里占位；
 *  - 不认识的函数调用（REDUCE / NEWOBJ）和 BUILD 一律保留成 [Obj]（类名 + 参数 + state），由调用方按需要解释。
 * 只用于读模型附带的数据文件，不执行任何代码。
 */
class PickleStream(input: InputStream, private val bigBytes: Long = 1L shl 20,
                   private val big: (kind: Big, len: Long, ins: InputStream) -> Any? = { _, len, ins -> skipFully(ins, len); Skipped(len) }) {
    enum class Big { BYTES, STR }
    class Global(val module: String, val name: String) { override fun toString() = "$module.$name" }
    /** 函数调用 / 对象：[fn] 为类或函数，[args] 为参数，[state] 为 BUILD 设进去的状态 */
    class Obj(val fn: Global, val args: List<Any?>) { var state: Any? = null; override fun toString() = "Obj($fn)" }
    class Skipped(val len: Long)
    class PersId(val id: Any?)
    private object Mark

    private val s = DataInputStream(input)
    private val b8 = ByteArray(8)
    private fun u8(): Int = s.readUnsignedByte()
    private fun le(n: Int): Long { s.readFully(b8, 0, n); var v = 0L; for (i in 0 until n) v = v or ((b8[i].toLong() and 0xff) shl (8 * i)); return v }
    private fun i32() = le(4).toInt()
    private fun bytes(n: Int): ByteArray = ByteArray(n).also { s.readFully(it) }
    private fun line(): String { val sb = StringBuilder(); while (true) { val c = u8(); if (c == '\n'.code) break; sb.append(c.toChar()) }; return sb.toString() }

    /** 读下一个 pickle（到 STOP 为止）。旧版 torch.save（非 zip）是几个 pickle 首尾相接，可以连着调用 */
    @Suppress("UNCHECKED_CAST")
    fun load(): Any? {
        val st = ArrayList<Any?>(); val memo = HashMap<Int, Any?>()
        fun pop() = st.removeAt(st.size - 1)
        fun popMark(): List<Any?> { val i = st.lastIndexOf(Mark); require(i >= 0) { "pickle 缺 MARK" }; val l = ArrayList(st.subList(i + 1, st.size)); while (st.size > i) pop(); return l }
        fun str(n: Long): Any? = if (n >= bigBytes) big(Big.STR, n, Bounded(s, n)) else String(bytes(n.toInt()), Charsets.UTF_8)
        fun bin(n: Long): Any? = if (n >= bigBytes) big(Big.BYTES, n, Bounded(s, n)) else bytes(n.toInt())
        fun call(g: Any?, a: List<Any?>): Any? {
            val gl = g as? Global ?: return Obj(Global("?", "?"), a)
            return when {
                gl.name == "OrderedDict" -> LinkedHashMap<Any?, Any?>()
                // 协议 2 的 bytes 写成 _codecs.encode(str, 'latin1')：大块字符串由回调已经按 latin1 还原，这里原样返回
                gl.module == "_codecs" && gl.name == "encode" -> when (val x = a.getOrNull(0)) {
                    is String -> x.toByteArray(Charsets.ISO_8859_1)
                    else -> x
                }
                gl.module == "builtins" && gl.name == "bytearray" -> a.getOrNull(0)
                else -> Obj(gl, a)
            }
        }
        while (true) {
            val op = try { u8() } catch (e: EOFException) { throw IllegalArgumentException("pickle 不完整") }
            when (op) {
                0x80 -> u8()                                       // PROTO
                0x95 -> le(8)                                      // FRAME（只是分帧提示，按顺序读即可）
                0x7d -> st.add(LinkedHashMap<Any?, Any?>())        // EMPTY_DICT
                0x5d -> st.add(ArrayList<Any?>())                  // EMPTY_LIST
                0x29 -> st.add(emptyList<Any?>())                  // EMPTY_TUPLE
                0x28 -> st.add(Mark)                               // MARK
                0x58 -> st.add(str(le(4)))                         // BINUNICODE
                0x8c -> st.add(str(u8().toLong()))                 // SHORT_BINUNICODE
                0x8d -> st.add(str(le(8)))                         // BINUNICODE8
                0x43 -> st.add(bytes(u8()))                        // SHORT_BINBYTES
                0x42 -> st.add(bin(le(4)))                         // BINBYTES
                0x8e -> st.add(bin(le(8)))                         // BINBYTES8
                0x96 -> st.add(bin(le(8)))                         // BYTEARRAY8
                0x63 -> st.add(Global(line(), line()))             // GLOBAL
                0x93 -> { val n = pop() as String; val m = pop() as String; st.add(Global(m, n)) }   // STACK_GLOBAL
                0x71 -> memo[u8()] = st.last()                     // BINPUT
                0x72 -> memo[i32()] = st.last()                    // LONG_BINPUT
                0x94 -> memo[memo.size] = st.last()                // MEMOIZE
                0x68 -> st.add(memo[u8()])                         // BINGET
                0x6a -> st.add(memo[i32()])                        // LONG_BINGET
                0x4b -> st.add(u8())                               // BININT1
                0x4d -> st.add(le(2).toInt())                      // BININT2
                0x4a -> st.add(i32())                              // BININT
                0x8a -> { val n = u8(); val a = bytes(n); var v = 0L; for (i in 0 until minOf(n, 8)) v = v or ((a[i].toLong() and 0xff) shl (8 * i))
                          if (n in 1..7 && a[n - 1] < 0) v = v or (-1L shl (8 * n)); st.add(v) }   // LONG1
                0x47 -> st.add(ByteBuffer.wrap(bytes(8)).order(ByteOrder.BIG_ENDIAN).double)        // BINFLOAT
                0x4e -> st.add(null)                               // NONE
                0x88 -> st.add(true); 0x89 -> st.add(false)        // NEWTRUE / NEWFALSE
                0x74 -> st.add(popMark())                          // TUPLE
                0x85 -> st.add(listOf(pop()))                      // TUPLE1
                0x86 -> { val b = pop(); val a = pop(); st.add(listOf(a, b)) }
                0x87 -> { val c = pop(); val b = pop(); val a = pop(); st.add(listOf(a, b, c)) }
                0x6c -> st.add(ArrayList(popMark()))               // LIST
                0x64 -> { val l = popMark(); val m = LinkedHashMap<Any?, Any?>(); for (i in l.indices step 2) m[l[i]] = l[i + 1]; st.add(m) }   // DICT
                0x61 -> { val v = pop(); (st.last() as MutableList<Any?>).add(v) }                 // APPEND
                0x65 -> { val l = popMark(); (st.last() as MutableList<Any?>).addAll(l) }           // APPENDS
                0x73 -> { val v = pop(); val k = pop(); (st.last() as MutableMap<Any?, Any?>)[k] = v }    // SETITEM
                0x75 -> { val l = popMark(); val m = st.last() as MutableMap<Any?, Any?>; for (i in l.indices step 2) m[l[i]] = l[i + 1] }   // SETITEMS
                0x8f -> st.add(LinkedHashSet<Any?>())              // EMPTY_SET
                0x90 -> { val l = popMark(); (st.last() as MutableSet<Any?>).addAll(l) }   // ADDITEMS
                0x52 -> { val a = pop() as List<Any?>; val g = pop(); st.add(call(g, a)) }  // REDUCE
                0x81 -> { val a = pop() as List<Any?>; val g = pop(); st.add(call(g, a)) }  // NEWOBJ
                0x62 -> { val state = pop(); when (val o = st.last()) {                     // BUILD
                    is MutableMap<*, *> -> if (state is Map<*, *>) (o as MutableMap<Any?, Any?>).putAll(state)
                    is Obj -> o.state = state
                    else -> {}
                } }
                0x51 -> st.add(PersId(pop()))                      // BINPERSID
                0x2e -> return pop()                               // STOP
                else -> throw IllegalArgumentException("pickle 指令 0x${op.toString(16)} 不支持")
            }
        }
    }

    /** 从底层流里最多读 [n] 字节的视图；关掉它不会关底层流 */
    class Bounded(private val s: InputStream, n: Long) : InputStream() {
        var left = n; private set
        override fun read(): Int { if (left <= 0) return -1; val r = s.read(); if (r >= 0) left--; return r }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val r = s.read(b, off, minOf(len.toLong(), left).toInt()); if (r > 0) left -= r; return r
        }
        override fun skip(n: Long): Long { val r = s.skip(minOf(n, left)); if (r > 0) left -= r; return r }
        override fun available(): Int = minOf(s.available().toLong(), left).toInt()
        override fun close() {}
        /** 把没读完的部分跳过去，保证底层流停在这块数据之后 */
        fun drain() { skipFully(this, left) }
    }

    companion object {
        fun skipFully(ins: InputStream, n0: Long) {
            var n = n0; val tmp = ByteArray(1 shl 16)
            while (n > 0) { val r = ins.skip(n); if (r > 0) { n -= r; continue }
                val k = ins.read(tmp, 0, minOf(n, tmp.size.toLong()).toInt()); if (k < 0) throw IllegalArgumentException("数据不完整"); n -= k }
        }

        /**
         * 协议 2 把 bytes 存成 latin1 字符串的 UTF-8：每个字节 < 0x80 原样，≥ 0x80 变成两个字节（0xC2 / 0xC3 开头）。
         * 这里边读边还原成原始字节写给 [sink]；遇到码位 ≥ 256 说明不是 latin1 编出来的，抛错。
         */
        fun latin1FromUtf8(ins: InputStream, len: Long, sink: (ByteArray, Int) -> Unit) {
            val inb = ByteArray(1 shl 16); val out = ByteArray(1 shl 16)
            var left = len; var pend = -1; var o = 0
            while (left > 0) {
                val r = ins.read(inb, 0, minOf(left, inb.size.toLong()).toInt()); if (r < 0) throw IllegalArgumentException("数据不完整")
                left -= r
                for (i in 0 until r) {
                    val c = inb[i].toInt() and 0xff
                    if (pend >= 0) { out[o++] = (((pend and 0x03) shl 6) or (c and 0x3f)).toByte(); pend = -1 }
                    else if (c < 0x80) out[o++] = c.toByte()
                    else if (c == 0xc2 || c == 0xc3) pend = c
                    else throw IllegalArgumentException("不是 latin1 字节串")
                    if (o == out.size) { sink(out, o); o = 0 }
                }
            }
            if (pend >= 0) throw IllegalArgumentException("latin1 字节串被截断")
            if (o > 0) sink(out, o)
        }
    }
}
