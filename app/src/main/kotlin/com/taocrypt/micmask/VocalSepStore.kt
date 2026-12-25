package com.taocrypt.micmask

import android.content.Context
import android.net.Uri
import com.taocrypt.micmask.repo.DownloadNetHint
import com.taocrypt.micmask.repo.DownloadNetRules
import com.taocrypt.micmask.repo.ModelRepo
import com.taocrypt.micmask.repo.PartFetch
import com.taocrypt.micmask.repo.RepoFailures
import com.taocrypt.micmask.repo.VoicePreview
import micmask.core.VocalSep
import org.json.JSONObject
import java.io.File

/**
 * 人声分离模型 nvs-m-v1.pte 的存放、下载、导入（阶段 B11 / 人声分离 V1）。
 *
 * 模型由 NeriPlayer 作者 cwuom 发布，原作者文档写明「仅限非商业用途」，**不进 APK**。两个来源：
 *  - 从「设置 → 模型仓库」里启用的仓库下载：清单 = models.json 同目录下的 vocalsep/hashes.json（不改 models.json，旧版 App 不知道这个文件，
 *    不受影响）。照 [MeanVc2Store]：url 以 / 开头按仓库站点解析（CNB LFS 直链），有 parts 的按顺序拼接，整体校验 size + sha256
 *    （[ModelRepo.receive]：.part → 校验 → 改名）。App 内不写任何地址。
 *  - 本地导入：单个 .pte，或 zip（里面任意目录下的 nvs-m-v1.pte，通常是 nvs-m-v1/nvs-m-v1.pte，可带 NOTICE.txt）。
 * 两条路都按内置的大小和 SHA-256（[VocalSep.MODEL_SIZE] / [VocalSep.MODEL_SHA256]）校验，仓库清单写的值不一致也不认。
 *
 * 存放：filesDir/vocalsep/nvs-m-v1.pte，旁边放 APK 里带的不含权重的 ONNX 模板（assets/vocalsep/nvs-m-v1.onnx，GPL-3.0）。
 * ORT 按模板里的外部数据偏移直接读 .pte 的权重，所以两个文件必须在同一目录、都是真文件。
 * 校验通过时写 .ok.json（大小 + 修改时间），之后只比这两项，不每次重算 sha256。
 */
object VocalSepStore {
    fun dir(ctx: Context) = File(ctx.filesDir, "vocalsep")
    fun model(ctx: Context) = File(dir(ctx), VocalSep.MODEL_FILE)
    private fun okFile(ctx: Context) = File(dir(ctx), ".ok.json")

    /** 模型在、且和上次校验通过时的大小、修改时间一致 */
    fun ready(ctx: Context): Boolean {
        val f = model(ctx)
        if (!f.isFile || f.length() != VocalSep.MODEL_SIZE) return false
        val m = runCatching { JSONObject(okFile(ctx).readText()) }.getOrNull() ?: return false
        return m.optLong("size") == f.length() && m.optLong("mtime") == f.lastModified() && m.optString("sha256").equals(VocalSep.MODEL_SHA256, true)
    }

    private fun markOk(ctx: Context) {
        val f = model(ctx)
        okFile(ctx).writeText(JSONObject().put("size", f.length()).put("mtime", f.lastModified()).put("sha256", VocalSep.MODEL_SHA256).toString())
    }

    fun sizeBytes(ctx: Context): Long = dir(ctx).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun delete(ctx: Context) {
        dir(ctx).deleteRecursively()
        L.i("人声分离：已删除模型")
    }

    /**
     * 模板：从 assets 复制到模型旁边（大小不同才复制）。返回模板文件。
     * 模板是 GPL-3.0 的计算图（neri-vocal-separation 的 nvs/model.py 导出），不含训练权重。
     */
    fun template(ctx: Context): File {
        val dst = File(dir(ctx).apply { mkdirs() }, VocalSep.TEMPLATE_FILE)
        val bytes = ctx.assets.open("vocalsep/${VocalSep.TEMPLATE_FILE}").use { it.readBytes() }
        if (!dst.isFile || dst.length() != bytes.size.toLong() || !dst.readBytes().contentEquals(bytes)) {
            val tmp = File(dst.parentFile, dst.name + ".part"); tmp.writeBytes(bytes)
            dst.delete(); if (!tmp.renameTo(dst)) throw java.io.IOException(tr("改名失败：{0}", dst.name))
        }
        return dst
    }

    // ---------------------------------------------------------------- 下载

