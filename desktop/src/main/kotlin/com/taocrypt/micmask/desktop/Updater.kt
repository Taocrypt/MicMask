package com.taocrypt.micmask.desktop

import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 电脑版检查更新：读 GitHub Releases，只看 win-v 开头的标签（电脑版独立标签，Release 一律 make_latest=false，不影响安卓的 Latest）。
 * 资产：MicMask-<版本>-windows-x64.msi / .exe。比较规则同手机端 Updater（数字段 + alpha<beta<rc<正式）。
 * 镜像加速与手机端 app/.../update/Updater.kt 同一套逻辑：
 *  - 检查：GitHub API 直连 → 不通时读滚动发布 update-feed 里的 win-beta.json / win-stable.json（用户镜像 → 直连 → 候选镜像并发）
 *  - 下载：有用户镜像按顺序（最后直连）；「自动」模式下直连与候选镜像并发测速，直连够快（≥300 KB/s 或不慢于最快镜像）优先直连，失败换下一个
 *  - 候选镜像 = git.mxg.pub 镜像列表（成功则缓存）+ 内置镜像，最多 10 个；设置项 upd_mode（0 自动 / 1 始终直连）、upd_mirrors（每行一个）
 * 更新通道（设置项 upd_channel = beta / stable，没设过时按当前版本：装的是 alpha/beta/rc/dev 就是测试版，否则正式版）：
 *  - 正式版只看 prerelease=false 的 win-v Release（通道清单 win-stable.json）；测试版看全部（win-beta.json）
 * 启动时 / 定时自动检查与弹窗见 AutoUpdate.kt；「跳过此版本」记在 upd_skip，只影响自动检查。
 */
object Updater {
    const val API = "https://api.github.com/repos/Taocrypt/MicMask/releases?per_page=30"
    const val TAG_PREFIX = "win-v"
    const val RELEASES = "https://github.com/Taocrypt/MicMask/releases"
    /** 滚动发布 update-feed（与手机端共用这个 Release）里的电脑版通道清单 */
    const val FEED_TAG = "update-feed"
    fun feedJson(beta: Boolean) = "$RELEASES/download/$FEED_TAG/${if (beta) "win-beta" else "win-stable"}.json"
    private const val MIRROR_LIST_API = "https://git.mxg.pub/api/github/list"
    val BUILTIN_MIRRORS = listOf("https://gh-proxy.com", "https://fastgit.cc", "https://ghfile.geekertao.top", "https://tvv.tw", "https://git.yylx.win")

    // ------------------------------------------------------------ 通道 / 跳过
    /** 没选过通道时的默认值：当前装的是测试版（alpha/beta/rc/dev）→ 测试版，否则正式版（与以前按版本号自动判定一致） */
    fun defaultBeta(v: String = BuildInfo.VERSION) = isPre(v)
    /** 更新通道：true 测试版（看全部 win-v）/ false 正式版（只看 prerelease=false） */
    var beta: Boolean
        get() = when (Settings.get("upd_channel")) { "beta" -> true; "stable" -> false; else -> defaultBeta() }
        set(v) = Settings.set("upd_channel", if (v) "beta" else "stable")
    /** 自动检查时是否提示这个版本：没跳过过，或比「跳过此版本」记下的更新（纯函数，自测覆盖） */
    fun shouldPrompt(v: String, skipped: String) = skipped.isBlank() || isNewer(v, skipped)

    // ------------------------------------------------------------ 镜像设置（与手机端同名）
    var mode: Int get() = Settings.getInt("upd_mode", 0); set(v) = Settings.setInt("upd_mode", v)   // 0 自动 1 始终直连
    var userMirrors: List<String>
        get() = Settings.get("upd_mirrors").split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = Settings.set("upd_mirrors", v.joinToString("\n"))

