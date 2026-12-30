package com.taocrypt.micmask

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import micmask.core.NpuPrepGuard
import micmask.core.OnnxSub
import micmask.core.VocalSepNpuCheck
import micmask.core.VocalSepNpuGraph
import java.io.File
import java.io.RandomAccessFile
import java.nio.FloatBuffer

/**
 * 「NPU 分离精度诊断」（开发者向）。test9（用户 12-29）：平时隐藏，只在本机正常路径的 NPU 分离校验没通过后（[VocalSepNpu.checkFailed]：
 * SNR < 20、编译 / 试跑 / 校验出错回 CPU、准备超时、天玑进程崩溃）在「分离用 NPU」下出现入口；精简成一个模式，约 3–5 分钟：
 *  - 骁龙（QNN HTP fp16，finalization 同正常路径）：原生 Gelu、as-mask、as、tanh 整图各编译运行一次（[VocalSepNpuGraph.DIAG]），
 *    可选「mask 头 GELU 留 CPU」对照（切段，[partitioned]，多约 2 分钟）；
 *  - 天玑（LiteRT + 联发科编译插件，[mtkSection]）：同样四种 GELU 写法各写一份 .tflite、加速器 NPU 编译运行；正常路径的变体（[VocalSepNpu.MTK_VARIANT]）
 *    再加 NPU 不回 CPU（disableAutoFallbackToCpu，编不过 = 有算子 APU 不支持）、LiteRT CPU（fp32，查写图本身对不对）、GPU fp16 / fp32（本机有 GPU 加速器时）。
 * 每项都和原折叠图的 ORT CPU fp32 比（两组固定样本取最小 SNR，同正常路径的校验），记单窗耗时与编译耗时；日志一行格式两边一致（「NPU 分离精度诊断 [GELU] …」）。
 * test6–test8 的逐段定位、QNN 选项组合、全部等长项去掉（真机已定位到 GELU / HTP Sigmoid，见 VocalSepNpuGraph）。
 * 诊断不读不写正常路径的结论文件、不动工作目录里的上下文 / 编译缓存（只可能多写一份 fold/npu_<变体>.onnx，和正常路径同名同内容），阈值不变；结果只进日志和弹窗。
 * 编译出的东西写 cacheDir/vsnpu-diag/，跑完删。诊断期间不能开始转换（MainViewModel 拦下）；放弃等待的编译线程记进 [VocalSepNpu.lingerAdd]。
 *
 * feat/qnn-shim（真机测试用）：骁龙再加 [SHIM] 四项——经 QNN 垫片（[QnnShim]）在首次编译时加 HTP 图配置：s5+高精度 Sigmoid（16=1）、
 * 仅 mask 头 s5+高精度 Sigmoid、as-mask+高精度 Sigmoid、原生 Gelu+关高级激活融合（15=0）。垫片不可用时这几项记「失败（垫片不可用）」，
 * 不会悄悄按不带配置的跑。每项日志多记 RTF（单窗 ÷ 窗步长 [WIN_SEC] 秒）。临时入口：长按「分离用 NPU」开关显示 / 隐藏诊断入口（[MainViewModel.sepNpuDiagForce]），
 * 校验通过的手机也能跑。诊断不影响正常路径的结论。
 * 3.0.2-alpha.3：正常路径骁龙首选改为 s5-mask + 16=1（[VocalSepQnn.PRIMARY]），回退 as-mask（[VocalSepQnn.FALLBACK]）；
 * 汇总里这两行分别标「正常路径」「垫片不可用时的回退」。汇总由 [Row] 表按计划生成：每个计划项恰好一行（成功、失败或「未跑」），开始日志列出全部计划项。
 */
internal object VocalSepNpuDiag {
    private const val TAG = "NPU 分离精度诊断"
    private const val COMPILE_TIMEOUT_MS = 180_000L

    /** 进行中时为界面进度文字，否则 null */
    val progress = MutableStateFlow<String?>(null)
    /** 最近一次诊断的结果摘要（弹窗显示），没跑过为 null */
    val summary = MutableStateFlow<String?>(null)
    @Volatile private var cancelReq = false

    fun cancel() { if (progress.value != null && !cancelReq) { cancelReq = true; L.i("$TAG：用户点了「停止诊断」") } }

    /** 本机能不能跑（骁龙在 QNN 架构表里，或天玑 + Android 12） */
    fun supported(): Boolean = VocalSepNpu.supported()

    /** 入口出现的条件：本机支持，且正常路径的 NPU 校验没通过（或诊断正在跑 / 刚跑完，让人能回去看结果）；[force] = 临时测试入口（长按开关打开） */
    fun available(ctx: Context, force: Boolean = false): Boolean = supported() && (force || progress.value != null || summary.value != null || VocalSepNpu.checkFailed(ctx))

