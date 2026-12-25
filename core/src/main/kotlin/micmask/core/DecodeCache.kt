package micmask.core

import java.io.File

/**
 * 阶段 B14（用户 12-23 17:16；真机 ph-1610：同一个心照.mp3 连续选两次，每次完整解码 14.4 s / 15.0 s）：选文件的解码结果缓存。
 *
 * 键：和 [VocalSepCache] 同一套内容指纹（文件大小 + 头 / 中 / 尾各 1 MB 的 SHA-256，[fingerprint]，模型位固定写 [TAG]），
 * 先用「URI + 大小 + 修改时间」快速预判（[hint]）；所以换了路径、同样内容也能命中，内容改了（大小或任一段变了）就不命中。
 * 每份一个目录 root/<指纹>/：m16.f32（16 kHz 单声道，已预处理）、raw.f32（原采样率立体声 f32，decodeKeep 那份）、meta.properties。
 * 写：[begin] 给一个临时目录（登记为「正在写」），写完 [commit] 改名；[end] 撤销登记、没提交的临时目录删掉。
 * 读：[find] 核对两个文件的长度和 meta 一致，不一致当未命中并删掉。
 * 淘汰（[prune]）：只留最近用过的 [keep] 份；正在写的临时目录和调用方要保留的（当前待转换的那份）不删
 * （B13 修过的「两次解码重叠互删」：以前选文件时删光 cache 里的 srcpcm_*，把另一个正在写的也删了）。
 */
class DecodeCache(val root: File, private val keep: Int = 2) {
    class Hit(val fp: String, val dir: File, val n16: Int, val rate: Int, val frames: Long, val originRate: Int) {
        val m16 get() = File(dir, M16)
        val raw get() = File(dir, RAW)
    }

    private val writing = HashSet<File>()
    private val hintsFile = File(root, HINTS)

    init { root.mkdirs() }

    // ---------------------------------------------------------------- 快速预判

    private fun loadHints(): java.util.Properties = java.util.Properties().also { p -> if (hintsFile.isFile) runCatching { hintsFile.inputStream().use { p.load(it) } } }

    /** URI + 大小 + 修改时间以前算过指纹就直接给（修改时间读不到时不预判） */
    @Synchronized fun hint(uri: String, size: Long, mtime: Long): String? {
        if (size < 0 || mtime <= 0) return null
        return loadHints().getProperty(hintKey(uri, size, mtime))?.substringBefore('@')
    }

    @Synchronized fun addHint(fp: String, uri: String, size: Long, mtime: Long) {
        if (size < 0 || mtime <= 0) return
        val p = loadHints()
        p.setProperty(hintKey(uri, size, mtime), fp + "@" + System.nanoTime())
        // 最多记 [MAX_HINTS] 条，按写入先后去掉最旧的
        if (p.size > MAX_HINTS) p.entries.sortedBy { (it.value as String).substringAfter('@').toLongOrNull() ?: 0L }
            .take(p.size - MAX_HINTS).forEach { p.remove(it.key) }
        val tmp = File(root, "$HINTS.tmp")
        tmp.outputStream().use { p.store(it, "micmask decode cache hints") }
        if (!tmp.renameTo(hintsFile)) { hintsFile.delete(); tmp.renameTo(hintsFile) }
    }

    // ---------------------------------------------------------------- 读

    @Synchronized fun find(fp: String): Hit? {
        val d = File(root, fp)
        val m = File(d, META)
        if (!m.isFile) return null
        val p = java.util.Properties().apply { runCatching { m.inputStream().use { load(it) } } }
        val n16 = p.getProperty("n16")?.toIntOrNull() ?: 0
        val frames = p.getProperty("frames")?.toLongOrNull() ?: 0L
        val rate = p.getProperty("rate")?.toIntOrNull() ?: 0
        val origin = p.getProperty("originRate")?.toIntOrNull() ?: rate
        val h = Hit(fp, d, n16, rate, frames, origin)
        if (n16 <= 0 || frames <= 0 || rate <= 0 || h.m16.length() != n16 * 4L || h.raw.length() != frames * 8L) {
            d.deleteRecursively(); return null
        }
        m.setLastModified(System.currentTimeMillis())
        return h
    }

