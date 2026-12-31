package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.google.ai.edge.litert.TensorBuffer
import micmask.core.GsvDecWindows
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * GSV「SoVITS 声码器用 NPU（实验）」：文件、会话与首次校验（2026-12-31，**未经真机验证**；评估见 notes/gsv-vits-npu.md、mtk-tts-npu.md）。
 *
 * SoVITS（vits.onnx）拆成两半：head = enc_p + ref_enc + flow（vits_head.onnx，ORT CPU，动态形状，占 SoVITS 耗时约 7%）→ z [1,192,F]、g [1,1024,1]；
 * HiFiGAN 解码器 dec（约 93%，纯卷积）按固定窗口 W=96 帧、两侧各 K=16 帧上下文、贴边不越界上 NPU（[GsvDecWindows]，对动态原图逐位一致）。
 * F < 96 帧（语义 token < 48 个，约 1.9 秒）的短句仍走 CPU 整图（vits.onnx / vits_int8.onnx，引擎本来就加载着）。
 *
 * 包（与 vits.onnx / vits_int8.onnx 无关的独立一套）：TTS 目录 npu/ 下
 *  - vits_head.onnx：从仓库 tts/vits.onnx（fp16 权重，sha256 4750ec40…）切出，与 fp32 / INT8 声码器的 head 都一样
 *    （INT8 版只量化了 dec 的 resblocks，head 未动），所以 NPU 路线不论 INT8 开关都用这一个 head；
 *  - dec_w96_f16w.onnx：骁龙 QNN HTP 用（fp16 权重 + Cast，ORT 折叠后 HTP 按 fp16 算；时间轴在 W，W=96 不受短窗 bug 影响）；
 *  - dec_w96_mtk.tflite：天玑 NeuroPilot 用（LiteRT CompiledModel，布局 NWC）；
 *  - check_z.f32 / check_g.f32 / check_ref.f32：首次校验样本（一窗 z、g 与 fp32 CPU 输出），SNR 阈值同 QnnVocoder（[TtsNpuVerdict]）。
 * 发版包 gsv-npu-model.zip（gsv/npu/ 下 + SHA256SUMS），「导入模型」导入；或模型仓库 ttsPacks 的 gsv-npu 包下载（两家的 dec 都在包里）。
 * 编译缓存 / 结论放 files/gsvnpu/。
 */
object GsvNpuStore {
    const val SUBDIR = "npu"
    const val HEAD = "vits_head.onnx"
    const val DEC_QNN = "dec_w96_f16w.onnx"
    const val DEC_MTK = "dec_w96_mtk.tflite"
    const val CHECK_Z = "check_z.f32"
    const val CHECK_G = "check_g.f32"
    const val CHECK_REF = "check_ref.f32"
    const val PACK = "gsv-npu-model.zip"
    /** 偏好：TTS 页高级参数「SoVITS 声码器用 NPU（实验）」（[TtsHub.Opts.gsvNpu]），默认关 */
    const val PREF = "ttsGsvNpu"
    const val W = GsvDecWindows.W
    const val K = GsvDecWindows.K
    const val CH = GsvDecWindows.CH
    const val GDIM = 1024

