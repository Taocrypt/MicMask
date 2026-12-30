package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import micmask.core.FileVcMem
import micmask.core.FileVcOrt
import micmask.core.PeakLimiter
import micmask.core.SincResampler
import micmask.core.VocalSep
import micmask.core.VocalSepCache
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel

/**
 * 文件变声「分离人声和伴奏」的执行（阶段 B11 / 人声分离 V1，B12 加复用和限幅）。
 *
 * 流程：
 *  0. 复用（阶段 B12，[VocalSepCache]）：按输入内容的指纹（大小 + 头中尾各 1 MB 的 SHA-256 + 分离模型 SHA-256）先找内部缓存，
 *     再找用户导出到 Music/MicMask 的 _vocal_orig、_inst（阶段 B13 起结果不再自动进 Music，只认导出过的；大小和 SHA-256 都对上才用），都没有才分离。
 *     变声引擎、音色、变调、音量都不影响指纹，换音色重新变声不用再分离；
 *  1. 输入：选文件时留下的原采样率立体声 PCM（[AudioIo.RawPcm]，不再解码第二遍；没有时现解码），不是 44.1 kHz 就重采样到 44.1 kHz，得到 x；
 *  2. ORT 跑不含权重的模板 + 原版 .pte（[VocalSepStore]），逐窗分离出人声 v；伴奏 a = x − v 存成文件；
 *  3. **分离会话关掉**，再交给变声引擎：v 下混单声道、多相表重采样到 16 kHz（分块多线程）、和普通输入一样预处理；
 *  4. 变声结果 v′ 重采样到 44.1 kHz、对齐长度，按「人声音量 × 响度匹配 × v′ + 伴奏音量 × a」混合，
 *     峰值限制器（阈值 −1 dBFS，前看 5 ms，释放 80 ms，[PeakLimiter]）只压超标的峰附近，写合并结果 _mix；
 *     打开「另存人声和伴奏」时再写变声人声 _vocal（单声道，含人声音量和响度匹配，不限幅）、伴奏 _inst（立体声，原样 a）、
 *     原人声 _vocal_orig（立体声，原样 v），_inst 和 _vocal_orig 的大小和 SHA-256 记进索引，下次复用。
 */
internal object VocalSepRun {
    /** 文件页的设置；[raw] = 选文件时留下的原采样率立体声 PCM（有就不再解码） */
    class Opts(val uri: Uri?, val volV: Float, val volA: Float, val keep: Boolean, val raw: AudioIo.RawPcm? = null,
               /** 「分离用 NPU」开着且本机能用（骁龙已下载 NPU 组件 / 天玑）；准备或校验不过、出错都自动用 CPU（[VocalSepNpu]）。高质量档恒为 false */
               val npu: Boolean = false,
               /** 这次用的分离模型（「分离质量」：标准 [VocalSep.STD] / 高质量 [VocalSep.HQ]，见 [VocalSepTier.pick]） */
               val model: VocalSep.Model = VocalSep.STD,
               /** 要了高质量档但这次用标准档的原因（界面提示用；没要或用成为 null） */
               val hqNote: String? = null) {
        /** 高质量档失败回落标准档：同样的设置换成标准档，记下原因 */
        fun fallback(why: String) = Opts(uri, volV, volA, keep, raw, npu = false, model = VocalSep.STD, hqNote = why)
    }

    /** 高质量档开跑前就知道跑不了（可用内存不够等）：不试，直接回落标准档 */
    class HqSkip(msg: String) : IllegalStateException(msg)

    /**
     * 分离结果：v（人声）、a（伴奏）都是 44.1 kHz 交错立体声 float32 文件，[n] 帧。
     * [from] = 来源（新分离 / 缓存 / Music/MicMask 已校验），[fp] = 指纹（没有输入文件时 null），[temp] = 用完要删（没进缓存）。
     */
    class Sep(val v: File, val a: File, val n: Int, val v16: FloatArray, val srcRate: Int, val vocalDb: Double, val desc: String,
              val fp: String?, val from: String, private val tempDir: File?,
              /** 要了 NPU 但没用成（准备失败、校验不过、中途出错）时给界面的原因；用成或没要为 null */
              val npuNote: String? = null) {
        /** 实际用的分离模型；[hqNote] = 要了高质量档但用了标准档的原因（界面提示），由 [separate] 填 */
        var model: VocalSep.Model = VocalSep.STD
        var hqNote: String? = null
        val reused get() = from != FROM_NEW
        /** 没进缓存的（没有输入文件、写缓存失败）用完就删；缓存里的留着 */
        fun delete() { tempDir?.deleteRecursively() }
    }

    class Mixed(val mix: AudioIo.SaveResult, val vocal: File?, val inst: File?, val orig: File?, val gainDb: Float,
                val lim: PeakLimiter.Stats, val peak: Float, val ms: Long)

    const val FROM_NEW = "新分离"
    const val FROM_CACHE = "缓存"
    const val FROM_MUSIC = "Music/MicMask 已导出的"

    /** 分离需要的可用内存下限（估计：ORT 关内存池单窗峰值约 300 MB，再留余量） */
    const val MIN_AVAIL = 600L shl 20

    fun cache(ctx: Context) = VocalSepCache(File(ctx.cacheDir, "vsep_cache"), File(ctx.filesDir, "vsep_index.json"))

    private fun map(f: File, bytes: Long, rw: Boolean): FloatBuffer =
        RandomAccessFile(f, if (rw) "rw" else "r").use { raf ->
            if (rw) raf.setLength(bytes)
            raf.channel.map(if (rw) FileChannel.MapMode.READ_WRITE else FileChannel.MapMode.READ_ONLY, 0, bytes)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        }