    // ---------------------------------------------------------------- 写

    /** 新的一份先写进临时目录（登记为正在写，[prune] 不删），[commit] 后才可见 */
    @Synchronized fun begin(fp: String): File = File(root, "$fp.tmp${System.nanoTime()}").also { it.deleteRecursively(); it.mkdirs(); writing += it }

    /**
     * 临时目录 [tmp] 里已有 m16.f32、raw.f32：写 meta、改名成正式目录，再淘汰（[protect] = 调用方要保留的指纹）。
     * 改名失败返回 null（临时目录留给 [end] 删）。
     */
    @Synchronized fun commit(tmp: File, fp: String, n16: Int, rate: Int, frames: Long, originRate: Int, protect: Set<String> = emptySet()): Hit? {
        val p = java.util.Properties().apply {
            setProperty("n16", n16.toString()); setProperty("rate", rate.toString()); setProperty("frames", frames.toString()); setProperty("originRate", originRate.toString())
        }
        File(tmp, META).outputStream().use { p.store(it, "micmask decode cache") }
        val d = File(root, fp)
        d.deleteRecursively()
        if (!tmp.renameTo(d)) return null
        writing -= tmp
        File(d, META).setLastModified(System.currentTimeMillis())
        prune(protect + fp)
        return find(fp)
    }

    /** 写完（不管成功与否）撤销「正在写」登记；没提交的临时目录删掉 */
    @Synchronized fun end(tmp: File) { writing -= tmp; if (tmp.exists()) tmp.deleteRecursively() }

    /** 只留最近用过的 [keep] 份（[protect] 里的不算、不删）；不在写的临时目录删掉。返回删了几个 */
    @Synchronized fun prune(protect: Set<String> = emptySet()): Int {
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return 0
        var del = 0
        dirs.filter { it.name.contains(".tmp") && it !in writing }.forEach { if (it.deleteRecursively()) del++ }
        val done = dirs.filter { !it.name.contains(".tmp") && it.name !in protect }.sortedByDescending { File(it, META).lastModified() }
        val room = maxOf(0, keep - dirs.count { !it.name.contains(".tmp") && it.name in protect })
        for (d in done.drop(room)) if (d.deleteRecursively()) del++
        return del
    }

    /** 测试和日志用：正在写的临时目录 */
    @Synchronized fun writingNow(): Set<File> = writing.toSet()

    companion object {
        const val META = "meta.properties"
        const val M16 = "m16.f32"
        const val RAW = "raw.f32"
        const val HINTS = "hints.properties"
        /** 指纹里「模型」那一位：解码缓存没有模型，固定写这个（和人声分离缓存的指纹不会撞） */
        const val TAG = "decode-v1"
        const val MAX_HINTS = 32

        private fun hintKey(uri: String, size: Long, mtime: Long) = "$uri|$size|$mtime"

        /** 内容指纹（[VocalSepCache.fingerprint] 同一套：大小 + 头 / 中 / 尾各 1 MB） */
        fun fingerprint(size: Long, read: (Long, Int) -> ByteArray): String = VocalSepCache.fingerprint(size, TAG, read)

        fun fingerprint(f: File): String = VocalSepCache.fingerprint(f, TAG)

        /** float 数组写成小端 f32 文件 / 读回来（长度不对抛异常） */
        fun writeF32(f: File, x: FloatArray) {
            java.io.RandomAccessFile(f, "rw").use { r ->
                r.setLength(0)
                val bb = java.nio.ByteBuffer.allocate(1 shl 16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                var i = 0
                while (i < x.size) {
                    bb.clear(); val c = minOf(bb.capacity() / 4, x.size - i)
                    for (k in 0 until c) bb.putFloat(x[i + k])
                    r.write(bb.array(), 0, c * 4); i += c
                }
            }
        }

        fun readF32(f: File, n: Int): FloatArray {
            require(f.length() == n * 4L) { "缓存长度不对：${f.length()} ≠ ${n * 4L}" }
            val out = FloatArray(n)
            java.io.RandomAccessFile(f, "r").use { r ->
                r.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, n * 4L).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
            }
            return out
        }
    }
}
