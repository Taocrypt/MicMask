package com.taocrypt.micmask.repo

import com.taocrypt.micmask.writeAtomic
import com.taocrypt.micmask.tr

import android.content.Context
import com.taocrypt.micmask.L
import com.taocrypt.micmask.ModelStore
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 在线模型仓库。
 *
 * 仓库根目录放一个 models.json（清单），格式：
 * {
 *   "version": 1,
 *   "base": [ {"name":"hubert_dyn8.onnx","url":"base/hubert_dyn8.onnx","sha256":"…","size":122470000} , … ],
 *   "models": [
 *     {"id":"myvoice","name":"我的音色","author":"…","desc":"…","license":"…","sr":48000,
 *      "files":[ {"name":"myvoice_stream_b50_qdq.onnx","url":"myvoice/myvoice_stream_b50_qdq.onnx","sha256":"…","size":41800000} ]}
 *   ]
 * }
 * url 可写绝对地址，也可写相对清单所在目录的路径（GitHub raw / HF resolve 都行）。
 * base = 所有音色共用的特征模型（hubert/rmvpe），缺了才下（下任意音色时一起下）。
 * pitch = 可选音高 / 降噪模型（FCPE：{"name":"fcpe_q8.onnx","url":"…","sha256":"…","size":…}、AstraF0 astraf0_fp32.onnx 等），2.1.1-alpha.27 之后的版本起，
 *   只在用户选该音高算法时下载。故意不放 base：旧版只读固定的几个顶层段（JSONObject.optJSONArray），
 *   不认识的 "pitch" 段整段忽略；放进 base 则旧版下载音色时会把它算进「缺的基础文件」，且文件名不在白名单里会报「文件名不合法」。
 * 大文件可写 "parts":[url…]（按顺序拼接，sha256/size 是拼好后的整体），url 仍填第一片以兼容旧版。
 * 下载先写 .part，校验 sha256（清单里有才校验）后改名，落到 ModelStore.internalDir。
 */
object ModelRepo {

    data class RFile(val name: String, val url: String, val sha256: String, val size: Long, val parts: List<String> = emptyList())
    data class RModel(
        val id: String, val name: String, val author: String, val desc: String,
        val license: String, val files: List<RFile>,
        /** 分类：info.json / 清单里的 "gender"：male / female / anime（动漫），其余都算 other */
        val gender: String = "other",
        /** 来自哪个仓库（地址，fetchAll 填） */
        val repo: String = "",
        /** 可选试听：清单 "preview":{"male":{…},"female":{…}}，键只有 male / female；没有就是空（不显示试听），见 VoicePreview */
        val preview: Map<String, VoicePreview.Clip> = emptyMap(),
    ) {
        val totalSize: Long get() = files.sumOf { it.size }
    }
    /** 语音包素材：清单 "sounds":[{"pack":"综艺","name":"掌声","url":"sounds/综艺/掌声.mp3","sha256":"…","size":123}] */
    data class RSound(val pack: String, val name: String, val url: String, val sha256: String, val size: Long) {
        val id: String get() = "$pack/$name"
    }
    /** TTS（GPT-SoVITS）文件：清单 "tts":[{"name":"bert.onnx","path":"bert.onnx"|"ref/ref_joy.refbin","url":"tts/…","sha256":"…","size":1}] */
    data class RTts(val path: String, val url: String, val sha256: String, val size: Long, val parts: List<String> = emptyList(),
                    /** 其它仓库里同路径、同 sha256 / size 的来源（每项 = 单个地址或按顺序拼接的分片），下载时按仓库顺序回退；只有 ttsPacks 合并时填 */
                    val mirrors: List<List<String>> = emptyList()) {
        /** 本条目自己的来源（有 parts 用 parts，否则单个 url）+ [mirrors] */
        val sources: List<List<String>> get() = (listOf(parts.ifEmpty { listOf(url) }) + mirrors).distinct()
    }
    /**
     * TTS 可选包（清单顶层 "ttsPacks"，2026-12-31 起）：建音色模型 gsv-voice / 多音字模型 gsv-g2pw / 英文前端 gsv-en-frontend。
     * 不放进 "tts" / "tts2"：那两段是基础下载必下的全套。旧版 App 不认这个键。files 的格式同 "tts"（name / path、url、sha256、size、parts）。
     */
    data class RTtsPack(val id: String, val name: String, val desc: String = "", val license: String = "", val pack: String = "",
                        val files: List<RTts> = emptyList()) {
        val size: Long get() = files.sumOf { it.size }
    }
    data class Manifest(val base: List<RFile>, val models: List<RModel>, val sounds: List<RSound> = emptyList(), val tts: List<RTts> = emptyList(),
                        /** 可选音高模型（FCPE），清单 "pitch":[…]；fetchAll 不去重，按仓库顺序保留各仓库的条目，下载时依次回退 */
                        val pitch: List<RFile> = emptyList(),
                        /** fetchAll：拿不到的仓库及原因 */
                        val errors: List<String> = emptyList(),
                        /** 可选：顶层 "previewSource"（试听用的原声），没有为 null */
                        val previewSource: VoicePreview.Source? = null,
                        /** TTS 可选包（"ttsPacks"），fetchAll 按 id 合并（[mergeTtsPacks]） */
                        val ttsPacks: List<RTtsPack> = emptyList()) {
        val ttsSize: Long get() = tts.sumOf { it.size }
    }