    /** models.json 的地址 → 同目录 vocalsep/hashes.json */
    fun hashesUrl(repoInput: String): String {
        val mu = ModelRepo.manifestUrl(ModelRepo.normalizeInput(repoInput))
        require(mu.isNotEmpty()) { tr("还没填模型仓库地址") }
        return mu.substringBeforeLast('/') + "/vocalsep/hashes.json"
    }

    private fun get(url: String): String {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000; c.setRequestProperty("User-Agent", "MicMask")
        try {
            if (c.responseCode == 404) throw java.io.IOException(tr("仓库里还没有人声分离模型"))
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}：$url")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally { c.disconnect() }
    }

    /** 清单里 path = nvs-m-v1.pte 的那一项（或 role = vocalsep）；大小、sha256 必须和内置值一致 */
    internal fun pick(root: JSONObject): JSONObject {
        val files = root.optJSONArray("files") ?: throw java.io.IOException(tr("仓库里还没有人声分离模型"))
        val items = (0 until files.length()).map { files.getJSONObject(it) }
        val it = items.firstOrNull { it.optString("path") == VocalSep.MODEL_FILE } ?: items.firstOrNull { it.optString("role") == "vocalsep" }
            ?: throw java.io.IOException(tr("仓库里还没有人声分离模型"))
        if (VocalSep.checkModel(it.optLong("size"), it.optString("sha256")) != null)
            throw java.io.IOException(tr("仓库里的人声分离模型和本版本要求的不一致（大小或 SHA-256 不同），不下载"))
        return it
    }

    /** 分段下载的临时目录（按段续传，完成后删掉） */
    private fun dlDir(ctx: Context) = File(dir(ctx), "dl")

