package com.taocrypt.micmask

import android.content.Context
import micmask.core.PthImport
import micmask.core.QdqDequant
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipInputStream

/**
 * 文件变声用的 fp32 合成器（feat/file-vc）：<音色>_file_fp32.onnx。
 *
 * 与该音色省电档流式合成器（<音色>_stream_b50_qdq.onnx，0.55 s 档）同一张图、同样的输入输出（phone/pitch/pitchf 100 帧窗口 → 末尾 55 帧 48 kHz 波形），
 * 只是权重和计算都是 fp32。实时通道不用它（实时照旧 int8）。
 *
 * 生成时机（12-21 用户定）：
 *  - 导入 .pth 时，开关「文件模式 fp32」开着就在量化完省电档后顺手生成（权重直接来自 .pth，精度最好），进度显示「文件模式 fp32 模型」；
 *    失败不影响导入，导入完成提示写成功 / 失败。
 *  - 已导入、还没有这个文件的老音色：首次用文件变声时由 [backfill] 从 QDQ 模型反推（权重是 int8 精度，激活改 fp32），作为兜底。
 *  - 开关关掉：导入时不生成，文件变声用 int8。
 * 音色自带 <音色>_stream_fp32.onnx（官方下载的 fp32 版）时直接用它，不生成。
 */
object FileVcModels {
    const val SUFFIX = "_file_fp32.onnx"
    val FILE_RE = Regex("^(.+?)_file_fp32\\.onnx$")
    /** 文件模式用的档位：省电档 0.55 s（一次合成 55 帧，窗口切换少） */
    const val TIER = "L55"
    const val PREF_FP32 = "file_fp32"
    const val PREF_NPU_F0 = "file_npu_f0"
    /** 文件变声音高算法（RVC 音色、SVC 模型）："rmvpe"（默认）/ "astraf0"；声纹音色自带音高，不用 */
    const val PREF_F0 = "file_f0"
    const val F0_DEFAULT = "rmvpe"
    /** 只认 "astraf0"，其余按 RMVPE */
    fun f0Of(v: String?): String = if (v == "astraf0") "astraf0" else "rmvpe"
    /**
     * 「音高用 NPU」的默认值（启动读取、「恢复默认参数」重读、UiState 初值共用这一处）。
     * 阶段 B14（用户 12-23 17:06）：骁龙、天玑都改成默认关。只有界面开关 setFileNpuF0 会写 [PREF_NPU_F0]，
     * 所以存过这个设置的用户（开或关）读到的仍是自己存的值，只有没动过的才用新默认。
     */
    const val NPU_F0_DEFAULT = false
    /**
     * 「分离用 NPU」（人声分离放到 NPU 上算，[VocalSepNpu]）。默认关：用户 12-23 定的规矩，文件变声的 NPU 开关骁龙、天玑都默认关。
     * 只有界面开关 setFileSepNpu 写这个 key。
     */
    const val PREF_NPU_SEP = "file_npu_sep"
    const val NPU_SEP_DEFAULT = false
    /** 预留：合成用 NPU fp16（还没做，开关只是接口；读到 true 也按 CPU fp32 跑并在日志里写明） */
    const val PREF_NPU_SYNTH = "file_npu_synth"

    fun fileName(v: String) = v + SUFFIX
    fun enabled(ctx: Context) = Prefs.main(ctx).getBoolean(PREF_FP32, true)

    /** 一次生成的结果：ok、给人看的说明、耗时、大小；off = 开关关着没生成 */
    data class GenNote(val ok: Boolean, val text: String, val ms: Long = 0, val bytes: Long = 0, val off: Boolean = false)

    /** 导入 .pth 时的 fp32 生成结果（按音色），ViewModel 拼导入完成提示时取走 */
    val importNotes = java.util.concurrent.ConcurrentHashMap<String, GenNote>()

