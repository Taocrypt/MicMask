package com.taocrypt.micmask.backup

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 配置备份包（本地 zip）的打包 / 解包核心。纯 JVM、不依赖 Android（也不用 org.json，单测里那是桩），见 BackupCodecTest。
 *
 * ## 包结构（formatVersion = 1）
 *
 * ```
 * manifest.json                 格式版本、App 版本、创建时间、内容清单
 * prefs/<名>.json               一个 SharedPreferences 文件：{"键":{"t":"s|i|l|f|b|ss","v":值}}，
 *                               标量的 v 一律存字符串（Long / Float 精确往返），ss 存字符串数组
 * files/<根>/<相对路径>          用户内容目录，根只认 [ROOTS]
 * ```
 *
 * ## 备什么、不备什么
 * 「用户自定义的全部内容，不含模型」：三个配置文件 [PREF_FILES] 里除 [keepPrefKey] 排除项外的所有键（新版本加的键默认也备份），
 * 加上 [ROOTS] 三个目录里用户添加/录入的文件。模型、权重、日志、崩溃、输出、录音、手册缓存、插件、各种缓存一律不进包。
 *
 * 恢复时：manifest 里不认识的字段、不认识的 prefs 文件 / zip 条目一律忽略；条目路径做穿越检查（[safeEntry]）。
 */
object BackupCodec {
    const val FORMAT = "micmask-backup"
    const val FORMAT_VERSION = 1
    const val MANIFEST = "manifest.json"

    /** 备份的 SharedPreferences 文件：micmask = 主配置（Prefs.main），live = 实时变声，ui = 外观 / 语言 / 折叠状态 */
    val PREF_FILES = listOf("micmask", "live", "ui")

    /** 备份的用户内容目录（zip 里 files/<根>/…）：sounds = 音效 / 语音包，voiceprint = 声纹录入，tts_library = TTS 常用语音收藏 */
    val ROOTS = listOf("sounds", "voiceprint", "tts_library")

    /** 不备份的键（全部 prefs 文件通用），每个都是运行态 / 设备标识 / 缓存 / 迁移标记，理由见 [EXCLUDED_KEY_REASONS] */
    val EXCLUDED_KEY_REASONS: Map<String, String> = linkedMapOf(
        "_migrated" to "旧配置 atri_vc → micmask 的迁移标记，目标机自己维护",
        "routeMigrated" to "路由硬迁移标记，目标机自己维护",
        "cal_epoch" to "测速口径迁移标记，目标机自己维护",
        "consent_v" to "隐私 / 统计同意弹窗的版本，应在每次安装上由本人重新确认",
        "show_slots" to "公告位运行态",
        "slot_seen" to "公告曝光去重（按天）",
        "slot_dismiss_ids" to "公告当天关闭记录",
        "sponsors_json" to "赞助墙联网缓存",
        "gh_stars" to "GitHub 星数联网缓存",
        "upd_mirror_cache" to "更新镜像测速 / 列表缓存",
        "sfx_builtin_done" to "内置音效安装进度（内置音效本身不进包，目标机自己装）",
        "sfx_builtin_ver" to "内置音效版本（同上）",
        "self_ok" to "注入服务自检结果，设备 / 安装相关",
        "shell_noroute" to "本机判定的「shell 无音频路由权限」记忆，设备相关",
        "shizuku_compat" to "本机判定的第三方 Shizuku 兼容版记忆，设备相关",
        "link_dev_id" to "传音设备 ID（设备标识），两台设备同 ID 会互相冲突",
        "ts_ok" to "Tailscale 插件就绪标记（插件不进包）",
        "ts_on" to "Tailscale 运行开关（插件不进包，开着但插件缺失会被代码自动关掉）",
        "float_x" to "旧悬浮播放按钮的屏幕像素坐标，换机 / 换分辨率可能出屏",
        "float_y" to "同上",
        "lf_x" to "实时悬浮窗的屏幕像素坐标，换机可能出屏（贴边方向 lf_right 照常备份）",
        "lf_y" to "同上",
    )

    /** 不备份的键前缀 */
    val EXCLUDED_PREFIX_REASONS: Map<String, String> = linkedMapOf(
        "bench_" to "各音色测速 / 性能测试结果摘要，随机型、模型、版本变化，换机后会误导",
        "slot_dismiss_" to "旧版公告关闭记录",
    )

