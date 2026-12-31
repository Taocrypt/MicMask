package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import micmask.core.M5CodecNpu
import micmask.core.M5NpuCodec
import java.io.File

/**
 * M5「解码用 NPU（实验）」的模型文件与会话（2026-12-31，未经真机验证）。两家芯片各一个包，同一个开关（pref ttsM5Npu）：
 *
 *  - 骁龙（[Vendor.QNN]）：Lite codec 改成的静态 fp16 图 codec_npu4_fp16.onnx + .onnx.data（约 228 MB），M5 目录 npu/；
 *    发版包 micmask-m5-npu-model.zip，或模型仓库 m5/hashes.json（role m5-npu）。骁龙 8 Gen 2 及更新（HTP v73+），另需 AI 变声页的 NPU 组件（QNN 2.42.0）。
 *    会话：[TtsNpuSessions.QnnCtx]（上下文缓存 files/m5npu/codec_npu4_fp16.r<GRAPH_REV>_<图 sha8>_<arch>_<QNN 版本>.ctx.onnx，失败 / 中断记 .fail.json）。
 *    图第 2 版（2026-12-31）：QNN 2.42 + ORT 1.29 QNN EP 真机拒收 Split（3110）和 Erf（EP 没有 Erf 的 builder），整图禁 CPU 回退下建会话失败；
 *    改成 Split → Slice、Erf 式 GELU → ONNX Gelu（opset 20）。权重 .data 逐字节没变，所以缓存 / 失败记录按图 .onnx 的 sha 加版本号区分。
 *  - 天玑（[Vendor.MTK]）：同一静态图写成的 m5_codec_mtk_f16w.tflite（约 227 MB）+ 码本表 m5_codebooks_16x2048x256.f16（16 MB），M5 目录 npu-mtk/；
 *    发版包 micmask-m5-npu-mtk-model.zip，或仓库 m5/hashes.json（role m5-npu-mtk）。App 认为能用天玑 NPU 的机器（[MtkVocoder.supported]：天玑 + Android 12+），
 *    不用另下组件（LiteRT 联发科插件随 App）。会话 [M5CodecMtk]（编译缓存 files/m5npu/codec.mtk_<sha8>_<LiteRT 版本>.cache/，首次与 CPU codec 比 SNR）。
 *    沙箱只在 MT6989（天玑 9300）离线编译通过；其他天玑型号能不能编译、要多久只能真机看。
 * 两个包都可以导入（各进各的目录）；用哪个按本机芯片（[vendor]）。
 */
object M5NpuStore {
    enum class Vendor { QNN, MTK }

    const val SUBDIR = "npu"
    const val SUBDIR_MTK = "npu-mtk"
    const val MTK_TFL = "m5_codec_mtk_f16w.tflite"
    const val MTK_BOOKS = "m5_codebooks_16x2048x256.f16"
    const val PACK_MTK = "micmask-m5-npu-mtk-model.zip"
    const val ONNX = "codec_npu4_fp16.onnx"
    const val DATA = "codec_npu4_fp16.onnx.data"
    const val PACK = "micmask-m5-npu-model.zip"
    /** 偏好：TTS 页「M5 解码用 NPU（实验）」开关（[TtsHub.Opts.m5Npu]） */
    const val PREF = "ttsM5Npu"

    val MODELS = listOf(
        M5AssetStore.Spec(ONNX, 167_276L, "6105b29257780f492b10acfc2e8f7f590950391ca11def6897744d50572d612a", "", ""),
        M5AssetStore.Spec(DATA, 228_029_760L, "4ba2a63c0a0f7108147708790d1b7fff6aa2470ede7bc3b9f8677ee8a1e782a9", "", ""),
    )
    /** 许可与修改声明（随包、随仓库；缺了不影响运行） */
    val LEGAL = listOf(
        M5AssetStore.Spec("LICENSE.txt", 11_343L, "a44a6081c73ad75f0255bb2bb5cab74ef1829565a895a24e53a4f11290ab7655", "", ""),
        M5AssetStore.Spec("NOTICE.txt", 1_578L, "659a84a6f74c610362f56a771d9417e73300858c5e113ceb0453cf3ceb99b114", "", ""),
    )
    val ALL get() = MODELS + LEGAL
    val TOTAL_BYTES: Long get() = ALL.sumOf { it.size }
    val PINNED_SHA: Map<String, String> get() = ALL.associate { it.file to it.sha256 }

