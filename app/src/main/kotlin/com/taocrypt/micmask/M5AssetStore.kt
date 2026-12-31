package com.taocrypt.micmask

import android.content.Context
import micmask.core.M5Engine
import java.io.File

/**
 * M5-TTS-50M Lite 离线模型（实验）：App 内一键下载或「导入模型」导入发版 zip，不进仓库、不进 APK。
 *
 *  - 合成：watertang/M5-TTS-50M-ONNX-iOS-Lite，钉在 revision 0718f4d8（2026-12-14），Apache-2.0；Weight-Only INT8 版，
 *    上游 ASLP-lab/M5-TTS-50M-ONNX（Apache-2.0），codec 来自 Qwen3-TTS 12Hz（Apache-2.0，NOTICE 随模型下载）。
 *    7 个模型文件约 353 MiB + LICENSE / NOTICE。sha256 与仓库 checksums.json、HF 的 LFS oid 一致。
 *  - 建音色另需官方 codec_encoder.onnx（FP32，约 182 MiB，ASLP-lab/M5-TTS-50M-ONNX @6a009494）；Lite 没带编码器，
 *    两者 codec 相同（codec_identity.json 的 encoder_sha256 就是这个文件），所以官方编码器出的码直接能用。
 *  - 来源：先试「设置 → 模型仓库」里启用的仓库的 m5/hashes.json（同 meanvc2 / vocalsep 约定；有 parts 的按分片拼接），再试五个 HF 镜像（下载前测速排序（[com.taocrypt.micmask.repo.ModelRepo.rankMirrors]）），都校验大小 + sha256。
 *  - 目录：<外部私有目录>/m5（外部建不出用内部）；用户音色在 m5/voices/。
 */
object M5AssetStore {
    class Spec(val file: String, val size: Long, val sha256: String, val repo: String = REPO, val revision: String = REVISION)

    const val REPO = "watertang/M5-TTS-50M-ONNX-iOS-Lite"
    const val REVISION = "0718f4d85d0ea81d87400e8c31d091ecaaa67b2e"
    const val ENC_REPO = "ASLP-lab/M5-TTS-50M-ONNX"
    const val ENC_REVISION = "6a009494173b36257c1dc8611625956de08b27f3"
    /** 发版用的打包（「导入模型」可直接导入），见 tools/m5_pack.py */
    const val PACK = "micmask-m5-lite-model.zip"
    const val PACK_ENCODER = "micmask-m5-encoder-model.zip"

    val MODELS = listOf(
        Spec("manifest.json", 846L, "014aebefbea89a186ee43f775b6b17b7eb534bf721a0f89b890d99ddf33c9f0c"),
        Spec("codec_cached.json", 3_234L, "2098e7439145aec44b6ae334610c8e97ccc29521f153944eebcb84e4cb59ca2a"),
        Spec("tokenizer.bin", 5_484_755L, "e3edd1c94d1cbcfa2af2dfe2bec21a60279e6c6640cd6d7160ed1b2e40458c42"),
        Spec("text_embeddings.qint8.bin", 67_075_888L, "c243fc9390ca901423c11b77576da55374c99fbfd1b2b81c6900b3c59b342134"),
        Spec("backbone.onnx", 34_381_878L, "c512168dbb97708c45ece8c9c534a66f11f0aba2650df9b039d78b704f6e0ed8"),
        Spec("depth_frame.onnx", 75_661_653L, "113f5d3c8e18f9f0c85cc4cd85cfdffde96a1078a946469688fe9e68a880c071"),
        Spec("codec_decoder_cached.onnx", 187_174_915L, "3a3ddfc33d6b88bc4bcdc7c7fe131fea34aa095ffa66f88d7f8171108aafd28d"),
    )
    /** 许可与声明（随模型下载、随包分发；缺了不影响合成） */
    val LEGAL = listOf(
        Spec("LICENSE", 11_343L, "a44a6081c73ad75f0255bb2bb5cab74ef1829565a895a24e53a4f11290ab7655"),
        Spec("NOTICE", 918L, "36e7ac48bead62373b9463acb24d9d125e95fd6cbaa8196d7584ef389ea88083"),
    )
    val TOTAL_BYTES: Long get() = (MODELS + LEGAL).sumOf { it.size }

    /** 建音色另需：官方 FP32 编码器 */
    val CLONE = listOf(Spec(M5Engine.ENCODER, 190_632_314L, "ae0364957dd52df283e88baea8ea09d1f1f34b579cd53d2806b38290ebc03b57", ENC_REPO, ENC_REVISION))
    val CLONE_BYTES: Long get() = CLONE.sumOf { it.size }