    private fun readF32(f: File): FloatArray {
        val n = (f.length() / 4).toInt()
        val fb = map(f, n * 4L, false)
        return FloatArray(n).also { fb.get(it) }
    }

    private fun writeF32(f: File, x: FloatArray) {
        val fb = map(f, x.size * 4L, true); fb.put(x)
    }

    /** Music 里的另存文件：content:// 走 ContentResolver，其它当本地路径 */
    private fun store(ctx: Context) = object : VocalSepCache.Store {
        override fun open(uri: String) = runCatching {
            if (uri.startsWith("content:")) ctx.contentResolver.openInputStream(Uri.parse(uri))
            else File(uri).takeIf { it.isFile }?.inputStream()
        }.getOrNull()
    }

    /** 输入文件的大小和修改时间（读不到为 -1） */
    private fun sizeTime(ctx: Context, uri: Uri): Pair<Long, Long> {
        var size = -1L; var mtime = -1L
        runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(android.provider.OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                    c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { mtime = c.getLong(it) }
                    if (mtime <= 0) c.getColumnIndex(android.provider.MediaStore.MediaColumns.DATE_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { mtime = c.getLong(it) * 1000 }
                }
            }
        }
        if (uri.scheme == "file") uri.path?.let { File(it) }?.let { if (size < 0) size = it.length(); if (mtime <= 0) mtime = it.lastModified() }
        return size to mtime
    }

    /** 指纹：先用 URI + 大小 + 修改时间预判，没记过才读文件头中尾各 1 MB 算。指纹含模型 SHA-256，两档分开（预判也按档分开） */
    private fun fingerprint(ctx: Context, c: VocalSepCache, uri: Uri, m: VocalSep.Model): Pair<String, String> {
        val (size, mtime) = sizeTime(ctx, uri)
        val tier = if (m == VocalSep.STD) "" else m.id
        c.hint(uri.toString(), size, mtime, tier)?.let { return it to "预判命中" }
        val fp = runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                    val len = ch.size()
                    VocalSepCache.fingerprint(len, m.sha256) { off, n ->
                        val b = java.nio.ByteBuffer.allocate(minOf(n.toLong(), len - off).toInt())
                        var p = off
                        while (b.hasRemaining()) { val k = ch.read(b, p); if (k <= 0) break; p += k }
                        b.array()
                    }
                }
            }
        }.getOrElse {
            // 不支持随机读的来源：整个读进来算
            val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            VocalSepCache.fingerprint(bytes.size.toLong(), m.sha256) { off, n -> bytes.copyOfRange(off.toInt(), minOf(bytes.size.toLong(), off + n).toInt()) }
        }
        c.addHint(fp, uri.toString(), size, mtime, tier)
        return fp to "读文件算"
    }

    /**
     * 分离或复用。[audio16] 是已经解码好的 16 kHz 单声道输入（[Opts.uri] 为 null 时用它升到 44.1 kHz 当立体声输入，不进缓存）。
     * [stage] 进度（文字，0..1），[cancelled] 抛 [FileVcRunner.Cancelled]。失败抛异常，调用方回退为不分离。
     * [beforeSeparate] 在确定要真正分离（缓存都没命中）时、开始分离前调用（调用方借此先释放已加载的变声引擎）。
     */
    fun separate(ctx: Context, o: Opts, audio16: FloatArray, threads: Int, stage: (String, Float) -> Unit, cancelled: () -> Boolean,
                 sample: () -> Unit, npuGate: Any = Any(), beforeSeparate: () -> Unit = {}): Sep {
        // 「分离质量」高质量档（nvs-p-v5，ExecuTorch CPU）：加载失败、内存不够（OOM / 开跑前可用内存不足）、任何异常都自动回落标准档，
        // 原因写日志和界面提示。回落时按标准档重新算指纹、重新找缓存（标准档以前分离过就直接复用）
        if (o.model != VocalSep.STD) {
            try {
                return separateWith(ctx, o, audio16, threads, stage, cancelled, sample, npuGate, beforeSeparate).also { it.model = o.model }
            } catch (e: Throwable) {
                if (e is FileVcRunner.Cancelled) throw e
                val why = hqWhy(e)
                if (e is HqSkip) L.w("FILEVC_SEP 高质量档（${o.model.id}）不试，回落标准档：$why")
                else L.e("FILEVC_SEP 高质量档（${o.model.id}，ExecuTorch CPU）失败，回落标准档：$why（${e.javaClass.simpleName}）", e)
                if (FileVcMem.isOom(e)) System.gc()
                stage(tr("高质量分离没成功，改用标准档"), 0f)
                val f = o.fallback(why)
                return separateWith(ctx, f, audio16, threads, stage, cancelled, sample, npuGate, beforeSeparate).also { it.model = VocalSep.STD; it.hqNote = why }
            }
        }
        return separateWith(ctx, o, audio16, threads, stage, cancelled, sample, npuGate, beforeSeparate).also { it.model = VocalSep.STD; it.hqNote = o.hqNote }
    }

    /** 高质量档失败的原因（给界面看，短） */
    private fun hqWhy(e: Throwable): String = when {
        e is HqSkip -> e.message ?: tr("可用内存不够")
        FileVcMem.isOom(e) -> tr("内存不足")
        e is UnsatisfiedLinkError || e is NoClassDefFoundError -> tr("ExecuTorch 运行库加载失败")
        else -> e.message?.take(80) ?: e.javaClass.simpleName
    }

    private fun separateWith(ctx: Context, o: Opts, audio16: FloatArray, threads: Int, stage: (String, Float) -> Unit, cancelled: () -> Boolean,
                             sample: () -> Unit, npuGate: Any, beforeSeparate: () -> Unit): Sep {
        val t0 = System.currentTimeMillis()
        if (!VocalSepStore.ready(ctx)) throw IllegalStateException(tr("没有人声分离模型"))
        if (o.model != VocalSep.STD && !VocalSepStore.ready(ctx, o.model)) throw HqSkip(tr("高质量模型还没下载"))
        val c = cache(ctx)
        val (fp, fpHow) = o.uri?.let { u -> runCatching { fingerprint(ctx, c, u, o.model) }.onFailure { L.w("人声分离：算不出输入指纹，这次不复用（${it.message}）") }.getOrNull() } ?: (null to "")
        val tFp = System.currentTimeMillis()
        if (fp != null) {
            c.findInternal(fp)?.let { e ->
                val v16 = readF32(e.v16)
                val desc = "复用分离结果（缓存） 模型=${o.model.id} 指纹=${fp.take(12)}（$fpHow，${tFp - t0}ms） 读取=${System.currentTimeMillis() - tFp}ms 上次分离耗时=${e.lng("sepMs")}ms"
                L.i("FILEVC_SEP $desc 输入=${"%.1f".format(e.int("n") / VocalSep.SR.toDouble())}s")
                stage(tr("已复用分离结果（缓存）"), 1f)
                return Sep(e.v, e.a, e.int("n"), v16, e.int("srcRate"), e.dbl("vocalDb"), desc, fp, FROM_CACHE, null)
            }
            val tm = System.currentTimeMillis()
            c.findMusic(fp, store(ctx))?.let { (orig, inst) ->
                stage(tr("已复用分离结果（已导出到音乐/MicMask 的）"), 0.5f)
                val r = runCatching { importMusic(ctx, c, fp, orig, inst, threads, cancelled) }
                    .onFailure { e -> if (e is FileVcRunner.Cancelled) throw e; L.w("人声分离：Music/MicMask 里的分离结果读不出来，重新分离（${e.message}）") }.getOrNull()
                if (r != null) {
                    val desc = "复用分离结果（Music/MicMask 已导出的，已校验） 模型=${o.model.id} 指纹=${fp.take(12)}（$fpHow，${tFp - t0}ms） 校验+导入=${System.currentTimeMillis() - tm}ms " +
                        "原人声=${orig.name} 伴奏=${inst.name}"
                    L.i("FILEVC_SEP $desc 输入=${"%.1f".format(r.n / VocalSep.SR.toDouble())}s")
                    return Sep(r.v, r.a, r.n, r.v16, r.srcRate, r.vocalDb, desc, fp, FROM_MUSIC, null)
                }
            } ?: run { if (System.currentTimeMillis() - tm > 50) L.i("人声分离：Music/MicMask 里没有导出过的可用分离结果（校验 ${System.currentTimeMillis() - tm}ms）") }
        }
        beforeSeparate()
        return separateNew(ctx, o, audio16, threads, stage, cancelled, sample, c, fp, fpHow, t0, npuGate)
    }

    private class Imported(val v: File, val a: File, val n: Int, val v16: FloatArray, val srcRate: Int, val vocalDb: Double)

    /** 读 16 位立体声 44.1 kHz WAV（我们自己写的格式）到交错 float32 文件；返回帧数 */
    private fun wavToF32(ctx: Context, uri: String, dst: File): Int {
        val ins = (if (uri.startsWith("content:")) ctx.contentResolver.openInputStream(Uri.parse(uri)) else File(uri).inputStream())
            ?: throw java.io.FileNotFoundException(uri)
        ins.buffered(1 shl 18).use { s ->
            val dis = java.io.DataInputStream(s)
            val hdr = ByteArray(12); dis.readFully(hdr)
            require(String(hdr, 0, 4, Charsets.US_ASCII) == "RIFF" && String(hdr, 8, 4, Charsets.US_ASCII) == "WAVE") { "不是 WAV" }
            var ch = 0; var rate = 0; var bits = 0; var dataLen = -1L
            val b8 = ByteArray(8)
            while (true) {
                dis.readFully(b8)
                val id = String(b8, 0, 4, Charsets.US_ASCII)
                val len = java.nio.ByteBuffer.wrap(b8, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                if (id == "fmt ") {
                    val fb = ByteArray(len.toInt()); dis.readFully(fb)
                    val bb = java.nio.ByteBuffer.wrap(fb).order(ByteOrder.LITTLE_ENDIAN)
                    ch = bb.getShort(2).toInt(); rate = bb.getInt(4); bits = bb.getShort(14).toInt()
                    if (len and 1 == 1L) dis.skipBytes(1)
                } else if (id == "data") { dataLen = len; break }
                else dis.skipBytes((len + (len and 1)).toInt())
            }
            require(ch == 2 && rate == VocalSep.SR && bits == 16) { "格式不对（$ch 声道 $rate Hz $bits 位）" }
            val n = (dataLen / 4).toInt()
            val out = map(dst, n.toLong() * 8, true)
            val buf = ByteArray(1 shl 16); val fl = FloatArray(buf.size / 2)
            var left = n.toLong() * 4
            while (left > 0) {
                val k = minOf(buf.size.toLong(), left).toInt()
                dis.readFully(buf, 0, k)
                val bb = java.nio.ByteBuffer.wrap(buf, 0, k).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until k / 2) fl[i] = bb.getShort(2 * i) / 32768f
                out.put(fl, 0, k / 2); left -= k
            }
            return n
        }
    }

    private fun importMusic(ctx: Context, c: VocalSepCache, fp: String, orig: VocalSepCache.Ext, inst: VocalSepCache.Ext,
                            threads: Int, cancelled: () -> Boolean): Imported {
        val tmp = c.begin(fp)
        try {
            val vf = File(tmp, "v.f32"); val af = File(tmp, "a.f32")
            val n = wavToF32(ctx, orig.uri, vf)
            if (cancelled()) throw FileVcRunner.Cancelled()
            val na = wavToF32(ctx, inst.uri, af)
            require(n == na && n > 0) { "原人声 $n 帧、伴奏 $na 帧，对不上" }
            val v = map(vf, n.toLong() * 8, false); val a = map(af, n.toLong() * 8, false)
            val v16 = toV16(v, n, threads)
            val vdb = vocalDb(v, a, n)
            AudioIo.preprocess16k(v16)
            writeF32(File(tmp, "v16.f32"), v16)
            val e = c.commit(tmp, fp, mapOf("n" to n, "srcRate" to VocalSep.SR, "vocalDb" to vdb, "sepMs" to 0, "from" to "music"))
                ?: throw java.io.IOException("缓存写入失败")
            return Imported(e.v, e.a, n, v16, VocalSep.SR, vdb)
        } catch (t: Throwable) { tmp.deleteRecursively(); throw t }
    }

    /** v（交错立体声）下混单声道、44.1k → 16 kHz（多相表，分块多线程） */
    private fun toV16(v: FloatBuffer, n: Int, threads: Int): FloatArray {
        val rs = SincResampler(VocalSep.SR, 16000)
        val n16 = rs.outLen(n.toLong()).toInt()
        val out = FloatArray(n16)
        val blk = 1 shl 16
        val jobs = (0 until n16 step blk).toList()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads.coerceIn(1, 8))
        try {
            jobs.map { o0 ->
                pool.submit {
                    val c = minOf(blk, n16 - o0)
                    val rg = rs.inRange(o0.toLong(), c, n.toLong())
                    val m = (rg.last - rg.first + 1).toInt()
                    val st = FloatArray(2 * m)
                    val d = v.duplicate(); d.position((2 * rg.first).toInt()); d.get(st)
                    val mono = FloatArray(m) { (st[2 * it] + st[2 * it + 1]) * 0.5f }
                    rs.processArr(mono, rg.first, n.toLong(), o0.toLong(), c, out, o0)
                }
            }.forEach { it.get() }
        } finally { pool.shutdown() }
        return out
    }

    /** 人声相对原曲（v + a）的能量，dB；分块读 */
    private fun vocalDb(v: FloatBuffer, a: FloatBuffer, n: Int): Double {
        var ex = 0.0; var ev = 0.0
        val blk = 1 shl 16; val bv = FloatArray(blk); val ba = FloatArray(blk)
        val dv = v.duplicate(); val da = a.duplicate(); dv.position(0); da.position(0)
        var left = 2 * n
        while (left > 0) {
            val k = minOf(blk, left)
            dv.get(bv, 0, k); da.get(ba, 0, k)
            for (i in 0 until k) { val x = (bv[i] + ba[i]).toDouble(); val y = bv[i].toDouble(); ex += x * x; ev += y * y }
            left -= k
        }
        return if (ex > 0) 10 * kotlin.math.log10(maxOf(ev, 1e-30) / ex) else 0.0
    }

    /** 进程 RSS / 峰值 RSS（/proc/self/status 的 VmRSS / VmHWM，MB；读不到为 -1） */
    internal fun procMb(key: String): Long = runCatching {
        java.io.File("/proc/self/status").readLines().firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLong()?.shr(10)
    }.getOrNull() ?: -1L

    /** 系统可用内存（availMem − threshold，字节；读不到时当作足够） */
    private fun availBytes(ctx: Context): Long = runCatching {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi); mi.availMem - mi.threshold
    }.getOrDefault(Long.MAX_VALUE)

    /** 每窗耗时：首窗 / 中位 / 最大（ms）；首窗常含 NPU 或 CPU 的预热 */
    internal fun winStat(ms: List<Long>): String {
        if (ms.isEmpty()) return "-"
        val s = ms.sorted()
        return "首窗${ms[0]}ms 中位${s[s.size / 2]}ms 最大${s.last()}ms（${ms.size}窗）"
    }

    private fun separateNew(ctx: Context, o: Opts, audio16: FloatArray, threads: Int, stage: (String, Float) -> Unit, cancelled: () -> Boolean,
                            sample: () -> Unit, c: VocalSepCache, fp: String?, fpHow: String, t0: Long, npuGate: Any): Sep {
        // 高质量档：开跑前先看可用内存，不够就不试（回落标准档），省得读完音频再被杀
        if (o.model.runtime == VocalSep.Runtime.EXECUTORCH) {
            val av = availBytes(ctx)
            if (av < VocalSepTier.MIN_AVAIL_HQ) throw HqSkip(tr("可用内存不够（{0} MB，高质量档要 {1} MB）", av shr 20, VocalSepTier.MIN_AVAIL_HQ shr 20))
        }
        val h0 = android.os.Debug.getNativeHeapAllocatedSize() shr 20
        val rss0 = procMb("VmRSS")
        var rssPeak = rss0
        val dir = if (fp != null) c.begin(fp) else File(ctx.cacheDir, "vsep_tmp${System.nanoTime()}").also { it.mkdirs() }
        val raw = File(dir, "raw.f32")
        val xf = File(dir, "x.f32")
        val vf = File(dir, "v.f32")
        val af = File(dir, "a.f32")
        var ok = false
        try {
            // ---- 1. 输入（复用选文件时的 PCM）+ 重采样到 44.1 kHz ----
            stage(tr("分离人声：读取音频"), 0f)
            val reuseRaw = o.raw?.takeIf { it.file.isFile && it.file.length() == it.frames * 8 }
            var srcFile = raw
            val (srcRate, frames) = when {
                reuseRaw != null -> { srcFile = reuseRaw.file; reuseRaw.rate to reuseRaw.frames }
                o.uri != null -> AudioIo.decodeStereoF32(ctx, o.uri, raw)
                else -> {
                    java.io.BufferedOutputStream(raw.outputStream(), 1 shl 18).use { os ->
                        val bb = java.nio.ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                        for (s in audio16) { bb.clear(); bb.putFloat(s); bb.putFloat(s); os.write(bb.array()) }
                    }
                    16000 to audio16.size.toLong()
                }
            }
            if (frames <= 0) throw IllegalStateException(tr("音频是空的"))
            val tDec = System.currentTimeMillis()
            val n: Int
            var xFile = xf
            if (srcRate == VocalSep.SR) {
                xFile = srcFile                                            // 已是 44.1 kHz：直接读（选文件时的 PCM 只读不动，留给下次）
                n = frames.toInt()
            } else {
                val rs = SincResampler(srcRate, VocalSep.SR)
                n = rs.outLen(frames).toInt()
                val src = map(srcFile, frames * 8, false)
                val dst = map(xf, n.toLong() * 8, true)
                val blk = 1 shl 15; val tmp = FloatArray(blk)
                for (ch in 0 until 2) {
                    var o0 = 0
                    while (o0 < n) {
                        if (cancelled()) throw FileVcRunner.Cancelled()
                        val k = minOf(blk, n - o0)
                        val rg = rs.inRange(o0.toLong(), k, frames)
                        val m = (rg.last - rg.first + 1).toInt()
                        val st = FloatArray(2 * m); src.position((2 * rg.first).toInt()); src.get(st)
                        val mono = FloatArray(m) { st[2 * it + ch] }
                        rs.processArr(mono, rg.first, frames, o0.toLong(), k, tmp)
                        for (j in 0 until k) dst.put(2 * (o0 + j) + ch, tmp[j])
                        o0 += k
                        stage(tr("分离人声：重采样"), (ch * n + o0).toFloat() / (2f * n))
                    }
                }
                raw.delete()
            }
            val tRs = System.currentTimeMillis()

            // ---- 2. 分离（会话用完就关） ----
            val x = map(xFile, n.toLong() * 8, false)
            val v = map(vf, n.toLong() * 8, true)
            // 按模型取 STFT 参数（标准档与原来的 VocalSep.Separator(n) 逐位相同，单测 VocalSepModelTest.stdOutputUnchanged）
            val sep = o.model.separator(n)
            val th = threads.coerceIn(1, 8)
            var loadMs = 0L
            var peakHeap = h0
            // 后端（阶段 vocalsep-npu）：「分离用 NPU」开着时先准备 NPU（骁龙 QNN / 天玑 LiteRT），首次与本会话 CPU 比 SNR；
            // 准备失败、校验不过、中途任何一窗出错都回 CPU（出错那一窗用 CPU 重算），原因写日志和界面提示
            var backend = "CPU（ORT，$th 线程）"
            var npuNote: String? = null
            var npuPrepMs = 0L
            var npuDesc = ""
            var npuWins = 0; var cpuWins = 0
            val winMs = ArrayList<Long>()
            if (o.model.runtime == VocalSep.Runtime.EXECUTORCH) {
                // ---- 高质量档：ExecuTorch（XNNPACK，CPU）直接跑原版 .pte，线程数同标准档；会话用完就关 ----
                stage(tr("分离人声：加载高质量模型"), 0f)
                val et = VocalSepEt.open(VocalSepStore.model(ctx, o.model), o.model, th)
                loadMs = et.loadMs
                backend = "ExecuTorch CPU（XNNPACK ${et.backends}，$th 线程）"
                rssPeak = maxOf(rssPeak, procMb("VmRSS"))
                L.i("FILEVC_SEP 高质量模型已加载 模型=${o.model.id} 后端=$backend 加载=${loadMs}ms 进程RSS=${procMb("VmRSS")}MB（加载前 ${rss0}MB）")
                try {
                    if (cancelled()) throw FileVcRunner.Cancelled()
                    var pos = 0
                    sep.run({ st, cnt, d ->
                        val m = minOf(cnt, n - st)
                        x.position(2 * st); x.get(d, 0, 2 * m)
                    }, { spec ->
                        if (cancelled()) throw FileVcRunner.Cancelled()
                        val tw = System.currentTimeMillis()
                        val r = et.run(spec)
                        cpuWins++
                        winMs += System.currentTimeMillis() - tw
                        sample()
                        peakHeap = maxOf(peakHeap, android.os.Debug.getNativeHeapAllocatedSize() shr 20)
                        rssPeak = maxOf(rssPeak, procMb("VmRSS"))
                        r
                    }, { buf, m -> v.position(2 * pos); v.put(buf, 0, 2 * m); pos += m },
                        { k, all -> stage(tr("分离人声 第 {0}/{1} 窗", k, all), k.toFloat() / all) })
                } finally { et.close() }
            } else {
            val env = OrtEnvironment.getEnvironment()
            val tpl = VocalSepStore.template(ctx)
            OrtSession.SessionOptions().use { so ->
                so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                so.setIntraOpNumThreads(th); so.setInterOpNumThreads(1)
                FileVcOrt.applyFileMode(so)
                val tl = System.currentTimeMillis()
                env.createSession(tpl.absolutePath, so).use { s ->
                    loadMs = System.currentTimeMillis() - tl
                    val inName = s.inputNames.first()
                    val shape = longArrayOf(1, 4, VocalSep.BINS.toLong(), VocalSep.FRAMES.toLong())
                    val outBuf = FloatArray(VocalSep.SPEC)
                    val cpuRun: (FloatArray) -> FloatArray = { spec ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(spec), shape).use { t ->
                            s.run(mapOf(inName to t)).use { r -> (r.get(0) as OnnxTensor).floatBuffer.get(outBuf) }
                        }
                        outBuf
                    }
                    var npu: VocalSepNpu.Backend? = null
                    if (o.npu) {
                        val tp = System.currentTimeMillis()
                        npu = runCatching {
                            VocalSepNpu.open(ctx, env, tpl, { x -> cpuRun(x).copyOf() }, npuGate, { msg -> stage(msg, 0f) }, cancelled)
                        }.onFailure { e ->
                            npuNote = (e as? VocalSepNpu.Unavailable)?.message ?: (e.message?.take(80) ?: e.javaClass.simpleName)
                            if (e is VocalSepNpu.Unavailable) L.w("FILEVC_SEP 分离用 NPU 没开成，用 CPU：$npuNote")
                            else L.e("FILEVC_SEP 分离用 NPU 准备出错，用 CPU", e)
                        }.getOrNull()
                        npuPrepMs = System.currentTimeMillis() - tp
                        npu?.let { backend = it.kind; npuDesc = it.desc }
                        if (cancelled()) { npu?.close(); throw FileVcRunner.Cancelled() }
                    }
                    try {
                        var pos = 0
                        sep.run({ st, cnt, d ->
                            val m = minOf(cnt, n - st)
                            x.position(2 * st); x.get(d, 0, 2 * m)
                        }, { spec ->
                            if (cancelled()) throw FileVcRunner.Cancelled()
                            val tw = System.currentTimeMillis()
                            val cur = npu
                            val out = if (cur != null) {
                                runCatching { cur.run(spec) }.onFailure { e ->
                                    L.e("FILEVC_SEP ${cur.kind} 第 ${winMs.size + 1} 窗出错，这一窗起改用 CPU", e)
                                    npuNote = tr("NPU 推理出错，后面改用 CPU")
                                    runCatching { cur.close() }; npu = null
                                    backend = "$backend → 第 ${winMs.size + 1} 窗起 CPU"
                                }.getOrNull()?.also { npuWins++ }
                            } else null
                            val r = out ?: cpuRun(spec).also { cpuWins++ }
                            winMs += System.currentTimeMillis() - tw
                            sample()
                            peakHeap = maxOf(peakHeap, android.os.Debug.getNativeHeapAllocatedSize() shr 20)
                            rssPeak = maxOf(rssPeak, procMb("VmRSS"))
                            r
                        }, { buf, m -> v.position(2 * pos); v.put(buf, 0, 2 * m); pos += m },
                            { k, all -> stage(tr("分离人声 第 {0}/{1} 窗", k, all), k.toFloat() / all) })
                    } finally { npu?.close() }
                }
            }
            }
            val tSep = System.currentTimeMillis()
            // ---- 3. 伴奏 a = x − v；人声 → 16 kHz 单声道（多相表、分块多线程） ----
            stage(tr("分离人声：整理"), 1f)
            val a = map(af, n.toLong() * 8, true)
            run {
                val blk = 1 shl 16; val bx = FloatArray(blk); val bv = FloatArray(blk)
                val dx = x.duplicate(); val dv = v.duplicate(); dx.position(0); dv.position(0); a.position(0)
                var left = 2 * n
                while (left > 0) { val k = minOf(blk, left); dx.get(bx, 0, k); dv.get(bv, 0, k); for (i in 0 until k) bx[i] -= bv[i]; a.put(bx, 0, k); left -= k }
            }
            val tA = System.currentTimeMillis()
            val v16 = toV16(v, n, th)
            val tV16 = System.currentTimeMillis()
            val vdb = vocalDb(v, a, n)
            AudioIo.preprocess16k(v16)
            xf.delete(); raw.delete()
            writeF32(File(dir, "v16.f32"), v16)
            val tEnd = System.currentTimeMillis()
            val sec = n / VocalSep.SR.toDouble()
            val desc = "模型=${o.model.id}（${o.model.nFft}/${o.model.hop}/${o.model.bins}/${o.model.frames}，每窗${"%.2f".format(sep.win / VocalSep.SR.toDouble())}s，重叠${(o.model.overlap * 100).toInt()}%） " +
                "窗数=${sep.windows} 耗时=${tEnd - t0}ms RTF=${"%.3f".format((tEnd - t0) / 1000.0 / sec)} " +
                "读取=${tDec - t0}ms(${if (reuseRaw != null) "复用选文件时的PCM" else if (o.uri != null) "重新解码" else "16k输入"}) 重采样=${tRs - tDec}ms(原${srcRate}Hz) " +
                "后端=$backend${if (npuDesc.isNotEmpty()) "（$npuDesc）" else ""}${if (o.npu) " NPU准备=${npuPrepMs}ms NPU窗=$npuWins CPU窗=$cpuWins" else ""}" +
                "${if (npuNote != null) " NPU未用成=$npuNote" else ""} 每窗=${winStat(winMs)} " +
                "模型加载=${loadMs}ms 推理=${sep.inferMs}ms STFT+iSTFT=${sep.dspMs}ms 分离段=${tSep - tRs}ms 整理=${tEnd - tSep}ms(伴奏=${tA - tSep} 16k人声=${tV16 - tA} 能量+写缓存=${tEnd - tV16}) 线程=$th " +
                "原生堆 开始前=${h0}MB 分离峰值=${peakHeap}MB 结束=${android.os.Debug.getNativeHeapAllocatedSize() shr 20}MB " +
                "进程RSS 开始前=${rss0}MB 分离峰值=${rssPeak}MB(逐窗采样) VmHWM=${procMb("VmHWM")}MB 人声相对原曲=${"%.1f".format(vdb)}dB" +
                (if (fp != null) " 指纹=${fp.take(12)}（$fpHow）已存缓存" else " 无输入文件不缓存")
            L.i("FILEVC_SEP $desc 输入=${"%.1f".format(sec)}s")
            ok = true
            if (fp != null) {
                val e = c.commit(dir, fp, mapOf("n" to n, "srcRate" to srcRate, "vocalDb" to vdb, "sepMs" to (tEnd - t0), "from" to "new"))
                if (e != null) return Sep(e.v, e.a, n, v16, srcRate, vdb, desc, fp, FROM_NEW, null, npuNote)
                L.w("人声分离：写缓存失败，这次结果用完即删")
            }
            return Sep(vf, af, n, v16, srcRate, vdb, desc, null, FROM_NEW, dir, npuNote)
        } finally {
            raw.delete()
            if (!ok) dir.deleteRecursively()
        }
    }

    /**
     * 混合并写出。[vc] = 变声结果的原始 float32 单声道临时文件（[vcN0] 点，[vcSr] Hz，未归一化）。
     * 返回合并结果（和另存的三条）；[base] = 文件名前缀（不含后缀）。
     */
    fun mix(ctx: Context, sep: Sep, vc: File, vcN0: Long, vcSr: Int, o: Opts, base: String, stage: (String, Float) -> Unit): Mixed {
        val t0 = System.currentTimeMillis()
        val vcN = minOf(vcN0, vc.length() / 4)
        val n = sep.n
        val v = map(sep.v, n.toLong() * 8, false)
        val a = map(sep.a, n.toLong() * 8, false)
        val work = File(ctx.cacheDir, "vsep_mix_${System.nanoTime()}").also { it.mkdirs() }
        val vcf = File(work, "vc.f32"); val gf = File(work, "gain.f32")
        try {
            // ---- v′ → 44.1 kHz，对齐到 n（多的截掉，少的补 0）；同时累计响度匹配 ----
            val src = map(vc, vcN * 4, false)
            val vc44 = map(vcf, n.toLong() * 4, true)
            val rs = SincResampler(vcSr, VocalSep.SR)
            val avail = minOf(rs.outLen(vcN), n.toLong()).toInt()
            val blk = 1 shl 15
            val bufC = FloatArray(blk); val bufA = FloatArray(2 * blk); val bufV = FloatArray(2 * blk)
            val lm = VocalSep.LoudMatch()
            var o0 = 0
            stage(tr("合并伴奏"), 0f)
            while (o0 < n) {
                val c = minOf(blk, n - o0)
                val ca = (avail - o0).coerceIn(0, c)
                if (vcSr == VocalSep.SR) { src.position(o0.coerceAtMost(vcN.toInt())); src.get(bufC, 0, ca) }
                else if (ca > 0) {
                    val rg = rs.inRange(o0.toLong(), ca, vcN)
                    val m = (rg.last - rg.first + 1).toInt()
                    val seg = FloatArray(m); src.position(rg.first.toInt()); src.get(seg)
                    rs.processArr(seg, rg.first, vcN, o0.toLong(), ca, bufC)
                }
                java.util.Arrays.fill(bufC, ca, c, 0f)
                vc44.position(o0); vc44.put(bufC, 0, c)
                v.position(2 * o0); v.get(bufV, 0, 2 * c)
                lm.add(bufV, bufC, c)
                o0 += c
                stage(tr("合并伴奏"), 0.3f * o0 / n)
            }
            val g = lm.gain()
            val gv = o.volV * g
            // ---- 需要的增益 r(t) 写进 gain.f32；顺便记下各部分峰值（查合并峰值偏大的原因） ----
            val gain = map(gf, n.toLong() * 4, true)
            var pk = 0f; var pkAt = -1; var pkVoc = 0f; var pkInst = 0f; var pkOrig = 0f; var pkVocOrig = 0f; var pkG1 = 0f
            var atVoc = 0f; var atInst = 0f
            o0 = 0
            while (o0 < n) {
                val c = minOf(blk, n - o0)
                a.position(2 * o0); a.get(bufA, 0, 2 * c); v.position(2 * o0); v.get(bufV, 0, 2 * c); vc44.position(o0); vc44.get(bufC, 0, c)
                for (i in 0 until c) {
                    val voc = gv * bufC[i]
                    val al = o.volA * bufA[2 * i]; val ar = o.volA * bufA[2 * i + 1]
                    val l = voc + al; val r = voc + ar
                    val m = maxOf(kotlin.math.abs(l), kotlin.math.abs(r))
                    if (m > pk) { pk = m; pkAt = o0 + i; atVoc = voc; atInst = if (kotlin.math.abs(l) >= kotlin.math.abs(r)) al else ar }
                    pkVoc = maxOf(pkVoc, kotlin.math.abs(voc))
                    pkInst = maxOf(pkInst, kotlin.math.abs(al), kotlin.math.abs(ar))
                    pkVocOrig = maxOf(pkVocOrig, kotlin.math.abs(bufV[2 * i]), kotlin.math.abs(bufV[2 * i + 1]))
                    pkOrig = maxOf(pkOrig, kotlin.math.abs(bufV[2 * i] + bufA[2 * i]), kotlin.math.abs(bufV[2 * i + 1] + bufA[2 * i + 1]))
                    val v1 = o.volV * bufC[i]
                    pkG1 = maxOf(pkG1, kotlin.math.abs(v1 + al), kotlin.math.abs(v1 + ar))
                    gain.put(o0 + i, PeakLimiter.required(m))
                }
                o0 += c
            }
            stage(tr("合并伴奏"), 0.4f)
            val lim = PeakLimiter.smooth(gain, n, VocalSep.SR)
            // ---- 写合并结果（乘限幅增益） ----
            var w = 0
            val mixR = AudioIo.saveWavStream(ctx, "${base}_mix", VocalSep.SR, 2, n.toLong(), blk) { buf ->
                val c = minOf(blk, n - w)
                if (c <= 0) return@saveWavStream 0
                a.position(2 * w); a.get(bufA, 0, 2 * c); vc44.position(w); vc44.get(bufC, 0, c)
                for (i in 0 until c) {
                    val k = gain.get(w + i); val voc = gv * bufC[i]
                    buf[2 * i] = (voc + o.volA * bufA[2 * i]) * k; buf[2 * i + 1] = (voc + o.volA * bufA[2 * i + 1]) * k
                }
                w += c; stage(tr("合并伴奏"), 0.4f + 0.3f * w / n); c
            }
            var vocalF: File? = null; var instR: AudioIo.SaveResult? = null; var origR: AudioIo.SaveResult? = null
            if (o.keep) {
                // test4：伴奏 / 原人声名字带实际用的分离档（缓存按缓存所属档，高质量回落时是标准）：_inst_std / _inst_hq、_vocal_orig_std / _vocal_orig_hq
                val tier = ResultTracks.tierOf(sep.model != VocalSep.STD)
                w = 0
                vocalF = AudioIo.saveWavStream(ctx, "${base}_vocal", VocalSep.SR, 1, n.toLong(), blk) { buf ->
                    val c = minOf(blk, n - w)
                    if (c <= 0) return@saveWavStream 0
                    vc44.position(w); vc44.get(buf, 0, c)
                    for (i in 0 until c) buf[i] *= gv
                    w += c; stage(tr("另存人声和伴奏"), 0.7f + 0.1f * w / n); c
                }.file
                w = 0
                instR = AudioIo.saveWavStream(ctx, base + ResultTracks.suffix(ResultTracks.Kind.INST, tier), VocalSep.SR, 2, n.toLong(), blk) { buf ->
                    val c = minOf(blk, n - w)
                    if (c <= 0) return@saveWavStream 0
                    a.position(2 * w); a.get(buf, 0, 2 * c)
                    w += c; stage(tr("另存人声和伴奏"), 0.8f + 0.1f * w / n); c
                }
                w = 0
                origR = AudioIo.saveWavStream(ctx, base + ResultTracks.suffix(ResultTracks.Kind.VOCAL_ORIG, tier), VocalSep.SR, 2, n.toLong(), blk) { buf ->
                    val c = minOf(blk, n - w)
                    if (c <= 0) return@saveWavStream 0
                    v.position(2 * w); v.get(buf, 0, 2 * c)
                    w += c; stage(tr("另存人声和伴奏"), 0.9f + 0.1f * w / n); c
                }
                // 阶段 B13：结果不再自动进 Music/MicMask。这里只记「output/ 里这两个文件属于哪首歌」，
                // 用户把它们导出（WAV）到 Music/MicMask 时才记成复用来源（MainViewModel.exportResult → VocalSepCache.exported）
                if (sep.fp != null) runCatching {
                    val c = cache(ctx)
                    c.recordOutput(sep.fp, VocalSepCache.KIND_ORIG, origR!!.file.name, origR.size, origR.sha256)
                    c.recordOutput(sep.fp, VocalSepCache.KIND_INST, instR!!.file.name, instR.size, instR.sha256)
                }.onFailure { L.w("人声分离：另存结果没记进复用索引（${it.message}）") }
            }
            val gDb = (20 * kotlin.math.log10(g.toDouble())).toFloat()
            val ms = System.currentTimeMillis() - t0
            val sec = { i: Int -> "%.2fs".format(i / VocalSep.SR.toDouble()) }
            L.i("FILEVC_MIX 分离来源=${sep.from} 人声音量=${"%.2f".format(o.volV)} 伴奏音量=${"%.2f".format(o.volA)} 响度匹配=${"%+.1f".format(gDb)}dB " +
                "合并峰值=${"%.3f".format(pk)}(在${if (pkAt >= 0) sec(pkAt) else "-"} 人声${"%+.3f".format(atVoc)} 伴奏${"%+.3f".format(atInst)}) " +
                "分项峰值 变声人声=${"%.3f".format(pkVoc)} 伴奏=${"%.3f".format(pkInst)} 原人声=${"%.3f".format(pkVocOrig)} 原曲=${"%.3f".format(pkOrig)} 不做响度匹配时合并=${"%.3f".format(pkG1)} " +
                "限幅=阈值-1dBFS 前看${PeakLimiter.LOOKAHEAD_MS.toInt()}ms 释放${PeakLimiter.RELEASE_MS.toInt()}ms 超阈值${lim.overs}点 受影响${lim.limited}点(${"%.2f".format(100.0 * lim.limited / maxOf(n, 1))}%) 最大衰减${"%.1f".format(lim.maxAttenDb)}dB " +
                "变声输出=${vcSr}Hz ${vcN}点 → 44100Hz ${n}点(有效${avail}) 另存=${if (o.keep) "开（分离档 ${sep.model.id}）" else "关"} 耗时=${ms}ms 输出=${mixR.file.name}" +
                (if (o.keep) " 变声人声=${vocalF?.name} 伴奏=${instR?.file?.name} 原人声=${origR?.file?.name}" else ""))
            return Mixed(mixR, vocalF, instR?.file, origR?.file, gDb, lim, pk, ms)
        } finally { work.deleteRecursively() }
    }
}