    /** 一窗的步长（秒）：RTF = 单窗耗时 ÷ 它（相邻窗重叠 6%，每窗前进 [VocalSep.step] 个 44.1 kHz 样本，约 5.57 s） */
    val WIN_SEC: Double = micmask.core.VocalSep.step().toDouble() / micmask.core.VocalSep.SR

    /** feat/qnn-shim：骁龙经垫片加 HTP 图配置的诊断项（[cfg] = MM_QNN_GCFG） */
    class ShimItem(val v: VocalSepNpuGraph.Variant, val cfg: String)
    val SHIM = listOf(
        ShimItem(VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.SIG5), QnnShim.CFG_HPSIG),
        ShimItem(VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.SIG5, setOf("mask")), QnnShim.CFG_HPSIG),
        ShimItem(VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.AS_SPLIT, setOf("mask")), QnnShim.CFG_HPSIG),
        ShimItem(VocalSepNpuGraph.Variant(VocalSepNpuGraph.Gelu.NATIVE), QnnShim.CFG_NOFUSE),
    )
    private fun cfgLabel(cfg: String): String = when (cfg) {
        QnnShim.CFG_HPSIG -> tr("高精度 Sigmoid")
        QnnShim.CFG_NOFUSE -> tr("关激活融合")
        else -> cfg
    }

    /**
     * 预计时长。骁龙按 test8 真机（SM8650）：整图编译 41–62 秒 / 次，四种写法约 3.5–4 分钟；mask 留 CPU 切 7 段，多约 2 分钟。
     * 天玑没实测（编译耗时未知），按同样规模估
     */
    fun estimate(maskCpu: Boolean): String = when {
        VocalSepNpu.mtk() -> tr("约 3–5 分钟（天玑未实测，以实际为准）")
        maskCpu -> tr("约 12 分钟")
        else -> tr("约 10 分钟")
    }

    /** 骁龙诊断项在正常路径里的角色（汇总标注）：首选 / 回退 / 无 */
    fun roleOf(v: VocalSepNpuGraph.Variant, cfg: String?): String? = when {
        v.tag == VocalSepQnn.PRIMARY.v.tag && cfg == VocalSepQnn.PRIMARY.cfg -> tr("正常路径")
        v.tag == VocalSepQnn.FALLBACK.v.tag && cfg == VocalSepQnn.FALLBACK.cfg -> tr("垫片不可用时的回退")
        else -> null
    }

    /** 骁龙诊断计划的一项（汇总一行）：[cfg] 非空 = 经垫片加 HTP 图配置 */
    class Row(val v: VocalSepNpuGraph.Variant, val cfg: String?) {
        val tag: String get() = v.tag + (cfg?.let { "+g" + it.replace("=", "") } ?: "")
    }
    /** 骁龙诊断计划（顺序即汇总顺序）：DIAG 四种 + SHIM 四种 */
    fun qnnPlan(): List<Row> = VocalSepNpuGraph.DIAG.map { Row(it, null) } + SHIM.map { Row(it.v, it.cfg) }

    /** 汇总：按计划每项一行，没有结果的记「未跑」（纯逻辑，单测 VocalSepNpuDiagTest） */
    fun table(plan: List<String>, done: Map<String, String>, notRun: (String) -> String): List<String> = plan.map { done[it] ?: notRun(it) }

    private class Stop(msg: String) : Exception(msg)

    private class Out(val data: FloatArray, val shape: LongArray)
    private class Q(val outs: List<Map<String, Out>>, val compileMs: Long, val runMs: Long, val ctxSum: String)

    /** [maskCpu]：骁龙加「mask 头 GELU 留 CPU」对照（天玑忽略） */
    fun run(ctx: Context, maskCpu: Boolean) {
        if (progress.value != null) return
        cancelReq = false
        summary.value = null
        progress.value = tr("准备诊断…")
        val tmp = File(ctx.cacheDir, "vsnpu-diag")
        val lines = ArrayList<String>()
        val t0 = System.currentTimeMillis()
        try {
            if (!supported()) throw Stop(tr("这台手机不支持「分离用 NPU」"))
            if (!VocalSepStore.ready(ctx)) throw Stop(tr("先下载或导入标准档人声分离模型"))
            if (VocalSepNpu.lingeringCount() > 0) throw Stop(tr("上次的 NPU 准备还在后台进行，等它结束或重启 App 后再诊断"))
            val mtk = VocalSepNpu.mtk()
            val qnnDir = if (mtk) null else VocalSepNpu.qnnLoad(ctx)
            val env = OrtEnvironment.getEnvironment()
            val tpl = VocalSepStore.template(ctx)
            val dir = VocalSepNpu.workDir(ctx)
            progress.value = tr("常量折叠…")
            val folded = VocalSepNpu.fold(env, tpl, dir).first
            tmp.deleteRecursively(); tmp.mkdirs()
            val m0 = OnnxSub.parse(folded.readBytes())
            val dev = if (mtk) "${MtkVocoder.soc()} · LiteRT ${MtkVocoder.VERSION}" else "${QnnPack.deviceSoc() ?: "?"} · ${QnnPack.deviceArch()} · QNN ${QnnPack.VERSION}"
            L.i("$TAG：开始（${if (mtk) "天玑" else "骁龙"}，${if (mtk) "GELU 写法 " + VocalSepNpuGraph.DIAG.joinToString("/") { it.tag } else "计划 " + qnnPlan().joinToString("/") { it.tag }}" +
                (if (!mtk && maskCpu) " + mask 留 CPU" else "") + "，预计 ${estimate(maskCpu)}）$dev · ORT ${env.version} · 模板 ${VocalSepNpu.tplTagNow()} 图 g${VocalSepNpu.GRAPH}，" +
                "折叠图 ${m0.nodes.size} 个节点；正常路径${if (mtk) "图变体 ${VocalSepNpu.variantNow().tag}（${VocalSepNpu.variantNow().label}）" else "方案 ${VocalSepQnn.PRIMARY.tag}（${VocalSepQnn.PRIMARY.v.label} + 图配置 ${VocalSepQnn.PRIMARY.cfg}），回退 ${VocalSepQnn.FALLBACK.tag}"}；临时目录 ${tmp.path}（跑完删除）；不改正常路径的结论文件")
            RandomAccessFile(File(folded.path + ".data"), "r").use { raf ->
                val rd: (OnnxSub.Ext) -> ByteArray = { e ->
                    val n = if (e.length >= 0) e.length.toInt() else (raf.length() - e.offset).toInt()
                    ByteArray(n).also { synchronized(raf) { raf.seek(e.offset); raf.readFully(it) } }
                }
                if (mtk) mtkSection(env, tmp, folded, m0, rd, lines)
                else qnnSection(env, qnnDir!!, tmp, m0, rd, maskCpu, lines)
            }
            val head = tr("诊断完成，用时 {0} 秒。详细结果已写进日志（搜「{1}」），可导出日志发给开发者。", (System.currentTimeMillis() - t0) / 1000, TAG)
            summary.value = head + "\n\n" + lines.joinToString("\n")
            L.i("$TAG：完成，用时 ${(System.currentTimeMillis() - t0) / 1000} 秒\n" + lines.joinToString("\n"))
        } catch (e: Throwable) {
            val why = when (e) { is Stop -> e.message ?: ""; is VocalSepNpu.Unavailable -> e.message ?: ""; else -> e.message?.take(120) ?: e.javaClass.simpleName }
            if (e is Stop || e is VocalSepNpu.Unavailable) L.w("$TAG：停止：$why") else L.e("$TAG：出错", e)
            summary.value = tr("诊断没有跑完：{0}", why) + (if (lines.isNotEmpty()) "\n\n" + tr("已完成的部分：") + "\n" + lines.joinToString("\n") else "") +
                "\n\n" + tr("详细结果已写进日志（搜「{0}」）。", TAG)
        } finally {
            tmp.deleteRecursively()
            progress.value = null
            cancelReq = false
        }
    }

    // ---------------------------------------------------------------- 会话

    private fun cpuOpts() = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT); setIntraOpNumThreads(4); setInterOpNumThreads(1)
    }

    /** [cfg] 非空：首次编译经 QNN 垫片加 HTP 图配置（backend_path 指向垫片） */
    private fun qnnOpts(qnnDir: File, fp16: String, fin: String, gen: File?, cfg: String? = null) = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(2); setInterOpNumThreads(1)
        addQnn(mapOf(
            "backend_path" to QnnShimUse.backend(qnnDir, cfg),
            "htp_performance_mode" to "burst",
            "enable_htp_fp16_precision" to fp16,
            "htp_graph_finalization_optimization_mode" to fin,
        ))
        if (gen != null) {
            addConfigEntry("ep.context_enable", "1")
            addConfigEntry("ep.context_file_path", gen.absolutePath)
            addConfigEntry("ep.context_embed_mode", "1")
        }
    }

    /** 跑一次：[inputs] 名 → 张量，返回 [outNames] 的结果（拷贝） */
    private fun runOnce(env: OrtEnvironment, s: OrtSession, inputs: Map<String, Out>, outNames: List<String>): Map<String, Out> {
        val ts = inputs.mapValues { (_, v) -> OnnxTensor.createTensor(env, FloatBuffer.wrap(v.data), v.shape) }
        try {
            s.run(ts).use { r ->
                return outNames.associateWith { n ->
                    val t = r.get(n).orElseThrow { IllegalStateException("没有输出 $n") } as OnnxTensor
                    if (t.info.type != OnnxJavaType.FLOAT) throw Stop("输出 $n 不是 float（${t.info.type}）")
                    val fb = t.floatBuffer; val a = FloatArray(fb.remaining()); fb.get(a); Out(a, t.info.shape)
                }
            }
        } finally { ts.values.forEach { it.close() } }
    }

    private fun cpuRun(env: OrtEnvironment, model: ByteArray, xs: List<Map<String, Out>>, outNames: List<String>): List<Map<String, Out>> =
        cpuOpts().use { so -> env.createSession(model, so).use { s -> xs.map { runOnce(env, s, it, outNames) } } }

    /**
     * 在 HTP 上编译 [model]（独立线程，最多等 [timeoutMs]，可停止），上下文写临时目录，再从上下文加载，对每组输入各跑一次（先热身一次）。
     * 放弃等待时原生编译线程留在后台：记进 [VocalSepNpu.lingerAdd]，它结束后删掉自己写的文件，然后抛 [Stop] 结束整个诊断。
     */
    private fun qnnRun(env: OrtEnvironment, qnnDir: File, tmp: File, label: String, model: ByteArray, fp16: String, fin: String, timeoutMs: Long,
                       xs: List<Map<String, Out>>, outNames: List<String>, cfg: String? = null, tick: (Long) -> Unit): Q {
        val ctxF = File(tmp, "d${System.nanoTime()}.ctx.onnx")
        // feat/qnn-shim：带图配置的项要求垫片就绪，否则直接算失败（不悄悄按不带配置的跑）
        if (cfg != null && QnnShim.shimPath(qnnDir) == null) throw IllegalStateException("QNN 垫片不可用：${QnnShim.broken ?: "?"}")
        val r = NpuPrepGuard.await("vsnpu-diag", timeoutMs = timeoutMs, cancelled = { cancelReq }, onTick = tick,
            onLate = { res, ms ->
                VocalSepNpu.lingerDone(); ctxF.delete()
                L.i("$TAG：放弃等待的编译（$label）在开始后 ${ms / 1000} 秒${if (res.isSuccess) "完成" else "以失败结束：" + res.exceptionOrNull()?.message?.take(120)}，文件已删")
            }) {
            QnnShimUse.compile(cfg, "$TAG $label 编译") { qnnOpts(qnnDir, fp16, fin, ctxF, cfg).use { so -> env.createSession(model, so).close() } }
            if (!ctxF.isFile || ctxF.length() == 0L) throw IllegalStateException("没生成 QNN 上下文文件")
        }
        val compileMs = when (r) {
            is NpuPrepGuard.Outcome.Done -> r.waitedMs
            is NpuPrepGuard.Outcome.Failed -> { ctxF.delete(); throw r.error }
            is NpuPrepGuard.Outcome.Abandoned -> {
                VocalSepNpu.lingerAdd()
                throw Stop(if (r.kind == NpuPrepGuard.KIND_TIMEOUT) tr("「{0}」编译超过 {1} 秒，诊断到此为止（编译线程留在后台跑完）", label, timeoutMs / 1000)
                    else tr("已停止"))
            }
        }
        val sum = QnnHubert.ctxSummaryOf(ctxF)
        try {
            return qnnOpts(qnnDir, fp16, fin, null).use { so ->
                QnnShim.locked(null, "$TAG $label 加载") { env.createSession(ctxF.absolutePath, so) }.use { s ->
                    runOnce(env, s, xs.first(), outNames)
                    var best = Long.MAX_VALUE
                    val outs = xs.map { x -> val a = System.nanoTime(); val o = runOnce(env, s, x, outNames); best = minOf(best, (System.nanoTime() - a) / 1_000_000); o }
                    Q(outs, compileMs, best, sum)
                }
            }
        } finally { ctxF.delete() }
    }

    private fun stat(ref: FloatArray, got: FloatArray): String {
        var mx = 0f; var bad = 0; var err = 0f
        for (i in ref.indices) { mx = maxOf(mx, kotlin.math.abs(ref[i])); val g = got[i]; if (!g.isFinite()) bad++ else err = maxOf(err, kotlin.math.abs(g - ref[i])) }
        return "参考最大绝对值 %.4g，NPU 非有限值 %d 个，最大误差 %.4g".format(mx, bad, err)
    }
    private fun db(s: Double) = if (s.isNaN()) "NaN" else "%.1f".format(s)
    private fun check() { if (cancelReq) throw Stop(tr("已停止")) }

    private fun spec(seed: Long) = mapOf("spec" to Out(VocalSepNpuCheck.sampleSpec(seed), longArrayOf(1, 4, micmask.core.VocalSep.BINS.toLong(), micmask.core.VocalSep.FRAMES.toLong())))

    /**
     * 一组结果：日志一行（SNR 各组、编译、单窗、额外信息、误差统计；骁龙 / 天玑同一格式）+ 弹窗摘要一行（SNR、单窗、编译、[tail]：QNN 分区数或天玑加速器）。
     * 单窗 = 热身后两组样本各跑一次取最小（含拷入拷出）
     */
    private fun reportLine(refs: List<FloatArray>, label: String, outs: List<FloatArray>, compileMs: Long, runMs: Long, extra: String, tail: String, lines: MutableList<String>) {
        val ss = refs.indices.map { VocalSepNpuCheck.snrDb(refs[it], outs[it]) }
        val worst = if (ss.any { it.isNaN() }) Double.NaN else ss.min()
        val rtf = "%.3f".format(runMs / 1000.0 / WIN_SEC)
        L.i("$TAG [GELU] $label：SNR ${db(worst)} dB（${ss.joinToString("/") { db(it) }}），编译 ${compileMs}ms，单窗 ${runMs}ms，RTF $rtf（窗步长 ${"%.2f".format(WIN_SEC)} s），$extra，${stat(refs[0], outs[0])}")
        lines += tr("{0}：SNR {1} dB，单窗 {2} ms，RTF {3}，编译 {4} 秒，{5}", label, db(worst), runMs, rtf, compileMs / 1000, tail)
    }

    private fun failLine(label: String, e: Throwable, lines: MutableList<String>) {
        L.e("$TAG [GELU] $label：失败", e)
        lines += "%s：%s".format(label, tr("失败（{0}）", QnnHubert.qnnErrName(e.message).ifEmpty { e.message?.take(60) ?: e.javaClass.simpleName }))
    }

    /** 界面用的写法名（与 [VocalSepNpuGraph.Gelu.label] 同义，日志里用 label 原文） */
    fun geluLabel(g: VocalSepNpuGraph.Gelu): String = when (g) {
        VocalSepNpuGraph.Gelu.NATIVE -> tr("原生 Gelu（QNN 融合）")
        VocalSepNpuGraph.Gelu.SIG5 -> tr("x·sigmoid(五次)")
        VocalSepNpuGraph.Gelu.SIGTANH -> tr("x·sigmoid(三次)＝tanh 近似")
        VocalSepNpuGraph.Gelu.TANH -> tr("tanh 近似")
        VocalSepNpuGraph.Gelu.SIG1702 -> tr("x·sigmoid(1.702x)")
        VocalSepNpuGraph.Gelu.AS_SPLIT -> tr("A&S 7.1.26（relu 拆分）")
        VocalSepNpuGraph.Gelu.AS_SIGN -> tr("A&S 7.1.26（sign 写法）")
        VocalSepNpuGraph.Gelu.BRK -> tr("保持 Erf、打断融合")
    }

    /** test8：界面用的变体名（含混合变体：只改某区域 + 其余写法） */
    fun variantLabel(v: VocalSepNpuGraph.Variant): String = geluLabel(v.gelu) + (v.only?.let { o ->
        tr("（只改 {0}，其余 {1}）", o.sorted().joinToString("/"), geluLabel(v.rest)) } ?: "")

    private data class P(val outs: List<FloatArray>, val compileMs: Long, val runMs: Long, val extra: String)

    // ---------------------------------------------------------------- 骁龙

    /**
     * 各写法从原折叠图 [m0] 出发、和原图整图 ORT CPU fp32 比（近似写法自身的误差也算在内，同正常路径的校验）。
     * test8 真机（observed）：原生 15.3 / 105 ms、as-mask 29.1 / 118、as 30.9 / 211、tanh 24.1 / 160、mask 留 CPU 31.4 / 289。
     */
    private fun qnnSection(env: OrtEnvironment, qnnDir: File, tmp: File, m0: OnnxSub.Model, rd: (OnnxSub.Ext) -> ByteArray, maskCpu: Boolean, lines: MutableList<String>) {
        val inName = m0.inputs.firstOrNull()?.name ?: "spec"
        val outName = m0.outputs.first()
        val xs = VocalSepNpuCheck.SEEDS.map { mapOf(inName to spec(it).getValue("spec")) }
        progress.value = tr("计算 CPU 参考…")
        val full0 = OnnxSub.build(m0, m0.nodes.indices.toList(), OnnxSub.graphInputs(m0), m0.outputs, rd)
        val refs = cpuRun(env, full0, xs, listOf(outName)).map { it.getValue(outName).data }
        lines += tr("【骁龙 QNN HTP fp16】（整图，两组固定样本取最小 SNR，和原图 ORT CPU fp32 比，finalization={0}）", VocalSepQnn.FINALIZE)
        L.i("$TAG [GELU]：原折叠图 ${m0.nodes.size} 个节点、GELU ${VocalSepNpuGraph.gelus(m0).size} 处；HTP fp16=1 finalization=${VocalSepQnn.FINALIZE}；和原图整图 ORT CPU fp32 比，两组样本取最小")
        val plan = qnnPlan()
        val total = plan.size + if (maskCpu) 1 else 0
        L.i("$TAG [GELU]：计划 ${plan.joinToString("、") { it.tag }}${if (maskCpu) " + mask 留 CPU" else ""}；QNN 垫片 ${QnnShim.status()}")
        // 每项的汇总行先放表里，最后按计划顺序写进 lines（停止 / 超时时没跑到的记「未跑」，不会漏行）
        val done = LinkedHashMap<String, String>()
        fun flush() { lines += table(plan.map { it.tag }, done) { t -> tr("{0}：未跑", labelOf(plan.first { it.tag == t })) } }
        try {
            for ((i, row) in plan.withIndex()) {
                check()
                val label = labelOf(row)
                val head = tr("诊断 {0}/{1}：{2}", i + 1, total, label)
                progress.value = head
                val sink = ArrayList<String>()
                runCatching {
                    val r = VocalSepNpuGraph.apply(m0, row.v)
                    val model = OnnxSub.build(r.model, r.model.nodes.indices.toList(), OnnxSub.graphInputs(r.model), r.model.outputs, rd)
                    val q = qnnRun(env, qnnDir, tmp, label, model, "1", VocalSepQnn.FINALIZE, COMPILE_TIMEOUT_MS, xs, listOf(outName), row.cfg) { ms -> progress.value = head + "\n" + tr("编译中，已等待 {0} 秒", ms / 1000) }
                    q to ("改写 ${r.count} 处，${r.model.nodes.size} 个节点，" +
                        (row.cfg?.let { "HTP 图配置 $it（${QnnShim.describe(it)}，经垫片），" } ?: "") + q.ctxSum)
                }.onSuccess { (q, extra) -> reportLine(refs, label, q.outs.map { o -> o.getValue(outName).data }, q.compileMs, q.runMs, extra, partsOf(extra), sink) }
                 .onFailure { e -> if (e is Stop) throw e; failLine(label, e, sink) }
                sink.firstOrNull()?.let { done[row.tag] = it }
            }
        } finally { flush() }
        if (!maskCpu) return
        check()
        val set = VocalSepNpuGraph.gelus(m0).filter { it.region == "mask" }.flatMap { it.nodes }.toSet()
        if (set.isNotEmpty()) {
            val label = tr("GELU 只在 {0} 留 CPU（其余原生 Gelu）", "mask")
            progress.value = tr("诊断 {0}/{1}：{2}", total, total, label)
            runCatching { partitioned(env, qnnDir, tmp, m0, rd, label, set, xs, outName) }
                .onSuccess { (outs, c, r, extra) -> reportLine(refs, label, outs, c, r, extra, partsOf(extra), lines) }
                .onFailure { e -> if (e is Stop) throw e; failLine(label, e, lines) }
        }
    }

    /** 骁龙诊断项的界面名：写法 [+ 图配置] [标记]（正常路径 / 回退另加角色） */
    private fun labelOf(row: Row): String = variantLabel(row.v) + (row.cfg?.let { " + " + cfgLabel(it) } ?: "") + " [${row.tag}]" +
        (roleOf(row.v, row.cfg)?.let { "（$it）" } ?: "")

    private fun partsOf(extra: String): String = tr("QNN 分区 {0}",
        Regex("QNN 分区 (\\d+) 个").find(extra)?.groupValues?.get(1) ?: Regex("共 (\\d+) 个 QNN 分区").find(extra)?.groupValues?.get(1) ?: "?")

    // ---------------------------------------------------------------- 天玑

    private class Acc(val label: String, val tag: String, val opts: () -> CompiledModel.Options)

    /**
     * 天玑：四种写法各写一份 .tflite（[VocalSepNpu.npuGraph] 改写 + [VocalSepTflite]），加速器 NPU 编译、运行；正常路径的变体再试 NPU 不回 CPU、
     * LiteRT CPU（fp32，参考写图是否正确：应远高于阈值）、GPU fp16 / fp32（本机 LiteRT 报告有 GPU 加速器时；APK 里没带 GPU 加速器库时不会有）。
     * LiteRT 2.4.2 Kotlin 接口没有联发科 NPU 的精度选项（[VocalSepMtk.PRECISION_NOTE]），所以 NPU 只有「允许 / 不允许回 CPU」两种。未经天玑真机验证。
     */
    private fun mtkSection(env: OrtEnvironment, tmp: File, folded: File, m0: OnnxSub.Model, rd: (OnnxSub.Ext) -> ByteArray, lines: MutableList<String>) {
        val lib = MtkVocoder.libDir() ?: throw Stop(tr("找不到 LiteRT 联发科库"))
        val inName = m0.inputs.firstOrNull()?.name ?: "spec"
        val outName = m0.outputs.first()
        val xs = VocalSepNpuCheck.SEEDS.map { mapOf(inName to spec(it).getValue("spec")) }
        progress.value = tr("计算 CPU 参考…")
        val refs = cpuOpts().use { so -> env.createSession(folded.absolutePath, so).use { s -> xs.map { runOnce(env, s, it, listOf(outName)).getValue(outName).data } } }
        val accs = runCatching { val c = File(tmp, "probe").apply { mkdirs() }
            Environment.create(MtkVocoder.CacheCtx(c), envOpts(lib), true).use { VocalSepMtk.accels(it) } }.getOrDefault("?")
        val gpu = accs.contains("GPU")
        val def = VocalSepNpu.MTK_VARIANT
        val npu = Acc(tr("NPU（允许回 CPU）"), "npu") { CompiledModel.Options(Accelerator.NPU) }
        val extra = buildList {
            add(Acc(tr("NPU（不回 CPU）"), "npu-strict") { CompiledModel.Options(Accelerator.NPU).disableAutoFallbackToCpu() })
            add(Acc(tr("LiteRT CPU fp32"), "cpu") { CompiledModel.Options(Accelerator.CPU) })
            if (gpu) for ((p, nm) in listOf(CompiledModel.GpuOptions.Precision.FP16 to "fp16", CompiledModel.GpuOptions.Precision.FP32 to "fp32"))
                add(Acc(tr("GPU {0}", nm), "gpu-$nm") { CompiledModel.Options(Accelerator.GPU).apply { gpuOptions = CompiledModel.GpuOptions(precision = p) } })
        }
        lines += tr("【天玑 LiteRT】（整图，两组固定样本取最小 SNR，和原图 ORT CPU fp32 比；可用加速器 {0}；NPU 精度由联发科编译插件决定）", accs)
        L.i("$TAG [GELU]：天玑 LiteRT ${MtkVocoder.VERSION}，可用加速器 $accs；${VocalSepMtk.PRECISION_NOTE}；原折叠图 ${m0.nodes.size} 个节点、GELU ${VocalSepNpuGraph.gelus(m0).size} 处；" +
            "各写法 NPU，正常路径变体 ${def.tag} 另加 ${extra.joinToString("/") { it.tag }}；和原图整图 ORT CPU fp32 比，两组样本取最小")
        val plan = VocalSepNpuGraph.DIAG.flatMap { v -> listOf(v to npu) + (if (v.tag == def.tag) extra.map { v to it } else emptyList()) }
        var lastV: String? = null; var tfl: File? = null; var tline = ""
        for ((i, pv) in plan.withIndex()) {
            check()
            val (v, acc) = pv
            val label = variantLabel(v) + " [${v.tag}] · " + acc.label
            val head = tr("诊断 {0}/{1}：{2}", i + 1, plan.size, label)
            progress.value = head
            runCatching {
                if (lastV != v.tag) {
                    tfl?.delete(); tfl = null; lastV = v.tag
                    val f = File(tmp, "v_${v.tag}.tflite")
                    val (src, _) = VocalSepNpu.npuGraph(folded, v)
                    val st = VocalSepTflite.write(src, f)
                    tline = with(VocalSepTflite) { st.line() }
                    tfl = f
                }
                val f = tfl ?: throw IllegalStateException("没写出 .tflite")
                mtkRun(lib, tmp, label, f, acc, xs.map { it.getValue(inName).data }) { ms -> progress.value = head + "\n" + tr("编译中，已等待 {0} 秒", ms / 1000) }
            }.onSuccess { (outs, c, r, nat) ->
                reportLine(refs, label, outs, c, r, "加速器 ${acc.tag}（${if (acc.tag == "npu") "LiteRT 默认，NPU 不支持的算子回 CPU" else acc.label}），" +
                    (if (acc.tag.startsWith("npu")) VocalSepMtk.PRECISION_NOTE + "，" else "") + ".tflite $tline，LiteRT 原生单次 ${nat}ms", acc.label, lines)
            }.onFailure { e -> if (e is Stop) throw e; failLine(label, e, lines); MtkVocoder.nativeLogTail().takeIf { it.isNotEmpty() }?.let { L.w("$TAG：LiteRT 原生日志：$it") } }
        }
        tfl?.delete()
    }

    private fun envOpts(lib: String) = mapOf(Environment.Option.DispatchLibraryDir to lib, Environment.Option.CompilerPluginLibraryDir to lib)

    private data class MR(val outs: List<FloatArray>, val compileMs: Long, val runMs: Long, val nativeMs: Long)

    /** 天玑：编译（独立线程，可停止 / 超时，编译缓存写临时目录）→ 热身一次 → 两组输入各跑一次，单窗取最小 */
    private fun mtkRun(lib: String, tmp: File, label: String, tfl: File, acc: Acc, xs: List<FloatArray>, tick: (Long) -> Unit): MR {
        val cache = File(tmp, "c${System.nanoTime()}").apply { mkdirs() }
        val r = NpuPrepGuard.await("vsnpu-diag", timeoutMs = COMPILE_TIMEOUT_MS, cancelled = { cancelReq }, onTick = tick,
            onLate = { res, ms ->
                VocalSepNpu.lingerDone()
                res.getOrNull()?.let { (e2, m2) -> runCatching { m2.close() }; runCatching { e2.close() } }
                cache.deleteRecursively()
                L.i("$TAG：放弃等待的编译（$label）在开始后 ${ms / 1000} 秒${if (res.isSuccess) "完成" else "以失败结束：" + res.exceptionOrNull()?.message?.take(120)}，文件已删")
            }) {
            val held = MtkVocoder.loadGate(true, TAG)
            try {
                val e = Environment.create(MtkVocoder.CacheCtx(cache), envOpts(lib), true)
                val m = try { CompiledModel.create(tfl.path, acc.opts(), e) } catch (t: Throwable) { runCatching { e.close() }; throw t }
                e to m
            } finally { MtkVocoder.unloadGate(held) }
        }
        val (e, m) = when (r) {
            is NpuPrepGuard.Outcome.Done -> r.value
            is NpuPrepGuard.Outcome.Failed -> { cache.deleteRecursively(); throw r.error }
            is NpuPrepGuard.Outcome.Abandoned -> {
                VocalSepNpu.lingerAdd()
                throw Stop(if (r.kind == NpuPrepGuard.KIND_TIMEOUT) tr("「{0}」编译超过 {1} 秒，诊断到此为止（编译线程留在后台跑完）", label, COMPILE_TIMEOUT_MS / 1000)
                    else tr("已停止"))
            }
        }
        val compileMs = (r as NpuPrepGuard.Outcome.Done).waitedMs
        try {
            val be = VocalSepMtk.Be(e, m, Any(), "", 0)
            try {
                be.run(xs.first())
                var best = Long.MAX_VALUE; var nat = Long.MAX_VALUE
                val outs = xs.map { x ->
                    val a = System.nanoTime(); val o = be.run(x).copyOf()
                    best = minOf(best, (System.nanoTime() - a) / 1_000_000); nat = minOf(nat, m.lastNativeInferenceDurationNanoseconds / 1_000_000); o
                }
                return MR(outs, compileMs, best, nat)
            } finally { be.close() }
        } catch (t: Throwable) { runCatching { m.close() }; runCatching { e.close() }; throw t }
        finally { cache.deleteRecursively() }
    }

    /**
     * [cpuSet] 里的节点留 CPU：按拓扑序切段，一段一段处理（编译 / 建会话 → 两组输入各跑 → 关掉），中间张量按名字放在每组输入自己的表里。
     * QNN 段的输入形状取自前面段的实际输出（HTP 要静态形状）。单窗耗时 = 各段单次耗时之和（QNN 段取热身后的一次，CPU 段同样）。
     */
    private fun partitioned(env: OrtEnvironment, qnnDir: File, tmp: File, m: OnnxSub.Model, rd: (OnnxSub.Ext) -> ByteArray, label: String,
                            cpuSet: Set<Int>, xs: List<Map<String, Out>>, outName: String): P {
        val segs = OnnxSub.segments(m) { it.idx in cpuSet }
        val nq = segs.count { !it.cpu }
        L.i("$TAG [GELU] $label：${cpuSet.size} 个节点留 CPU，切成 ${segs.size} 段（QNN $nq 段，CPU ${segs.size - nq} 段）")
        val envs = xs.map { HashMap(it) }
        var compile = 0L; var run = 0L; var parts = 0; var cpuNodes = 0; var qi = 0
        for ((si, sg) in segs.withIndex()) {
            check()
            val ins = sg.inputs.map { n -> val o = envs[0][n] ?: throw IllegalStateException("段 $si 缺输入 $n"); OnnxSub.In(n, 1, if (sg.cpu) null else o.shape) }
            val model = OnnxSub.build(m, sg.nodes, ins, sg.outputs, rd)
            val inputsPer = envs.map { e -> sg.inputs.associateWith { e.getValue(it) } }
            val res: List<Map<String, Out>> = if (sg.cpu) {
                cpuNodes += sg.nodes.size
                cpuOpts().use { so -> env.createSession(model, so).use { s ->
                    val r = inputsPer.map { runOnce(env, s, it, sg.outputs) }
                    val a = System.nanoTime(); runOnce(env, s, inputsPer[0], sg.outputs); run += (System.nanoTime() - a) / 1_000_000
                    r
                } }
            } else {
                qi++
                val head = tr("{0}（QNN 段 {1}/{2}）", label, qi, nq)
                progress.value = head
                val q = qnnRun(env, qnnDir, tmp, "$label 段 $si", model, "1", VocalSepQnn.FINALIZE, COMPILE_TIMEOUT_MS, inputsPer, sg.outputs) { ms ->
                    progress.value = head + "\n" + tr("编译中，已等待 {0} 秒", ms / 1000)
                }
                compile += q.compileMs; run += q.runMs
                Regex("QNN 分区 (\\d+) 个，CPU 节点 (\\d+) 个").find(q.ctxSum)?.let { mm -> parts += mm.groupValues[1].toInt(); cpuNodes += mm.groupValues[2].toInt() }
                q.outs
            }
            res.forEachIndexed { k, r -> envs[k].putAll(r) }
            // 后面不再用的张量放掉，省内存
            val later = HashSet<String>(); segs.drop(si + 1).forEach { later += it.inputs }
            envs.forEach { e -> e.keys.retainAll { it in later || it == outName } }
        }
        return P(envs.map { it.getValue(outName).data }, compile, run, "QNN 段 $nq 个（共 $parts 个 QNN 分区），留 CPU 的节点 $cpuNodes 个")
    }
}
