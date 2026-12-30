package micmask.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * 在 .onnx 文件里找某个初始值（initializer）的 raw_data 字节位置，不把整个模型读进内存。
 * 只扫 protobuf 的字段头（ModelProto.graph=7 → GraphProto.initializer=5 → TensorProto），遇到大字段直接跳过，
 * 所以几百 MB 的模型也只读几 KB。用来把模型里的嵌入表直接 mmap（见 [QInt8Rows]、[M5Engine]）。
 *
 * 只用 RandomAccessFile / FileChannel.map，Android 与桌面 JVM 都支持。
 */
object OnnxRawTensor {
    class Loc(val name: String, val dataType: Int, val dims: LongArray, val offset: Long, val length: Long)

    const val FLOAT = 1
    const val INT8 = 3
    const val FLOAT16 = 10

    /** IEEE 半精度 → float（与 ORT 的 Cast 逐位一致） */
    fun f16ToF32(h0: Short): Float {
        val h = h0.toInt() and 0xFFFF; val sign = (h and 0x8000) shl 16; val e = (h ushr 10) and 0x1F; val m = h and 0x3FF
        val bits = when {
            e == 0 -> if (m == 0) sign else { var mm = m; var ee = -14; while (mm and 0x400 == 0) { mm = mm shl 1; ee-- }; sign or ((ee + 127) shl 23) or ((mm and 0x3FF) shl 13) }
            e == 0x1F -> sign or 0x7F800000 or (m shl 13)
            else -> sign or ((e - 15 + 127) shl 23) or (m shl 13)
        }
        return java.lang.Float.intBitsToFloat(bits)
    }

    private class Reader(private val f: RandomAccessFile) {
        val size = f.length()
        private val buf = ByteArray(1 shl 16)
        private var bufStart = 0L
        private var bufLen = 0
        var pos = 0L

        private fun byte(): Int {
            if (pos < bufStart || pos >= bufStart + bufLen) {
                f.seek(pos); bufStart = pos
                bufLen = f.read(buf, 0, buf.size).coerceAtLeast(0)
                if (bufLen == 0) error("ONNX 文件意外结束 @$pos")
            }
            return buf[(pos++ - bufStart).toInt()].toInt() and 0xFF
        }

        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) {
                val b = byte(); r = r or ((b and 0x7F).toLong() shl s)
                if (b and 0x80 == 0) return r
                s += 7; require(s < 64) { "varint 过长 @$pos" }
            }
        }

        fun bytes(n: Int): ByteArray = ByteArray(n) { byte().toByte() }

        /** 跳过一个字段的值 */
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> { val n = varint(); pos += n }
                5 -> pos += 4
                else -> error("不支持的 protobuf wire type $wire @$pos")
            }
        }
    }

    /** 找名为 [name] 的初始值；[name] 为 null 时取第一个。找不到或不是内嵌 raw_data（外部数据）时抛异常。 */
    fun find(file: File, name: String? = null): Loc = RandomAccessFile(file, "r").use { raf ->
        val r = Reader(raf)
        // ModelProto：找 graph(7)
        while (r.pos < r.size) {
            val key = r.varint(); val num = (key ushr 3).toInt(); val wire = (key and 7).toInt()
            if (num == 7 && wire == 2) {
                val gEnd = r.varint() + r.pos
                while (r.pos < gEnd) {
                    val k2 = r.varint(); val n2 = (k2 ushr 3).toInt(); val w2 = (k2 and 7).toInt()
                    if (n2 == 5 && w2 == 2) {
                        val tEnd = r.varint() + r.pos
                        val t = tensor(r, tEnd)
                        if (t != null && (name == null || t.name == name)) return t
                        r.pos = tEnd
                    } else r.skip(w2)
                }
                error("${file.name} 里没有初始值 ${name ?: ""}")
            } else r.skip(wire)
        }
        error("${file.name} 里没有 graph")
    }

    private fun tensor(r: Reader, end: Long): Loc? {
        val dims = ArrayList<Long>(); var type = 0; var tname = ""; var off = -1L; var len = 0L
        while (r.pos < end) {
            val key = r.varint(); val num = (key ushr 3).toInt(); val wire = (key and 7).toInt()
            when {
                num == 1 && wire == 0 -> dims.add(r.varint())
                num == 1 && wire == 2 -> { val e = r.varint() + r.pos; while (r.pos < e) dims.add(r.varint()) }
                num == 2 && wire == 0 -> type = r.varint().toInt()
                num == 8 && wire == 2 -> { val n = r.varint().toInt(); require(n in 0..4096) { "名字过长" }; tname = String(r.bytes(n), Charsets.UTF_8) }
                num == 9 && wire == 2 -> { len = r.varint(); off = r.pos; r.pos += len }
                else -> r.skip(wire)
            }
        }
        if (off < 0) return null
        return Loc(tname, type, dims.toLongArray(), off, len)
    }

    /** 只读映射这段 raw_data（小端）。映射是惰性的：只有读到的页才进常驻内存。 */
    fun map(file: File, loc: Loc): MappedByteBuffer = RandomAccessFile(file, "r").use { raf ->
        raf.channel.map(FileChannel.MapMode.READ_ONLY, loc.offset, loc.length).also { it.order(ByteOrder.LITTLE_ENDIAN) }
    }
}

/**
 * 逐行 int8 量化的嵌入表 [rows, dim] 的 mmap 视图：行 i = q[i, :] · scale[i]。
 * M5 Lite 的音频嵌入（depth_frame.onnx 里的 `audio_embeddings.weight__qint8` + fp16 `__scale16`）用它，
 * 不开 ORT 会话也不把整张表读进内存，只有用到的行才进常驻内存。
 */
class QInt8Rows(file: File, qName: String, scaleName: String) {
    val rows: Int
    val dim: Int
    private val q: MappedByteBuffer
    private val sc: MappedByteBuffer
    private val scaleF16: Boolean

    init {
        val lq = OnnxRawTensor.find(file, qName)
        val ls = OnnxRawTensor.find(file, scaleName)
        require(lq.dataType == OnnxRawTensor.INT8 && lq.dims.size == 2) { "$qName 应为 int8 二维，实为 type=${lq.dataType} dims=${lq.dims.toList()}" }
        rows = lq.dims[0].toInt(); dim = lq.dims[1].toInt()
        require(lq.length == rows.toLong() * dim) { "$qName 长度 ${lq.length} 与形状不符" }
        scaleF16 = ls.dataType == OnnxRawTensor.FLOAT16
        require(scaleF16 || ls.dataType == OnnxRawTensor.FLOAT) { "$scaleName 应为 fp16 / fp32，实为 type=${ls.dataType}" }
        require(ls.length == rows.toLong() * (if (scaleF16) 2 else 4)) { "$scaleName 长度 ${ls.length} 与行数 $rows 不符" }
        q = OnnxRawTensor.map(file, lq); sc = OnnxRawTensor.map(file, ls)
    }

    fun scale(row: Int): Float = if (scaleF16) OnnxRawTensor.f16ToF32(sc.getShort(row * 2)) else sc.getFloat(row * 4)

    /** out[off until off+dim] += 行 [row] */
    fun addRow(row: Int, out: FloatArray, off: Int) {
        require(row in 0 until rows) { "行号越界：$row" }
        val s = scale(row); val base = row * dim
        for (k in 0 until dim) out[off + k] += q.get(base + k) * s
    }
}