    /** 天玑包（钉值来自沙箱产物 /workspace/work/mtknpu/results/sha256.txt 与发版包 SHA256SUMS） */
    val MTK_MODELS = listOf(
        M5AssetStore.Spec(MTK_TFL, 227_365_148L, "450c41f5d923c8f8513bc716feed9a1ddcba916083e98173323babdf2a474e69", "", ""),
        M5AssetStore.Spec(MTK_BOOKS, 16_777_216L, "bef3ab89eca6d05e27e37328ae0e67f16c12fdb7eb39f123e2e47fc5715c259e", "", ""),
    )
    val MTK_LEGAL = listOf(
        M5AssetStore.Spec("LICENSE.txt", 11_343L, "a44a6081c73ad75f0255bb2bb5cab74ef1829565a895a24e53a4f11290ab7655", "", ""),
        M5AssetStore.Spec("NOTICE.txt", 1_587L, "e724bd09d245dbcb9ab16f8e6613474d373f9a90a9e6a9ac395fe33a1e307b9c", "", ""),
    )
    val MTK_PINNED_SHA: Map<String, String> get() = (MTK_MODELS + MTK_LEGAL).associate { it.file to it.sha256 }

    /** 支持的 HTP 架构：v73（8 Gen 2）及更新 */
    val ARCHS = setOf("V73", "V75", "V79", "V81")

    /** 本机用哪家的 NPU 包：天玑（App 认为能用天玑 NPU）/ 骁龙 8 Gen 2+；都不是为 null */
    fun vendor(): Vendor? = vendorOf(CpuPin.mediaTek, runCatching { MtkVocoder.supported }.getOrDefault(false), QnnPack.deviceArch())
    /** [vendor] 的纯逻辑（单测用） */
    internal fun vendorOf(mediaTek: Boolean, mtkSupported: Boolean, qnnArch: String?): Vendor? = when {
        mediaTek -> if (mtkSupported) Vendor.MTK else null
        qnnArch in ARCHS -> Vendor.QNN
        else -> null
    }
    /** 界面用：本机的包（不支持的机器按骁龙包显示） */
    fun uiVendor(): Vendor = vendor() ?: if (CpuPin.mediaTek) Vendor.MTK else Vendor.QNN

    fun models(v: Vendor) = if (v == Vendor.MTK) MTK_MODELS else MODELS
    fun legal(v: Vendor) = if (v == Vendor.MTK) MTK_LEGAL else LEGAL
    fun all(v: Vendor) = models(v) + legal(v)
    fun packName(v: Vendor) = if (v == Vendor.MTK) PACK_MTK else PACK
    /** 界面用：包大小（MB） */
    fun packMb(v: Vendor): Long = all(v).sumOf { it.size } shr 20

    fun dir(ctx: Context) = File(M5AssetStore.dir(ctx), SUBDIR)
    fun dir(ctx: Context, v: Vendor) = File(M5AssetStore.dir(ctx), if (v == Vendor.MTK) SUBDIR_MTK else SUBDIR)
    fun modelFile(ctx: Context) = File(dir(ctx), ONNX)
    private fun ok(d: File, s: M5AssetStore.Spec) = File(d, s.file).length() == s.size
    fun missing(ctx: Context, v: Vendor): List<M5AssetStore.Spec> = dir(ctx, v).let { d -> models(v).filter { !ok(d, it) } }
    fun missing(ctx: Context): List<M5AssetStore.Spec> = missing(ctx, uiVendor())
    /** 本机那家的 NPU 模型文件齐了（按钉住的大小；sha256 在导入 / 下载时已校验） */
    fun ready(ctx: Context, v: Vendor) = missing(ctx, v).isEmpty()
    fun ready(ctx: Context) = ready(ctx, uiVendor())
    fun bytes(ctx: Context): Long = Vendor.values().sumOf { v -> all(v).sumOf { File(dir(ctx, v), it.file).takeIf { f -> f.isFile }?.length() ?: 0L } }
    /** 本机芯片能用 NPU 包：骁龙 8 Gen 2+（HTP v73+）或 App 认为能用 NPU 的天玑 */
    fun socSupported(): Boolean = vendor() != null
    /** NPU 组件（QNN 库）已下载；天玑不需要组件，恒为 true */
    fun qnnReady(ctx: Context): Boolean = vendor() == Vendor.MTK || runCatching { SvcNpu.qnnDir(ctx) != null }.getOrDefault(false)