    /**
     * after-211：自动修正用户填的仓库地址（添加 / 修改仓库时用）：
     * 去掉所有空白和零宽字符；中文 / 全角标点改半角（：／。．，？＝＆＃％～＿－）；
     * 协议头写错（htps、http:/、https//、hhttps、HTTPS、重复协议头等）改成 http(s)://；
     * 没写协议头的补 https://（owner/repo 简写保持不变）。
     */
    fun normalizeInput(input: String): String {
        var s = input.filterNot { it.isWhitespace() || it == '\u200B' || it == '\u200C' || it == '\u200D' || it == '\uFEFF' || it == '\u3000' }
        val map = mapOf('：' to ':', '／' to '/', '。' to '.', '．' to '.', '，' to ',', '？' to '?', '＝' to '=', '＆' to '&',
            '＃' to '#', '％' to '%', '～' to '~', '＿' to '_', '－' to '-', '＼' to '/', '\\' to '/')
        s = s.map { map[it] ?: it }.joinToString("")
        s = s.trim('"', '\'', '“', '”', '‘', '’', '<', '>', '(', ')', '（', '）', '[', ']', '【', '】', '《', '》')
        // 协议头：字母部分像 http / https（允许多打少打字母、大小写），后面冒号和斜杠数量不对都修
        val m = Regex("^([A-Za-z]{3,6})[:;]*/*", RegexOption.IGNORE_CASE).find(s)
        if (m != null) {
            val w = m.groupValues[1].lowercase()
            val sep = m.value.substring(m.groupValues[1].length)
            val looksHttp = w.length >= 3 && w.count { it == 't' } >= 1 && w.first() == 'h' && w.all { it in "htps" }
            if (looksHttp && (sep.isNotEmpty() || w != "http" && w != "https")) {
                s = (if ('s' in w) "https://" else "http://") + s.substring(m.value.length)
            }
        }
        // 重复协议头 https://https://x
        while (Regex("^https?://https?:/*", RegexOption.IGNORE_CASE).containsMatchIn(s))
            s = s.replaceFirst(Regex("^https?://", RegexOption.IGNORE_CASE), "")
        // 主机名小写，路径保持原样
        Regex("^(https?://)([^/?#]+)(.*)$").matchEntire(s)?.let { r -> s = r.groupValues[1] + r.groupValues[2].lowercase() + r.groupValues[3] }
        if (!s.startsWith("http://") && !s.startsWith("https://") && s.isNotEmpty()) {
            val shorthand = Regex("^[\\w-]+/[\\w.-]+$").matches(s)
            if (!shorthand) s = "https://" + s.trimStart('/')
        }
        return s.replace(Regex("(?<!:)/{2,}"), "/")
    }

    /** 用户填的仓库地址 → 清单 URL。支持直接给 models.json，或给 GitHub 仓库主页。 */
    fun manifestUrl(input: String): String {
        val s = input.trim().trimEnd('/')
        if (s.isEmpty()) return ""
        if (s.endsWith(".json")) return s
        // https://cnb.cool|cnb.build/group/repo[/-/tree/branch] → raw（CNB 国内/国际）
        Regex("^(?:https?://)?(cnb\\.(?:cool|build))/(.+?)(?:\\.git)?(?:/-/tree/([^/]+))?$").matchEntire(s)?.let { m ->
            val br = m.groupValues[3].ifEmpty { "main" }
            return "https://${m.groupValues[1]}/${m.groupValues[2]}/-/git/raw/$br/models.json"
        }
        // https://modelscope.cn/models/owner/repo[/files|/summary|/tree/branch] → resolve（魔搭国内站/国际站）
        Regex("^(?:https?://)?(?:www\\.)?(modelscope\\.(?:cn|ai))/models/([^/]+)/([^/]+?)(?:/(?:files|summary|feedback))?(?:/tree/([^/]+))?$").matchEntire(s)?.let { m ->
            val br = m.groupValues[4].ifEmpty { "master" }
            return "https://${m.groupValues[1]}/models/${m.groupValues[2]}/${m.groupValues[3]}/resolve/$br/models.json"
        }
        // https://github.com/owner/repo[/tree/branch] → raw
        Regex("^https?://github\\.com/([^/]+)/([^/]+?)(?:\\.git)?(?:/tree/([^/]+))?$").matchEntire(s)?.let { m ->
            val br = m.groupValues[3].ifEmpty { "main" }
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/$br/models.json"
        }
        // owner/repo 简写
        Regex("^([\\w.-]+)/([\\w.-]+)$").matchEntire(s)?.let { m ->
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/main/models.json"
        }
        return "$s/models.json"
    }

    /** 中文路径等非 ASCII 字符转成 %XX */
    private fun ascii(url: String): URL = URL(url).let { u ->
        URL(java.net.URI(u.protocol, u.userInfo, u.host, u.port, java.net.URLDecoder.decode(u.path.replace("+", "%2B"), "UTF-8"), u.query, null).toASCIIString())
    }

