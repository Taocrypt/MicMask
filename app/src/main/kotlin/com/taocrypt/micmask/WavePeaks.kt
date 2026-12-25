package com.taocrypt.micmask

import java.io.File
import kotlin.math.abs

/**
 * 结果区波形条的峰值包络（阶段 B8 起在 ui2/WaveSeekBar 里，B12 挪到这里）：
 * 按 路径 + 大小 + 修改时间 缓存；写 WAV 时（[AudioIo.saveWavStream]）顺便算好放进缓存，结果区切换试听的那条时直接取，不再回读整个文件。
 * 缓存里没有（例如历史结果、App 重启后）才流式扫一遍文件（[compute]）。
 */
object WavePeaks {
    /** 波形条的列数（和输入卡片原来的缩略图一样 160 根） */
    const val BINS = 160

    private val cache = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, FloatArray>?) = size > 24
    }

    fun key(f: File) = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
    fun get(f: File): FloatArray? = synchronized(cache) { cache[key(f)] }
    fun put(f: File, p: FloatArray) { synchronized(cache) { cache[key(f)] = p } }
    /** 缓存里有就直接给，没有就扫文件并放进缓存 */
    fun load(f: File): FloatArray? = get(f) ?: runCatching { compute(f, BINS) }.getOrNull()?.also { put(f, it) }

    /** 流式累计：每个点（第一声道）按位置落进 [bins] 列取绝对值峰值，最后归一化（同 [compute]） */
    class Acc(private val frames: Long, private val bins: Int) {
        private val out = FloatArray(bins)
        private var fi = 0L
        fun add(v: Float) {
            if (frames <= 0) return
            val bi = (fi * bins / frames).toInt().coerceIn(0, bins - 1)
            val a = abs(v)
            if (a > out[bi]) out[bi] = a
            fi++
        }
        fun result(): FloatArray {
            val r = out.copyOf()
            val mx = r.maxOrNull()?.takeIf { it > 1e-6f } ?: return r
            for (i in r.indices) r[i] /= mx
            return r
        }
    }

    /**
     * 流式读 wav（16 位 PCM 或 32 位浮点，任意声道取第一声道），按 [bins] 列取绝对值峰值并归一化。
     * 只扫一遍、64 KB 缓冲，不把整段读进内存，十几分钟的结果也不会卡。
     */
    fun compute(f: File, bins: Int): FloatArray? {
        java.io.RandomAccessFile(f, "r").use { r ->
            val hdr = ByteArray(12); r.readFully(hdr)
            if (String(hdr, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(hdr, 8, 4, Charsets.ISO_8859_1) != "WAVE") return null
            var fmt = 0; var ch = 1; var bits = 16; var dataOff = -1L; var dataLen = 0L
            val b8 = ByteArray(8)
            while (r.filePointer + 8 <= r.length()) {
                r.readFully(b8)
                val id = String(b8, 0, 4, Charsets.ISO_8859_1)
                val len = java.nio.ByteBuffer.wrap(b8, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                if (id == "fmt ") {
                    val fb = ByteArray(16); r.readFully(fb)
                    val bb = java.nio.ByteBuffer.wrap(fb).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    fmt = bb.getShort(0).toInt() and 0xffff; ch = maxOf(1, bb.getShort(2).toInt()); bits = bb.getShort(14).toInt()
                    r.seek(r.filePointer + len - 16 + (len and 1))
                } else if (id == "data") {
                    dataOff = r.filePointer; dataLen = minOf(len, r.length() - dataOff); break
                } else r.seek(r.filePointer + len + (len and 1))
            }
            val bps = bits / 8
            if (dataOff < 0 || bps <= 0 || !(bits == 16 || (bits == 32 && fmt == 3))) return null
            val frame = bps * ch
            val frames = dataLen / frame
            if (frames <= 0) return FloatArray(bins)
            val acc = Acc(frames, bins)
            r.seek(dataOff)
            val buf = ByteArray(64 * 1024 / frame * frame)
            var left = frames * frame
            while (left > 0) {
                val n = r.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                left -= n
                val bb = java.nio.ByteBuffer.wrap(buf, 0, n).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                var o = 0
                while (o + frame <= n) { acc.add(if (bits == 16) bb.getShort(o) / 32768f else bb.getFloat(o)); o += frame }
            }
            return acc.result()
        }
    }
}
