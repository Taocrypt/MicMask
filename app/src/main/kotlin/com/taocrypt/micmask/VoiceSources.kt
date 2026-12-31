package com.taocrypt.micmask

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.Properties

/**
 * 建音色的「历史音源」（2026-12-31）：GSV / M5 新建音色时录的音、选的音频各留一份，换个引擎建音色时可以直接再用（连同原话）。
 * 目录 <外部 files>/voice_sources/：每条 `<id>.wav`（单声道 wav，与对话框里的参考片段相同）+ `<id>.properties`
 * （name、text、created、seconds、recorded、sha256），最多 [MAX] 条、合计 [MAX_BYTES]，超了从最旧的删。
 * 同一段音频（内容 SHA-256 相同）再加只刷新时间、不重复存。原话在建好音色时补上（[setText]）。
 * 只管自己目录里的副本；建音色用的临时片段（tts_ref）照旧由对话框管。
 */
class VoiceSourceStore(val dir: File, private val max: Int = MAX, private val maxBytes: Long = MAX_BYTES, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        const val MAX = 30
        const val MAX_BYTES = 60L * 1024 * 1024
        private const val WAV = ".wav"
        private const val META = ".properties"
        fun of(ctx: Context) = VoiceSourceStore(File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "voice_sources"))
    }

    class Entry(val id: String, val file: File, val name: String, val text: String, val created: Long, val seconds: Float, val recorded: Boolean, val sha: String) {
        val preview: String get() = text.replace('\n', ' ').trim()
    }

    @Synchronized fun list(): List<Entry> {
        val fs = dir.listFiles { f -> f.name.endsWith(META) }.orEmpty()
        return fs.mapNotNull { read(it) }.sortedByDescending { it.created }
    }

    fun get(id: String): Entry? = read(File(dir, id + META))

    /** 收一段（[src] 是单声道 wav）；返回存下的条目（同内容已存在时刷新时间后返回那条）。[name] 给人看的来源名 */
    @Synchronized fun add(src: File, seconds: Float, recorded: Boolean, name: String, text: String = ""): Entry {
        require(src.isFile) { "音源文件不存在：${src.name}" }
        dir.mkdirs()
        val sha = sha256(src)
        list().firstOrNull { it.sha == sha }?.let { e ->
            val upd = Entry(e.id, e.file, e.name, text.ifBlank { e.text }, now(), e.seconds, e.recorded, e.sha)
            write(upd); return upd
        }
        var id = "src_" + now()
        var n = 1
        while (File(dir, id + WAV).exists() || File(dir, id + META).exists()) id = "src_${now()}_${n++}"
        val f = File(dir, id + WAV)
        src.copyTo(f, overwrite = true)
        val e = Entry(id, f, name.trim().take(64).ifEmpty { id }, text.trim(), now(), seconds, recorded, sha)
        write(e)
        trim()
        return e
    }

    /** 补 / 改原话 */
    @Synchronized fun setText(id: String, text: String): Entry? {
        val e = get(id) ?: return null
        val upd = Entry(e.id, e.file, e.name, text.trim().take(500), e.created, e.seconds, e.recorded, e.sha)
        write(upd); return upd
    }

    @Synchronized fun delete(id: String) {
        File(dir, id + WAV).delete(); File(dir, id + META).delete()
    }

    fun totalBytes(): Long = dir.listFiles().orEmpty().sumOf { it.length() }

    /** 超过条数或总大小：从最旧的删，至少留最新一条 */
    private fun trim() {
        val all = list().toMutableList()
        var bytes = all.sumOf { it.file.length() }
        while (all.size > 1 && (all.size > max || bytes > maxBytes)) {
            val old = all.removeAt(all.size - 1)
            bytes -= old.file.length()
            delete(old.id)
        }
    }

    private fun read(meta: File): Entry? = runCatching {
        if (!meta.isFile) return null
        val p = Properties().apply { meta.reader(Charsets.UTF_8).use { load(it) } }
        val id = meta.name.removeSuffix(META)
        val f = File(dir, id + WAV)
        if (!f.isFile) return null
        Entry(id, f, p.getProperty("name", id), p.getProperty("text", ""), p.getProperty("created", "0").toLong(),
            p.getProperty("seconds", "0").toFloat(), p.getProperty("recorded", "false").toBoolean(), p.getProperty("sha256", ""))
    }.getOrNull()

    private fun write(e: Entry) {
        val p = Properties()
        p["name"] = e.name; p["text"] = e.text; p["created"] = e.created.toString(); p["seconds"] = e.seconds.toString()
        p["recorded"] = e.recorded.toString(); p["sha256"] = e.sha
        val tmp = File(dir, e.id + META + ".tmp")
        tmp.writer(Charsets.UTF_8).use { p.store(it, null) }
        if (!tmp.renameTo(File(dir, e.id + META))) { File(dir, e.id + META).delete(); tmp.renameTo(File(dir, e.id + META)) }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(65536); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
