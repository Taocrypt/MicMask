package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * TTS 侧资源（模型 + 文本前端数据表 + 参考特征）的目录管理。
 *
 * ## 目录布局
 *
 * ```
 * <ext>/tts/                     外部私有目录优先（adb push 方便）
 *   ├─ 模型
 *   │   bert.onnx                 288.2 MB
 *   │   t2s_prefill.onnx            0.2 MB
 *   │   t2s_decode.onnx             0.2 MB
 *   │   t2s_shared.data           145.3 MB   （prefill/decode 共享权重）
 *   │   t2s_encoder.onnx           10.5 MB
 *   │   t2s_step_embed.onnx         8.8 MB
 *   │   vits_int8.onnx            139.4 MB   （2026-12-31 起基础包默认；旧装的 vits.onnx 161.8 MB 也认，两个都在时默认 INT8）
 *   ├─ 文本前端（assets/，约 3.4 MB）
 *   │   symbols.txt / syl.txt / charmap.txt / poly.txt / phrases.txt
 *   │   p2s.txt / bert_vocab.txt
 *   ├─ 可选：英文前端包 gsv-en-frontend（en_*，约 17 MB，导入 gsv-en-frontend-model.zip；没有时英文略过、只读中文）
 *   └─ ref/
 *       ref_joy.refbin / ref_sad.refbin / ref_angry.refbin / ref_calm.refbin      （日语参考，旧版也认）
 *       ref_zh_joy.refbin / ref_zh_sad.refbin / ref_zh_angry.refbin / ref_zh_calm.refbin  （中文参考，新版默认）
 * ```
 *
 * 内部私有目录是兜底（首次启动可从 assets 解包，避免外置存储不可用）。
 */
object TtsAssetStore {

    /** 模型清单：[文件名] -> 说明。用于 UI 展示与完整性校验 */
    val MODELS = linkedMapOf(
        "bert.onnx" to "文本理解（字级 RoBERTa，int8）",
        "t2s_encoder.onnx" to "序列编码器",
        "t2s_prefill.onnx" to "AR 首帧",
        "t2s_decode.onnx" to "AR 逐帧",
        "t2s_step_embed.onnx" to "token 位置嵌入",
        "vits.onnx" to "SoVITS 声码器",
    )

    /** external data，prefill/decode 都要读它，单独列出来提示用户别漏 */
    val SHARED_DATA = "t2s_shared.data"

    /** 中文文本前端数据表（随 APK 解包） */
    val ASSETS = listOf(
        "symbols.txt", "syl.txt", "charmap.txt", "poly.txt",
        "phrases.txt", "p2s.txt", "bert_vocab.txt",
    )

    /**
     * 可选英文前端包（[micmask.core.EnglishG2p]，gsv-en-frontend-model.zip，约 17 MB）：不随 APK，从「导入模型」装到模型目录。
     * 装了 GSV 能读英文和中英混合（上游 language=zh）；没装时英文单词略过、只读中文（与加英文前端之前相同）。
     * 旧版 APK 解包过的 en_* 留在模型目录里照常可用。
     */
    val EN_FILES = micmask.core.EnglishG2p.FILES
    const val EN_PACK = "gsv-en-frontend-model.zip"
    const val EN_MB = 17
    fun enReady(ctx: Context): Boolean = micmask.core.EnglishG2p.present(dir(ctx))