    /** 导入时：用已算好的 fp32 权重 + fp32 模板拼出文件模式模型，写到 [tmp]。不抛异常（含 OOM），失败返回 ok=false */
    fun genFromWeights(plan: PthImport.Plan, w: PthImport.Weights, tplF32: File, tmp: File, vid: String, tick: () -> Unit = {}): GenNote {
        val t0 = System.currentTimeMillis()
        return try {
            tmp.delete()
            PthImport.writeF32(plan, w, tplF32, tmp)
            tick()
            check(tmp.length() > 1024) { "生成的文件是空的" }
            // 能建会话才算成功（图和权重对得上）
            OrtSessionCheck.check(tmp)
            val ms = System.currentTimeMillis() - t0
            L.i("pth 导入 $vid：文件模式 fp32 模型 ${tmp.length() shr 20}MB，用时 ${ms}ms")
            GenNote(true, tr("已生成"), ms, tmp.length())
        } catch (t: Throwable) {
            tmp.delete()
            L.e("pth 导入 $vid：文件模式 fp32 模型生成失败（不影响导入，文件变声用 int8）", t)
            GenNote(false, if (t is OutOfMemoryError) tr("内存不足") else (t.message ?: t.javaClass.simpleName).take(60), System.currentTimeMillis() - t0)
        }
    }