    // ---------------------------------------------------------------- 导入（MainViewModel.importTtsFiles 调用）

    /**
     * zip 条目 / 单选文件的路径 → 相对 M5 模型目录的目标（"npu/<文件名>" 或 "npu-mtk/<文件名>"），不是 NPU 包的文件返回 null。
     * 模型文件名独一无二，平铺也认；LICENSE.txt / NOTICE.txt 只在路径里有 npu/（或 npu-mtk/）目录时认。
     */
    fun importTarget(path: String): String? {
        val n = path.substringAfterLast('/')
        val dirs = path.split('/').dropLast(1)
        val inNpu = dirs.any { it.equals(SUBDIR, true) }
        val inMtk = dirs.any { it.equals(SUBDIR_MTK, true) }
        return when {
            MODELS.any { it.file == n } -> "$SUBDIR/$n"
            MTK_MODELS.any { it.file == n } -> "$SUBDIR_MTK/$n"
            inMtk && MTK_LEGAL.any { it.file == n } -> "$SUBDIR_MTK/$n"
            inNpu && LEGAL.any { it.file == n } -> "$SUBDIR/$n"
            else -> null
        }
    }

    /** 导入校验用的钉值：[dst] 在 <M5 目录>/npu/（或 npu-mtk/）下且是已知文件时返回 sha256，否则 null */
    fun pinnedSha(dst: File, m5Dir: File): String? = when (dst.parentFile?.absolutePath) {
        File(m5Dir, SUBDIR).absolutePath -> PINNED_SHA[dst.name]
        File(m5Dir, SUBDIR_MTK).absolutePath -> MTK_PINNED_SHA[dst.name]
        else -> null
    }

    // ---------------------------------------------------------------- 下载（只从模型仓库，HF 上没有）

    /** 从启用的模型仓库的 m5/hashes.json 下载本机那家的包（只认大小 + sha256 与钉值一致的条目）。仓库里都没有时抛异常，提示改用导入 */
    fun download(ctx: Context, progress: (Float, String) -> Unit) {
        val v = uiVendor()
        val all = all(v); val models = models(v)
        val want = all.associateBy { it.file }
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
        val miss = models.filter { src[it.file].isNullOrEmpty() }
        if (miss.isNotEmpty()) throw IllegalStateException(tr("启用的模型仓库里没有这个包，请用上面的「导入模型」导入"))
        val d = dir(ctx, v).apply { mkdirs() }
        val total = all.sumOf { it.size }.toFloat()
        var before = 0L
        for (s in all) {
            val l = src[s.file].orEmpty()
            if (l.isNotEmpty() && !(ok(d, s))) runCatching {
                com.taocrypt.micmask.repo.ModelRepo.downloadSources(l, File(d, s.file), s.sha256, s.size) { p -> progress((before + p * s.size) / total, s.file) }
            }.onFailure { if (s in models) throw it else L.w("M5 NPU：${s.file} 下载失败（不影响运行）：${it.message}") }
            before += s.size
        }
        progress(1f, "")
    }