    private fun spec(f: String, size: Long, sha: String) = M5AssetStore.Spec(f, size, sha, "", "")
    val COMMON = listOf(
        spec(HEAD, 101_992_711L, "f32d3c80e0b89e05398b7b1bf46983e4ec98da1f98ebf3a9675542b2ff2eea34"),
        spec(CHECK_Z, 73_728L, "2522e5f0d4b34127f4a727afa04d8464545125082ca3a034274db3dd23b7bdf6"),
        spec(CHECK_G, 4_096L, "cb32b2ca0f76ce7be24b206d01f8e29b4f4adc5641ff5b8db9271168ff0b6d77"),
        spec(CHECK_REF, 245_760L, "6c40d5c7b1f289587622ac67236d42bcc0e6b9b163ebac43786fb2b1785ab2da"),
    )
    val QNN_DEC = spec(DEC_QNN, 67_713_759L, "1cde0a1dfadcc234c97e477fb77823b3582fc1e66c08b1ea691f5f50872aac36")
    val MTK_DEC = spec(DEC_MTK, 82_192_268L, "fc76bcde23037efce56c0004104bb961eebc7c2b9494921e45903e85f9cce0d6")
    val LEGAL = listOf(
        spec("LICENSE.txt", 1_065L, "8a064eada186601fc602e45feef61c6abb62246d5ae9c3764dd1fc92d946c3c6"),
        spec("NOTICE.txt", 1_245L, "0c870952de005ecdaf752e593ec3934c25cc1e54d8b54b7860fc360a309ee6ae"),
    )
    val ALL get() = COMMON + QNN_DEC + MTK_DEC + LEGAL
    val PINNED_SHA: Map<String, String> get() = ALL.associate { it.file to it.sha256 }
    /** 仓库可选包 gsv-npu 允许的路径（相对 TTS 目录，[com.taocrypt.micmask.repo.ModelRepo.TTS_PACK_FILES]） */
    val REPO_PATHS: Set<String> get() = ALL.map { "$SUBDIR/${it.file}" }.toSet()

    fun dir(ctx: Context) = File(TtsAssetStore.dir(ctx), SUBDIR)
    fun models(v: M5NpuStore.Vendor) = COMMON + (if (v == M5NpuStore.Vendor.MTK) MTK_DEC else QNN_DEC)
    fun missing(ctx: Context, v: M5NpuStore.Vendor = M5NpuStore.uiVendor()): List<M5AssetStore.Spec> =
        dir(ctx).let { d -> models(v).filter { File(d, it.file).length() != it.size } }
    /** 本机那家要的文件齐了（按钉住的大小；sha256 在导入 / 下载时已校验） */
    fun ready(ctx: Context, v: M5NpuStore.Vendor = M5NpuStore.uiVendor()) = missing(ctx, v).isEmpty()
    fun packMb(v: M5NpuStore.Vendor = M5NpuStore.uiVendor()): Long = (models(v) + LEGAL).sumOf { it.size } shr 20
    fun bytes(ctx: Context): Long = ALL.sumOf { File(dir(ctx), it.file).takeIf { f -> f.isFile }?.length() ?: 0L }

    // ---------------------------------------------------------------- 导入

    /**
     * zip 条目 / 单选文件的路径 → 相对 TTS 目录的目标（"npu/<文件名>"），不是这个包的文件返回 null。
     * 模型文件名独一无二，平铺也认；LICENSE / NOTICE / 校验样本只在路径里有 gsv/npu/ 两级目录时认（M5 的 NPU 包是 m5/npu/，不能混）。
     */
    fun importTarget(path: String): String? {
        val n = path.substringAfterLast('/')
        val dirs = path.split('/').dropLast(1).map { it.lowercase() }
        val inGsvNpu = dirs.windowed(2).any { it[0] == "gsv" && it[1] == SUBDIR }
        return when {
            n == HEAD || n == DEC_QNN || n == DEC_MTK -> "$SUBDIR/$n"
            inGsvNpu && ALL.any { it.file == n } -> "$SUBDIR/$n"
            else -> null
        }
    }

    /** 导入校验用的钉值：[dst] 在 <TTS 目录>/npu/ 下且是已知文件时返回 sha256，否则 null */
    fun pinnedSha(dst: File, ttsDir: File): String? =
        if (dst.parentFile?.absolutePath == File(ttsDir, SUBDIR).absolutePath) PINNED_SHA[dst.name] else null