    /** 「导入模型」认的文件名（都装到 [dir]） */
    val IMPORT_NAMES: Set<String> get() = (MODELS + LEGAL + CLONE).map { it.file }.toSet()
    /** 导入时按钉住的 sha256 校验（不依赖包里有没有 SHA256SUMS） */
    val PINNED_SHA: Map<String, String> get() = (MODELS + LEGAL + CLONE).associate { it.file to it.sha256 }
    /** 与 GSV 文件不会重名、zip 里平铺也能认出是 M5 的文件 */
    val UNIQUE_NAMES = setOf("tokenizer.bin", "text_embeddings.qint8.bin", "backbone.onnx", "depth_frame.onnx",
        "codec_decoder_cached.onnx", "codec_cached.json", M5Engine.ENCODER)

    val MIRRORS = listOf(
        "https://hf-mirror.com",
        "https://hf-mirror.net",
        "https://aifasthub.com",
        "https://hf-cdn.sufy.com",
        "https://huggingface.co",
    )
    fun url(base: String, s: Spec) = "$base/${s.repo}/resolve/${s.revision}/${s.file}"

    fun externalDir(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: File(ctx.filesDir, "ext"), "m5")
    fun internalDir(ctx: Context) = File(ctx.filesDir, "m5")

    /** 已有文件的目录优先；都没有就用外部（建不出用内部） */
    fun dir(ctx: Context): File =
        listOf(externalDir(ctx), internalDir(ctx)).firstOrNull { d -> MODELS.any { File(d, it.file).length() == it.size } }
            ?: Dirs.extOrInternal(externalDir(ctx), internalDir(ctx), "M5")

    private fun ok(d: File, s: Spec) = File(d, s.file).length() == s.size
    fun missing(ctx: Context): List<Spec> = dir(ctx).let { d -> MODELS.filter { !ok(d, it) } }
    fun ready(ctx: Context) = missing(ctx).isEmpty()
    fun cloneReady(ctx: Context) = dir(ctx).let { d -> CLONE.all { ok(d, it) } }
    fun encoderFile(ctx: Context) = File(dir(ctx), M5Engine.ENCODER)
    fun bytes(ctx: Context): Long = listOf(externalDir(ctx), internalDir(ctx)).sumOf { d ->
        (MODELS + LEGAL + CLONE).sumOf { File(d, it.file).takeIf { f -> f.isFile }?.length() ?: 0L } }

    /** models.json 的地址 → 同目录 m5/hashes.json（与 meanvc2 / vocalsep 同一约定，不改 models.json） */
    fun hashesUrl(repoInput: String): String {
        val mu = com.taocrypt.micmask.repo.ModelRepo.manifestUrl(com.taocrypt.micmask.repo.ModelRepo.normalizeInput(repoInput))
        require(mu.isNotEmpty()) { "no repo" }
        return mu.substringBeforeLast('/') + "/m5/hashes.json"
    }

    /** m5/hashes.json 里的一条（纯数据，[repoSources] 用）：url 可相对 hashes.json 所在目录，"/…" 按站点解析；parts 非空时按顺序拼接 */
    class RepoEntry(val path: String, val url: String, val sha256: String, val size: Long, val parts: List<String> = emptyList())

    /**
     * 一个仓库的 m5/hashes.json 条目 → 每个文件的来源列表（每个来源 = 要按顺序拼接的分片地址，没有 parts 就是单个 url）。
     * 只认文件名在 [want] 里、大小与 sha256 和钉值完全一致的条目；地址用 [com.taocrypt.micmask.repo.VoicePreview.resolve] 相对 [hashesUrl] 解析。
     */
    internal fun repoSources(hashesUrl: String, entries: List<RepoEntry>, want: Map<String, Spec>): Map<String, List<List<String>>> {
        val out = LinkedHashMap<String, MutableList<List<String>>>()
        for (f in entries) {
            val s = want[f.path.substringAfterLast('/')] ?: continue
            if (f.size != s.size || !f.sha256.equals(s.sha256, true)) continue   // 版本不符（调用方记日志）
            val raw = f.parts.filter { it.isNotEmpty() }.ifEmpty { listOf(f.url) }.filter { it.isNotEmpty() }
            if (raw.isEmpty()) continue
            val src = runCatching { raw.map { com.taocrypt.micmask.repo.VoicePreview.resolve(hashesUrl, it) } }.getOrNull() ?: continue
            val l = out.getOrPut(s.file) { ArrayList() }
            if (src !in l) l += src
        }
        return out
    }

    /** 合并多个仓库的来源（按仓库顺序，去重） */
    internal fun mergeSources(perRepo: List<Map<String, List<List<String>>>>): Map<String, List<List<String>>> {
        val out = LinkedHashMap<String, MutableList<List<String>>>()
        for (m in perRepo) for ((k, v) in m) { val l = out.getOrPut(k) { ArrayList() }; v.forEach { if (it !in l) l += it } }
        return out
    }

