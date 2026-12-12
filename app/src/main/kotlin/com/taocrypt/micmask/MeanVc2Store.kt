package com.taocrypt.micmask

import android.content.Context
import com.taocrypt.micmask.repo.ModelRepo
import com.taocrypt.micmask.repo.VoicePreview
import org.json.JSONObject
import java.io.File

/**
 * MeanVC2 int8 流式套装的下载与存放（feat/meanvc2，P0 测速）。
 *
 * 与其他模型一样只走「设置 → 模型仓库」里用户启用的仓库，App 内不写任何地址：
 * 清单 = 仓库 models.json 同目录下的 meanvc2/hashes.json（不改 models.json）。
 * url 以 / 开头按仓库站点解析（CNB LFS 直链），其余相对 hashes.json；有 parts 的按顺序拼接后整体校验 size + sha256
 * （复用 ModelRepo.receive：.part → 校验 → 改名）。多个仓库按顺序试，第一个成功的为准。
 * 存 filesDir/meanvc2/，文件名同仓库 path（stream_int8 套装 5 个文件，约 74 MB）。
 */
object MeanVc2Store {
    private const val SET = "stream_int8"

    fun dir(ctx: Context) = File(ctx.filesDir, "meanvc2")

    private fun meta(ctx: Context) = File(dir(ctx), ".ok.json")

    /** 5 个文件都在且与上次校验通过时记录的大小一致 */
    fun ready(ctx: Context): Boolean {
        val m = runCatching { JSONObject(meta(ctx).readText()) }.getOrNull() ?: return false
        return MeanVc2Stream.FILES.values.all { f -> File(dir(ctx), f).let { it.isFile && it.length() == m.optLong(f, -1) } }
    }

    fun sizeMb(ctx: Context): Long = (dir(ctx).walkTopDown().filter { it.isFile }.sumOf { it.length() }) shr 20

    fun delete(ctx: Context) { dir(ctx).deleteRecursively() }

    /** models.json 的地址 → 同目录 meanvc2/hashes.json */
    fun hashesUrl(repoInput: String): String {
        val mu = ModelRepo.manifestUrl(ModelRepo.normalizeInput(repoInput))
        require(mu.isNotEmpty()) { tr("还没填模型仓库地址") }
        return mu.substringBeforeLast('/') + "/meanvc2/hashes.json"
    }

    private fun get(url: String): String {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000; c.setRequestProperty("User-Agent", "MicMask")
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}：$url")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally { c.disconnect() }
    }

    /** 从已启用的仓库 [repos] 下载套装；[progress] 0..1。拿不到抛异常，消息给用户看 */
    fun download(ctx: Context, repos: List<String>, progress: (Float, String) -> Unit) {
        if (ready(ctx)) { progress(1f, ""); return }
        if (repos.isEmpty()) throw java.io.IOException(tr("没有启用的模型仓库"))
        val errs = ArrayList<String>()
        for (repo in repos) {
            val r = runCatching { downloadFrom(ctx, repo, progress) }
            if (r.isSuccess) return
            val why = r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "?"
            L.w("MeanVC2 模型：仓库 $repo 下载失败：$why")
            errs += repo.substringAfter("://").take(40) + "：" + why
        }
        throw java.io.IOException(errs.joinToString("；"))
    }

    private fun downloadFrom(ctx: Context, repo: String, progress: (Float, String) -> Unit) {
        val hu = hashesUrl(repo)
        val root = JSONObject(get(hu))
        val want = root.optJSONObject("sets")?.optJSONArray(SET)?.let { a -> List(a.length()) { a.getString(it) } }
            ?: throw java.io.IOException(tr("仓库里没有 MeanVC2 模型"))
        val files = root.getJSONArray("files")
        val byPath = (0 until files.length()).map { files.getJSONObject(it) }.associateBy { it.getString("path") }
        val items = want.map { p -> byPath[p] ?: throw java.io.IOException(tr("仓库清单缺 {0}", p)) }
        val total = items.sumOf { it.getLong("size") }.coerceAtLeast(1)
        var done = 0L
        val d = dir(ctx).apply { mkdirs() }
        val ok = JSONObject()
        for (it in items) {
            val path = it.getString("path"); val size = it.getLong("size"); val sha = it.getString("sha256")
            val dst = File(d, path)
            val parts = it.optJSONArray("parts")?.let { a -> List(a.length()) { i -> VoicePreview.resolve(hu, a.getString(i)) } }
                ?: listOf(VoicePreview.resolve(hu, it.getString("url")))
            if (!(dst.isFile && dst.length() == size && sha256(dst).equals(sha, true))) {
                L.i("MeanVC2 模型：下载 $path ${size shr 20}MB（${parts.size} 段，${hu.substringAfter("://").substringBefore('/')}）")
                val base = done
                ModelRepo.receive(parts, dst, size, sha) { b -> progress(((base + b).toFloat() / total).coerceAtMost(1f), path) }
            }
            done += size; ok.put(path, size)
            progress((done.toFloat() / total).coerceAtMost(1f), path)
        }
        meta(ctx).writeText(ok.toString())
        L.i("MeanVC2 模型：套装就绪 ${total shr 20}MB（$hu）")
    }

    private fun sha256(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
