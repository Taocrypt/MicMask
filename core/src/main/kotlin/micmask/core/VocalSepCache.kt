package micmask.core

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * 阶段 B12：人声分离结果的复用（内部缓存 + Music/MicMask 里另存的分离结果）。
 *
 * 指纹（[fingerprint]）只按输入内容和分离模型算：文件大小 + 头、中、尾各 1 MB 的 SHA-256 + 分离模型 SHA-256。
 * 和变声引擎、音色、变调、人声 / 伴奏音量都无关，同一首歌换音色、换参数、换路径或重新选文件都命中。
 * URI + 大小 + 修改时间只当快速预判（[hint]）：记过的就不用再读文件算指纹。
 *
 * 查找顺序（调用方按这个顺序）：
 *  1. 内部缓存 [findInternal]：<root>/<指纹>/ 里的 v.f32（人声）、a.f32（伴奏，= 原曲 − 人声）、v16.f32（16 kHz 人声）+ meta；只留最近 [keep] 份；
 *  2. 用户「导出」（WAV）到 Music/MicMask 的 _vocal_orig、_inst（[findMusic]）：索引里记着它们的 URI、大小和 SHA-256，
 *     现读校验，大小和 SHA-256 都对上才复用；文件被删、被改就不用，并把这一条清掉。
 *     阶段 B13（用户 12-23 16:20）：文件变声结果不再自动复制进 Music/MicMask，只写 App 的 output/。另存时只在索引的 [OUTPUTS] 里记
 *     「output/ 里哪个文件属于哪个指纹、是原人声还是伴奏、大小、SHA-256」（[recordOutput]）；用户导出这个文件时（[exported]）
 *     才把导出后的 URI 记成这首歌的 Music 来源。两条都导出过才复用（只导出一条不够）；导出 M4A（有损）不记；
 *  3. 都没有就重新分离。
 * 索引是一个小 json（[indexFile]，App 内部）。Music 里的文件不受缓存清理影响（这里从不删它们）。
 */
class VocalSepCache(val root: File, val indexFile: File, keep: Int = 2) {
    val keep = keep.coerceAtLeast(1)

    /** Music/MicMask 里的一条另存文件 */
    data class Ext(val uri: String, val name: String, val size: Long, val sha256: String)

    /** 读 Music 里的文件（App 里走 ContentResolver，单测用本地文件）；不存在返回 null */
    interface Store {
        fun open(uri: String): InputStream?
    }

    private class Rec(var cached: Boolean = false, var orig: Ext? = null, var inst: Ext? = null, val hints: MutableSet<String> = linkedSetOf())

    class Entry(val fp: String, val dir: File, val meta: java.util.Properties) {
        val v get() = File(dir, "v.f32")
        val a get() = File(dir, "a.f32")
        val v16 get() = File(dir, "v16.f32")
        fun int(k: String) = meta.getProperty(k)?.toIntOrNull() ?: 0
        fun lng(k: String) = meta.getProperty(k)?.toLongOrNull() ?: 0L
        fun dbl(k: String) = meta.getProperty(k)?.toDoubleOrNull() ?: 0.0
        fun str(k: String) = meta.getProperty(k) ?: ""
    }

    private val recs = LinkedHashMap<String, Rec>()

    /** 阶段 B13：output/ 里另存的原人声 / 伴奏（文件名 → 指纹、类型、大小、SHA-256），导出时据此记 Music 来源 */
    data class Out(val fp: String, val kind: String, val size: Long, val sha256: String)
    private val outs = LinkedHashMap<String, Out>()

    init { root.mkdirs(); load() }

    // ---------------------------------------------------------------- 索引