    /** 支持 Range 的分段读取（跟随重定向，每一跳都带 Range），给 [PartFetch] 用 */
    private val http = PartFetch.Http { url, from ->
        var u = java.net.URL(url)
        repeat(6) {
            val c = (u.openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", "MicMask")
                if (from > 0) setRequestProperty("Range", "bytes=$from-")
            }
            val code = try { c.responseCode } catch (e: java.io.IOException) { c.disconnect(); throw e }
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: run { c.disconnect(); throw java.io.IOException(tr("重定向无地址")) }
                c.disconnect(); u = java.net.URL(u, loc); return@repeat
            }
            if (code != 200 && code != 206) { c.disconnect(); throw java.io.IOException("HTTP $code：${u.host}") }
            val len = if (c.contentEncoding == null) c.contentLengthLong else -1L
            return@Http PartFetch.Resp(code, c.inputStream.buffered(1 shl 16), len) { c.disconnect() }
        }
        throw java.io.IOException(tr("重定向次数过多"))
    }

    /**
     * 从已启用的仓库 [repos] 依次试，第一个成功的为准；[progress] 0..1，在里面抛异常即中止。
     * 阶段 B13（真机 ph-1610）：分段下载、每段最多重试 3 次（退避 1 / 3 / 8 s）、断点续传、校验过的段不重下（[PartFetch]）；
     * 一个仓库失败（读不到 hashes.json、仓库里没有、下载重试用完）就换下一个启用的仓库；全部失败时只要有一个是网络问题就按网络问题报（[RepoFailures]）。
     */
    fun download(ctx: Context, repos: List<String>, progress: (Float) -> Unit) {
        if (ready(ctx)) { progress(1f); return }
        if (repos.isEmpty()) throw java.io.IOException(tr("没有启用的模型仓库"))
        val errs = ArrayList<Pair<String, Throwable>>()
        val fetch = PartFetch(http, log = { L.i(it) }, onBytes = { n -> DownloadNetHint.bytes(n) })
        for ((ri, repo) in repos.withIndex()) {
            val r = runCatching {
                val hu = hashesUrl(repo)
                // 清单也按网络问题重试（最多 3 次，退避同分段）；「仓库里没有」（404）不重试
                var txt: String? = null; var k = 0
                while (txt == null) {
                    try { txt = get(hu) } catch (e: java.io.IOException) {
                        if (!PartFetch.retryable(e) || k >= PartFetch.RETRIES) throw e
                        k++; L.i("人声分离：读清单第 $k/${PartFetch.RETRIES} 次重试（${e.javaClass.simpleName}：${e.message}）")
                        Thread.sleep(PartFetch.BACKOFF_MS[k - 1])
                    }
                }
                val it = pick(JSONObject(txt))
                val parts = it.optJSONArray("parts")?.let { a -> List(a.length()) { i -> VoicePreview.resolve(hu, a.getString(i)) } }
                    ?: listOf(VoicePreview.resolve(hu, it.getString("url")))
                val dst = model(ctx).also { f -> f.parentFile?.mkdirs() }
                L.i("人声分离：下载 ${VocalSep.MODEL_FILE} ${VocalSep.MODEL_SIZE shr 20}MB（${parts.size} 段，${hu.substringAfter("://").substringBefore('/')}，第 ${ri + 1}/${repos.size} 个仓库）")
                okFile(ctx).delete()
                fetch.fetch("人声分离", parts, dlDir(ctx), dst, VocalSep.MODEL_SIZE, VocalSep.MODEL_SHA256) { b -> progress((b.toFloat() / VocalSep.MODEL_SIZE).coerceAtMost(1f)) }
                // 拼接后已整体校验 size + sha256；再按内置值核一次大小（防清单被改）
                if (dst.length() != VocalSep.MODEL_SIZE) { dst.delete(); throw java.io.IOException(tr("{0} 下载不完整（文件长度不符），请重新下载", dst.name)) }
                markOk(ctx)
                L.i("人声分离：模型下载完成并校验通过（$hu）")
            }
            if (r.isSuccess) { progress(1f); return }
            val e = r.exceptionOrNull()!!
            if (e is java.util.concurrent.CancellationException || e is InterruptedException) throw e
            val why = e.message ?: e.javaClass.simpleName
            val net = DownloadNetRules.isNetwork(e)
            L.w("人声分离：仓库 $repo 下载失败（${if (net) "网络问题" else "非网络"}，${e.javaClass.simpleName}）：$why" +
                if (ri + 1 < repos.size) "，换下一个启用的仓库" else "")
            errs += repo.substringAfter("://").take(40) to e
        }
        throw RepoFailures.combine(errs)
    }

    // ---------------------------------------------------------------- 导入

    /**
     * 导入一个文件：.pte 直接校验；zip 找里面名为 nvs-m-v1.pte 的条目（任意目录）。流式写到 .part 同时算 sha256，
     * 和内置值一致才改名。返回 null = 成功，否则给用户看的原因。
     */
    fun import(ctx: Context, uri: Uri, name: String): String? {
        val d = dir(ctx).apply { mkdirs() }
        val tmp = File(d, VocalSep.MODEL_FILE + ".part"); tmp.delete()
        val lower = name.lowercase()
        val isZip = lower.endsWith(".zip") || ctx.contentResolver.openInputStream(uri)?.use { s ->
            val b = ByteArray(4); s.read(b) == 4 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() && b[2] == 3.toByte() && b[3] == 4.toByte()
        } == true
        val (n, sha) = try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                if (isZip) {
                    val z = java.util.zip.ZipInputStream(input.buffered(1 shl 16))
                    var e = z.nextEntry
                    while (e != null && !(e.name.substringAfterLast('/') == VocalSep.MODEL_FILE && !e.isDirectory)) e = z.nextEntry
                    if (e == null) return tr("压缩包里没有 {0}", VocalSep.MODEL_FILE)
                    tmp.outputStream().buffered(1 shl 20).use { o -> Mv2Import.copyHash(z, o) }
                } else tmp.outputStream().buffered(1 shl 20).use { o -> Mv2Import.copyHash(input, o) }
            } ?: return tr("无法读取所选文件")
        } catch (t: Throwable) { tmp.delete(); L.e("人声分离：导入读取失败", t); return tr("导入失败：{0}", t.message ?: t.javaClass.simpleName) }
        when (VocalSep.checkModel(n, sha)) {
            "size" -> { tmp.delete(); L.w("人声分离：导入 $name 大小不符（$n 字节）")
                return tr("{0} 大小不对（{1} 字节，应为 {2} 字节），不是 nvs-m-v1 模型或已损坏", name, n, VocalSep.MODEL_SIZE) }
            "sha" -> { tmp.delete(); L.w("人声分离：导入 $name sha256 不符（${sha.take(12)}…）")
                return tr("{0} 内容校验不符（SHA-256 不同），不是原版 nvs-m-v1 模型或已损坏", name) }
        }
        val dst = model(ctx)
        okFile(ctx).delete(); dst.delete()
        if (!tmp.renameTo(dst)) { tmp.delete(); return tr("改名失败：{0}", dst.name) }
        markOk(ctx)
        L.i("人声分离：导入 $name 校验通过（${n shr 20} MB${if (isZip) "，来自 zip" else ""}）")
        return null
    }
}