    /** 下载到的是 Git LFS 指针而不是文件本体 */
    private fun checkLfs(f: File) {
        if (f.length() in 1..1024 && f.readText(Charsets.UTF_8).startsWith("version https://git-lfs"))
            throw java.io.IOException(tr("{0} 在仓库里是 LFS 指针，raw 地址拿不到本体；请把这个文件放到 Release 附件，清单里写绝对地址", f.name))
    }

    private fun open(url: String): HttpURLConnection {
        var u = ascii(url)
        repeat(6) {
            val c = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "MicMask")
            }
            val code = try { c.responseCode } catch (e: java.io.IOException) { c.disconnect(); throw e }
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw java.io.IOException(tr("重定向无地址"))
                c.disconnect(); u = URL(u, loc); return@repeat
            }
            if (code != 200) { c.disconnect(); throw java.io.IOException("HTTP $code：$u") }
            return c
        }
        throw java.io.IOException(tr("重定向次数过多"))
    }

    /**
     * 多仓库：逐个拉清单后合并。音色按 id、素材按 pack/name、base/文件变声/TTS 按文件名去重，靠前的仓库优先。
     * 单个仓库失败不影响其它，原因放进 errors；全部失败才抛异常。
     */
    fun fetchAll(inputs: List<String>): Manifest {
        val ok = ArrayList<Manifest>(); val err = ArrayList<String>()
        for (u in inputs) runCatching { fetch(u).let { m -> m.copy(models = m.models.map { it.copy(repo = u) }) } }.onSuccess { ok += it }.onFailure {
            L.w("模型仓库 $u 获取失败：${it.message}"); err += (u.substringAfter("://").take(40) + "：" + (it.message ?: tr("未知错误")))
        }
        if (ok.isEmpty()) throw java.io.IOException(err.joinToString("；"))
        fun <T, K> merge(sel: (Manifest) -> List<T>, key: (T) -> K) = ok.flatMap(sel).distinctBy(key)
        // 试听：以优先级最高的仓库为准，其它仓库里同 id、同 sha256 / size 的试听当镜像（魔搭 / CNB / 自建仓库按顺序回退）
        val allModels = ok.flatMap { it.models }
        val models = merge({ it.models }, { it.id }).map { m ->
            if (m.preview.isEmpty()) m else m.copy(preview = m.preview.mapValues { (k, c) ->
                VoicePreview.withMirrors(c, allModels.filter { it.id == m.id }.mapNotNull { it.preview[k] }) })
        }
        val srcs = ok.mapNotNull { it.previewSource }
        val previewSource = srcs.firstOrNull()?.let { s -> s.copy(clips = s.clips.mapValues { (k, c) -> VoicePreview.withMirrors(c, srcs.mapNotNull { it.clips[k] }) }) }
        return Manifest(base = merge({ it.base }, { it.name }), models = models,
            sounds = merge({ it.sounds }, { it.id }), tts = merge({ it.tts }, { it.path }),
            pitch = ok.flatMap { it.pitch }, errors = err, previewSource = previewSource,
            ttsPacks = mergeTtsPacks(ok.map { it.ttsPacks }))
    }

    /** TTS 可选包 id（与模型仓库 models.json 的 "ttsPacks" 一致） */
    const val PACK_VOICE = "gsv-voice"
    const val PACK_G2PW = "gsv-g2pw"
    const val PACK_EN = "gsv-en-frontend"
    /** SoVITS 声码器上 NPU（实验，2026-12-31）：文件落在 TTS 目录 npu/ 下（[com.taocrypt.micmask.GsvNpuStore]） */
    const val PACK_NPU = "gsv-npu"

    /** 每个可选包允许下载的文件路径（相对 TTS 目录；gsv-npu 在 npu/ 子目录，其余在顶层）；不在表里的包 id 不认 */
    val TTS_PACK_FILES: Map<String, Set<String>> by lazy {
        mapOf(PACK_VOICE to setOf(com.taocrypt.micmask.GsvVoices.SSL_MODEL, com.taocrypt.micmask.GsvVoices.SV_MODEL),
            PACK_G2PW to micmask.core.G2pw.FILES.toSet(),
            PACK_EN to micmask.core.EnglishG2p.FILES.toSet(),
            PACK_NPU to com.taocrypt.micmask.GsvNpuStore.REPO_PATHS)
    }

    /** 包 [id] 是否允许文件路径 [path]：只认表里的路径（gsv-npu 是 npu/<文件名>，其余不带目录） */
    internal fun ttsPackPathOk(id: String, path: String): Boolean = TTS_PACK_FILES[id]?.contains(path) == true

    /**
     * 多仓库合并 ttsPacks（[perRepo] 按仓库优先级排列）：同 id 以第一个仓库为准；其它仓库里同 id、同路径且 sha256 与 size 相同的文件
     * 当镜像追加到 [RTts.mirrors]（按仓库顺序）。sha256 或 size 不同的不当镜像（版本不同，不能混拼）。
     */
    internal fun mergeTtsPacks(perRepo: List<List<RTtsPack>>): List<RTtsPack> {
        val all = perRepo.flatten()
        return all.distinctBy { it.id }.map { p ->
            val others = all.filter { it.id == p.id && it !== p }
            p.copy(files = p.files.map { f ->
                val own = f.parts.ifEmpty { listOf(f.url) }
                val m = others.flatMap { o -> o.files.filter { it.path == f.path && it.size == f.size && it.sha256.isNotEmpty() && it.sha256.equals(f.sha256, true) } }
                    .flatMap { it.sources }
                f.copy(mirrors = (f.mirrors + m).distinct().filter { it != own })
            })
        }
    }

    fun fetch(repoInput: String): Manifest {
        val mu = manifestUrl(repoInput)
        require(mu.isNotEmpty()) { tr("还没填模型仓库地址") }
        val text = open(mu).let { c -> c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }.also { c.disconnect() } }
        return parse(mu, text)
    }

    /** 添加仓库时的检查结果：error 非空 = 不能用；warnings = 能用但不规范；summary = 内容概览 */
    data class Check(val manifestUrl: String, val error: String = "", val warnings: List<String> = emptyList(), val summary: String = "")

    /**
     * after-211：添加 / 修改仓库前先拉一次清单并按格式检查，不规范的当场提示（不再等到刷新时报「部分仓库获取失败」）。
     * 只读清单，不下载模型文件。
     */
    fun check(repoInput: String): Check {
        val mu = manifestUrl(normalizeInput(repoInput))
        if (mu.isEmpty()) return Check(mu, tr("还没填模型仓库地址"))
        if (!mu.startsWith("http://") && !mu.startsWith("https://")) return Check(mu, tr("地址要以 http:// 或 https:// 开头"))
        val text = try { open(mu).let { c -> c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }.also { c.disconnect() } } }
            catch (e: Exception) { return Check(mu, tr("打不开清单 {0}：{1}", mu, e.message ?: e.javaClass.simpleName)) }
        return checkText(mu, text)
    }

    /** 纯文本检查（单测用） */
    internal fun checkText(mu: String, text: String): Check {
        val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (t.startsWith("<")) return Check(mu, tr("这个地址返回的是网页，不是 models.json；请填仓库主页或清单的原始（raw）链接"))
        if (t.startsWith("version https://git-lfs")) return Check(mu, tr("models.json 是 LFS 指针，请不要用 LFS 存清单"))
        val root = try { JSONObject(t) } catch (e: Exception) { return Check(mu, tr("models.json 不是合法的 JSON：{0}", e.message ?: "")) }
        val m = try { parse(mu, t) } catch (e: Exception) { return Check(mu, tr("清单字段缺失或类型不对：{0}", e.message ?: "")) }
        val total = m.models.size + m.sounds.size + m.base.size + m.tts.size + m.pitch.size + m.ttsPacks.size
        if (total == 0) return Check(mu, tr("清单里没有任何内容（models、sounds、base 等都为空或缺失）"))
        val w = ArrayList<String>()
        val ids = m.models.groupBy { it.id }.filter { it.value.size > 1 }.keys
        if (ids.isNotEmpty()) w += tr("音色 id 重复：{0}（只会显示第一个）", ids.take(3).joinToString("、"))
        m.models.filter { it.files.isEmpty() }.takeIf { it.isNotEmpty() }?.let { l -> w += tr("{0} 个音色没有 files，下不了：{1}", l.size, l.take(3).joinToString("、") { it.id }) }
        val all = m.models.flatMap { it.files } + m.base + m.pitch
        all.filter { it.sha256.isEmpty() }.takeIf { it.isNotEmpty() }?.let { l -> w += tr("{0} 个文件没写 sha256，下载后无法校验：{1}", l.size, l.take(3).joinToString("、") { it.name }) }
        all.filter { it.size <= 0L }.takeIf { it.isNotEmpty() }?.let { l -> w += tr("{0} 个文件没写 size，进度和完整性无法判断：{1}", l.size, l.take(3).joinToString("、") { it.name }) }
        val sum = tr("{0} 个音色，{1} 个素材，基础文件 {2} 个", m.models.size, m.sounds.size, m.base.size)
        return Check(mu, warnings = w, summary = sum)
    }

    /** 解析清单文本（fetch 与 check 共用） */
    /** "tts" + "tts2"：tts2 的条目（带被它顶替的文件名，空 = 不顶替）加在后面，被顶替的和同名的旧条目去掉 */
    internal fun mergeTts(tts1: List<RTts>, tts2: List<Pair<RTts, String>>): List<RTts> {
        val drop = tts2.map { it.second }.filter { it.isNotEmpty() }.toSet() + tts2.map { it.first.path }
        return tts1.filter { it.path !in drop } + tts2.map { it.first }
    }

    internal fun parse(mu: String, text: String): Manifest {
        val root = JSONObject(text.trimStart('\uFEFF'))
        val baseDir = mu.substringBeforeLast('/') + "/"
        // 相对路径按清单所在目录解析；"/…" 按清单所在站点解析（同一份清单国内 cnb.cool / 国际 cnb.build 通用）
        fun abs(raw: String): String = VoicePreview.resolve(mu, raw)
        // 试听段：{"male":{…},"female":{…}}；字段不全的那段忽略（VoicePreview.clipOf），整段缺失 = 无试听
        fun clips(o: JSONObject?): Map<String, VoicePreview.Clip> = if (o == null) emptyMap() else VoicePreview.KEYS.mapNotNull { k ->
            val c = o.optJSONObject(k) ?: return@mapNotNull null
            VoicePreview.clipOf(mu, c.optString("url", ""), c.optString("sha256", ""), c.optLong("size", 0L),
                c.optDouble("duration", 0.0), c.optInt("pitch", 0))?.let { k to it }
        }.toMap()
        fun parts(o: JSONObject): List<String> = o.optJSONArray("parts")?.let { a -> (0 until a.length()).map { abs(a.getString(it)) } } ?: emptyList()
        fun files(a: org.json.JSONArray?): List<RFile> = if (a == null) emptyList() else (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val raw = o.getString("url")
            RFile(o.getString("name"), abs(raw),
                o.optString("sha256", ""), o.optLong("size", 0L), parts(o))
        }
        val ms = root.optJSONArray("models")
        val models = if (ms == null) emptyList() else (0 until ms.length()).map { i ->
            val o = ms.getJSONObject(i)
            RModel(o.getString("id"), o.optString("name", o.getString("id")), o.optString("author", ""),
                o.optString("desc", ""), o.optString("license", ""), files(o.optJSONArray("files")),
                o.optString("gender", "").lowercase().let { if (it in setOf("female", "male", "anime")) it else "other" },
                preview = clips(o.optJSONObject("preview")))
        }
        val ss = root.optJSONArray("sounds")
        val sounds = if (ss == null) emptyList() else (0 until ss.length()).map { i ->
            val o = ss.getJSONObject(i); val raw = o.getString("url")
            RSound(o.optString("pack", "仓库"), o.optString("name", raw.substringAfterLast('/').substringBeforeLast('.')),
                abs(raw), o.optString("sha256", ""), o.optLong("size", 0L))
        }
        fun ttsOf(a: org.json.JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { i ->
            val o = a.getJSONObject(i); val raw = o.getString("url")
            RTts(o.optString("path", o.optString("name")), abs(raw),
                o.optString("sha256", ""), o.optLong("size", 0L), parts(o)) to o.optString("replaces", "")
        }
        // "tts2"（2026-12-31）：只有新版读的 TTS 条目，可带 "replaces" 顶替 "tts" 里的旧文件（INT8 声码器 vits_int8.onnx 顶替 vits.onnx）。
        // 旧版 App 不认这个键，照旧下 "tts" 里的全套，所以 "tts" 不动。
        val tts = mergeTts(ttsOf(root.optJSONArray("tts")).map { it.first }, ttsOf(root.optJSONArray("tts2")))
        val pitch = files(root.optJSONArray("pitch"))
        val previewSource = root.optJSONObject("previewSource")?.let { o ->
            VoicePreview.Source(o.optString("text", ""), o.optString("license", ""), o.optString("tts", ""), clips(o))
        }?.takeIf { it.clips.isNotEmpty() }
        val tp = root.optJSONArray("ttsPacks")
        val ttsPacks = if (tp == null) emptyList() else (0 until tp.length()).mapNotNull { i ->
            val o = tp.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id", ""); if (id.isEmpty()) return@mapNotNull null
            RTtsPack(id, o.optString("name", id), o.optString("desc", ""), o.optString("license", ""), o.optString("pack", ""),
                ttsOf(o.optJSONArray("files")).map { it.first })
        }
        L.i("模型仓库 $mu：可选 TTS 包 ${ttsPacks.size} 个（${ttsPacks.joinToString { it.id }}）；${models.size} 个音色，基础文件 ${root.optJSONArray("base")?.length() ?: 0} 个，素材 ${sounds.size} 个，TTS ${tts.size} 个，音高模型 ${pitch.size} 个，试听 ${models.count { it.preview.isNotEmpty() }} 个")
        return Manifest(files(root.optJSONArray("base")), models, sounds, tts, pitch = pitch, previewSource = previewSource, ttsPacks = ttsPacks)
    }

    /** 本地是否已装该音色（至少一个合成器文件在） */
    fun installed(ctx: Context, m: RModel): Boolean =
        m.files.any { ModelStore.locate(ctx, it.name) != null }

    /** 已装音色里本机缺的合成器文件（如只下到 b50、缺标准档）；未装时返回空 */
    fun missing(ctx: Context, m: RModel): List<RFile> {
        val miss = m.files.filter { ModelStore.locate(ctx, it.name) == null }
        return if (miss.size < m.files.size) miss else emptyList()
    }

    /**
     * 下载一个音色（连同缺失的基础文件）。[progress] 回调 0..1。
     * 只认合法文件名（ModelStore 认识的或 <音色>_stream_…onnx），防止清单写出奇怪路径。
     */
    fun download(ctx: Context, man: Manifest, m: RModel, onlyMissing: Boolean = false, progress: (Float, String) -> Unit) {
        // 基础文件：缺的下；App 自己下到内部目录、但大小和清单不符的（仓库更新过，如 hubert 加了 v1 特征输出）也重下
        val inner = ModelStore.internalDir(ctx)
        val need = man.base.filter { b ->
            val cur = ModelStore.locate(ctx, b.name)
            cur == null || (b.size > 0 && cur.parentFile == inner && cur.length() != b.size)
        } + (if (onlyMissing) m.files.filter { ModelStore.locate(ctx, it.name) == null } else m.files)
        if (onlyMissing) L.i("补全音色 ${m.id}：缺 ${need.joinToString { it.name }}")
        for (f in need) {
            val okName = f.name == f.name.substringAfterLast('/') &&
                (f.name in ModelStore.required || f.name in ModelStore.optional || ModelStore.VOICE_RE.matches(f.name))
            require(okName) { tr("清单里的文件名不合法：{0}", f.name) }
        }
        val total = need.sumOf { it.size }.coerceAtLeast(1L)
        var done = 0L
        val dir = ModelStore.internalDir(ctx).also { it.mkdirs() }
        for (f in need) {
            val dst = File(dir, f.name)
            if (dst.exists() && f.size > 0 && dst.length() == f.size && (f.sha256.isEmpty() || sha256(dst) == f.sha256.lowercase())) {
                done += f.size; progress(done.toFloat() / total, f.name); continue
            }
            receive(f.parts.ifEmpty { listOf(f.url) }, dst, f.size, f.sha256) { bytes ->
                progress(((done + bytes).toFloat() / total).coerceAtMost(1f), f.name)
            }
            done += dst.length()
            ModelStore.dropExternal(ctx, f.name, "仓库下载")
            L.i("仓库下载完成 ${f.name} ${dst.length() / 1048576}MB")
        }
        progress(1f, "")
    }

    /** TTS 文件名白名单（含 ref/ 子目录），防止清单写出奇怪路径 */
    private val TTS_RE = Regex("^(?:[\\w.]+\\.(?:onnx|data|txt)|ref/[\\w.]+\\.(?:refbin|txt))$")

    /**
     * 中文内置参考（2026-12-31，"tts2" 里的 ref/ref_zh_<语气>.refbin + ref/ref_zh_phones.txt，不顶替日语参考）。
     * 基础下载（[downloadTts]）本来就会一起下；模型早已装好的用户用这个只补这几个文件（清单换成这些条目再交给 [downloadTts]）。
     */
    fun zhRefFiles(man: Manifest): List<RTts> = man.tts.filter { it.path.startsWith("ref/ref_zh_") }

    /** 下载全部 TTS 文件到 [dst]（缺的、大小或校验不符的才下）。 */
    fun downloadTts(man: Manifest, dst: File, progress: (Float, String) -> Unit) {
        require(man.tts.isNotEmpty()) { tr("仓库里没有 TTS 模型") }
        man.tts.forEach { require(TTS_RE.matches(it.path)) { tr("清单里的 TTS 路径不合法：{0}", it.path) } }
        val total = man.ttsSize.coerceAtLeast(1L)
        var done = 0L
        for (f in man.tts) {
            val out = File(dst, f.path).also { it.parentFile?.mkdirs() }
            if (out.exists() && f.size > 0 && out.length() == f.size && (f.sha256.isEmpty() || sha256(out) == f.sha256.lowercase())) {
                done += f.size; progress(done.toFloat() / total, f.path); continue
            }
            receive(f.parts.ifEmpty { listOf(f.url) }, out, f.size, f.sha256) { bytes ->
                progress(((done + bytes).toFloat() / total).coerceAtMost(1f), f.path)
            }
            done += out.length()
            L.i("TTS 下载完成 ${f.path} ${out.length() / 1048576}MB")
        }
        progress(1f, "")
    }

    /**
     * 下载一个 TTS 可选包（[Manifest.ttsPacks] 里 id 为 [id] 的条目）到 [dst]（TTS 目录），缺的、大小或校验不符的才下。
     * 文件名只认 [TTS_PACK_FILES] 里该包的白名单；每个文件按 [RTts.sources]（本仓库 + 其它仓库同 sha 镜像）依次试，
     * 分片拼接、size / sha256 校验同 [downloadTts]。仓库里没有这个包抛异常。
     */
    fun downloadTtsPack(man: Manifest, id: String, dst: File, progress: (Float, String) -> Unit) {
        val p = man.ttsPacks.firstOrNull { it.id == id } ?: throw java.io.IOException(tr("仓库里没有这个模型包：{0}", id))
        require(p.files.isNotEmpty()) { tr("仓库里没有这个模型包：{0}", id) }
        p.files.forEach { require(ttsPackPathOk(id, it.path)) { tr("清单里的 TTS 路径不合法：{0}", it.path) } }
        val total = p.size.coerceAtLeast(1L)
        var done = 0L
        for (f in p.files) {
            val out = File(dst, f.path).also { it.parentFile?.mkdirs() }
            if (out.exists() && f.size > 0 && out.length() == f.size && (f.sha256.isEmpty() || sha256(out) == f.sha256.lowercase())) {
                done += f.size; progress(done.toFloat() / total, f.path); continue
            }
            val base = done
            downloadMirrors(f.sources, out, f.sha256, f.size) { q ->
                progress(((base + q * f.size) / total).coerceAtMost(1f), f.path)
            }
            done += out.length()
            L.i("TTS 可选包 $id 下载完成 ${f.path} ${out.length() / 1048576}MB")
        }
        progress(1f, "")
    }

    /**
     * 下载一个素材并解码进语音包。round6：[progress] 回调已下字节（约每 0.2 s 一次）；读数据时喂 [DownloadNetHint]（慢速提示），
     * 失败由调用方交给 DownloadNetHint.failed（网络问题弹「下载慢或中断？」音效包版）。
     */
    fun downloadSound(ctx: Context, s: RSound, progress: (Long) -> Unit = {}): com.taocrypt.micmask.SoundBoard.Sound {
        val tmp = File(ctx.cacheDir, "sfx_${System.currentTimeMillis()}.${s.url.substringAfterLast('.').take(5)}")
        val md = MessageDigest.getInstance("SHA-256")
        val c = open(s.url)
        try { c.inputStream.use { ins -> tmp.outputStream().use { out ->
            val b = ByteArray(1 shl 16); var tot = 0L; var lastTick = 0L
            while (true) { val n = ins.read(b); if (n < 0) break; out.write(b, 0, n); md.update(b, 0, n); tot += n
                DownloadNetHint.bytes(n.toLong())
                val now = System.nanoTime()
                if (now - lastTick >= 200_000_000L) { progress(tot); lastTick = now }
                if (tot > 200L shl 20) throw java.io.IOException(tr("素材过大")) }
            progress(tot)
            val length = c.contentLengthLong
            if (c.contentEncoding == null && length >= 0 && tot != length) throw java.io.EOFException(tr("{0} 下载不完整（连接中断），请重试", s.name))
        } } } finally { c.disconnect() }
        try {
            checkLfs(tmp)
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            if (s.sha256.isNotEmpty() && hex != s.sha256.lowercase()) throw java.io.IOException(tr("{0} 校验失败", s.name))
            return if (tmp.name.endsWith(".mim3", true)) com.taocrypt.micmask.SoundBoard.importMim3(ctx, tmp, s.name).first()
                   else com.taocrypt.micmask.SoundBoard.importFile(ctx, tmp, s.pack, s.name)
        } finally { tmp.delete() }
    }

    /**
     * 镜像测速：并发取每个地址的前 1 KB（Range，跟随重定向），按耗时从快到慢排序。
     * 连不上的不剔除，按原顺序排在最后，仍可作为兜底。用法同 QnnPack 的镜像测速，供 [downloadDirect] 前排序。
     */
    fun rankMirrors(urls: List<String>, timeoutMs: Int = 8000): List<String> {
        if (urls.size < 2) return urls
        val res = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val ts = urls.map { u ->
            Thread {
                runCatching {
                    val t = System.nanoTime()
                    val c = (ascii(u).openConnection() as HttpURLConnection).apply {
                        connectTimeout = timeoutMs; readTimeout = timeoutMs
                        instanceFollowRedirects = true
                        setRequestProperty("Range", "bytes=0-1023")
                        setRequestProperty("User-Agent", "MicMask")
                    }
                    try {
                        val code = c.responseCode
                        if (code != 200 && code != 206) throw java.io.IOException("HTTP $code")
                        val buf = ByteArray(1024); var n = 0
                        c.inputStream.use { ins -> while (n < buf.size) { val r = ins.read(buf, n, buf.size - n); if (r < 0) break; n += r } }
                        if (n < 1024) throw java.io.IOException("只收到 $n 字节")
                    } finally { c.disconnect() }
                    res[u] = (System.nanoTime() - t) / 1_000_000
                }.onFailure { L.w("镜像测速 ${u.substringAfter("://").substringBefore('/')} 不可用：${it.message}") }
            }.also { it.isDaemon = true; it.start() }
        }
        ts.forEach { it.join(timeoutMs + 2000L) }
        val ranked = res.entries.sortedBy { it.value }.map { it.key }
        L.i("镜像测速：" + res.entries.sortedBy { it.value }.joinToString { it.key.substringAfter("://").substringBefore('/') + " " + it.value + "ms" })
        return ranked + urls.filter { !res.containsKey(it) }
    }

    /**
     * 单个文件直链下载（声纹模型等不在仓库清单里的固定文件）：[mirrors] 是同一文件的多个地址，按顺序试，
     * 先写 .part、校验大小与 sha256 后改名为 [dst]。已存在且校验一致直接返回。全部失败抛异常（各地址的原因）。
     */
    fun downloadDirect(mirrors: List<String>, dst: File, sha256: String, size: Long, progress: (Float) -> Unit) =
        downloadMirrors(mirrors.map { listOf(it) }, dst, sha256, size, progress = progress)

    /**
     * 可选模型（清单 pitch 段：FCPE、AstraF0、DeepFilterNet3 等）：在 [man].pitch 里找名为 [name] 的条目，
     * 以第一个（优先级最高的仓库）为准，所有仓库里 sha256 相同的条目都当镜像按仓库顺序回退；
     * 分片（parts）照常拼接，sha256 + 大小必须一致。仓库里没有这个文件返回 false（不抛）。
     */
    fun downloadPitch(man: Manifest, name: String, dst: File, progress: (Float) -> Unit): Boolean {
        val all = man.pitch.filter { it.name == name && it.sha256.isNotEmpty() }
        val first = all.firstOrNull() ?: return false
        val src = all.filter { it.sha256.equals(first.sha256, true) && it.size == first.size }
            .map { it.parts.ifEmpty { listOf(it.url) } }.distinct()
        downloadMirrors(src, dst, first.sha256, first.size, progress = progress)
        return true
    }

    /**
     * 下载一段试听到 [dst]（缓存目录）：按 [VoicePreview.Clip.sources]（本仓库地址 + 其它仓库的同 sha 镜像）依次试，
     * 走与模型相同的 receive（.part → 校验 size / sha256 → 改名）。全部失败抛异常。
     */
    fun downloadPreview(c: VoicePreview.Clip, dst: File) =
        downloadMirrors(c.sources.map { listOf(it) }, dst, c.sha256, c.size, hint = false) { }

    /**
     * 公开版的多来源下载（M5AssetStore 用）：[sources] 每项是同一文件的一个来源（单个地址或按顺序拼接的分片），按顺序试，
     * 第一个大小与 sha256 都对的为准；已存在且校验一致直接返回。全部失败抛异常（各来源的原因）。
     */
    fun downloadSources(sources: List<List<String>>, dst: File, sha256: String, size: Long, progress: (Float) -> Unit) =
        downloadMirrors(sources.filter { it.isNotEmpty() }, dst, sha256, size, progress = progress)

    /** [sources] 每项是同一文件的一个来源（单个地址或按顺序拼接的分片），按顺序试，第一个成功的为准 */
    private fun downloadMirrors(sources: List<List<String>>, dst: File, sha256: String, size: Long, hint: Boolean = true, progress: (Float) -> Unit) {
        if (dst.isFile && dst.length() == size && sha256(dst) == sha256.lowercase()) { progress(1f); return }
        dst.parentFile?.mkdirs()
        val errs = ArrayList<String>()
        for (u in sources) {
            val r = runCatching {
                receive(u, dst, size, sha256, hint) { bytes ->
                    progress((bytes.toFloat() / size.coerceAtLeast(1L)).coerceAtMost(1f))
                }
            }
            if (r.isSuccess) { L.i("直链下载完成 ${dst.name} ${dst.length() / 1048576}MB（${u.first()}）"); progress(1f); return }
            val why = r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "?"
            L.w("直链下载失败 ${dst.name}（${u.first()}）：$why")
            errs += u.first().substringAfter("://").substringBefore('/') + "：" + why
        }
        throw java.io.IOException(errs.joinToString("；"))
    }

    @JvmName("receive")
    internal fun receive(urls: List<String>, dst: File, size: Long, expectedSha: String, hint: Boolean = true, progress: (Long) -> Unit) {
        require(urls.isNotEmpty())
        writeAtomic(dst.absoluteFile) { tmp ->
            java.io.RandomAccessFile(tmp, "rw").use { out ->
                val buf = ByteArray(1 shl 16)
                var lastTick = 0L
                for (url in urls) {
                    val start = out.filePointer
                    var retried = false
                    while (true) {
                        try {
                            val c = open(url)
                            try {
                                c.inputStream.buffered().use { input ->
                                    val prefix = "version https://git-lfs".toByteArray()
                                    input.mark(prefix.size)
                                    val peek = java.io.DataInputStream(input)
                                    val head = ByteArray(prefix.size)
                                    try { peek.readFully(head) } catch (_: java.io.EOFException) { }
                                    input.reset()
                                    if (head.contentEquals(prefix)) throw java.io.IOException(tr("{0} 下到的是 LFS 指针，仓库里这个对象还没上传", dst.name))
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        if (hint) DownloadNetHint.bytes(n.toLong())
                                        val now = System.nanoTime()
                                        if (now - lastTick >= 200_000_000L) { progress(out.filePointer); lastTick = now }
                                    }
                                    val length = c.contentLengthLong
                                    if (c.contentEncoding == null && length >= 0 && out.filePointer - start != length)
                                        throw java.io.EOFException("模型分片提前结束")
                                }
                            } finally { c.disconnect() }
                            break
                        } catch (e: java.io.IOException) {
                            val interruptedTransfer = e is java.net.SocketException || e is java.net.SocketTimeoutException ||
                                e is java.io.EOFException || (e is java.net.ProtocolException && e.message.orEmpty().contains("end of stream", true))
                            if (retried || !interruptedTransfer || Thread.currentThread().isInterrupted) throw e
                            retried = true
                            if (hint) DownloadNetHint.retry(e)
                            out.setLength(start); out.seek(start)
                            progress(start)
                            L.w("模型下载分片重试：${dst.name} 已保留 ${start} 字节，${e.javaClass.simpleName}")
                        }
                    }
                }
            }
            if (tmp.length() == 0L || (size > 0 && tmp.length() != size))
                throw java.io.IOException(tr("{0} 下载不完整（文件长度不符），请重新下载", dst.name))
            if (expectedSha.isNotEmpty() && !sha256(tmp).equals(expectedSha, ignoreCase = true))
                throw java.io.IOException(tr("{0} 校验失败（sha256 不符）", dst.name))
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins -> val b = ByteArray(1 shl 16); while (true) { val n = ins.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