    /** 删模型文件和编译缓存，返回释放的字节数 */
    fun delete(ctx: Context): Long {
        var b = 0L
        for (d in listOf(File(M5AssetStore.externalDir(ctx), SUBDIR), File(M5AssetStore.internalDir(ctx), SUBDIR),
                File(M5AssetStore.externalDir(ctx), SUBDIR_MTK), File(M5AssetStore.internalDir(ctx), SUBDIR_MTK), cacheDir(ctx))) {
            if (!d.isDirectory) continue
            b += d.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            d.deleteRecursively()
        }
        return b
    }

    // ---------------------------------------------------------------- 会话

    fun cacheDir(ctx: Context) = File(ctx.filesDir, "m5npu")
    /** 图的版本：改图（哪怕权重不变）就加 1，旧图的上下文缓存、失败 / 中断 / 校验记录随之作废 */
    const val GRAPH_REV = 2
    private const val BASE_PREFIX = "codec_npu4_fp16."
    /** 缓存 / 结论文件的前缀名。按图 .onnx 的 sha（权重 .data 没变过）+ [GRAPH_REV]：第 1 版图在 QNN 2.42 上失败记下的 .fail.json 不会挡住新图 */
    internal fun baseName(arch: String) = "${BASE_PREFIX}r${GRAPH_REV}_${MODELS[0].sha256.take(8)}_${arch}_${QnnPack.VERSION}"
    private fun base(ctx: Context, arch: String) = File(cacheDir(ctx), baseName(arch)).also { dropStale(it) }
    /** 删掉旧图 / 旧 QNN 版本留下的上下文缓存和结论文件（同前缀、不是当前 [base] 的） */
    private fun dropStale(cur: File) = runCatching {
        cur.parentFile?.listFiles()?.filter { it.isFile && it.name.startsWith(BASE_PREFIX) && !it.name.startsWith(cur.name + ".") }?.forEach {
            L.i("M5 codec NPU：删旧缓存 / 结论 ${it.name}"); it.delete()
        }
    }

    /** 清掉「编译失败 / 中断 / 校验不通过 / 天玑崩溃判定」的结论（用户重新打开开关时） */
    fun clearFail(ctx: Context) {
        val d = cacheDir(ctx)
        d.listFiles()?.filter { it.name.endsWith(".fail.json") || it.name.endsWith(".compiling") }?.forEach { it.delete() }
        TtsNpuSessions.Mtk.clear(d)
    }

    /** 编译缓存在不在（日志 / 界面用） */
    fun ctxReady(ctx: Context): Boolean = when (vendor()) {
        Vendor.QNN -> QnnPack.deviceArch()?.let { a -> TtsNpuSessions.QnnCtx.ctxFile(base(ctx, a)).length() > 0 } == true
        Vendor.MTK -> !TtsNpuSessions.Mtk.cache(M5CodecMtk.base(ctx)).listFiles().isNullOrEmpty()
        null -> false
    }

    /**
     * 建 NPU codec（[micmask.core.M5Engine.npuOpen] 调用，在加载线程上，可能要编译几分钟）。按本机芯片选骁龙 / 天玑；
     * 不能用时抛异常（消息进日志），引擎回退 CPU。
     */
    fun open(ctx: Context, env: OrtEnvironment): M5NpuCodec = when (vendor()) {
        Vendor.MTK -> M5CodecMtk.open(ctx)
        Vendor.QNN -> {
            val arch = QnnPack.deviceArch()!!
            check(ready(ctx, Vendor.QNN)) { "NPU 模型文件不全（缺 ${missing(ctx, Vendor.QNN).joinToString { it.file }}）" }
            val (s, desc) = TtsNpuSessions.QnnCtx.open(ctx, env, modelFile(ctx), base(ctx, arch), "M5 codec NPU")
            L.i("M5 codec=${M5CodecNpu.KIND}：$desc")
            try { M5CodecNpu(env, s) } catch (t: Throwable) { runCatching { s.close() }; throw t }
        }
        null -> throw IllegalStateException("本机芯片不支持（${QnnPack.deviceSoc() ?: "?"} → ${QnnPack.deviceArch() ?: "未知"}，需要骁龙 8 Gen 2+ / HTP v73+ 或支持 NPU 的天玑）")
    }
}
