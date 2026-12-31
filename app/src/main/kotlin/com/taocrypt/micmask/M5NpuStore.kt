package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File

/**
 * M5「解码用 NPU（实验）」的模型文件与 QNN 会话（2026-12-31，未经真机验证）。
 *
 *  - 文件：M5 Lite 的 codec 改成的静态 fp16 图 codec_npu4_fp16.onnx + .onnx.data（约 228 MB，Apache-2.0 衍生，修改见 NOTICE.txt），
 *    放在 M5 模型目录的 npu/ 子目录（[dir]）。发版包 micmask-m5-npu-model.zip（m5/npu/ 下 + SHA256SUMS），「导入模型」导入；
 *    也可从启用的模型仓库的 m5/hashes.json（role m5-npu，CNB 4 MiB 分片）下载（[download]，HF 镜像上没有）。
 *  - 设备：骁龙 8 Gen 2 及更新（HTP v73+，[socSupported]），另需 AI 变声页下载的 NPU 组件（QNN 2.42.0，[VocalSepNpu.qnnLoad]）。
 *  - 会话（[open]）：QNN EP（htp_performance_mode=burst、enable_htp_fp16_precision=1、整图禁 CPU 回退），第一次编译后把 EP 上下文
 *    写进 App 内部目录 files/m5npu/（文件名带模型 sha 前缀、HTP 架构、QNN 版本），之后直接从上下文加载。
 *    编译失败或上次编译中途进程没了（崩溃 / 被杀）记下结论（.fail.json），同一 App 版本不再自动编译；用户重新打开开关时清掉（[clearFail]）。
 */
object M5NpuStore {
    const val SUBDIR = "npu"
    const val ONNX = "codec_npu4_fp16.onnx"
    const val DATA = "codec_npu4_fp16.onnx.data"
    const val PACK = "micmask-m5-npu-model.zip"
    /** 偏好：TTS 页「M5 解码用 NPU（实验）」开关（[TtsHub.Opts.m5Npu]） */
    const val PREF = "ttsM5Npu"

    val MODELS = listOf(
        M5AssetStore.Spec(ONNX, 164_304L, "a5eb5f51d191e5c84a8ed7ed38629c843e06765385546cd2a0c264b7dbcef9d0", "", ""),
        M5AssetStore.Spec(DATA, 228_029_760L, "4ba2a63c0a0f7108147708790d1b7fff6aa2470ede7bc3b9f8677ee8a1e782a9", "", ""),
    )
    /** 许可与修改声明（随包、随仓库；缺了不影响运行） */
    val LEGAL = listOf(
        M5AssetStore.Spec("LICENSE.txt", 11_343L, "a44a6081c73ad75f0255bb2bb5cab74ef1829565a895a24e53a4f11290ab7655", "", ""),
        M5AssetStore.Spec("NOTICE.txt", 1_328L, "bfdef22c66e3156915da797823207901518a2d9ef84eabbd27f974a1cd9b4183", "", ""),
    )
    val ALL get() = MODELS + LEGAL
    val TOTAL_BYTES: Long get() = ALL.sumOf { it.size }
    val PINNED_SHA: Map<String, String> get() = ALL.associate { it.file to it.sha256 }
    /** 支持的 HTP 架构：v73（8 Gen 2）及更新 */
    val ARCHS = setOf("V73", "V75", "V79", "V81")

    fun dir(ctx: Context) = File(M5AssetStore.dir(ctx), SUBDIR)
    fun modelFile(ctx: Context) = File(dir(ctx), ONNX)
    private fun ok(d: File, s: M5AssetStore.Spec) = File(d, s.file).length() == s.size
    fun missing(ctx: Context): List<M5AssetStore.Spec> = dir(ctx).let { d -> MODELS.filter { !ok(d, it) } }
    /** NPU 模型文件齐了（按钉住的大小；sha256 在导入 / 下载时已校验） */
    fun ready(ctx: Context) = missing(ctx).isEmpty()
    fun bytes(ctx: Context): Long = ALL.sumOf { File(dir(ctx), it.file).takeIf { f -> f.isFile }?.length() ?: 0L }
    /** 本机芯片是不是骁龙 8 Gen 2+（HTP v73+） */
    fun socSupported(): Boolean = QnnPack.deviceArch() in ARCHS
    /** NPU 组件（QNN 库）已下载 */
    fun qnnReady(ctx: Context): Boolean = runCatching { SvcNpu.qnnDir(ctx) != null }.getOrDefault(false)

    // ---------------------------------------------------------------- 导入（MainViewModel.importTtsFiles 调用）