    /** 把生成好的临时文件改名为正式文件（内部目录），删外部同名旧副本 */
    fun install(ctx: Context, tmp: File, vid: String, note: GenNote): GenNote = try {
        val dir = ModelStore.internalDir(ctx)
        val dst = File(dir, fileName(vid))
        OrtLoad.dropCache(dst)
        Files.move(tmp.toPath(), dst.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        ModelStore.dropExternal(ctx, dst.name, "文件模式 fp32")
        note
    } catch (t: Throwable) {
        L.e("文件模式 fp32 模型安装失败", t)
        tmp.delete(); GenNote(false, (t.message ?: t.javaClass.simpleName).take(60), note.ms)
    }

    /** 删掉某音色的文件模式 fp32（内部 + 外部目录），返回删掉的个数 */
    fun dropStale(ctx: Context, v: String): Int {
        var n = 0
        for (d in listOf(ModelStore.internalDir(ctx), ModelStore.externalDir(ctx))) {
            val f = File(d, fileName(v))
            if (f.isFile) { OrtLoad.dropCache(f); if (runCatching { f.delete() }.getOrDefault(false)) n++ }
        }
        if (n > 0) L.i("文件模式 fp32：删除音色 $v 的旧文件 $n 个（这次导入没生成）")
        return n
    }

    /** 本音色可用的 fp32 合成器：文件模式 fp32 优先，其次官方的流式 fp32 */
    fun fp32For(ctx: Context, v: String): File? =
        ModelStore.locate(ctx, fileName(v)) ?: ModelStore.locate(ctx, ModelStore.voiceFile(v, "micmask_stream_fp32.onnx"))

    /** int8 合成器：省电档优先（窗口切换少），没有就标准档 */
    fun int8For(ctx: Context, v: String): File? =
        ModelStore.locate(ctx, ModelStore.voiceFile(v, "micmask_stream_b50_qdq.onnx"))
            ?: ModelStore.locate(ctx, ModelStore.voiceFile(v, ModelStore.LIVE_NETG))
            ?: ModelStore.locate(ctx, ModelStore.voiceFile(v, "micmask_stream_d8.onnx"))

    /** 兼容模式（w-okada 整段模型） */
    fun compatFor(ctx: Context, v: String): File? = ModelStore.locate(ctx, ModelStore.voiceFile(v, ModelStore.COMPAT_CANON))

    /**
     * 老音色兜底：从手机导入生成的 QDQ 模型反推 fp32（见 [QdqDequant]）。先认省电档，再认标准档。
     * 不是 pthkit 模板生成的（如官方在电脑上转的音色）返回 ok=false + 原因。
     */
    fun backfill(ctx: Context, v: String, progress: (String) -> Unit): GenNote {
        val t0 = System.currentTimeMillis()
        val work = java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(), "filefp32-").toFile()
        val tmp = File(ModelStore.internalDir(ctx).also { it.mkdirs() }, ".file-fp32-$v.tmp")
        try {
            progress(tr("准备 fp32 模型"))
            // 模板与 qdq 对应：qdq 文件开头就是模板原样字节
            val cands = listOf("L55" to ModelStore.voiceFile(v, "micmask_stream_b50_qdq.onnx"), "L35" to ModelStore.voiceFile(v, ModelStore.LIVE_NETG))
                .mapNotNull { (l, n) -> ModelStore.locate(ctx, n)?.let { l to it } }
            if (cands.isEmpty()) {
                L.i("文件变声：音色 $v 补生成 fp32 跳过：没有可反推的 int8 模型（省电档 / 标准档 QDQ 都不在）")
                return GenNote(false, tr("此音色没有可反推的 int8 模型"))
            }
            val names = HashSet<String>()
            ctx.assets.open("pthkit.zip").use { a -> ZipInputStream(a.buffered()).use { z ->
                while (true) { val e = z.nextEntry ?: break
                    if (e.name.endsWith("_qdq.onnx") || e.name.endsWith("_f32.onnx") || e.name.endsWith(".plan")) { File(work, e.name).outputStream().use { z.copyTo(it) }; names += e.name } } } }
            for ((l, q) in cands) {
                val tpl = names.filter { it.endsWith("_${l}_qdq.onnx") }.map { File(work, it) }
                    .firstOrNull { t -> QdqDequant.startsWith(q, t.readBytes()) } ?: continue
                val base = tpl.name.removeSuffix("_qdq.onnx")
                progress(tr("生成 fp32 模型"))
                val plan = PthImport.parsePlan(File(work, "$base.plan").readText())
                QdqDequant.toF32(q, tpl, File(work, "${base}_f32.onnx"), plan, tmp)
                OrtSessionCheck.check(tmp)
                val ms = System.currentTimeMillis() - t0
                val note = install(ctx, tmp, v, GenNote(true, tr("已从 int8 模型补生成"), ms, tmp.length().takeIf { it > 0 } ?: 0))
                val f = ModelStore.locate(ctx, fileName(v))
                L.i("文件变声：音色 $v 补生成 fp32（反推自 ${q.name}，模板 $base）${(f?.length() ?: 0) shr 20}MB，用时 ${ms}ms")
                return note.copy(bytes = f?.length() ?: 0)
            }
            L.i("文件变声：音色 $v 补生成 fp32 跳过：${cands.joinToString("、") { it.second.name }} 与内置模板都对不上（不是手机导入 .pth 生成的，如官方在电脑上转的音色），用时 ${System.currentTimeMillis() - t0}ms")
            return GenNote(false, tr("此音色不是手机导入 .pth 生成的，无法补生成"))
        } catch (t: Throwable) {
            L.e("文件变声：音色 $v 补生成 fp32 失败", t)
            return GenNote(false, if (t is OutOfMemoryError) tr("内存不足") else (t.message ?: t.javaClass.simpleName).take(60), System.currentTimeMillis() - t0)
        } finally { tmp.delete(); work.deleteRecursively() }
    }

    /** 这个音色补生成失败过（同一份 int8 文件）就不每次都试：记 文件名\t长度 */
    fun backfillFailedBefore(ctx: Context, v: String): Boolean {
        val f = int8For(ctx, v) ?: return true
        return Prefs.main(ctx).getString("file_fp32_fail_$v", null) == "${f.name}\t${f.length()}"
    }
    fun markBackfillFailed(ctx: Context, v: String) {
        val f = int8For(ctx, v) ?: return
        Prefs.main(ctx).edit().putString("file_fp32_fail_$v", "${f.name}\t${f.length()}").apply()
    }
}

/** 生成的模型能不能被 ORT 打开（只建会话不推理，最小线程） */
internal object OrtSessionCheck {
    fun check(f: File) {
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        ai.onnxruntime.OrtSession.SessionOptions().use { so ->
            so.setIntraOpNumThreads(1)
            so.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.NO_OPT)
            env.createSession(f.absolutePath, so).use { s ->
                check("phone" in s.inputNames && "pitchf" in s.inputNames) { "生成的模型输入不对" }
            }
        }
    }
}