    /** 删文件和编译缓存，返回释放的字节数 */
    fun delete(ctx: Context): Long {
        var b = 0L
        for (d in TtsAssetStore.candidateDirs(ctx).map { File(it, SUBDIR) } + cacheDir(ctx)) {
            if (!d.isDirectory) continue
            b += d.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            d.walkBottomUp().filter { it.isFile }.forEach { OrtLoad.dropCache(it) }
            d.deleteRecursively()
        }
        return b
    }

    // ---------------------------------------------------------------- 会话

    fun cacheDir(ctx: Context) = File(ctx.filesDir, "gsvnpu")
    private fun qnnBase(ctx: Context, arch: String) = File(cacheDir(ctx), "dec_w96.${QNN_DEC.sha256.take(8)}_${arch}_${QnnPack.VERSION}")
    private fun mtkBase(ctx: Context) = File(cacheDir(ctx), "dec_w96.mtk_${MTK_DEC.sha256.take(8)}_${MtkVocoder.VERSION}")

    /** 清掉「编译失败 / 中断 / 校验不通过 / 天玑崩溃判定」的结论（用户重新打开开关时） */
    fun clearFail(ctx: Context) { TtsNpuSessions.Mtk.clear(cacheDir(ctx)) }

    /**
     * 建 NPU dec（[TtsEngine.load] 在加载线程上调用；第一次可能要编译几分钟）：按本机芯片选骁龙 / 天玑，第一次与 fp32 参照比 SNR。
     * 不能用时抛异常（消息进日志），引擎整段走 CPU。
     */
    fun open(ctx: Context, env: OrtEnvironment): GsvNpuDec {
        val v = M5NpuStore.vendor() ?: throw IllegalStateException("本机芯片不支持（需要骁龙 8 Gen 2+ / HTP v73+ 或支持 NPU 的天玑）")
        check(ready(ctx, v)) { "没装 GSV NPU 包（缺 ${missing(ctx, v).joinToString { it.file }}）" }
        val d = dir(ctx)
        val (dec, base, failFile) = when (v) {
            M5NpuStore.Vendor.QNN -> {
                val b = qnnBase(ctx, QnnPack.deviceArch()!!)
                val (s, desc) = TtsNpuSessions.QnnCtx.open(ctx, env, File(d, DEC_QNN), b, "GSV dec NPU")
                Triple(GsvDecQnn(env, s, desc), b, TtsNpuSessions.QnnCtx.failFile(b))
            }
            M5NpuStore.Vendor.MTK -> {
                val b = mtkBase(ctx)
                val mm = TtsNpuSessions.Mtk.open(File(d, DEC_MTK), b, "GSV dec 天玑 NPU")
                val dec = try { GsvDecMtk(mm) } catch (t: Throwable) {
                    TtsNpuSessions.Mtk.markFail(b, "建输入输出缓冲失败：${t.message?.take(160)}"); mm.settled(false); mm.close()
                    throw IllegalStateException("天玑 NPU 建输入输出缓冲失败：${t.message}", t)
                }
                Triple(dec, b, TtsNpuSessions.Mtk.failFile(b))
            }
        }
        val passed = TtsNpuVerdict.passed(base)
        val res = runCatching {
            val z = readF32(File(d, CHECK_Z), CH * W); val g = readF32(File(d, CHECK_G), GDIM); val ref = readF32(File(d, CHECK_REF), W * GsvDecWindows.HOP)
            val t0 = System.nanoTime(); val y = dec.run(z, g); val ms1 = (System.nanoTime() - t0) / 1_000_000
            val t1 = System.nanoTime(); dec.run(z, g); val ms2 = (System.nanoTime() - t1) / 1_000_000
            Triple(GsvDecWindows.snr(ref, y), ms1, ms2)
        }
        val (snr, ms1, ms2) = res.getOrNull() ?: Triple(null, -1L, -1L)
        val detail = if (snr != null) "与 fp32 CPU dec 同一窗 SNR ${"%.1f".format(snr)} dB，首窗 ${ms1}ms / 再跑 ${ms2}ms · ${dec.desc}"
            else "试跑出错：${res.exceptionOrNull()?.let { LiteRtDiag.chain(it, max = 2) }}"
        val ok = if (passed && snr != null && !snr.isNaN()) {
            L.i("GSV dec=${dec.kind} 试跑：$detail（之前已校验通过）"); true
        } else TtsNpuVerdict.record(base, "GSV dec=${dec.kind}", snr, detail, failFile)
        if (dec is GsvDecMtk) dec.mm.settled(ok)
        if (!ok) {
            runCatching { dec.close() }
            if (v == M5NpuStore.Vendor.MTK) runCatching { TtsNpuSessions.Mtk.cache(base).deleteRecursively() }
            else runCatching { TtsNpuSessions.QnnCtx.ctxFile(base).delete() }
            throw IllegalStateException("GSV NPU dec 首次校验不通过：$detail")
        }
        dec.desc += " · 校验 ${"%.1f".format(snr)} dB"
        return dec
    }