    fun externalDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: File(ctx.filesDir, "ext"), "tts")

    fun internalDir(ctx: Context): File = File(ctx.filesDir, "tts")

    fun candidateDirs(ctx: Context): List<File> = listOf(externalDir(ctx), internalDir(ctx))

    /** 当前生效目录（优先外部；都为空则用外部并创建） */
    fun dir(ctx: Context): File =
        candidateDirs(ctx).firstOrNull { d ->
            d.listFiles()?.any { it.isFile || it.name == "ref" } == true
        } ?: Dirs.extOrInternal(externalDir(ctx), internalDir(ctx), "TTS")   // 外部建不出（被清理软件删掉等）改用内部

    fun modelsDir(ctx: Context): File = dir(ctx)

    /** 建自定义音色用的两个可选模型（[GsvVoices]），不影响合成是否就绪 */
    val VOICE_MODELS = GsvVoices.MODELS

    /**
     * INT8 SoVITS（约 140 MB）。2026-12-30 起可选包 gsv-vits-int8-model.zip；2026-12-31 起（真机：长文 RTF 1.32→1.09、听感差别不大）
     * 基础包 / 仓库清单用它**代替** vits.onnx。两个都在时默认 INT8（TTS 页可关）；只有一个时用那个。
     */
    val VITS_INT8_FILES = listOf(TtsEngine.VITS_INT8)
    const val VITS_INT8_PACK = "gsv-vits-int8-model.zip"
    const val VITS_INT8_MB = 140
    fun vitsInt8Ready(ctx: Context): Boolean = locate(ctx, TtsEngine.VITS_INT8) != null
    /** 旧版导入过的段内流式 vits_stream.onnx：不再加载，只在删除模型时一并删 */
    private val LEGACY_FILES = listOf(TtsEngine.LEGACY_STREAM_VITS)

    /** 可选多音字模型（G2PW，约 152 MB）：装了中文多音字按整句上下文判读，没装用词典 */
    val G2PW_FILES = micmask.core.G2pw.FILES
    const val G2PW_MB = 153
    fun g2pwReady(ctx: Context): Boolean = G2PW_FILES.all { locate(ctx, it) != null }

    /** 可删的大文件：六个模型 + 共享权重 + 建音色模型（文本前端和参考特征是小文件，自定义音色也留着） */
    private fun bigFiles(ctx: Context): List<File> =
        candidateDirs(ctx).flatMap { d -> (MODELS.keys + SHARED_DATA + VOICE_MODELS + G2PW_FILES + VITS_INT8_FILES + LEGACY_FILES + EN_FILES).map { File(d, it) } }.filter { it.isFile }
    fun modelBytes(ctx: Context): Long = bigFiles(ctx).sumOf { it.length() }
    /** 删除合成模型，返回释放的字节数 */
    fun deleteModels(ctx: Context): Long {
        var b = 0L
        for (f in bigFiles(ctx)) { b += f.length(); OrtLoad.dropCache(f); f.delete() }
        return b
    }
    fun refDir(ctx: Context): File = File(dir(ctx), "ref").also { it.mkdirs() }

    fun locate(ctx: Context, name: String): File? =
        candidateDirs(ctx).map { File(it, name) }
            .firstOrNull { it.exists() && it.length() > 16 }

    class Item(val name: String, val note: String, val present: Boolean, val bytes: Long)

    class Status(val items: List<Item>, val sharedDataPresent: Boolean) {
        /** 六个模型 + 共享权重都齐才算可加载 */
        val ready: Boolean get() = items.all { it.present } && sharedDataPresent

        val missing: List<String>
            get() = items.filter { !it.present }.map { it.name } +
                (if (sharedDataPresent) emptyList() else listOf(SHARED_DATA))

        val totalBytes: Long get() = items.sumOf { it.bytes }

        val totalMb: Double get() = totalBytes / 1048576.0
    }

    /** 声码器：vits.onnx 或 vits_int8.onnx 任一个在就算有（[TtsEngine] 会挑能用的那个） */
    private fun locateModel(ctx: Context, name: String): File? =
        if (name == TtsEngine.VITS) locate(ctx, TtsEngine.VITS_INT8) ?: locate(ctx, TtsEngine.VITS) else locate(ctx, name)

    fun status(ctx: Context): Status {
        val items = MODELS.map { (n, note) ->
            val f = locateModel(ctx, n)
            Item(n, note, f != null, f?.length() ?: 0L)
        }
        val sd = locate(ctx, SHARED_DATA)
        return Status(items, sd != null)
    }

    /** 文本前端数据表是否齐（缺了 G2P 会退化成全 UNK） */
    fun assetsReady(ctx: Context): Boolean =
        ASSETS.all { locate(ctx, it) != null }

    /** 参考特征是否齐 */
    fun refsReady(ctx: Context): List<String> =
        RefFeatureStore.EMOTIONS.filter { RefFeatureStore.exists(ctx, it) }

    /**
     * 首次启动：把打包进 assets/ 的文本前端数据表解包到工作目录。
     *
     * 只负责小文件（几 MB）。大模型走 [ensureExtractedFromAssets]，那里带进度回调。
     * 注：参考特征 refbin 也由 [ensureExtractedFromAssets] 统一处理（要判魔数版本）。
     */
    fun unpackTextAssets(ctx: Context): Int {
        val dst = dir(ctx)
        dst.mkdirs()
        var n = 0
        for (name in ASSETS) {
            val out = File(dst, name)
            if (out.exists() && out.length() > 16) continue
            runCatching {
                ctx.assets.open("tts/$name").use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                n++
            }.onFailure { L.w("解包 $name 失败：${it.message}") }
        }
        if (n > 0) L.i("unpackTextAssets 解包 $n 个文件到 $dst")
        return n
    }

    // ---------------------------------------------------------------- 全量包自动导入

    /** assets 里是否带了 TTS 大模型（= 这是全量包） */
    fun hasBundledModels(ctx: Context): Boolean = try {
        val have = ctx.assets.list("tts").orEmpty().toSet()
        MODELS.any { (name, _) -> name in have }
    } catch (e: Exception) {
        false
    }

    /** assets 里实际存在的文件（tts/xxx、tts/ref/xxx），精简包里没有大模型和参考特征 */
    private fun bundledPaths(ctx: Context): Set<String> {
        val s = HashSet<String>()
        runCatching { ctx.assets.list("tts").orEmpty().forEach { s += "tts/$it" } }
        runCatching { ctx.assets.list("tts/ref").orEmpty().forEach { s += "tts/ref/$it" } }
        return s
    }

    /**
     * 把 APK 里的 TTS 资源释放到工作目录：六个模型 + t2s_shared.data +
     * 文本前端数据表 + 4 条参考特征。
     *
     * 与 [unpackTextAssets] 的区别：这个函数**大小比对**做幂等
     * （610 MB 的模型重传一次代价太大），并且会回调进度。
     * refbin 额外用魔数判版本 —— v01 少了 phones 段会让 xy_pos 长度对不上基线。
     *
     * @return 实际复制的文件数
     */
    fun ensureExtractedFromAssets(
        ctx: Context,
        onProgress: ((done: Int, total: Int, name: String) -> Unit)? = null,
    ): Int {
        val dst = dir(ctx).also { it.mkdirs() }
        val rd = refDir(ctx)

        // 组装任务表：(assets 路径, 目标文件, 是否用魔数判版本)
        val jobs = mutableListOf<Triple<String, File, Boolean>>()
        for ((name, _) in MODELS) jobs += Triple("tts/$name", File(dst, name), false)
        jobs += Triple("tts/$SHARED_DATA", File(dst, SHARED_DATA), false)
        for (name in ASSETS) jobs += Triple("tts/$name", File(dst, name), false)
        // 英文前端包：自建全量包把 en_* 放进 model_assets/tts 时一并导入（官方包不带，下面按缺失跳过）
        for (name in EN_FILES) jobs += Triple("tts/$name", File(dst, name), false)
        for (emo in RefFeatureStore.EMOTIONS) {
            jobs += Triple("tts/ref/ref_$emo.refbin", File(rd, "ref_$emo.refbin"), true)
            jobs += Triple("tts/ref/ref_zh_$emo.refbin", File(rd, "ref_zh_$emo.refbin"), true)   // 中文参考（全量包带了才有）
        }

        var done = 0
        var copied = 0
        val bundled = bundledPaths(ctx)
        var absent = 0
        for ((assetPath, out, byMagic) in jobs) {
            done++
            // 精简包不带大模型/参考特征：不存在就跳过，不再逐个报「导入失败」
            if (assetPath !in bundled) { absent++; onProgress?.invoke(done, jobs.size, out.name); continue }
            // refbin 只认当前魔数：旧版 v01 缺 phones 段，必须覆盖重解
            val upToDate = if (byMagic) {
                out.exists() && out.length() > 64 && magicOf(out) == RefFeatureStore.MAGIC
            } else {
                val want = assetSizeOf(ctx, assetPath)
                out.exists() && out.length() > 16 && (want <= 0 || out.length() == want)
            }
            if (upToDate) {
                onProgress?.invoke(done, jobs.size, out.name)
                continue
            }
            try {
                ctx.assets.open(assetPath).use { ins ->
                    out.outputStream().use { outs -> ins.copyTo(outs, 1 shl 20) }
                }
                copied++
                L.i("导入 ${out.name} (%.1f MB)".format(out.length() / 1048576.0))
            } catch (t: Throwable) {
                L.w("导入 ${out.name} 失败：${t.message}")
                runCatching { if (out.exists()) out.delete() }
            }
            onProgress?.invoke(done, jobs.size, out.name)
        }
        if (absent > 0 && copied == 0) L.d("TTS：安装包未自带 $absent 个文件，需从模型仓库下载")
        return copied
    }

    private fun assetSizeOf(ctx: Context, path: String): Long = try {
        ctx.assets.openFd(path).use { it.length }
    } catch (e: Exception) {
        -1L
    }

    /** 读文件前 8 字节魔数（失败返回空串） */
    private fun magicOf(f: File): String = runCatching {
        val b = ByteArray(8)
        f.inputStream().use { it.read(b) }
        String(b, Charsets.US_ASCII)
    }.getOrDefault("")
}
