package micmask.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 阶段 B13（用户 12-23 16:20：B12 导出的 M4A 放不了）：WAV → M4A 导出里不依赖 MediaCodec 的部分，抽成纯函数单测（M4aPlanTest）。
 *
 * B12 的 encodeM4a（读码）：Wav.read 整个读进内存并**下混成单声道**、一律重采样到 48 kHz；时间戳按样本数算（没问题）；
 * 最后一块数据带 EOS；临时文件就是最终文件名，出错时不删，下次导出看到「已存在」就**不重新编码直接复制**（坏文件会一直被导出，也不写日志）。
 * B13：保持原声道（1 或 2）、原采样率是 AAC 标准采样率就不重采样；时间戳 = 已送帧数 × 10^6 / 采样率；数据送完再送一个空的 EOS；
 * 写到临时文件，成功并核对时长后才改名；导出后时长和原文件差太多算失败。
 */
object M4aPlan {
    /** AAC-LC 编码器普遍支持的采样率 */
    val AAC_RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)

    /** 输出采样率：原采样率是 AAC 标准采样率就不变，否则 48 kHz（RVC 的 40 kHz 等） */
    fun outRate(inRate: Int): Int = if (inRate in AAC_RATES) inRate else 48000

    /** 输出声道：1 或 2（多于 2 声道取前两路，0 当 1） */
    fun outChannels(ch: Int): Int = ch.coerceIn(1, 2)

    /** 第 [frames] 帧（每声道样本数）的时间戳（微秒） */
    fun ptsUs(frames: Long, rate: Int): Long = frames * 1_000_000L / rate

    /** 每个输入缓冲区送多少帧（16 位 PCM，[cap] = 缓冲区字节数） */
    fun framesPerBuffer(cap: Int, ch: Int): Int = (cap / (2 * ch)).coerceAtLeast(1)

    /** 码率：和导出弹窗写的「AAC 128k」一致，单声道、立体声都是 128 kbps */
    fun bitRate(@Suppress("UNUSED_PARAMETER") ch: Int): Int = 128_000

    /**
     * 导出后时长核对：AAC 有约 1024 样本的编码延迟，MP4 时长按帧取整，允许 max(300 ms, 2%) 的差；
     * [outMs] ≤ 0（读不出时长）算失败。
     */
    fun durationOk(srcMs: Long, outMs: Long): Boolean = outMs > 0 && kotlin.math.abs(outMs - srcMs) <= maxOf(300L, srcMs / 50)

    /** WAV 头（只认 PCM 16 位，文件变声输出都是这种） */
    class Hdr(val rate: Int, val channels: Int, val bits: Int, val format: Int, val dataOffset: Long, val dataLen: Long) {
        val frames get() = if (channels > 0 && bits > 0) dataLen / (channels * bits / 8) else 0
        val durationMs get() = if (rate > 0) frames * 1000 / rate else 0
        val pcm16 get() = format == 1 && bits == 16
    }

    /** 读 WAV 头（逐个 chunk 找 fmt 和 data，不读数据）；不是 WAV 抛 IllegalArgumentException */
    fun header(f: File): Hdr = RandomAccessFile(f, "r").use { r ->
        val b = ByteArray(12); r.readFully(b)
        require(String(b, 0, 4, Charsets.US_ASCII) == "RIFF" && String(b, 8, 4, Charsets.US_ASCII) == "WAVE") { "不是 WAV 文件" }
        var pos = 12L; var rate = 0; var ch = 0; var bits = 0; var fmt = 0
        val h = ByteArray(8)
        while (pos + 8 <= r.length()) {
            r.seek(pos); r.readFully(h)
            val id = String(h, 0, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(h, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (id == "fmt ") {
                val fb = ByteArray(16); r.readFully(fb)
                val bb = ByteBuffer.wrap(fb).order(ByteOrder.LITTLE_ENDIAN)
                fmt = bb.getShort(0).toInt(); ch = bb.getShort(2).toInt(); rate = bb.getInt(4); bits = bb.getShort(14).toInt()
            } else if (id == "data") {
                val len = minOf(size, r.length() - pos - 8)
                require(rate > 0 && ch > 0) { "WAV 缺少 fmt" }
                return Hdr(rate, ch, bits, fmt, pos + 8, len)
            }
            pos += 8 + size + (size and 1)
        }
        throw IllegalArgumentException("WAV 里没有 data")
    }
}