    private fun readF32(f: File, n: Int): FloatArray {
        val b = f.readBytes(); require(b.size == n * 4) { "${f.name} 大小 ${b.size} ≠ ${n * 4}" }
        return FloatArray(n).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
    }
}

/** GSV dec 的一个 NPU 窗口（W=96 帧）：z 通道优先 [192][96]、g [1024] → 61440 个 32 kHz 样本。线程安全（内部加锁） */
interface GsvNpuDec : AutoCloseable {
    /** "npu-qnn" / "npu-mtk" */
    val kind: String
    var desc: String
    fun run(z: FloatArray, g: FloatArray): FloatArray
}

/** 骁龙：QNN HTP 上的 dec_w96_f16w.onnx（输入 z [1,192,96]、g [1,1024,1]，输出 audio [1,1,61440]，与 ORT 同布局） */
class GsvDecQnn(private val env: OrtEnvironment, private val s: OrtSession, override var desc: String) : GsvNpuDec {
    override val kind = "npu-qnn"
    private val zs = longArrayOf(1, GsvNpuStore.CH.toLong(), GsvNpuStore.W.toLong())
    private val gs = longArrayOf(1, GsvNpuStore.GDIM.toLong(), 1)
    @Synchronized override fun run(z: FloatArray, g: FloatArray): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(z), zs).use { zt ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(g), gs).use { gt ->
                s.run(mapOf("z" to zt, "g" to gt)).use { r ->
                    val fb = (r.get(0) as OnnxTensor).floatBuffer
                    FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        }
    override fun close() { runCatching { s.close() } }
}

/** 天玑：LiteRT 上的 dec_w96_mtk.tflite（NWC：z [1,1,96,192] 时间优先，g [1,1,1,1024]，输出 audio [1,1,61440,1]） */
class GsvDecMtk internal constructor(internal val mm: TtsNpuSessions.MtkModel) : GsvNpuDec {
    override val kind = "npu-mtk"
    override var desc: String = mm.desc
    private val zin: TensorBuffer = mm.model.createInputBuffer("z")
    private val gin: TensorBuffer = mm.model.createInputBuffer("g")
    private val out: TensorBuffer = mm.model.createOutputBuffer("audio")
    private val zt = FloatArray(GsvNpuStore.CH * GsvNpuStore.W)
    @Synchronized override fun run(z: FloatArray, g: FloatArray): FloatArray {
        val c = GsvNpuStore.CH; val w = GsvNpuStore.W
        for (ci in 0 until c) { val b = ci * w; for (t in 0 until w) zt[t * c + ci] = z[b + t] }
        zin.writeFloat(zt); gin.writeFloat(g)
        MtkVocoder.infer { mm.model.run(mapOf("z" to zin, "g" to gin), mapOf("audio" to out)) }
        return out.readFloat()
    }
    override fun close() { runCatching { zin.close() }; runCatching { gin.close() }; runCatching { out.close() }; mm.close() }
}