    private fun load() {
        recs.clear()
        if (!indexFile.isFile) return
        val m = runCatching { MiniJson.parse(indexFile.readText()) as? Map<*, *> }.getOrNull() ?: return
        @Suppress("UNCHECKED_CAST")
        for ((k, v) in m) {
            if (k == OUTPUTS) {
                (v as? Map<*, *>)?.forEach { (n, x) -> (x as? Map<*, *>)?.let { e ->
                    val fp = e["fp"] as? String ?: return@let; val kind = e["kind"] as? String ?: return@let
                    outs[n.toString()] = Out(fp, kind, (e["size"] as? Double)?.toLong() ?: -1, e["sha256"] as? String ?: "")
                } }
                continue
            }
            val o = v as? Map<String, Any?> ?: continue
            fun ext(x: Any?): Ext? = (x as? Map<*, *>)?.let { e ->
                Ext(e["uri"] as? String ?: return@let null, e["name"] as? String ?: "", (e["size"] as? Double)?.toLong() ?: -1, e["sha256"] as? String ?: "")
            }
            recs[k.toString()] = Rec(o["cached"] == true, ext(o["orig"]), ext(o["inst"]),
                ((o["hints"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()).toMutableSet())
        }
    }

    private fun save() {
        fun q(s: String) = buildString {
            append('"')
            for (c in s) when {
                c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n"); c == '\r' -> append("\\r")
                c < ' ' -> append("\\u%04x".format(c.code)); else -> append(c)
            }
            append('"')
        }
        fun ext(e: Ext?) = if (e == null) "null" else "{\"uri\":${q(e.uri)},\"name\":${q(e.name)},\"size\":${e.size},\"sha256\":${q(e.sha256)}}"
        val body = recs.entries.joinToString(",\n") { (k, r) ->
            "${q(k)}:{\"cached\":${r.cached},\"orig\":${ext(r.orig)},\"inst\":${ext(r.inst)},\"hints\":[${r.hints.joinToString(",") { q(it) }}]}"
        }
        val outBody = if (outs.isEmpty()) "" else (if (body.isEmpty()) "" else ",\n") + "${q(OUTPUTS)}:{" + outs.entries.joinToString(",") { (n, o) ->
            "${q(n)}:{\"fp\":${q(o.fp)},\"kind\":${q(o.kind)},\"size\":${o.size},\"sha256\":${q(o.sha256)}}" } + "}"
        indexFile.parentFile?.mkdirs()
        val tmp = File(indexFile.path + ".tmp")
        tmp.writeText("{\n$body$outBody\n}\n")
        if (!tmp.renameTo(indexFile)) { indexFile.writeText(tmp.readText()); tmp.delete() }
    }

    private fun dropIfEmpty(fp: String) { recs[fp]?.let { if (!it.cached && it.orig == null && it.inst == null) recs.remove(fp) } }

    /**
     * 快速预判：这个 URI + 大小 + 修改时间以前算过指纹就直接给（修改时间读不到时不预判）。
     * 指纹里含分离模型 SHA-256，同一首歌两档（标准 / 高质量）的指纹不同，所以预判也按档分开：[tier] 为空 = 标准档（键和以前一样，旧索引照用），
     * 其它档在键后面加上档的名字，两档的预判互不覆盖。
     */
    @Synchronized fun hint(uri: String, size: Long, mtime: Long, tier: String = ""): String? {
        if (size < 0 || mtime <= 0) return null
        val h = hintKey(uri, size, mtime, tier)
        return recs.entries.firstOrNull { h in it.value.hints }?.key
    }

    @Synchronized fun addHint(fp: String, uri: String, size: Long, mtime: Long, tier: String = "") {
        if (size < 0 || mtime <= 0) return
        val r = recs.getOrPut(fp) { Rec() }
        val h = hintKey(uri, size, mtime, tier)
        recs.values.forEach { it.hints.remove(h) }
        r.hints += h
        while (r.hints.size > 4) r.hints.remove(r.hints.first())
        save()
    }

    // ---------------------------------------------------------------- 内部缓存

    @Synchronized fun findInternal(fp: String): Entry? {
        val d = File(root, fp)
        val m = File(d, META)
        if (!m.isFile) { recs[fp]?.let { if (it.cached) { it.cached = false; dropIfEmpty(fp); save() } }; return null }
        val p = java.util.Properties().apply { m.inputStream().use { load(it) } }
        val e = Entry(fp, d, p)
        val n = e.lng("n")
        if (n <= 0 || e.v.length() != n * 8 || e.a.length() != n * 8 || !e.v16.isFile) {
            d.deleteRecursively(); recs[fp]?.let { it.cached = false; dropIfEmpty(fp); save() }; return null
        }
        m.setLastModified(System.currentTimeMillis())
        return e
    }

    /** 新的一份先写进临时目录，[commit] 后才可见 */
    fun begin(fp: String): File = File(root, "$fp.tmp${System.nanoTime()}").also { it.deleteRecursively(); it.mkdirs() }

    @Synchronized fun commit(tmp: File, fp: String, meta: Map<String, Any>): Entry? {
        val p = java.util.Properties(); meta.forEach { (k, v) -> p.setProperty(k, v.toString()) }
        File(tmp, META).outputStream().use { p.store(it, "micmask vocal separation cache") }
        val d = File(root, fp)
        d.deleteRecursively()
        if (!tmp.renameTo(d)) return null                     // 留着临时目录，调用方这次照样能用
        File(d, META).setLastModified(System.currentTimeMillis())
        recs.getOrPut(fp) { Rec() }.cached = true
        prune()
        save()
        return findInternal(fp)
    }

    /** 内部缓存只留最近使用的 [keep] 份；没写完的临时目录一律删。Music 里的文件不动。返回删了几份 */
    @Synchronized fun prune(): Int {
        val all = root.listFiles()?.filter { it.isDirectory } ?: return 0
        var del = 0
        all.filter { it.name.contains(".tmp") }.forEach { if (it.deleteRecursively()) del++ }
        val done = all.filter { !it.name.contains(".tmp") }.sortedByDescending { File(it, META).lastModified() }
        for (d in done.drop(keep)) if (d.deleteRecursively()) { del++; recs[d.name]?.let { it.cached = false; dropIfEmpty(d.name) } }
        save()
        return del
    }

    // ---------------------------------------------------------------- Music/MicMask

    @Synchronized fun recordMusic(fp: String, orig: Ext, inst: Ext) {
        val r = recs.getOrPut(fp) { Rec() }
        r.orig = orig; r.inst = inst
        save()
    }

    /** 索引里有这首歌另存的原人声和伴奏，现读校验大小和 SHA-256；有一条对不上（被删、被改）就清掉 Music 这部分记录并返回 null */
    @Synchronized fun findMusic(fp: String, store: Store): Pair<Ext, Ext>? {
        val r = recs[fp] ?: return null
        val o = r.orig; val i = r.inst
        if (o == null || i == null) return null
        val okO = verify(o, store); val okI = verify(i, store)
        // 阶段 B13：只清对不上的那一条（另一条导出过的仍然记着，用户再导出缺的那条就能复用）
        if (!okO || !okI) { if (!okO) r.orig = null; if (!okI) r.inst = null; dropIfEmpty(fp); save(); return null }
        return o to i
    }

    /** 阶段 B13：另存时记下 output/ 里的原人声（[KIND_ORIG]）/ 伴奏（[KIND_INST]）文件属于哪个指纹（只留最近 [MAX_OUTS] 条） */
    @Synchronized fun recordOutput(fp: String, kind: String, name: String, size: Long, sha256: String) {
        require(kind == KIND_ORIG || kind == KIND_INST)
        outs.remove(name); outs[name] = Out(fp, kind, size, sha256)
        while (outs.size > MAX_OUTS) outs.remove(outs.keys.first())
        save()
    }

    /** 这个 output/ 文件是不是另存的原人声 / 伴奏 */
    @Synchronized fun output(name: String): Out? = outs[name]

    /**
     * 阶段 B13：用户把 output/ 里的 [name] 原样导出到了 [uri]（WAV，逐字节相同，大小 [size]、SHA-256 [sha256]）。
     * 是另存的原人声 / 伴奏、且大小和 SHA-256 与另存时一致，就记成这首歌的 Music 来源，返回记下的类型；否则返回 null。
     */
    @Synchronized fun exported(name: String, uri: String, size: Long, sha256: String): String? {
        val o = outs[name] ?: return null
        if (o.size != size || !o.sha256.equals(sha256, true)) return null
        val r = recs.getOrPut(o.fp) { Rec() }
        val e = Ext(uri, name, size, sha256)
        if (o.kind == KIND_ORIG) r.orig = e else r.inst = e
        save()
        return o.kind
    }

    /** 测试和日志用：索引里还有没有这条的 Music 记录 */
    @Synchronized fun hasMusic(fp: String): Boolean = recs[fp]?.let { it.orig != null && it.inst != null } ?: false

    companion object {
        const val META = "meta.properties"
        const val OUTPUTS = "@outputs"
        const val KIND_ORIG = "orig"
        const val KIND_INST = "inst"
        const val MAX_OUTS = 60
        const val PART = 1L shl 20

        private fun hintKey(uri: String, size: Long, mtime: Long, tier: String = "") = "$uri|$size|$mtime" + if (tier.isEmpty()) "" else "|$tier"

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        /**
         * 指纹：大小 + 头、中、尾各 1 MB 的 SHA-256 + 分离模型 SHA-256。[read] = 从偏移读最多 len 字节（不足 3 MB 时三段有重叠，照样确定）。
         */
        fun fingerprint(size: Long, modelSha: String, read: (Long, Int) -> ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("size=$size;model=${modelSha.lowercase()};".toByteArray(Charsets.UTF_8))
            val len = minOf(PART, size).toInt()
            for (off in listOf(0L, maxOf(0L, size / 2 - PART / 2), maxOf(0L, size - PART))) {
                md.update(MessageDigest.getInstance("SHA-256").digest(read(off, len)))
            }
            return hex(md.digest()).take(40)
        }

        fun fingerprint(f: File, modelSha: String): String = java.io.RandomAccessFile(f, "r").use { r ->
            fingerprint(r.length(), modelSha) { off, len -> ByteArray(minOf(len.toLong(), r.length() - off).toInt()).also { r.seek(off); r.readFully(it) } }
        }

        /** 整个流的大小和 SHA-256 */
        fun sizeSha(s: InputStream): Pair<Long, String> {
            val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16); var n = 0L
            while (true) { val k = s.read(buf); if (k < 0) break; md.update(buf, 0, k); n += k }
            return n to hex(md.digest())
        }

        fun verify(e: Ext, store: Store): Boolean = runCatching {
            store.open(e.uri)?.use { s -> sizeSha(s).let { (n, h) -> n == e.size && h.equals(e.sha256, true) } } ?: false
        }.getOrDefault(false)
    }
}