    /** 该 prefs 文件的该键是否进备份 / 是否允许从备份写回 */
    fun keepPrefKey(file: String, key: String): Boolean {
        if (file !in PREF_FILES) return false
        if (key.isEmpty() || key in EXCLUDED_KEY_REASONS) return false
        return EXCLUDED_PREFIX_REASONS.keys.none { key.startsWith(it) }
    }

    /** 模型 / 权重类扩展名：即使误放进用户目录也不进包（voiceprint.bin 是声纹数据，不按 .bin 排除） */
    val MODEL_EXT = setOf("onnx", "pth", "pt", "ckpt", "index", "alk", "safetensors", "tflite", "mnn", "so", "data", "qnn", "dlc")

    /** App 自带的 9 个预设音效（SoundBoard.ORDER，sounds/效果包/<名>.pcm）：目标机启动时自己装，不进包、恢复时也不删 */
    val BUILTIN_SFX = setOf("大笑", "鼓掌", "欢呼", "唏嘘", "哇哦", "叮", "失败", "冷笑话", "乌鸦")

    /** 某根目录下相对路径 [rel]（用 / 分隔）的文件是否属于用户内容 */
    fun keepFile(root: String, rel: String): Boolean {
        if (root !in ROOTS || !safeRel(rel)) return false
        val name = rel.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in MODEL_EXT) return false
        if (name.endsWith(".tmp") || name.endsWith(".part")) return false
        if (root == "sounds" && rel.substringBefore('/') == "效果包" && rel.count { it == '/' } == 1 &&
            ext == "pcm" && name.removeSuffix(".pcm") in BUILTIN_SFX) return false
        return true
    }

    /** 相对路径是否安全：非空、无绝对路径 / 盘符 / 反斜杠 / 控制字符，没有空段、"."、".." */
    fun safeRel(rel: String): Boolean {
        if (rel.isEmpty() || rel.length > 512 || rel.startsWith("/") || rel.contains('\\') || rel.contains(':')) return false
        if (rel.any { it < ' ' || it == '\u007f' }) return false
        return rel.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    /** zip 条目分类；不安全或不认识的返回 null（解包时忽略 / 拒绝） */
    sealed class Entry {
        object ManifestFile : Entry()
        data class Prefs(val file: String) : Entry()
        data class Data(val root: String, val rel: String) : Entry()
    }

    /** 条目名 → 分类；路径穿越（../、绝对路径、反斜杠、盘符）一律 null */
    fun safeEntry(name: String): Entry? {
        if (!safeRel(name)) return null
        if (name == MANIFEST) return Entry.ManifestFile
        if (name.startsWith("prefs/")) {
            val f = name.removePrefix("prefs/")
            if (f.contains('/') || !f.endsWith(".json")) return null
            return f.removeSuffix(".json").takeIf { it in PREF_FILES }?.let { Entry.Prefs(it) }
        }
        if (name.startsWith("files/")) {
            val r = name.removePrefix("files/")
            val root = r.substringBefore('/', "")
            val rel = r.substringAfter('/', "")
            if (root !in ROOTS || rel.isEmpty()) return null
            return Entry.Data(root, rel)
        }
        return null
    }

    // ---------------------------------------------------------------- 数据结构

    class FileItem(val root: String, val rel: String, val file: File)

    class RootInfo(val files: Int, val bytes: Long)

    class Manifest(
        val formatVersion: Int,
        val appVersionName: String,
        val appVersionCode: Long,
        val createdAtMs: Long,
        val createdAt: String,
        /** prefs 文件名 → 键数 */
        val prefs: Map<String, Int>,
        /** 根目录 → 文件数 / 字节数；出现在这里的根恢复时整体覆盖（哪怕 0 个文件） */
        val roots: Map<String, RootInfo>,
        /** 摘要计数：userPresets / repos / voiceAliases … */
        val counts: Map<String, Int>,
    )

    /** 打包：prefs 先按 [keepPrefKey] 过滤，文件按 [keepFile] 过滤。返回写进去的 manifest */
    fun pack(
        out: OutputStream,
        appVersionName: String,
        appVersionCode: Long,
        createdAtMs: Long,
        createdAt: String,
        prefs: Map<String, Map<String, Any?>>,
        files: List<FileItem>,
        rootsScanned: Collection<String> = ROOTS,
    ): Manifest {
        val kept = PREF_FILES.filter { it in prefs }.associateWith { f -> filterPrefs(f, prefs.getValue(f)) }
        val items = files.filter { it.file.isFile && keepFile(it.root, it.rel) }
        val roots = linkedMapOf<String, RootInfo>()
        for (r in ROOTS) if (r in rootsScanned) {
            val l = items.filter { it.root == r }
            roots[r] = RootInfo(l.size, l.sumOf { it.file.length() })
        }
        val m = Manifest(FORMAT_VERSION, appVersionName, appVersionCode, createdAtMs, createdAt,
            kept.mapValues { it.value.size }, roots, summaryCounts(kept))
        ZipOutputStream(out.buffered()).use { z ->
            z.putNextEntry(ZipEntry(MANIFEST)); z.write(manifestJson(m).toByteArray()); z.closeEntry()
            for ((f, map) in kept) {
                z.putNextEntry(ZipEntry("prefs/$f.json")); z.write(prefsJson(map).toByteArray()); z.closeEntry()
            }
            for (it in items) {
                z.putNextEntry(ZipEntry("files/${it.root}/${it.rel}"))
                it.file.inputStream().use { i -> i.copyTo(z) }
                z.closeEntry()
            }
        }
        return m
    }

    fun filterPrefs(file: String, all: Map<String, Any?>): Map<String, Any> {
        val o = sortedMapOf<String, Any>()
        for ((k, v) in all) if (v != null && keepPrefKey(file, k) && typeOf(v) != null) o[k] = v
        return o
    }

    private fun typeOf(v: Any): String? = when (v) {
        is String -> "s"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is Boolean -> "b"
        is Set<*> -> if (v.all { it is String }) "ss" else null
        else -> null
    }

    /** 摘要计数（恢复确认时给用户看） */
    fun summaryCounts(prefs: Map<String, Map<String, Any>>): Map<String, Int> {
        val main = prefs["micmask"].orEmpty()
        val live = prefs["live"].orEmpty()
        fun arrLen(s: Any?): Int = (s as? String)?.let { runCatching { (MiniJson.parse(it) as? List<*>)?.size }.getOrNull() } ?: 0
        val presets = main.filterKeys { it.startsWith("user_presets_") }.values.sumOf { arrLen(it) }
        val repos = (main["repos"]?.let { arrLen(it) }) ?: 0
        val aliases = (main.keys + live.keys).count { it.startsWith("alias_") }
        return linkedMapOf("userPresets" to presets, "repos" to repos, "voiceAliases" to aliases)
    }

    // ---------------------------------------------------------------- 解包

    class Limits(val maxEntries: Int = 20_000, val maxEntryBytes: Long = 1L shl 30, val maxTotalBytes: Long = 4L shl 30, val maxSmallBytes: Int = 8 shl 20)

    class Unpacked(
        val manifest: Manifest,
        /** prefs 文件 → 过滤后的键值（类型已还原） */
        val prefs: Map<String, Map<String, Any>>,
        /** 已解到 staging/<根>/… 的文件，根 → 相对路径列表 */
        val files: Map<String, List<String>>,
        /** 被忽略的条目数（不认识 / 不安全 / 被过滤） */
        val ignored: Int,
        val staging: File,
    )

    class BadBackup(msg: String) : Exception(msg)

    /**
     * 解包到 [staging]（调用方给一个空目录）。manifest 缺失 / 格式不对抛 [BadBackup]；
     * 路径穿越的条目直接拒绝整个包（被篡改的包不可信）。
     */
    fun unpack(input: InputStream, staging: File, limits: Limits = Limits()): Unpacked {
        staging.mkdirs()
        val base = staging.canonicalFile
        var manifestText: String? = null
        val prefsText = HashMap<String, String>()
        val files = linkedMapOf<String, MutableList<String>>()
        var ignored = 0; var count = 0; var total = 0L
        ZipInputStream(input.buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (++count > limits.maxEntries) throw BadBackup("too many entries")
                if (e.isDirectory) { z.closeEntry(); continue }
                val name = e.name
                val kind = safeEntry(name)
                if (kind == null) {
                    if (name.split('/', '\\').any { it == ".." } || name.startsWith("/") || name.startsWith("\\") || Regex("^[A-Za-z]:").containsMatchIn(name))
                        throw BadBackup("unsafe entry: $name")
                    ignored++; z.closeEntry(); continue
                }
                when (kind) {
                    is Entry.ManifestFile -> manifestText = String(readSmall(z, limits.maxSmallBytes), Charsets.UTF_8)
                    is Entry.Prefs -> prefsText[kind.file] = String(readSmall(z, limits.maxSmallBytes), Charsets.UTF_8)
                    is Entry.Data -> {
                        if (!keepFile(kind.root, kind.rel)) { ignored++; z.closeEntry(); continue }
                        val dst = File(base, "${kind.root}/${kind.rel}").canonicalFile
                        if (!dst.path.startsWith(base.path + File.separator)) throw BadBackup("unsafe entry: $name")
                        dst.parentFile?.mkdirs()
                        var n = 0L
                        dst.outputStream().use { o ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val k = z.read(buf); if (k < 0) break
                                n += k; total += k
                                if (n > limits.maxEntryBytes || total > limits.maxTotalBytes) throw BadBackup("too large")
                                o.write(buf, 0, k)
                            }
                        }
                        files.getOrPut(kind.root) { mutableListOf() } += kind.rel
                    }
                }
                z.closeEntry()
            }
        }
        val m = parseManifest(manifestText ?: throw BadBackup("no manifest"))
        val prefs = linkedMapOf<String, Map<String, Any>>()
        for (f in PREF_FILES) prefsText[f]?.let { t -> prefs[f] = parsePrefs(f, t) }
        return Unpacked(m, prefs, files, ignored, staging)
    }

    private fun readSmall(i: InputStream, max: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val k = i.read(buf); if (k < 0) break
            o.write(buf, 0, k)
            if (o.size() > max) throw BadBackup("entry too large")
        }
        return o.toByteArray()
    }

    // ---------------------------------------------------------------- JSON

    fun prefsJson(map: Map<String, Any>): String {
        val o = linkedMapOf<String, Any?>()
        for ((k, v) in map) {
            val t = typeOf(v) ?: continue
            o[k] = linkedMapOf("t" to t, "v" to if (v is Set<*>) v.map { it as String }.sorted() else v.toString())
        }
        return MiniJson.write(o)
    }

    /** 读回 prefs；类型不认识 / 值解析不了的键忽略（不崩），再按 [keepPrefKey] 过滤 */
    fun parsePrefs(file: String, text: String): Map<String, Any> {
        val root = MiniJson.parse(text) as? Map<*, *> ?: throw BadBackup("bad prefs $file")
        val o = linkedMapOf<String, Any>()
        for ((k0, e0) in root) {
            val k = k0 as? String ?: continue
            if (!keepPrefKey(file, k)) continue
            val e = e0 as? Map<*, *> ?: continue
            val v = e["v"]
            val value: Any? = when (e["t"]) {
                "s" -> v as? String
                "i" -> (v as? String)?.toIntOrNull()
                "l" -> (v as? String)?.toLongOrNull()
                "f" -> (v as? String)?.toFloatOrNull()
                "b" -> (v as? String)?.toBooleanStrictOrNull()
                "ss" -> (v as? List<*>)?.takeIf { l -> l.all { it is String } }?.map { it as String }?.toSet()
                else -> null
            }
            if (value != null) o[k] = value
        }
        return o
    }

    fun manifestJson(m: Manifest): String = MiniJson.write(linkedMapOf(
        "format" to FORMAT,
        "formatVersion" to m.formatVersion,
        "appVersionName" to m.appVersionName,
        "appVersionCode" to m.appVersionCode,
        "createdAt" to m.createdAt,
        "createdAtMs" to m.createdAtMs,
        "prefs" to m.prefs,
        "roots" to m.roots.mapValues { linkedMapOf("files" to it.value.files, "bytes" to it.value.bytes) },
        "counts" to m.counts,
        "excludes" to listOf("models", "voice/model weights", "logs", "crash", "output", "recordings", "clips", "manual", "plugins", "caches"),
    ))

    fun parseManifest(text: String): Manifest {
        val o = runCatching { MiniJson.parse(text) }.getOrNull() as? Map<*, *> ?: throw BadBackup("bad manifest")
        if (o["format"] != FORMAT) throw BadBackup("not a MicMask backup")
        val fv = (o["formatVersion"] as? Number)?.toInt() ?: throw BadBackup("bad manifest")
        fun num(k: String) = (o[k] as? Number)?.toLong() ?: 0L
        val prefs = (o["prefs"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) -> (k as? String)?.let { kk -> (v as? Number)?.let { kk to it.toInt() } } }.toMap()
        val roots = (o["roots"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) ->
            val r = k as? String ?: return@mapNotNull null
            if (r !in ROOTS) return@mapNotNull null
            val m = v as? Map<*, *> ?: return@mapNotNull null
            r to RootInfo((m["files"] as? Number)?.toInt() ?: 0, (m["bytes"] as? Number)?.toLong() ?: 0L)
        }.toMap()
        val counts = (o["counts"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) -> (k as? String)?.let { kk -> (v as? Number)?.let { kk to it.toInt() } } }.toMap()
        return Manifest(fv, o["appVersionName"] as? String ?: "?", num("appVersionCode"), num("createdAtMs"), o["createdAt"] as? String ?: "", prefs, roots, counts)
    }
}

