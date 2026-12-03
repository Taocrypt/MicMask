package com.taocrypt.micmask.repo

import java.io.File
import java.net.URL
import java.security.MessageDigest

/**
 * 模型仓库「音色试听」的纯逻辑（不碰 Android / org.json，便于单测）。
 *
 * 清单格式（均为可选，旧仓库没有就不显示试听）：
 * - models[].preview = {"male":{url,sha256,size,duration,pitch},"female":{…}}：男声 / 女声原始录音经该音色转换后的试听；
 * - 顶层 previewSource = {text,tts,license,readme,"male":{url,sha256,size,duration,…},"female":{…}}：转换前的原声。
 * url 与其它文件一样相对 models.json 所在目录解析（[resolve]）。sha256（64 位十六进制）与 size（>0）必填，缺了这一段就忽略。
 * 缓存：cacheDir/previews/<音色id>/<male|female>.m4a，原声放 cacheDir/previews/.source/；每次播放前按 size + sha256 校验，
 * 不符就删掉重下（仓库重新生成试听后 sha 变了也会自动重下）。
 */
object VoicePreview {
    const val MALE = "male"
    const val FEMALE = "female"
    val KEYS = listOf(MALE, FEMALE)
    /** 原声的缓存目录名：音色 id 经 [safeId] 后不会以 "." 开头，不会撞名 */
    const val SOURCE_DIR = ".source"

    /** 一段试听；[mirrors] 是其它已启用仓库里 sha256 / size 相同的同一文件（按仓库顺序回退） */
    data class Clip(val url: String, val sha256: String, val size: Long, val duration: Double = 0.0, val pitch: Int = 0,
                    val mirrors: List<String> = emptyList()) {
        val sources: List<String> get() = (listOf(url) + mirrors).distinct()
    }

    /** 顶层 previewSource：原声文案 / 许可 / 两段原声 */
    data class Source(val text: String = "", val license: String = "", val tts: String = "", val clips: Map<String, Clip> = emptyMap())

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** 与 ModelRepo.fetch 里解析 files / sounds 的方式相同：http(s) 开头原样用，否则相对清单 URL；"/…" 按清单所在站点 */
    fun resolve(manifestUrl: String, raw: String): String = if (raw.startsWith("http")) raw else URL(URL(manifestUrl), raw).toString()

    /** 由清单字段构造一段试听；url 空、sha256 不是 64 位十六进制、size ≤ 0 时返回 null（忽略这一段） */
    fun clipOf(manifestUrl: String, rawUrl: String?, sha256: String?, size: Long, duration: Double, pitch: Int): Clip? {
        val u = rawUrl?.trim().orEmpty()
        val s = sha256?.trim().orEmpty()
        if (u.isEmpty() || !HEX64.matches(s) || size <= 0L) return null
        val abs = runCatching { resolve(manifestUrl, u) }.getOrNull() ?: return null
        return Clip(abs, s.lowercase(), size, if (duration.isFinite() && duration > 0) duration else 0.0, pitch)
    }

    /** 合并多仓库：以 [primary] 为准，[all] 里 sha256 与 size 都相同的条目的地址作为镜像（去重、保持顺序） */
    fun withMirrors(primary: Clip, all: List<Clip>): Clip {
        val m = all.filter { it.sha256.equals(primary.sha256, true) && it.size == primary.size }
            .flatMap { listOf(it.url) + it.mirrors }.filter { it != primary.url }.distinct()
        return primary.copy(mirrors = (primary.mirrors + m).filter { it != primary.url }.distinct())
    }

    /** 缓存目录名：只留 [A-Za-z0-9._-]，其它字符换成 _，去掉开头的点（防 "."、".." 与 [SOURCE_DIR]） */
    fun safeId(id: String): String {
        val s = id.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.')
        return s.ifEmpty { "_" }
    }

    /** [voiceId] 为 null 表示原声 */
    fun cacheFile(root: File, voiceId: String?, key: String): File {
        require(key in KEYS) { "bad preview key $key" }
        return File(File(root, if (voiceId == null) SOURCE_DIR else safeId(voiceId)), "$key.m4a")
    }

    /** 播放 / 状态用的键：「音色id/male」，原声「.source/male」 */
    fun token(voiceId: String?, key: String): String = (voiceId ?: SOURCE_DIR) + "/" + key

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins -> val b = ByteArray(1 shl 16); while (true) { val n = ins.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 缓存命中：文件在、长度等于 size、sha256 一致 */
    fun cacheHit(f: File, c: Clip): Boolean = f.isFile && f.length() == c.size && sha256(f).equals(c.sha256, true)

    /**
     * 确保 [dst] 是校验过的 [c]：命中直接返回 true（未下载）；否则删掉旧文件，调 [download]（按 [Clip.sources] 依次试）
     * 下载后再校验一次，不符删文件并抛 IOException。返回 false 表示这次是新下载的。
     */
    fun ensure(dst: File, c: Clip, download: (sources: List<String>, dst: File) -> Unit): Boolean {
        if (cacheHit(dst, c)) return true
        dst.delete()
        dst.parentFile?.mkdirs()
        try {
            download(c.sources, dst)
            if (!cacheHit(dst, c)) throw java.io.IOException("preview checksum mismatch: ${dst.name}")
        } catch (t: Throwable) {
            dst.delete(); throw t
        }
        return false
    }

    /** 上次选的素材还在就用它；否则男声优先；都没有返回 null */
    fun pickKey(saved: String?, available: Set<String>): String? = when {
        saved != null && saved in available -> saved
        MALE in available -> MALE
        FEMALE in available -> FEMALE
        else -> null
    }

    /** 音调显示：+12 / -12 / 0 */
    fun pitchText(p: Int): String = if (p > 0) "+$p" else p.toString()

    /** 播放进度 0..1（时长未知或异常返回 0） */
    fun progress(posMs: Int, durMs: Int): Float = if (durMs <= 0) 0f else (posMs.toFloat() / durMs).coerceIn(0f, 1f)
}