    /**
     * 已启用的模型仓库里 m5/hashes.json 给的来源（`{"files":[{"path":"backbone.onnx","url":"…","sha256":"…","size":…,"parts":["…"]}]}`）。
     * 有 parts 的按分片拼接（CNB 4 MiB 分片）；只认大小、sha256 与 [Spec] 完全一致的条目；仓库没有这个清单就跳过（之后照常走 HF 镜像）。
     */
    private fun repoUrls(ctx: Context): Map<String, List<List<String>>> {
        val per = ArrayList<Map<String, List<List<String>>>>()
        val want = (MODELS + LEGAL + CLONE).associateBy { it.file }
        for (r in MainViewModel.loadRepos(ctx).filter { it.on }) runCatching {
            val hu = hashesUrl(r.url)
            val c = (java.net.URL(hu).openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000; setRequestProperty("User-Agent", "MicMask") }
            val txt = try { if (c.responseCode != 200) null else c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) } } finally { c.disconnect() }
            val files = org.json.JSONObject(txt ?: return@runCatching).optJSONArray("files") ?: return@runCatching
            val entries = (0 until files.length()).mapNotNull { i ->
                val f = files.optJSONObject(i) ?: return@mapNotNull null
                val parts = f.optJSONArray("parts")?.let { a -> (0 until a.length()).map { a.optString(it, "") } } ?: emptyList()
                RepoEntry(f.optString("path", f.optString("name", "")), f.optString("url", ""), f.optString("sha256", ""), f.optLong("size", -1L), parts)
            }
            entries.filter { e -> want[e.path.substringAfterLast('/')]?.let { e.size != it.size || !e.sha256.equals(it.sha256, true) } == true }
                .forEach { L.w("M5：仓库清单里 ${it.path} 的大小或 sha256 与本版本不符，不用") }
            per += repoSources(hu, entries, want)
        }.onFailure { L.w("M5：读仓库 ${r.url} 的 m5/hashes.json 失败：${it.message}") }
        return mergeSources(per)
    }

    private fun fetch(ctx: Context, specs: List<Spec>, progress: (Float, String) -> Unit) {
        val d = dir(ctx)
        val probe = specs.minByOrNull { it.size }!!
        val order = com.taocrypt.micmask.repo.ModelRepo.rankMirrors(MIRRORS.map { url(it, probe) })
            .map { u -> MIRRORS.first { u.startsWith(it) } }
        val repo = runCatching { repoUrls(ctx) }.getOrDefault(emptyMap())
        L.i("M5 下载：仓库提供 ${repo.size} 个文件（分片来源 ${repo.values.sumOf { l -> l.count { it.size > 1 } }} 个），镜像顺序 ${order.joinToString()}")
        val total = specs.sumOf { it.size }.toFloat()
        var before = 0L
        for (s in specs) {
            // 先试仓库来源（可能是分片），再试 HF 镜像（单个地址）；都校验钉住的大小 + sha256
            if (!ok(d, s)) com.taocrypt.micmask.repo.ModelRepo.downloadSources(repo[s.file].orEmpty() + order.map { listOf(url(it, s)) }, File(d, s.file), s.sha256, s.size) { p ->
                progress((before + p * s.size) / total, s.file)
            }
            before += s.size
        }
        progress(1f, "")
    }

    /** 下载缺的合成文件（含 LICENSE / NOTICE）。失败抛异常，消息给用户看。 */
    fun download(ctx: Context, progress: (Float, String) -> Unit) {
        fetch(ctx, MODELS + LEGAL, progress)
        check(M5Engine.FILES.all { File(dir(ctx), it).isFile }) { "M5 文件清单与引擎不一致" }
    }

    /** 下载建音色用的编码器 */
    fun downloadClone(ctx: Context, progress: (Float, String) -> Unit) = fetch(ctx, CLONE, progress)

    /** 两处都删模型文件（用户音色 voices/ 保留：只有几 KB，重新下载模型后照常可用），返回释放的字节数 */
    fun delete(ctx: Context): Long {
        var b = 0L
        for (d in listOf(externalDir(ctx), internalDir(ctx))) {
            for (s in MODELS + LEGAL + CLONE) {
                val f = File(d, s.file)
                if (f.isFile) { b += f.length(); f.delete() }
                File(d, s.file + ".part").delete()
            }
        }
        return b
    }

    // ---- 旧版 Ming 离线模型（2026-12-30 起不再支持）：只提供删除，释放空间 ----

    private fun mingDirs(ctx: Context) = listOf(File(ctx.getExternalFilesDir(null) ?: File(ctx.filesDir, "ext"), "ming"), File(ctx.filesDir, "ming"))
    fun legacyMingBytes(ctx: Context): Long = mingDirs(ctx).sumOf { d -> if (d.isDirectory) d.walkBottomUp().filter { it.isFile }.sumOf { it.length() } else 0L }
    fun deleteLegacyMing(ctx: Context): Long {
        val b = legacyMingBytes(ctx)
        for (d in mingDirs(ctx)) if (d.isDirectory) d.deleteRecursively()
        return b
    }
}