/** 够用就好的 JSON 读写（对象 / 数组 / 字符串 / 数字 / 布尔 / null），给备份包用；不依赖 org.json，单测可跑 */
object MiniJson {
    fun write(v: Any?): String = StringBuilder().also { w(it, v) }.toString()

    private fun w(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> str(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v)
            is Number -> { val d = v.toDouble(); if (d.isNaN() || d.isInfinite()) str(sb, v.toString()) else sb.append(v) }
            is Map<*, *> -> { sb.append('{'); var first = true
                for ((k, x) in v) { if (!first) sb.append(','); first = false; str(sb, k.toString()); sb.append(':'); w(sb, x) }
                sb.append('}') }
            is Iterable<*> -> { sb.append('['); var first = true
                for (x in v) { if (!first) sb.append(','); first = false; w(sb, x) }
                sb.append(']') }
            else -> str(sb, v.toString())
        }
    }

    private fun str(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
            else -> if (c < ' ' || c == '\u2028' || c == '\u2029') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    fun parse(s: String): Any? {
        val p = P(s); p.ws(); val v = p.value(0); p.ws()
        if (p.i != s.length) throw IllegalArgumentException("trailing data at ${p.i}")
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun err(): Nothing = throw IllegalArgumentException("bad json at $i")
        fun value(depth: Int): Any? {
            if (depth > 64) err()
            if (i >= s.length) err()
            return when (s[i]) {
                '{' -> { i++; val m = linkedMapOf<String, Any?>(); ws()
                    if (i < s.length && s[i] == '}') { i++; return m }
                    while (true) { ws(); if (i >= s.length || s[i] != '"') err(); val k = string(); ws()
                        if (i >= s.length || s[i] != ':') err(); i++; ws(); m[k] = value(depth + 1); ws()
                        if (i >= s.length) err(); if (s[i] == ',') { i++; continue }; if (s[i] == '}') { i++; return m }; err() } }
                '[' -> { i++; val l = ArrayList<Any?>(); ws()
                    if (i < s.length && s[i] == ']') { i++; return l }
                    while (true) { ws(); l += value(depth + 1); ws()
                        if (i >= s.length) err(); if (s[i] == ',') { i++; continue }; if (s[i] == ']') { i++; return l }; err() } }
                '"' -> string()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> number()
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) err(); i += w.length; return v }
        fun number(): Number {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val t = s.substring(st, i); if (t.isEmpty()) err()
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLongOrNull() ?: t.toDouble()
        }
        fun string(): String {
            i++; val sb = StringBuilder()
            while (true) {
                if (i >= s.length) err()
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> { if (i >= s.length) err(); when (val e = s[i++]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                        'u' -> { if (i + 4 > s.length) err(); sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e) } }
                    else -> sb.append(c)
                }
            }
        }
    }
}