    /**
     * zip 条目 / 单选文件的路径 → 相对 M5 模型目录的目标（"npu/<文件名>"），不是 NPU 包的文件返回 null。
     * 模型文件名独一无二，平铺也认；LICENSE.txt / NOTICE.txt 只在路径里有 npu/ 目录时认。
     */
    fun importTarget(path: String): String? {
        val n = path.substringAfterLast('/')
        val inNpu = path.split('/').dropLast(1).any { it.equals(SUBDIR, true) }
        return when {
            MODELS.any { it.file == n } -> "$SUBDIR/$n"
            inNpu && LEGAL.any { it.file == n } -> "$SUBDIR/$n"
            else -> null
        }
    }

    /** 导入校验用的钉值：[dst] 在 <M5 目录>/npu/ 下且是已知文件时返回 sha256，否则 null */
    fun pinnedSha(dst: File, m5Dir: File): String? =
        if (dst.parentFile?.absolutePath == File(m5Dir, SUBDIR).absolutePath) PINNED_SHA[dst.name] else null

    // ---------------------------------------------------------------- 下载（只从模型仓库，HF 上没有）

    /** 从启用的模型仓库的 m5/hashes.json 下载（只认大小 + sha256 与钉值一致的条目）。仓库里都没有时抛异常，提示改用导入 */
    fun download(ctx: Context, progress: (Float, String) -> Unit) {
        val want = ALL.associateBy { it.file }
        val per = ArrayList<Map<String, List<List<String>>>>()
        for (r in MainViewModel.loadRepos(ctx).filter { it.on }) runCatching {
            val hu = M5AssetStore.hashesUrl(r.url)
            val c = (java.net.URL(hu).openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000; setRequestProperty("User-Agent", "MicMask") }
            val txt = try { if (c.responseCode != 200) null else c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) } } finally { c.disconnect() }
            val files = org.json.JSONObject(txt ?: return@runCatching).optJSONArray("files") ?: return@runCatching
            val entries = (0 until files.length()).mapNotNull { i ->
                val f = files.optJSONObject(i) ?: return@mapNotNull null
                val parts = f.optJSONArray("parts")?.let { a -> (0 until a.length()).map { a.optString(it, "") } } ?: emptyList()
                M5AssetStore.RepoEntry(f.optString("path", f.optString("name", "")), f.optString("url", ""), f.optString("sha256", ""), f.optLong("size", -1L), parts)
            }
            per += M5AssetStore.repoSources(hu, entries, want)
        }.onFailure { L.w("M5 NPU：读仓库 ${r.url} 的 m5/hashes.json 失败：${it.message}") }
        val src = M5AssetStore.mergeSources(per)
        val miss = MODELS.filter { src[it.file].isNullOrEmpty() }
        if (miss.isNotEmpty()) throw IllegalStateException(tr("启用的模型仓库里没有这个包，请用上面的「导入模型」导入"))
        val d = dir(ctx).apply { mkdirs() }
        val total = ALL.sumOf { it.size }.toFloat()
        var before = 0L
        for (s in ALL) {
            val l = src[s.file].orEmpty()
            if (l.isNotEmpty() && !(ok(d, s))) runCatching {
                com.taocrypt.micmask.repo.ModelRepo.downloadSources(l, File(d, s.file), s.sha256, s.size) { p -> progress((before + p * s.size) / total, s.file) }
            }.onFailure { if (s in MODELS) throw it else L.w("M5 NPU：${s.file} 下载失败（不影响运行）：${it.message}") }
            before += s.size
        }
        progress(1f, "")
    }

    /** 删模型文件和编译缓存，返回释放的字节数 */
    fun delete(ctx: Context): Long {
        var b = 0L
        for (d in listOf(File(M5AssetStore.externalDir(ctx), SUBDIR), File(M5AssetStore.internalDir(ctx), SUBDIR), cacheDir(ctx))) {
            if (!d.isDirectory) continue
            b += d.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            d.deleteRecursively()
        }
        return b
    }

    // ---------------------------------------------------------------- QNN 会话

    fun cacheDir(ctx: Context) = File(ctx.filesDir, "m5npu")
    private fun base(ctx: Context, arch: String) = File(cacheDir(ctx), "codec_npu4_fp16.${MODELS[1].sha256.take(8)}_${arch}_${QnnPack.VERSION}")

    /** 清掉「编译失败 / 中断」的结论（用户重新打开开关时） */
    fun clearFail(ctx: Context) {
        val d = cacheDir(ctx)
        d.listFiles()?.filter { it.name.endsWith(".fail.json") || it.name.endsWith(".compiling") }?.forEach { it.delete() }
    }

    /** 编译缓存在不在（日志 / 界面用） */
    fun ctxReady(ctx: Context): Boolean = QnnPack.deviceArch()?.let { a -> File(base(ctx, a).path + ".ctx.onnx").length() > 0 } == true

    private fun qnnOpts(qdir: File, gen: File?): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(1); setInterOpNumThreads(1)
        addQnn(mapOf(
            "backend_path" to File(qdir, "libQnnHtp.so").absolutePath,
            "htp_performance_mode" to "burst",
            "enable_htp_fp16_precision" to "1",
        ))
        addConfigEntry("session.disable_cpu_ep_fallback", "1")
        if (gen != null) {
            addConfigEntry("ep.context_enable", "1")
            addConfigEntry("ep.context_file_path", gen.absolutePath)
            addConfigEntry("ep.context_embed_mode", "1")
        }
    }

    /**
     * 建 NPU codec 会话（[micmask.core.M5Engine.npuOpen] 调用，在加载线程上，可能要编译几分钟）。不能用时抛异常（消息进日志），引擎回退 CPU。
     */
    fun open(ctx: Context, env: OrtEnvironment): OrtSession {
        val arch = QnnPack.deviceArch()
        check(arch != null && arch in ARCHS) { "本机芯片不支持（${QnnPack.deviceSoc() ?: "?"} → ${arch ?: "未知"}，需要骁龙 8 Gen 2+ / HTP v73+）" }
        check(ready(ctx)) { "NPU 模型文件不全（缺 ${missing(ctx).joinToString { it.file }}）" }
        val qdir = VocalSepNpu.qnnLoad(ctx)
        val b = base(ctx, arch).also { it.parentFile?.mkdirs() }
        val ctxF = File(b.path + ".ctx.onnx"); val fail = File(b.path + ".fail.json"); val mark = File(b.path + ".compiling")
        if (fail.isFile) {
            val j = runCatching { org.json.JSONObject(fail.readText()) }.getOrNull()
            if (j != null && j.optLong("ver", -1) == BuildConfig.VERSION_CODE.toLong()) throw IllegalStateException("之前判定不可用：${j.optString("why")}（重新打开开关可重试）")
            fail.delete()
        }
        fun markFail(why: String) = runCatching {
            fail.writeText(org.json.JSONObject().put("ok", false).put("why", why).put("ver", BuildConfig.VERSION_CODE.toLong())
                .put("arch", arch).put("qnn", QnnPack.VERSION).toString())
        }
        var genMs = 0L
        if (ctxF.length() == 0L) {
            if (mark.isFile) {
                mark.delete(); ctxF.delete()
                markFail("上次编译 NPU 图时进程中断（崩溃或被系统杀掉）")
                throw IllegalStateException("上次编译 NPU 图时进程中断，不再自动重试（重新打开开关可重试）")
            }
            ctxF.delete()
            mark.writeText(System.currentTimeMillis().toString())
            val t0 = System.nanoTime()
            L.i("M5 codec NPU：开始编译 QNN 上下文（$arch，QNN ${QnnPack.VERSION}，模型 ${modelFile(ctx).length() shr 10} KB + 权重 ${File(dir(ctx), DATA).length() shr 20} MB）rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
            try {
                QnnShim.locked(null, "M5 codec NPU 编译") { env.createSession(modelFile(ctx).absolutePath, qnnOpts(qdir, ctxF)).close() }
            } catch (t: Throwable) {
                ctxF.delete(); mark.delete()
                markFail("编译失败：${t.message?.take(200)}")
                throw IllegalStateException("编译 NPU 图失败：${t.message?.take(200)}", t)
            }
            mark.delete()
            genMs = (System.nanoTime() - t0) / 1_000_000
            if (ctxF.length() == 0L) { markFail("编译后没有生成上下文文件"); throw IllegalStateException("编译后没有生成上下文文件") }
            L.i("M5 codec NPU：首次编译 ${genMs}ms，上下文 ${ctxF.name} ${ctxF.length() shr 20} MB rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
        }
        val t1 = System.nanoTime()
        val s = try { QnnShim.locked(null, "M5 codec NPU 加载") { env.createSession(ctxF.absolutePath, qnnOpts(qdir, null)) } } catch (t: Throwable) {
            ctxF.delete()
            throw IllegalStateException("从上下文加载 NPU 图失败（已删缓存，下次重新编译）：${t.message?.take(200)}", t)
        }
        L.i("M5 codec NPU：上下文加载 ${(System.nanoTime() - t1) / 1_000_000}ms${if (genMs > 0) "（本次先编译 ${genMs}ms）" else ""}（$arch，QNN ${QnnPack.VERSION}）rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
        return s
    }
}