    /** 用户输入的镜像 → https://host[/path]，不合法返回 null */
    fun normalizeMirror(input: String): String? {
        var s = input.trim()
        if (s.isEmpty() || s.contains(' ')) return null
        if (!s.contains("://")) s = "https://$s"
        val u = runCatching { java.net.URI(s) }.getOrNull() ?: return null
        if (u.scheme != "http" && u.scheme != "https") return null
        val host = u.host ?: return null
        if (!host.contains('.') && host != "localhost") return null
        if (u.rawQuery != null || u.rawFragment != null) return null
        return s.trimEnd('/')
    }
    fun mirrorUrl(base: String?, gh: String) = if (base == null) gh else base.trimEnd('/') + "/" + gh
    fun nameOf(base: String?) = if (base == null) tr("GitHub 直连") else (runCatching { java.net.URI(base).host }.getOrNull() ?: base)

    private class HttpFail(val code: Int, msg: String) : Exception(msg)
    private fun getText(url: String, timeout: Int, accept: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
        if (accept != null) c.setRequestProperty("Accept", accept)
        try {
            val code = c.responseCode
            if (code != 200) throw HttpFail(code, "HTTP $code")
            if (c.contentType?.startsWith("text/html") == true) throw HttpFail(0, tr("返回网页而不是数据"))
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    private val pool = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "mm-upd").apply { isDaemon = true } }
    /** 并发跑，返回第一个成功的结果；全失败返回 null */
    private fun <T : Any> firstOf(blocks: List<() -> T>, timeoutMs: Long = 15000): T? =
        if (blocks.isEmpty()) null else runCatching { pool.invokeAny(blocks.map { b -> java.util.concurrent.Callable { b() } }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()

    /**
     * 12-24（赞赏墙快照）：读 GitHub 上的文本文件（raw.githubusercontent.com），取最新的一份。与检查更新同一套镜像：
     * 用户镜像与直连依次试，直连合格就直接用（用户镜像合格的也直接在其中取）；都不行且是自动模式时并发问候选镜像，
     * 最多等 [waitMs]，在合格（[valid]）的结果里按生成时间取最新（镜像可能给缓存的旧文件，见 [SponsorSnap.newest]）。全失败返回 null。
     */
    fun fetchGhNewest(url: String, valid: (String) -> Boolean, waitMs: Long = 12000): String? {
        val mine = mutableListOf<String>()
        for (m in userMirrors + listOf<String?>(null)) {
            val t = runCatching { getText(mirrorUrl(m, url), 8000) }.getOrNull() ?: continue
            if (!runCatching { valid(t) }.getOrDefault(false)) continue
            if (m == null) return t
            mine += t
        }
        if (mine.isNotEmpty() || mode == 1) return SponsorSnap.newest(mine, valid)
        val futures = mirrorCandidates().map { m -> pool.submit(java.util.concurrent.Callable { runCatching { getText(mirrorUrl(m, url), 10000) }.getOrNull() }) }
        val deadline = System.currentTimeMillis() + waitMs
        val got = futures.map { f -> runCatching { f.get((deadline - System.currentTimeMillis()).coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() }
        futures.forEach { it.cancel(true) }
        return SponsorSnap.newest(got, valid)
    }

    /** 候选镜像：git.mxg.pub 列表（成功缓存到 upd_mirror_cache）+ 内置，最多 10 个 */
    fun mirrorCandidates(): List<String> {
        val fetched = runCatching {
            val j = org.json.JSONObject(getText(MIRROR_LIST_API, 6000))
            val data = j.optJSONArray("data") ?: JSONArray()
            (0 until data.length()).map { data.getJSONObject(it) }
                .filter { it.optString("status") == "success" }
                .mapNotNull { o -> normalizeMirror(o.optString("url"))?.takeIf { it.startsWith("https://") }?.let { it to o.optDouble("latency", 1e9) } }
                .distinctBy { it.first }.sortedBy { it.second }.map { it.first }
        }.getOrDefault(emptyList())
        if (fetched.isNotEmpty()) Settings.set("upd_mirror_cache", fetched.joinToString("\n"))
        val cached = Settings.get("upd_mirror_cache").lines().filter { it.isNotBlank() }
        return ((fetched.ifEmpty { cached }) + BUILTIN_MIRRORS).distinct().take(10)
    }

    /** 解析通道清单（与手机端 update.json 同格式：tag / version / notes / assets[name,url,size]） */
    fun fromFeed(text: String): Release {
        val j = org.json.JSONObject(text)
        val tag = j.optString("tag").ifEmpty { j.optString("version").takeIf { it.isNotEmpty() }?.let { TAG_PREFIX + it } ?: "" }
        if (!tag.startsWith(TAG_PREFIX)) throw IllegalStateException(tr("清单为空"))
        val a = j.optJSONArray("assets") ?: JSONArray()
        val v = tag.removePrefix(TAG_PREFIX)
        return Release(tag, v, isPre(v), j.optString("notes"), "$RELEASES/tag/$tag",
            (0 until a.length()).map { a.getJSONObject(it) }.map { Asset(it.optString("name"), it.optString("url"), it.optLong("size")) })
    }

    /**
     * GitHub API 不通时：读通道清单。用户镜像与直连按顺序，再（自动模式）并发试候选镜像。
     * 直连返回 404 = 这个通道还没有清单（例如电脑版还没发过正式版，win-stable.json 不存在）→ 返回 null（没有新版本），不当成失败
     */
    private fun fetchFeed(beta: Boolean): Release? = fetchFeedFull(beta).rel

    // ------------------------------------------------------------ 12-17 强制更新：通道清单里的「最低可用版本」
    /**
     * 通道清单解析结果：rel = 清单里的版本（清单为空 null）；minVersion = 最低可用版本（没写 = 空 = 不强制）。
     * 字段名与手机端 update.json 一致用 `min_supported_version`（feed.py 一直写着 null），也认 `minVersion`；值可带 v / win-v 前缀。
     */
    data class Feed(val rel: Release?, val minVersion: String)

    /** 纯函数（自测覆盖）：解析通道清单（含最低可用版本）；不是 JSON 抛异常 */
    fun parseFeed(text: String): Feed {
        val j = org.json.JSONObject(text)
        val min = listOf("min_supported_version", "minVersion").map { j.optString(it).trim() }.firstOrNull { it.isNotEmpty() && it != "null" } ?: ""
        return Feed(runCatching { fromFeed(text) }.getOrNull(), normMin(min))
    }

    private fun normMin(v: String) = v.trim().removePrefix(TAG_PREFIX).removePrefix("v").removePrefix("V").trim()

    /** 发布说明里的「最低支持版本: x」行（与手机端 / feed.py 同一写法；纯函数）；没有返回空 */
    private val minRe = Regex("""(?m)^[ \t]*(?:<!--[ \t]*)?(?:[-*][ \t]*)?(?:最低支持版本|最低可用版本|min-version|min_supported_version|minVersion)[ \t]*[:：][ \t]*(?:win-v|[vV])?([0-9][0-9A-Za-z.\-]*)""")
    fun minFromNotes(notes: String): String = minRe.find(notes)?.groupValues?.get(1)?.trimEnd('.', '-') ?: ""

    /** 纯函数（自测覆盖）：当前版本 [current] 低于最低可用版本 [min] 时必须更新（比较规则同 [isNewer]；[min] 空 = 不强制；等于不强制） */
    fun mustUpdate(current: String, min: String): Boolean = min.isNotBlank() && isNewer(min, current)

    /** 两个最低版本取较高的（空的忽略；纯函数） */
    fun maxMin(a: String, b: String): String = when { a.isBlank() -> b; b.isBlank() -> a; isNewer(b, a) -> b; else -> a }

    /**
     * 拉通道清单（含最低可用版本）：用户镜像与直连按顺序，再（自动模式）并发试候选镜像；直连 404 = 该通道还没有清单 → Feed(null, "")。
     * 都连不上抛异常（调用方：强制更新检查拉不到就不拦）。
     */
    fun fetchFeedFull(beta: Boolean): Feed {
        val u = feedJson(beta); var last: Exception = IllegalStateException(tr("网络不通"))
        for (m in userMirrors + listOf<String?>(null)) {
            try { return parseFeed(getText(mirrorUrl(m, u), 6000)) } catch (e: Exception) {
                last = e
                if (m == null && e is HttpFail && e.code == 404) { DeskLog.i("更新", "通道清单 ${u.substringAfterLast('/')} 不存在（该通道还没有发布）"); return Feed(null, "") }
            }
        }
        if (mode == 1) throw last
        return firstOf(mirrorCandidates().map { m -> { parseFeed(getText(mirrorUrl(m, u), 8000)) } })
            ?: throw IllegalStateException(tr("GitHub 和镜像都连不上"))
    }

    data class Asset(val name: String, val url: String, val size: Long)
    data class Release(val tag: String, val version: String, val pre: Boolean, val notes: String, val page: String, val assets: List<Asset>) {
        fun installer(): Asset? = assets.firstOrNull { it.name.endsWith(".msi") } ?: assets.firstOrNull { it.name.endsWith(".exe") }
        fun sums(): Asset? = assets.firstOrNull { it.name.equals("SHA256SUMS.txt", true) }
    }

    fun isPre(v: String) = Regex("(?i)(alpha|beta|rc|dev)").containsMatchIn(v)

    /**
     * 比较键：核心版本三段 + 阶段 + 序号。阶段：alpha 1 < beta 2 < rc 3 < **dev 4** < 正式 5（其它未知标签 0）。
     * 12-17 fb405（用户 dev.68 / dev.69 日志反复「自动检查（测试版 通道）：发现 win-v0.1.0-alpha.8」并弹框）：以前 dev 排 0，
     * 0.1.0-dev.69 被当成比 0.1.0-alpha.8 还旧。dev 是分支上的测试构建，总是基于已发布的同核心预发布之后的代码，
     * 所以改为：dev 比同一核心版本的所有 alpha / beta / rc 都新、比同核心正式版旧；dev 之间按序号比；核心版本更高的任何版本都更新。
     * 强制更新 [mustUpdate] 同一规则：min=0.1.0-alpha.x / rc.x 时 dev 不强制，min=0.1.0（正式）或更高核心时强制。
     */
    private fun verKey(v: String): List<Int> {
        val core = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }.let { it + List((3 - it.size).coerceAtLeast(0)) { 0 } }
        val pre = v.substringAfter('-', "").lowercase()
        val rank = when { pre.isEmpty() -> 5; pre.startsWith("dev") -> 4; pre.startsWith("rc") -> 3; pre.startsWith("beta") -> 2; pre.startsWith("alpha") -> 1; else -> 0 }
        val n = Regex("\\d+").find(pre)?.value?.toIntOrNull() ?: 0
        return core.take(3) + rank + n
    }

    fun isNewer(remote: String, local: String): Boolean {
        val a = verKey(remote); val b = verKey(local)
        for (i in a.indices) if (a[i] != b[i]) return a[i] > b[i]
        return false
    }

    /** 返回比当前新的最新 Release；没有返回 null；GitHub 与镜像都失败抛异常。includePre 默认按设置里的更新通道 */
    fun check(current: String = BuildInfo.VERSION, includePre: Boolean = beta): Release? {
        val best = try { checkApi(includePre) } catch (e: Exception) {
            DeskLog.i("更新", "GitHub API 不通（${e.message}），改走通道清单（${if (includePre) "测试版" else "正式版"}）")
            fetchFeed(includePre)
        }
        return best?.takeIf { isNewer(it.version, current) && (includePre || !it.pre) }
    }

    private fun checkApi(includePre: Boolean): Release? {
        val arr = JSONArray(getText(API, 10000, "application/vnd.github+json"))
        val rels = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { !it.optBoolean("draft") && it.optString("tag_name").startsWith(TAG_PREFIX) }
            .map { j ->
                val a = j.optJSONArray("assets") ?: JSONArray()
                Release(j.optString("tag_name"), j.optString("tag_name").removePrefix(TAG_PREFIX), j.optBoolean("prerelease"), j.optString("body"), j.optString("html_url"),
                    (0 until a.length()).map { a.getJSONObject(it) }.map { Asset(it.optString("name"), it.optString("browser_download_url"), it.optLong("size")) })
            }
        return pickBest(rels, includePre)
    }

    /** 纯函数（自测覆盖）：正式版通道只取 pre=false（GitHub prerelease 标记），测试版通道取全部，返回版本最高的 */
    fun pickBest(rels: List<Release>, includePre: Boolean): Release? = rels.filter { includePre || !it.pre }
        .maxWithOrNull { x, y -> if (isNewer(x.version, y.version)) 1 else if (isNewer(y.version, x.version)) -1 else 0 }

    /** 弹窗里的更新说明：去掉 Markdown 标题 / 粗体记号，超过 [max] 字截断（全文在发布页） */
    fun notesForDialog(notes: String, max: Int = 4000): String {
        val t = notes.replace("\r", "").lines().filter { l -> minFromNotes(l).isEmpty() }.joinToString("\n") { l -> l.replace(Regex("^#{1,6}\\s+"), "").replace("**", "") }.trim()
        return when { t.isEmpty() -> tr("（这个版本没有写更新说明）"); t.length > max -> t.take(max).trimEnd() + "\n…" + tr("（内容较长，完整说明见发布页）"); else -> t }
    }

    // ------------------------------------------------------------ 测速
    data class Speed(val base: String?, val ok: Boolean, val bps: Double)

    fun probe(base: String?, gh: String, limit: Int = 64 * 1024, timeoutMs: Int = 5000): Speed {
        val t0 = System.nanoTime(); var got = 0
        return try {
            val c = URL(mirrorUrl(base, gh)).openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
            c.setRequestProperty("Range", "bytes=0-${limit - 1}")
            val code = c.responseCode
            if ((code != 200 && code != 206) || c.contentType?.startsWith("text/html") == true) return Speed(base, false, 0.0)
            c.inputStream.use { ins ->
                val buf = ByteArray(16384)
                while (got < limit) {
                    if ((System.nanoTime() - t0) / 1e6 > timeoutMs) break
                    val n = ins.read(buf); if (n < 0) break; got += n
                }
            }
            c.disconnect()
            val sec = (System.nanoTime() - t0) / 1e9
            Speed(base, got >= limit || (code == 206 && got > 0), got / sec.coerceAtLeast(1e-3))
        } catch (_: Exception) { Speed(base, false, 0.0) }
    }

    private fun probeAll(bases: List<String?>, f: (String?) -> Speed): List<Speed> =
        pool.invokeAll(bases.map { b -> java.util.concurrent.Callable { f(b) } }, 20, java.util.concurrent.TimeUnit.SECONDS)
            .mapIndexed { i, fu -> runCatching { fu.get() }.getOrDefault(Speed(bases[i], false, 0.0)) }

    /** 设置页「测速」：直连 + 用户镜像 + 候选镜像，各取 16 KB */
    fun speedTestAll(gh: String = feedJson(true)): List<Speed> = probeAll((listOf<String?>(null) + userMirrors + mirrorCandidates()).distinct()) { probe(it, gh, 16 * 1024) }

    /** 下载顺序（与手机端 plan() 一致） */
    fun plan(gh: String): List<String?> {
        val users = userMirrors
        if (users.isNotEmpty()) return users + listOf(null)
        if (mode == 1) return listOf(null)
        val res = probeAll(listOf<String?>(null) + mirrorCandidates()) { probe(it, gh) }
        DeskLog.i("更新", "测速 " + res.joinToString { "${nameOf(it.base)}=${if (it.ok) "%.0fKB/s".format(it.bps / 1024) else "×"}" })
        return order(res)
    }

    /** 纯函数（自测覆盖）：res[0] 是直连。直连够快（≥300 KB/s 或不慢于最快镜像）放最前，否则可用镜像按速度在前 */
    fun order(res: List<Speed>): List<String?> {
        val direct = res.first()
        val good = res.drop(1).filter { it.ok }.sortedByDescending { it.bps }
        val bad = res.drop(1).filter { !it.ok }
        return if (direct.ok && (good.isEmpty() || direct.bps >= 300 * 1024 || direct.bps >= good.first().bps))
            listOf<String?>(null) + good.map { it.base } + bad.map { it.base }
        else good.map { it.base } + listOf(null) + bad.map { it.base }
    }

    // ------------------------------------------------------------ 下载并安装（应用内更新）
    // 流程：下载安装包到 %TEMP%\MicMask-update\ → 校验大小与 SHA256SUMS.txt → 用 msiexec 启动「带界面」的安装（不加 /quiet，
    // 用户能看到安装向导与 UAC，出错有提示）并写详细日志到日志文件夹 → 确认安装程序已在运行后退出自身（释放安装目录里的文件）。
    // 任何一步失败都写日志并在关于页显示原因，不退出。

    /** 下载目录（%TEMP%\MicMask-update） */
    val downloadDir: File get() = File(System.getProperty("java.io.tmpdir"), "MicMask-update").apply { mkdirs() }

    private fun open(url: String): HttpURLConnection {
        var u = url
        repeat(6) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000; c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
            val code = c.responseCode
            if (code in 300..399) { u = URL(URL(u), c.getHeaderField("Location")).toString(); c.disconnect(); return@repeat }
            if (code != 200) throw IllegalStateException(tr("下载返回 HTTP {0}", code))
            return c
        }
        throw IllegalStateException(tr("重定向次数过多"))
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 下载安装包并校验，返回本地文件；onProgress(已下载, 总大小, 来源名)。按 [plan] 逐个来源尝试，失败换下一个 */
    fun download(rel: Release, onProgress: (Long, Long, String) -> Unit = { _, _, _ -> }): File {
        val a = rel.installer() ?: throw IllegalStateException(tr("这个版本没有 Windows 安装包"))
        onProgress(0, a.size, tr("测速中…"))
        var err: Throwable = IllegalStateException(tr("下载失败"))
        for (b in plan(a.url)) {
            val name = nameOf(b)
            try { return downloadFrom(rel, a, b) { got, total -> onProgress(got, total, name) } }
            catch (t: Throwable) { err = t; DeskLog.w("更新", "从 $name 下载失败：${t.message}，换下一个") }
        }
        throw IllegalStateException(err.message ?: tr("下载失败"), err)
    }

    private fun downloadFrom(rel: Release, a: Asset, base: String?, onProgress: (Long, Long) -> Unit): File {
        val dst = File(downloadDir, a.name)
        val part = File(downloadDir, a.name + ".part")
        DeskLog.i("更新", "下载 ${a.name}（${a.size} 字节）← ${nameOf(base)} ${a.url}")
        val c = open(mirrorUrl(base, a.url))
        if (c.contentType?.startsWith("text/html") == true) { c.disconnect(); throw IllegalStateException(tr("返回了网页，不是安装包")) }
        val total = c.contentLengthLong.takeIf { it > 0 } ?: a.size
        if (a.size > 0 && total != a.size) { c.disconnect(); throw IllegalStateException(tr("大小不对：{0} / {1} 字节", total, a.size)) }
        var got = 0L
        c.inputStream.use { i -> part.outputStream().use { o ->
            val b = ByteArray(1 shl 16); var last = 0L
            while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); got += n
                val now = System.currentTimeMillis(); if (now - last > 200) { last = now; onProgress(got, total) } }
        } }
        onProgress(got, total)
        if (a.size > 0 && got != a.size) { part.delete(); throw IllegalStateException(tr("下载不完整：{0} / {1} 字节", got, a.size)) }
        // SHA256SUMS：同一来源取，不通再直连（镜像只是加速，校验值必须来自同一 Release）
        val want = rel.sums()?.let { s -> (listOf(base, null).distinct()).firstNotNullOfOrNull { sb -> runCatching {
            open(mirrorUrl(sb, s.url)).inputStream.bufferedReader().readLines().map { it.trim().split(Regex("\\s+")) }
                .firstOrNull { it.size >= 2 && it.last().removePrefix("*") == a.name }?.first()?.lowercase()
        }.onFailure { DeskLog.w("更新", "取 SHA256SUMS 失败（${nameOf(sb)}）：${it.message}") }.getOrNull() } }
        val have = sha256(part)
        if (want != null && want != have) { part.delete(); throw IllegalStateException(tr("校验失败（SHA-256 不符），已删除下载文件")) }
        dst.delete()
        if (!part.renameTo(dst)) { part.copyTo(dst, true); part.delete() }
        DeskLog.i("更新", "下载完成 ${dst.path}，SHA-256 $have${if (want == null) "（没有 SHA256SUMS，未比对）" else "，与 Release 一致"}")
        return dst
    }

    /**
     * 启动安装程序（带界面）。MSI：msiexec /i 安装包 /l*v 日志；EXE（jpackage 外壳，参数原样转给 msiexec）：安装包 /l*v 日志。
     * extra 只给自测用（如 /qn）；返回日志文件。等 1.5 秒：安装程序已自己退出且退出码非 0/3010 时视为失败抛异常。
     * Windows 上用 [WinProc] 原样拼命令行启动（属性参数要写成 INSTALLDIR="…"，ProcessBuilder 的整体加引号 msiexec 不认）。
     */
    fun launchInstaller(f: File, extra: List<String> = emptyList()): File {
        val log = File(DeskLog.dir, "install-${f.nameWithoutExtension}-${System.currentTimeMillis() / 1000}.log")
        // 记住用户自选的安装目录：新版 MSI 是「先卸旧版再装新版」（MajorUpgrade），jpackage 只把目录记在带版本号的注册表键下，
        // 不传 INSTALLDIR 会装回默认的 C:\Program Files\MicMask（CI 升级测试 G 实测）。这里把当前安装位置传给 msiexec（EXE 外壳也会转给它）。
        val dir = currentInstallDir()
        val keep = if (dir != null && extra.none { it.startsWith("INSTALLDIR=", true) }) listOf(installDirArg(dir)) else emptyList()
        if (dir != null) DeskLog.i("更新", "沿用当前安装目录：$dir")
        val head = if (f.name.endsWith(".msi", true))
            listOf(File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\msiexec.exe").path, "/i", f.absolutePath, "/l*v", log.absolutePath)
        else listOf(f.absolutePath, "/l*v", log.absolutePath)
        // 路径类参数按 Windows 规则加引号；属性参数（INSTALLDIR="…"）已按 msiexec 的写法拼好，原样放
        val line = (head.map { WinProc.quote(it) } + keep + extra.map { if (it.contains('=')) it else WinProc.quote(it) }).joinToString(" ")
        DeskLog.i("更新", "启动安装：$line")
        lastInstallerPid = 0
        val code: Int? = if (System.getProperty("os.name").startsWith("Windows")) {
            val p = WinProc.start(line)
            lastInstallerPid = p.pid
            p.waitFor(1500).also { p.close() }
        } else {
            val p = ProcessBuilder(head + keep + extra).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) p.exitValue() else null
        }
        if (code != null && code != 0 && code != 3010) {
            DeskLog.e("更新", "安装程序立即退出，退出码 $code（${msiError(code)}），日志 ${log.path}")
            throw IllegalStateException(tr("安装程序退出码 {0}（{1}），日志：{2}", code, msiErrorUi(code), log.path))
        }
        return log
    }

    /** msiexec 属性参数：值整体加引号（INSTALLDIR="C:\Program Files\MicMask"），去掉结尾反斜杠（否则 \" 会被当成转义的引号） */
    fun installDirArg(dir: String) = "INSTALLDIR=\"" + dir.trimEnd('\\', '/') + "\""

    /**
     * 当前已安装的 MicMask 目录：「应用和功能」里 DisplayName=MicMask 那一项的 InstallLocation（jpackage 写入 ARPINSTALLLOCATION）。
     * 不用本进程路径：自测/便携解包运行时那不是安装目录。找不到或不在 Windows 上返回 null（安装程序用默认目录）。
     */
    fun currentInstallDir(): String? = runCatching {
        if (!System.getProperty("os.name").startsWith("Windows")) return null
        val root = "HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall"
        val keys = reg(listOf("reg", "query", root, "/s", "/f", "MicMask", "/d", "/e")).lines().map { it.trim() }.filter { it.startsWith("HKEY_", true) }
        keys.firstNotNullOfOrNull { k -> parseRegValue(reg(listOf("reg", "query", k, "/v", "InstallLocation")), "InstallLocation") }
            ?.takeIf { it.isNotBlank() && File(it, "MicMask.exe").isFile }
    }.onFailure { DeskLog.w("更新", "读取安装目录失败：${it.message}") }.getOrNull()

    private fun reg(cmd: List<String>): String {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(runCatching { java.nio.charset.Charset.forName(System.getProperty("native.encoding")) }.getOrDefault(Charsets.UTF_8))
        p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        return out
    }

    /** 从 reg query 输出取某个值（「    名称    REG_SZ    数据」），纯函数，自测覆盖 */
    fun parseRegValue(out: String, name: String): String? = out.lines().map { it.trim() }
        .firstOrNull { it.startsWith("$name ", true) || it.startsWith("$name\t", true) }
        ?.let { Regex("^\\S+\\s+REG_\\w+\\s+(.*)$").find(it)?.groupValues?.get(1)?.trim() }

    /** 最近一次 [launchInstaller] 启动的安装程序 PID（D1：更新后重新打开要等它结束） */
    @Volatile var lastInstallerPid = 0; private set

    /** msiexec 退出码说明（界面用，C8）；日志与自测用下面的 [msiError]（中文） */
    fun msiErrorUi(code: Int) = when (code) {
        0 -> tr("成功"); 1602 -> tr("用户取消"); 1603 -> tr("安装出错"); 1618 -> tr("另一个安装正在进行"); 1619 -> tr("安装包打不开")
        1638 -> tr("已安装同一产品的另一版本"); 3010 -> tr("成功，需要重启"); else -> tr("见日志")
    }

    fun msiError(code: Int) = when (code) {
        0 -> "成功"; 1602 -> "用户取消"; 1603 -> "安装出错"; 1618 -> "另一个安装正在进行"; 1619 -> "安装包打不开"
        1638 -> "已安装同一产品的另一版本"; 3010 -> "成功，需要重启"; else -> "见日志"
    }

    /** 关于页「下载并安装」：下载 → 启动带界面的安装 → 退出自身。失败抛异常（调用方显示 + 已写日志） */
    fun downloadAndInstall(rel: Release, onProgress: (Long, Long, String) -> Unit) {
        val f = try { download(rel, onProgress) } catch (t: Throwable) { DeskLog.e("更新", "下载失败：${t.message}"); throw t }
        launchInstaller(f)
        // D1（12-09）：安装结束后以当前用户身份自动重新打开（窗口开着就开窗口，在托盘就回托盘）
        if (lastInstallerPid > 0) Relaunch.afterInstaller(lastInstallerPid, window = Ui.windowShown)
        DeskLog.i("更新", "安装程序已启动，退出 MicMask 以便覆盖安装（${BuildInfo.VERSION} → ${rel.version}）")
        AppExit.quit()
    }
}
