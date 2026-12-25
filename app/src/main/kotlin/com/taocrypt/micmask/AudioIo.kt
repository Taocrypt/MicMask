package com.taocrypt.micmask

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import micmask.core.Resampler
import micmask.core.Wav
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.abs
import kotlin.math.max

/**
 * 音频输入输出。
 *
 * 输入：WAV 直接解析；mp3/m4a/aac/flac/ogg 走 MediaExtractor + MediaCodec 解码成 PCM。
 *       解码后统一下混为单声道，并重采样到 16k（HuBERT / RMVPE 的输入采样率）。
 * 输出：40k 单声道 WAV；优先落到系统「音乐/MicMask」，失败则落到应用外部私有目录。
 */
object AudioIo {

    const val TARGET_SR = 16000

    class Decoded(val samples: FloatArray, val sampleRate: Int, val originRate: Int, val sourceName: String)

    fun displayName(ctx: Context, uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) return c.getString(idx) ?: "audio"
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "audio"
    }

    /** 解码任意可被系统解出的音频，返回 16k 单声道浮点 */
    fun decodeTo16k(ctx: Context, uri: Uri, maxSec: Int = 0): Decoded {
        val name = displayName(ctx, uri)
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException(tr("无法读取所选文件"))

        // 1) WAV 自己解，采样率原样保留
        val isWav = bytes.size > 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"

        val raw: FloatArray
        val sr: Int
        if (isWav) {
            val d = Wav.read(bytes)
            val lim = if (maxSec > 0) maxSec.toLong() * d.sampleRate else Long.MAX_VALUE
            raw = if (d.samples.size > lim) d.samples.copyOf(lim.toInt()) else d.samples
            sr = d.sampleRate
        } else {
            val tmp = File(ctx.cacheDir, "in_${System.currentTimeMillis()}")
            tmp.writeBytes(bytes)
            try {
                val d = decodeWithCodec(tmp, maxSec)
                raw = d.first
                sr = d.second
            } finally {
                tmp.delete()
            }
        }

        val mono16k = if (sr == TARGET_SR) raw else Resampler.convert(raw, sr, TARGET_SR)
        return Decoded(preprocess16k(mono16k), TARGET_SR, sr, name)
    }

    /** 阶段 B12：选文件时顺便留下的原采样率立体声 PCM（交错 float32 临时文件），人声分离直接用，不再解码第二遍 */
    class RawPcm(val file: File, val rate: Int, val frames: Long)

    /** 阶段 B14：解码缓存用的源文件信息（大小、修改时间；修改时间读不到为 0，这时不做快速预判） */
    class SrcStat(val size: Long, val mtime: Long)

    fun srcStat(ctx: Context, uri: Uri): SrcStat {
        if (uri.scheme == "file") { val f = File(uri.path ?: ""); return SrcStat(f.length(), f.lastModified()) }
        val size = ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        val mtime = runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
            } ?: 0L
        }.getOrDefault(0L)
        return SrcStat(size, mtime)
    }

    /** 阶段 B14：源文件内容指纹（[micmask.core.DecodeCache.fingerprint]：大小 + 头 / 中 / 尾各 1 MB），按偏移随机读 */
    fun srcFingerprint(ctx: Context, uri: Uri, size: Long): String {
        val pfd = if (uri.scheme == "file") null else (ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.IOException("打不开 $uri"))
        val ins = pfd?.let { java.io.FileInputStream(it.fileDescriptor) } ?: java.io.FileInputStream(File(uri.path ?: ""))
        try {
            val ch = ins.channel
            return micmask.core.DecodeCache.fingerprint(size) { off, len ->
                val n = minOf(len.toLong(), size - off).toInt().coerceAtLeast(0)
                val bb = ByteBuffer.allocate(n); var p = off
                while (bb.hasRemaining()) { val k = ch.read(bb, p); if (k < 0) break; p += k }
                bb.array().copyOf(bb.position())
            }
        } finally { runCatching { ins.close() }; runCatching { pfd?.close() } }
    }

    /**
     * 阶段 B12：解码一次，同时得到 16 kHz 单声道（和 [decodeTo16k] 同样的重采样和预处理）和原采样率立体声 [RawPcm]（写到 [dst]）。
     * 单声道 = 两路平均（单声道文件两路相同）；多于两声道时只取前两路（[decodeTo16k] 是全部平均，差别只在多声道文件）。
     */
    fun decodeKeep(ctx: Context, uri: Uri, dst: File): Pair<Decoded, RawPcm> {
        val name = displayName(ctx, uri)
        val (sr, frames) = decodeStereoF32(ctx, uri, dst)
        require(frames > 0) { tr("音频是空的") }
        require(frames <= Int.MAX_VALUE) { "文件太长" }
        val mono = FloatArray(frames.toInt())
        java.io.RandomAccessFile(dst, "r").use { raf ->
            val fb = raf.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, frames * 8).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val blk = FloatArray(1 shl 16)
            var i = 0
            while (i < mono.size) {
                val c = minOf(blk.size / 2, mono.size - i)
                fb.position(2 * i); fb.get(blk, 0, 2 * c)
                for (k in 0 until c) mono[i + k] = (blk[2 * k] + blk[2 * k + 1]) * 0.5f
                i += c
            }
        }
        val mono16k = if (sr == TARGET_SR) mono else Resampler.convert(mono, sr, TARGET_SR)
        return Decoded(preprocess16k(mono16k), TARGET_SR, sr, name) to RawPcm(dst, sr, frames)
    }

    /**
     * 管线前端统一预处理：去直流 + 峰值归一化到 0.95。
     *
     * 录音和文件解码必须走同一套处理，否则同一个人「录进来」和「选文件进来」
     * 会得到不同幅度的特征，变声结果对不上。
     *
     * @param inPlace true 时直接改写传入数组（音频来自本地变量时省一次拷贝）
     * @param maxGain 增益上限。归一化本身是无脑放大到 0.95，遇到「几乎全是底噪」的
     *   录音（用户没出声、麦克风被静音）会把噪声拉满，再喂给 RVC 就是一段纯噪声。
     *   录音路径传一个上限（约 +30dB）把这种情况压住；文件路径不限制。
     */
    fun preprocess16k(
        samples: FloatArray,
        inPlace: Boolean = true,
        maxGain: Float = Float.MAX_VALUE,
    ): FloatArray {
        val out = if (inPlace) samples else samples.copyOf()
        var mean = 0.0
        for (v in out) mean += v
        mean /= max(1, out.size)
        var peak = 1e-6f
        for (v in out) {
            val a = abs(v - mean).toFloat()
            if (a > peak) peak = a
        }
        val gain = (0.95f / peak).coerceAtMost(maxGain)
        val meanF = mean.toFloat()
        for (i in out.indices) out[i] = (out[i] - meanF) * gain
        return out
    }

    /**
     * MediaExtractor + MediaCodec 解出 PCM16 后转单声道 float。
     * PCM 存在可增长的 ShortArray 里（旧版用 ArrayList<Short> 装箱，几分钟的 mp3 就能撑爆 512 MB 堆）。
     * @param maxSec >0 时只解前 maxSec 秒（按输出采样率与声道数折算），够用就停
     */
    private fun decodeWithCodec(file: File, maxSec: Int = 0): Pair<FloatArray, Int> {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i; format = f; break
            }
        }
        require(trackIndex >= 0 && format != null) { tr("文件里没有音频轨道") }
        extractor.selectTrack(trackIndex)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var out = ShortArray(1 shl 18)
        var n = 0
        val info = MediaCodec.BufferInfo()
        var sawInputEos = false
        var sawOutputEos = false
        var srcBuf: ByteBuffer? = null

        while (!sawOutputEos) {
            if (!sawInputEos) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)!!
                    val sz = extractor.readSampleData(inBuf, 0)
                    if (sz < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawInputEos = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val nf = codec.outputFormat
                sampleRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (outIdx >= 0) {
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(outIdx)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    srcBuf = buf
                    val sb: ShortBuffer = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val cnt = sb.remaining()
                    if (n + cnt > out.size) out = out.copyOf(maxOf(out.size * 2, n + cnt))
                    sb.get(out, n, cnt)
                    n += cnt
                    if (maxSec > 0 && n.toLong() >= maxSec.toLong() * sampleRate * max(1, channels)) sawOutputEos = true
                }
                codec.releaseOutputBuffer(outIdx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEos = true
            }
        }
        srcBuf?.clear()
        codec.stop(); codec.release(); extractor.release()

        val ch = max(1, channels)
        val frames = n / ch
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var acc = 0f
            for (c in 0 until ch) acc += out[f * ch + c] / 32768f
            mono[f] = acc / ch
        }
        return mono to sampleRate
    }

    /**
     * 阶段 B11（人声分离）：按原采样率解码成立体声，交错 float32（小端）流式写进 [dst]，不在内存里留整首。
     * 单声道复制成两路；多于两声道只取前两路。返回（采样率，帧数）。WAV 支持 PCM 8/16/24/32 位和 32 位浮点。
     */
    fun decodeStereoF32(ctx: Context, uri: Uri, dst: File): Pair<Int, Long> {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException(tr("无法读取所选文件"))
        java.io.BufferedOutputStream(dst.outputStream(), 1 shl 18).use { o ->
            val bb = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
            var frames = 0L
            fun put(l: Float, r: Float) {
                if (bb.remaining() < 8) { o.write(bb.array(), 0, bb.position()); bb.clear() }
                bb.putFloat(l); bb.putFloat(r); frames++
            }
            val isWav = bytes.size > 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
            val sr: Int
            if (isWav) {
                val w = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                var pos = 12; var fmt = -1; var ch = 0; var rate = 0; var bits = 0; var data = -1; var dataLen = 0
                while (pos + 8 <= bytes.size) {
                    val id = String(bytes, pos, 4, Charsets.US_ASCII); val len = w.getInt(pos + 4)
                    val body = pos + 8
                    if (id == "fmt ") {
                        fmt = w.getShort(body).toInt() and 0xffff; ch = w.getShort(body + 2).toInt(); rate = w.getInt(body + 4); bits = w.getShort(body + 14).toInt()
                        if (fmt == 0xFFFE && len >= 26) fmt = w.getShort(body + 24).toInt() and 0xffff
                    } else if (id == "data") { data = body; dataLen = minOf(len.toLong() and 0xffffffffL, (bytes.size - body).toLong()).toInt(); break }
                    pos = body + len + (len and 1)
                }
                require(data >= 0 && ch > 0 && rate > 0 && (fmt == 1 || fmt == 3)) { tr("WAV 格式不支持") }
                val bps = bits / 8
                val n = dataLen / (bps * ch)
                fun sample(off: Int): Float = when {
                    fmt == 3 && bits == 32 -> w.getFloat(off)
                    bits == 8 -> ((bytes[off].toInt() and 0xff) - 128) / 128f
                    bits == 16 -> w.getShort(off) / 32768f
                    bits == 24 -> ((bytes[off].toInt() and 0xff) or ((bytes[off + 1].toInt() and 0xff) shl 8) or (bytes[off + 2].toInt() shl 16)) / 8388608f
                    bits == 32 -> w.getInt(off) / 2147483648f
                    else -> throw IllegalArgumentException(tr("WAV 格式不支持"))
                }
                for (f in 0 until n) {
                    val b0 = data + f * bps * ch
                    val l = sample(b0); val r = if (ch > 1) sample(b0 + bps) else l
                    put(l, r)
                }
                sr = rate
            } else {
                val tmp = File(ctx.cacheDir, "in_${System.currentTimeMillis()}")
                tmp.writeBytes(bytes)
                try { sr = codecStereo(tmp) { l, r -> put(l, r) } } finally { tmp.delete() }
            }
            o.write(bb.array(), 0, bb.position())
            return sr to frames
        }
    }

    /** MediaCodec 解码（PCM16），逐帧回调前两路；返回采样率 */
    private fun codecStereo(file: File, put: (Float, Float) -> Unit): Int {
        val ex = MediaExtractor(); ex.setDataSource(file.absolutePath)
        var track = -1; var format: MediaFormat? = null
        for (i in 0 until ex.trackCount) { val f = ex.getTrackFormat(i); if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; format = f; break } }
        require(track >= 0 && format != null) { tr("文件里没有音频轨道") }
        ex.selectTrack(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0); codec.start()
        var sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val info = MediaCodec.BufferInfo()
        var inEos = false; var outEos = false
        var sh = ShortArray(1 shl 14)
        try {
            while (!outEos) {
                // 阶段 B12：有空的输入缓冲就一次喂满（原来每轮只喂一个、再等 10 ms 输出，解码器流水线吃不满；真机 217 s mp3 解码 9.0 s）
                var fed = 0
                while (!inEos) {
                    val ii = codec.dequeueInputBuffer(0)
                    if (ii < 0) break
                    val ib = codec.getInputBuffer(ii)!!
                    val sz = ex.readSampleData(ib, 0)
                    if (sz < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                    else { codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                    fed++
                }
                val oi = codec.dequeueOutputBuffer(info, 2_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = codec.outputFormat; sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (oi >= 0) {
                    if (info.size > 0) {
                        val buf = codec.getOutputBuffer(oi)!!
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val sb = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val cnt = sb.remaining()
                        if (cnt > sh.size) sh = ShortArray(cnt)
                        sb.get(sh, 0, cnt)
                        val c = max(1, ch)
                        for (f in 0 until cnt / c) { val l = sh[f * c] / 32768f; put(l, if (c > 1) sh[f * c + 1] / 32768f else l) }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                }
            }
        } finally { runCatching { codec.stop() }; codec.release(); ex.release() }
        return sr
    }

    /**
     * 阶段 B11：流式写 16 位 WAV（[ch] 声道，[frames] 帧）到 output/。
     * 阶段 B13（用户 12-23 16:20）：文件变声结果不再自动复制进「音乐/MicMask」，用户点「导出」才写过去（[exportToMusic]）。
     * [fill] 被反复调用，每次往数组里写最多 [block] 帧交错样本（已是最终幅度，这里只夹到 ±1），返回写了几帧，0 = 结束。
     */
    fun saveWavStream(ctx: Context, baseName: String, sampleRate: Int, ch: Int, frames: Long, block: Int = 1 shl 14,
                      fill: (FloatArray) -> Int): SaveResult {
        val fileName = "$baseName.wav"
        val f = File(outputDir(ctx), fileName)
        val dataLen = frames * 2 * ch
        require(dataLen + 36 <= 0xFFFFFFFFL) { "结果太长，超出 WAV 上限" }
        // 阶段 B12：写的同时算 SHA-256（导出到 Music 的 WAV 和它逐字节相同，分离复用时据此校验）和波形条峰值（结果区直接用，不再回读整个文件）
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val pk = WavePeaks.Acc(frames, WavePeaks.BINS)
        java.io.BufferedOutputStream(f.outputStream(), 1 shl 18).use { o ->
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray(Charsets.US_ASCII)); h.putInt((36 + dataLen).toInt())
            h.put("WAVE".toByteArray(Charsets.US_ASCII))
            h.put("fmt ".toByteArray(Charsets.US_ASCII)); h.putInt(16)
            h.putShort(1); h.putShort(ch.toShort())
            h.putInt(sampleRate); h.putInt(sampleRate * 2 * ch)
            h.putShort((2 * ch).toShort()); h.putShort(16)
            h.put("data".toByteArray(Charsets.US_ASCII)); h.putInt(dataLen.toInt())
            o.write(h.array()); md.update(h.array())
            val buf = FloatArray(block * ch)
            val ob = ByteBuffer.allocate(block * ch * 2).order(ByteOrder.LITTLE_ENDIAN)
            var left = frames
            while (left > 0) {
                val m = minOf(fill(buf).toLong(), left).toInt()
                if (m <= 0) break
                ob.clear()
                for (i in 0 until m * ch) {
                    val q = (buf[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    ob.putShort(q)
                    if (i % ch == 0) pk.add(q / 32768f)
                }
                o.write(ob.array(), 0, ob.position()); md.update(ob.array(), 0, ob.position())
                left -= m
            }
            while (left > 0) { val k = minOf(left, 16384L).toInt(); val z = ByteArray(k * 2 * ch); o.write(z); md.update(z); repeat(k) { pk.add(0f) }; left -= k }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        WavePeaks.put(f, pk.result())
        return SaveResult(f, f.absolutePath, null, f.length(), sha)
    }

    /** 录音落盘目录：外部私有目录/recordings（外部不可用时退回内部） */
    fun recordingsDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "recordings").also { it.mkdirs() }

    /**
     * 只写 App 私有目录的 WAV（不进系统媒体库）。
     *
     * 用于录音这类「中间素材」：用户不需要在系统音乐 App 里看到几十条试录片段，
     * 但要能在应用内回放和再次作为输入。
     */
    fun saveLocalWav(
        ctx: Context,
        samples: FloatArray,
        sampleRate: Int,
        subDir: String,
        baseName: String,
        normalize: Boolean = true,
        maxGain: Float = Float.MAX_VALUE,
    ): File {
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, subDir).also { it.mkdirs() }
        val f = File(dir, "$baseName.wav")
        val data = if (normalize) preprocess16k(samples.copyOf(), inPlace = true, maxGain = maxGain) else samples
        // 传 peak = 实际峰值，避免 Wav.write 内部再做一次归一化把 maxGain 的限制抹掉
        var mx = 1e-9f
        for (s in data) if (abs(s) > mx) mx = abs(s)
        Wav.write(f, data, sampleRate, peak = minOf(0.95f, mx))
        return f
    }

    /** 列出某个 App 子目录里的 wav，按修改时间倒序（新录的排前面） */
    fun listWavs(ctx: Context, subDir: String): List<File> {
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, subDir)
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.equals("wav", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /** [size] / [sha256]：阶段 B12 流式写 WAV 时顺便算的整文件大小和 SHA-256（导出后分离结果复用时校验用）；其它写法为 -1 / ""。
     *  阶段 B13 起文件变声的两种写法（[saveWavStream] / [saveWavFromF32]）[mediaUri] 都是 null（不再自动进「音乐/MicMask」） */
    class SaveResult(val file: File, val displayPath: String, val mediaUri: Uri?, val size: Long = -1, val sha256: String = "")

    /** 保存 40k 单声道 WAV。总是先落本地文件（用于播放/分享），再尝试复制进系统「音乐/MicMask」。 */
    fun saveWav(ctx: Context, samples: FloatArray, sampleRate: Int, baseName: String): SaveResult {
        val bytes = buildWav(samples, sampleRate, 0.95f)
        val fileName = "$baseName.wav"

        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "output").also { it.mkdirs() }
        val f = File(dir, fileName)
        f.writeBytes(bytes)

        var uri: Uri? = null
        var display = f.absolutePath
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/MicMask")
                    put(MediaStore.Audio.Media.IS_MUSIC, 1)
                }
                val u = ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                if (u != null) {
                    ctx.contentResolver.openOutputStream(u)?.use { it.write(bytes) }
                    uri = u
                    display = tr("音乐/MicMask/{0}", fileName)
                }
            } catch (_: Exception) {
            }
        }
        return SaveResult(f, display, uri)
    }

    /**
     * 文件变声（feat/file-vc）：把逐段写好的临时 f32 文件（小端，[n] 个样本）流式转成 16 bit WAV，峰值归一化到 0.95（[maxAbs] 为写入时统计的峰值），
     * 存进 output/（阶段 B13 起不再自动复制到「音乐/MicMask」，导出时才写）。全程按 64 KB 分块，不把整段结果放进内存。
     */
    fun saveWavFromF32(ctx: Context, f32: File, n: Long, sampleRate: Int, baseName: String, maxAbs: Float): SaveResult {
        val fileName = "$baseName.wav"
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "output").also { it.mkdirs() }
        val f = File(dir, fileName)
        val gain = 0.95f / maxOf(maxAbs, 1e-9f)
        val dataLen = n * 2
        require(dataLen + 36 <= 0xFFFFFFFFL) { "结果太长，超出 WAV 上限" }
        java.io.BufferedOutputStream(f.outputStream(), 1 shl 18).use { o ->
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray(Charsets.US_ASCII)); h.putInt((36 + dataLen).toInt())
            h.put("WAVE".toByteArray(Charsets.US_ASCII))
            h.put("fmt ".toByteArray(Charsets.US_ASCII)); h.putInt(16)
            h.putShort(1); h.putShort(1)
            h.putInt(sampleRate); h.putInt(sampleRate * 2)
            h.putShort(2); h.putShort(16)
            h.put("data".toByteArray(Charsets.US_ASCII)); h.putInt(dataLen.toInt())
            o.write(h.array())
            java.io.BufferedInputStream(f32.inputStream(), 1 shl 18).use { i ->
                val inb = ByteArray(1 shl 16); val outb = ByteBuffer.allocate(1 shl 15).order(ByteOrder.LITTLE_ENDIAN)
                var left = n
                while (left > 0) {
                    val want = (minOf(left, (inb.size / 4).toLong()) * 4).toInt()
                    var got = 0
                    while (got < want) { val r = i.read(inb, got, want - got); if (r < 0) break; got += r }
                    if (got <= 0) break
                    val fb = ByteBuffer.wrap(inb, 0, got).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    outb.clear()
                    while (fb.hasRemaining()) { val v = (fb.get() * gain).coerceIn(-1f, 1f); outb.putShort((v * 32767f).toInt().toShort()) }
                    o.write(outb.array(), 0, outb.position())
                    left -= got / 4
                    if (got < want) break
                }
                // 临时文件比预期短（理论上不会）：补静音，保证头里的长度对得上
                while (left > 0) { val k = minOf(left, 16384L).toInt(); o.write(ByteArray(k * 2)); left -= k }
            }
        }
        return SaveResult(f, f.absolutePath, null)
    }

    private fun buildWav(samples: FloatArray, sampleRate: Int, peak: Float): ByteArray {
        var maxAbs = 1e-9f
        for (s in samples) if (abs(s) > maxAbs) maxAbs = abs(s)
        val gain = peak / maxAbs
        val dataLen = samples.size * 2
        val bb = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII)); bb.putInt(36 + dataLen)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII)); bb.putInt(16)
        bb.putShort(1); bb.putShort(1)
        bb.putInt(sampleRate); bb.putInt(sampleRate * 2)
        bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII)); bb.putInt(dataLen)
        for (s in samples) {
            val v = (s * gain).coerceIn(-1f, 1f)
            bb.putShort((v * 32767f).toInt().toShort())
        }
        return bb.array()
    }

    // ---------------------------------------------------------------- 文件变声体验（P3）

    /** 不解码，先读时长（秒）；读不到返回 null。用来在解码前拦截超长音频 */
    fun probeDurationSec(ctx: Context, uri: Uri): Float? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { it / 1000f }
        } finally { runCatching { r.release() } }
    }.getOrNull()

    /** 输入波形缩略图：分 [bins] 段取峰值（0..1） */
    fun waveOf(x: FloatArray, bins: Int = 160): FloatArray {
        if (x.isEmpty()) return FloatArray(0)
        val out = FloatArray(bins); var mx = 1e-6f
        for (b in 0 until bins) {
            val a = (x.size.toLong() * b / bins).toInt(); val e = maxOf(a + 1, (x.size.toLong() * (b + 1) / bins).toInt())
            var p = 0f; var i = a; while (i < e && i < x.size) { val v = abs(x[i]); if (v > p) p = v; i++ }
            out[b] = p; if (p > mx) mx = p
        }
        for (b in 0 until bins) out[b] /= mx
        return out
    }

    fun outputDir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "output").also { it.mkdirs() }

    /** 结果历史：output/ 里的 wav/m4a，新→旧 */
    fun listOutputs(ctx: Context): List<File> = outputDir(ctx).listFiles()
        ?.filter { it.isFile && it.extension.lowercase() in setOf("wav", "m4a") && !it.name.startsWith("autorun") }
        ?.sortedByDescending { it.lastModified() } ?: emptyList()

    /** LRU：只留最近 [keep] 条（App 内副本；已存进「音乐/MicMask」的不动） */
    fun pruneOutputs(ctx: Context, keep: Int = 30): Int {
        val old = listOutputs(ctx).drop(keep)
        old.forEach { it.delete() }
        return old.size
    }

    /** 阶段 B14：一次 M4A 编码的结果（输出采样率、声道、实际用的编码器、循环统计），写进 FILEVC_EXPORT 和编码日志 */
    class M4aResult(val rate: Int, val ch: Int, val codec: String, val codecKind: String, val stats: micmask.core.AacLoop.Stats)

    /**
     * WAV → M4A（AAC-LC 128 kbps），用系统 MediaCodec + MediaMuxer，不引第三方编码库。
     * 阶段 B13（用户 12-23 16:20：B12 导出的 M4A 放不了）：保持原声道（文件变声的 _mix / _inst / _vocal_orig 是 44.1 kHz 立体声，
     * B12 下混成单声道再重采样到 48 kHz）；原采样率是 AAC 标准采样率就不重采样（[M4aPlan.outRate]），否则整段重采样到 48 kHz；
     * 16 位 PCM 按块流式送进编码器（不整段读进内存），时间戳 = 已送帧数 × 10^6 / 采样率；数据送完再送一个空的 EOS 并把输出 drain 完；
     * 先写 [dst].tmp，muxer stop 之后才改名；任何一步出错（含取消、看门狗）删掉临时文件。
     * 阶段 B14（真机 ph-1708：217 s 音频编码 148 s）：输入输出交替循环换成 [micmask.core.AacLoop]（输出一次取完、输入一次填满、
     * 没动静才等 10 ms、30 s 没有任何输出才判失败），[progress] 按已编码样本数报 0..1，[cancelled] 每轮查。
     */
    fun encodeM4a(src: File, dst: File, cancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {}): M4aResult {
        val h = micmask.core.M4aPlan.header(src)
        require(h.pcm16) { "只支持 16 位 PCM WAV（这个是 ${h.bits} 位，格式 ${h.format}）" }
        val ch = micmask.core.M4aPlan.outChannels(h.channels)
        val sr = micmask.core.M4aPlan.outRate(h.rate)
        val tmp = File(dst.path + ".tmp"); tmp.delete()
        // 来源：每次往 [out] 里写最多 [max] 帧交错 16 位样本，返回帧数，0 = 结束
        val next: (ShortArray, Int) -> Int
        if (sr == h.rate) {
            val raf = java.io.RandomAccessFile(src, "r").also { it.seek(h.dataOffset) }
            var left = h.frames
            val inCh = h.channels
            var bytes = ByteArray(1 shl 16)
            next = { out, max ->
                if (bytes.size < max * 2 * inCh) bytes = ByteArray(max * 2 * inCh)
                val n = minOf(max.toLong(), left).toInt()
                if (n <= 0) 0 else {
                    raf.readFully(bytes, 0, n * 2 * inCh)
                    val bb = ByteBuffer.wrap(bytes, 0, n * 2 * inCh).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) for (c in 0 until inCh) { val v = bb.short; if (c < ch) out[i * ch + c] = v }
                    left -= n; n
                }
            }
            try { return encodeAac(next, sr, ch, h.frames, tmp, dst, cancelled, progress) } finally { raf.close() }
        } else {
            // 非 AAC 标准采样率（如 RVC 的 40 kHz）：按声道读出、各自重采样到 48 kHz
            val inCh = h.channels
            require(h.frames <= Int.MAX_VALUE) { "文件太长" }
            val chans = Array(ch) { FloatArray(h.frames.toInt()) }
            java.io.RandomAccessFile(src, "r").use { raf ->
                raf.seek(h.dataOffset)
                val bytes = ByteArray(inCh * 2 * 8192); var f0 = 0
                while (f0 < h.frames) {
                    val n = minOf(8192L, h.frames - f0).toInt()
                    raf.readFully(bytes, 0, n * 2 * inCh)
                    val bb = ByteBuffer.wrap(bytes, 0, n * 2 * inCh).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) for (c in 0 until inCh) { val v = bb.short; if (c < ch) chans[c][f0 + i] = v / 32768f }
                    f0 += n
                }
            }
            if (cancelled()) throw micmask.core.AacLoop.Cancelled()
            val rs = Array(ch) { micmask.core.Resampler.convert(chans[it], h.rate, sr) }
            var pos = 0; val total = rs[0].size
            next = { out, max ->
                val n = minOf(max, total - pos)
                for (i in 0 until n) for (c in 0 until ch) out[i * ch + c] = (rs[c][pos + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                pos += n; n
            }
            return encodeAac(next, sr, ch, total.toLong(), tmp, dst, cancelled, progress)
        }
    }

    /** 编码器是哪一类（日志用）：Android 10 起 MediaCodecInfo 能直接说；更早按名字猜（c2.android / OMX.google 是系统软件编码器） */
    private fun codecKind(enc: MediaCodec): String {
        val n = enc.name
        if (Build.VERSION.SDK_INT >= 29) runCatching {
            val i = enc.codecInfo
            return (if (i.isVendor) "厂商" else "系统") + (if (i.isHardwareAccelerated) "硬件" else if (i.isSoftwareOnly) "软件" else "") + "编码器"
        }
        return if (n.startsWith("c2.android.") || n.startsWith("OMX.google.")) "系统软件编码器（按名字判断）" else "厂商编码器（按名字判断）"
    }

    private fun encodeAac(next: (ShortArray, Int) -> Int, sr: Int, ch: Int, totalFrames: Long, tmp: File, dst: File,
                          cancelled: () -> Boolean, progress: (Float) -> Unit): M4aResult {
        val P = micmask.core.M4aPlan
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, P.bitRate(ch))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val codec = enc.name
        val kind = runCatching { codecKind(enc) }.getOrDefault("?")
        var mux: android.media.MediaMuxer? = null
        var ok = false
        var inCap = -1
        try {
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val m = android.media.MediaMuxer(tmp.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { mux = it }
            var track = -1
            val info = MediaCodec.BufferInfo()
            var shorts = ShortArray(0)
            val io = object : micmask.core.AacLoop.Enc {
                override fun dequeueIn(timeoutUs: Long) = enc.dequeueInputBuffer(timeoutUs)
                override fun feed(idx: Int, ptsUs: Long): Int {
                    val buf = enc.getInputBuffer(idx)!!; buf.clear(); buf.order(ByteOrder.LITTLE_ENDIAN)
                    if (inCap < 0) inCap = buf.capacity()
                    val max = P.framesPerBuffer(buf.remaining(), ch)
                    if (shorts.size < max * ch) shorts = ShortArray(max * ch)
                    val n = next(shorts, max)
                    if (n <= 0) return 0
                    buf.asShortBuffer().put(shorts, 0, n * ch)
                    enc.queueInputBuffer(idx, 0, n * ch * 2, ptsUs, 0)
                    return n
                }
                override fun queueEos(idx: Int, ptsUs: Long) = enc.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                override fun dequeueOut(o: micmask.core.AacLoop.Out, timeoutUs: Long): Int {
                    val r = enc.dequeueOutputBuffer(info, timeoutUs)
                    if (r >= 0) {
                        o.size = info.size; o.ptsUs = info.presentationTimeUs
                        o.eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        o.config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    }
                    return r
                }
                // outputFormat 里带 csd-0（AudioSpecificConfig），muxer 据此写 esds
                override fun startMux() { track = m.addTrack(enc.outputFormat); m.start() }
                override fun write(idx: Int, o: micmask.core.AacLoop.Out) {
                    val ob = enc.getOutputBuffer(idx)!!
                    ob.position(info.offset); ob.limit(info.offset + info.size); m.writeSampleData(track, ob, info)
                }
                override fun releaseOut(idx: Int) = enc.releaseOutputBuffer(idx, false)
            }
            val st = micmask.core.AacLoop.run(io, sr, totalFrames, { System.currentTimeMillis() }, cancelled, progress)
            m.stop(); m.release(); mux = null
            ok = true
            val sec = st.fedFrames.toDouble() / sr
            runCatching {
                L.i("M4A 编码：编码器 $codec（$kind），${sr}Hz ${ch} 声道，输入缓冲 ${inCap} 字节，送入 ${st.fedFrames} 帧 / ${"%.2f".format(sec)} 秒音频，" +
                    "用时 ${st.ms}ms（每秒送 ${if (st.ms > 0) (st.fedFrames * ch * 2 * 1000 / st.ms / 1024) else -1} KB，约 ${if (st.ms > 0) "%.1f".format(sec * 1000 / st.ms) else "?"} 倍速），" +
                    "输出 ${st.outBuffers} 帧，空等 ${st.waits} 次 / ${st.loops} 轮")
            }
            dst.delete()
            if (!tmp.renameTo(dst)) { tmp.delete(); throw java.io.IOException("改名失败：${dst.name}") }
            return M4aResult(sr, ch, codec, kind, st)
        } catch (t: Throwable) {
            runCatching { L.i("M4A 编码失败：编码器 $codec（$kind），${sr}Hz ${ch} 声道，输入缓冲 ${inCap} 字节：${t.javaClass.simpleName}：${t.message}") }
            throw t
        } finally {
            runCatching { enc.stop() }; runCatching { enc.release() }
            mux?.let { runCatching { it.stop() }; runCatching { it.release() } }
            if (!ok) tmp.delete()
        }
    }

    /** 媒体文件时长（毫秒，MediaMetadataRetriever 读容器）；读不出为 -1 */
    fun mediaDurationMs(f: File): Long = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try { r.setDataSource(f.absolutePath); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L } finally { r.release() }
    }.getOrDefault(-1L)

    /** 导出结果：[display] 给用户看的位置，[uri] 写进媒体库的地址（Android 10 以下为 null），[bytes] 写了多少字节，[sha256] 写进去的内容的 SHA-256 */
    class Exported(val display: String, val uri: Uri?, val bytes: Long, val sha256: String)

    /**
     * 阶段 B13：把 App 内文件写进系统「音乐/MicMask」（只在用户点「导出」时调用）。
     * 先以 IS_PENDING = 1 插入（写完之前别的 App、媒体扫描看不到这个文件），写完再清 IS_PENDING；写的同时算 SHA-256。
     * 失败时删掉插入的那一条并抛异常（B12 的 copyToMusic 吞掉异常返回 null，调用方就当成「导出到 App 目录」，没有日志）。
     * Android 10 以下没有 RELATIVE_PATH，返回 null，调用方用 App 内的路径。
     */
    fun exportToMusic(ctx: Context, f: File, mime: String): Exported? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, f.name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/MicMask")
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val u = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: throw java.io.IOException("媒体库拒绝新建文件（insert 返回空）")
        try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            var n = 0L
            (cr.openOutputStream(u) ?: throw java.io.IOException("打不开媒体库文件")).use { os ->
                f.inputStream().use { ins -> val b = ByteArray(1 shl 16); while (true) { val k = ins.read(b); if (k < 0) break; os.write(b, 0, k); md.update(b, 0, k); n += k } }
            }
            if (n != f.length()) throw java.io.IOException("只写进 $n / ${f.length()} 字节")
            cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            // 媒体库可能因重名改了文件名（x (1).m4a），显示实际名字
            val name = runCatching { cr.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull() ?: f.name
            return Exported(tr("音乐/MicMask/{0}", name), u, n, md.digest().joinToString("") { "%02x".format(it) })
        } catch (t: Throwable) {
            runCatching { cr.delete(u, null, null) }
            throw t
        }
    }
}
