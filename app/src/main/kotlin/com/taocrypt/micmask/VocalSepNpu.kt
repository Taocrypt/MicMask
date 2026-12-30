package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import micmask.core.NpuPrepGuard
import micmask.core.VocalSepNpuCheck
import micmask.core.VocalSepNpuGraph
import java.io.File

/**
 * 文件变声「分离人声和伴奏」上 NPU（界面开关「分离用 NPU」，默认关）。两条路：
 *  - 骁龙：[VocalSepQnn]，ORT 会话加 QNN EP（HTP、fp16、上下文缓存），照 [QnnRmvpe] / [SvcNpu]；QNN 库用 AI 变声页下载的 NPU 组件（不进 APK）；
 *  - 天玑：[VocalSepMtk]，在手机上把图写成 .tflite（[VocalSepTflite]），LiteRT CompiledModel + 联发科编译插件 fp16，照 [MtkHubert]。**未经天玑真机验证。**
 *
 * 共同的第一步是常量折叠（[fold]）：APK 里的模板（不含权重，GPL-3.0）有 3015 个节点，大多是导出时留下的形状计算（Constant / Unsqueeze /
 * Concat），权重按外部数据偏移读同目录的 .pte。用 ORT CPU 以 BASIC 级别打开一次，把优化后的图存成 folded.onnx + folded.onnx.data
 * （944 个节点、15 种算子、全静态形状，BN 已并进 Conv）。折叠结果含权重的变换（来自用户自己的 .pte，非商用），**只放 filesDir，不进 APK / 仓库**；
 * 模板本身、模板里指向 .pte 的外部数据偏移都不动。为什么不在构建期折叠：折叠出的常量是权重算出来的，放进仓库就等于分发权重。
 *
 * 目录：filesDir/vocalsep/npu/<.pte 大小>_<修改时间>_v<versionCode>_g<[GRAPH]>_t<[tplTag]>/，模型重新导入、App 升级或模板改动就换目录（旧目录删掉）：
 *  fold/folded.onnx(.data)、fold/sep.vsnpu_qnn_<架构>_<QNN 版本>_o<finalization>_t<模板标签>.ctx.onnx、sep.vsnpu_qnn_….json、sep.vsnpu_mtk_<LiteRT 版本>.tflite / .cache / .json。
 *
 * test5（test4 真机 V2329A / SM8650 / V75：编译 53.6 s 完成、1 个 QNN 分区、0 个 CPU 节点、单窗 106 ms，但校验 15.6 / 16.2 dB 回 CPU）：
 * 沙箱用真实权重做 fp16 模拟定位到模板里手写的 LayerNorm（attn_norm="ln_manual"）：(x-mean)² 最大约 2.1e5，超过 fp16 上限 65504，方差溢出。
 * 模板改成先乘 1/32 再平方（[GRAPH] = 2），CPU 输出逐位不变；模拟（GELU 按 QNN EP 融合成原生 Gelu）合成样本 35.9 / 35.6 dB、真实音乐（MUSDB 11 首 20 窗）最低 37 dB。
 *
 * test7（test6 真机诊断：逐段 SNR 从 dec1 48 dB 掉到 mask 28、整图 15.3；GELU 切段留 CPU 35.7 dB，其余选项不变）：骁龙 QNN 改用图变体
 * [NPU_VARIANT]（[npuGraph]，GELU 写成 x·sigmoid(五次多项式)，避开 QNN EP gelu_fusion 融成的原生 Gelu），[GRAPH] = 3，结论 tpl 带变体标签。
 * test8（test7 真机诊断：s5 / 原生 Gelu / 所有 Sigmoid 写法都是 15.3 dB，A&S relu 拆分 30.9 dB 单分区）：默认变体改为 as（[VocalSepNpuGraph.DEFAULT]），
 * 变体标签进 QNN 上下文名和结论 tpl（_as），test7 的 _s5 结论 / 上下文不再被读到，重新编译校验；[GRAPH] 不变（折叠图不用重做）。
 *
 * 校验：首次用两组固定种子样本窗（[VocalSepNpuCheck.sampleSpec]）和同一进程里的 ORT CPU 比整窗谱 SNR，滞回判定 [VocalSepNpuCheck.verdict]
 * （≥20 dB 启用，<15 dB 禁用）；结论写 .json（带 versionCode，试跑失败的结论跨版本作废，见 [NpuTrialVerdict]），不通过以后直接用 CPU。
 * 任何异常都回 CPU，原因写日志，结果缓存的指纹不变（NPU 结果视为同一模型）。
 *
 * 沙箱（aarch64，随机权重，BN 方差取正）验证：ORT 折叠前后输出逐位一致（最大差 0）；天玑 .tflite 用 LiteRT CPU 解释器 fp32 对 ORT CPU 128 dB（[VocalSepTflite]）。
 * 真机 QNN HTP 是否全收、fp16 精度、天玑编译器能否吃下整图，都未验证。
 */
internal object VocalSepNpu {
    /**
     * 折叠 / 写图方式版本（进目录名）。2 = test5：模板里 20 处 LayerNorm 改成 fp16 安全写法（tools/vocalsep_template/fp16safe.py，
     * CPU 输出逐位不变），旧的折叠图 / QNN 上下文 / 校验结论随目录一起作废，重新折叠、编译、校验
     */
    const val GRAPH = 3

    /**
     * test7：骁龙 QNN 用的图变体（[VocalSepNpuGraph.DEFAULT]，进 QNN 上下文名和结论的 tpl）。CPU 路径、天玑 LiteRT 仍用原折叠图。
     * 真机 test6 诊断：GELU 留 CPU 35.7 dB、其余设置都是 15.3 dB → QNN EP 把 Erf-GELU 融成的原生 Gelu 精度差，mask 头最关键；
     * 沙箱 fp16 模拟各写法见 [VocalSepNpuGraph]，选 x·sigmoid(五次多项式)（s5，24 处全换，全是 HTP 支持的算子）。
     * test8：真机 s5 仍 15.3（HTP Sigmoid 本身精度差），改 as（A&S 7.1.26 relu 拆分，24 处，真机 30.9 dB）
     * test9：真机 test8 诊断 as-mask 29.1 dB / 118 ms（as 30.9 / 211）→ 默认 as-mask（只改 mask 头 6 处），_as 结论作废、重新编译校验
     * qnnshim-test2：首选 s5-mask + 首次编译加 HTP 图配置 16=1（高精度 Sigmoid，经 QNN 垫片），方案 [VocalSepNpuGraph.QNN_PRIMARY]（标记 s5-mask_g161）；
     *   垫片不可用 / 带配置编译出错时本次改用 [VocalSepNpuGraph.QNN_FALLBACK]（as-mask，不加配置），见 [VocalSepQnn.open]。旧的 _as-mask 结论不复用于首选方案。
     */
    val NPU_VARIANT: VocalSepNpuGraph.Variant = VocalSepNpuGraph.DEFAULT
    /**
     * test9：天玑 LiteRT 写 .tflite 前用的图变体（[VocalSepNpuGraph.MTK_DEFAULT] = as，不用内置 GELU）。进 .tflite / 结论文件名和结论 tpl。
     * 未经天玑真机验证；沙箱理由见 [VocalSepNpuGraph.MTK_DEFAULT]
     */
    val MTK_VARIANT: VocalSepNpuGraph.Variant = VocalSepNpuGraph.MTK_DEFAULT
    /** 本机正常路径用的图变体（天玑 / 骁龙） */
    fun variantNow(): VocalSepNpuGraph.Variant = if (mtk()) MTK_VARIANT else NPU_VARIANT
    /** 本机正常路径方案的标记：天玑 = 图变体（as）；骁龙 = 首选方案 s5-mask_g161（回退方案的结论由 [VocalSepQnn] 显式传 as-mask） */
    fun variantTagNow(): String = if (mtk()) MTK_VARIANT.tag else VocalSepNpuGraph.QNN_PRIMARY.tag
    /** 结论 .json 的 tpl：模板标签 + 图变体（骁龙含图配置标记），二者任一变了都重新校验；[vtag] 显式给方案标记（骁龙回退方案用） */
    fun graphTagNow(vtag: String? = null): String = "${tplTagNow()}_${vtag ?: variantTagNow()}"

    /**
     * 骁龙 QNN 用的图：在 [folded] 同目录写 npu_<变体>.onnx（常量仍按相对路径指向 folded.onnx.data，新加的标量常量内联），已有就直接用。
     * 先写 .tmp 再改名。返回（文件，改写说明）
     */
    fun npuGraph(folded: File, v: VocalSepNpuGraph.Variant = NPU_VARIANT): Pair<File, String> {
        val f = File(folded.parentFile, "npu_${v.tag}.onnx")
        val label = if (v.isNative) "原图（GELU 由 QNN 融合成原生 Gelu / 天玑写成内置 GELU）" else "GELU 改写为 ${v.label}"
        if (v.isNative) return folded to "图变体 ${v.tag}：$label"
        if (f.isFile && f.length() > 0) return f to "图变体 ${v.tag}：$label"
        val t0 = System.currentTimeMillis()
        val m = micmask.core.OnnxSub.parse(folded.readBytes())
        val r = VocalSepNpuGraph.apply(m, v)
        if (r.count == 0) throw Unavailable(tr("NPU 图改写失败：没找到 GELU"))
        val bytes = micmask.core.OnnxSub.build(r.model, r.model.nodes.indices.toList(), micmask.core.OnnxSub.graphInputs(r.model), r.model.outputs, null)
        val tmp = File(f.path + ".tmp"); tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { tmp.delete(); throw Unavailable(tr("改名失败：{0}", f.name)) }
        val desc = "图变体 ${v.tag}：$label，${r.count} 处，节点 ${m.nodes.size} → ${r.model.nodes.size}"
        L.i("人声分离 NPU：已写出 NPU 图 ${f.name}（${f.length() shr 10}KB，${System.currentTimeMillis() - t0}ms），$desc")
        return f to desc
    }

    /**
     * 模板标签：APK 里模板（assets/vocalsep/nvs-m-v1.onnx）SHA-256 前 8 位。进工作目录名和 QNN 上下文文件名，
     * 结论（.json 的 tpl）按 versionCode + 模板标签记：模板一变就重新折叠、编译、校验（[VocalSepNpuCheck.reuseFail]）
     */
    @Volatile private var tplTagCache: String? = null
    fun tplTag(ctx: Context): String = tplTagCache ?: runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        ctx.assets.open("vocalsep/${micmask.core.VocalSep.TEMPLATE_FILE}").use { i ->
            val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n <= 0) break; md.update(b, 0, n) }
        }
        md.digest().take(4).joinToString("") { "%02x".format(it) }
    }.getOrDefault("t0").also { tplTagCache = it }
    /** 最近一次 [tplTag] 的值（[workDir] 已算过；进 QNN 上下文 / 天玑 .tflite 文件名） */
    fun tplTagNow(): String = tplTagCache ?: "t0"

    interface Backend : java.io.Closeable {
        /** "骁龙 QNN" / "天玑 LiteRT" */
        val kind: String
        /** 日志用：芯片、首次准备 / 从缓存加载耗时、单窗耗时、SNR */
        val desc: String
        /** 首次准备耗时（折叠 + 编译 + 校验），ms */
        val prepMs: Long
        /** spec[1,4,2048,256] → vocal_spec，返回的数组会被下一次调用覆盖 */
        fun run(spec: FloatArray): FloatArray
    }

    open class Unavailable(msg: String) : Exception(msg)
    /** 首次准备被放弃（超时 / 跳过 / 取消），原生编译线程还在后台；[kind] 见 [NpuPrepGuard] */
    class PrepAbandoned(val kind: String, msg: String) : Unavailable(msg)

    // ---------------------------------------------------------------- 首次准备的超时 / 跳过（test4，见 [NpuPrepGuard]）

    /** 正在等首次准备时为已等待 ms，否则 null；FilePage 据此在进度下显示「跳过，用 CPU」 */
    val prepWaiting = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    @Volatile private var skipReq = false
    /** 被放弃、还在后台跑的准备线程数（原生编译打断不了）。>0 时本进程不再开始新的准备 */
    private val lingering = java.util.concurrent.atomic.AtomicInteger(0)
    fun lingeringCount(): Int = lingering.get()
    /** test6：「NPU 分离精度诊断」放弃等待、原生编译还在后台时也记在这里（正常路径这时不开始新的准备，避免两个 QNN 编译抢 HTP） */
    internal fun lingerAdd() { lingering.incrementAndGet() }
    internal fun lingerDone() { lingering.decrementAndGet() }

    /** 界面「跳过，用 CPU」：只跳过 NPU 准备，转换继续（本次分离用 CPU） */
    fun requestSkip() {
        if (prepWaiting.value != null && !skipReq) { skipReq = true; L.i("人声分离 NPU：用户点了「跳过，用 CPU」（已等 ${(prepWaiting.value ?: 0) / 1000} 秒）") }
    }

    /**
     * 在独立线程里跑首次准备 [block]（QNN 生成上下文 / LiteRT 编译），最多等 [NpuPrepGuard.TIMEOUT_MS]；界面每秒刷新已等待秒数，
     * 每 30 秒记一行日志。超时、跳过、取消时写结论（kind + versionCode，同版本不再自动试）并抛 [PrepAbandoned]，调用方用 CPU；
     * 线程跑完后由 [onLate] 收尾（在那个线程上调用）。[block] 自己出错照原样抛出。
     */
    fun <T> guarded(what: String, meta: File, soc: String, cancelled: () -> Boolean, onStage: (String) -> Unit,
                    onLate: (Result<T>, Long) -> Unit, vtag: String? = null, block: () -> T): T {
        if (lingering.get() > 0) throw Unavailable(tr("上次的 NPU 准备还在后台进行，这次用 CPU"))
        skipReq = false
        val head = tr("正在为 NPU 准备人声分离（只需一次）")
        L.i("$what：开始编译（在独立线程，超时 ${NpuPrepGuard.TIMEOUT_MS / 1000} 秒，可跳过 / 取消）")
        var lastSec = -1L
        val r = try {
            NpuPrepGuard.await("vocalsep-npu-prep", cancelled = cancelled, skip = { skipReq },
                onTick = { ms ->
                    prepWaiting.value = ms
                    val sec = ms / 1000
                    if (sec != lastSec) {
                        lastSec = sec
                        onStage(if (sec < 1) head else tr("{0}：已等待 {1} 秒。首次准备可能需要 1–2 分钟，可点「跳过，用 CPU」", head, sec))
                        if (sec > 0 && sec % 30 == 0L) L.i("$what：编译中，已等待 $sec 秒")
                    }
                },
                onLate = { res, ms -> lingering.decrementAndGet(); onLate(res, ms) }, block = block)
        } finally { prepWaiting.value = null; skipReq = false }
        when (r) {
            is NpuPrepGuard.Outcome.Done -> return r.value
            is NpuPrepGuard.Outcome.Failed -> throw r.error
            is NpuPrepGuard.Outcome.Abandoned -> {
                lingering.incrementAndGet()
                val why = NpuPrepGuard.why(r.kind, r.waitedMs)
                L.w("$what：$why，放弃等待，这次用 CPU；原生编译线程打断不了，留在后台跑完（它不拿 NPU 锁，跑完会关掉会话、留下已生成的缓存）。" +
                    "结论已记（版本 ${BuildConfig.VERSION_CODE}），同版本不再自动尝试，可在「分离用 NPU」下重试")
                writeMeta(meta, false, why, kind = r.kind, extra = mapOf("soc" to soc, "waitedMs" to r.waitedMs), vtag = vtag)
                throw PrepAbandoned(r.kind, when (r.kind) {
                    NpuPrepGuard.KIND_TIMEOUT -> tr("NPU 准备超过 {0} 秒，这次改用 CPU", NpuPrepGuard.TIMEOUT_MS / 1000)
                    NpuPrepGuard.KIND_SKIP -> tr("已跳过 NPU 准备，这次用 CPU")
                    else -> tr("NPU 准备被取消")
                })
            }
        }
    }

    /** 当前工作目录名（不建、不删别的目录；界面读结论用） */
    private fun workName(ctx: Context): String { val pte = VocalSepStore.model(ctx); return "${pte.length()}_${pte.lastModified()}_v${BuildConfig.VERSION_CODE}_g${GRAPH}_t${tplTag(ctx)}" }

    private fun prepMetas(ctx: Context): List<Pair<File, Meta>> =
        File(root(ctx), workName(ctx)).listFiles { f -> f.name.startsWith("sep.vsnpu_") && f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { f -> readMeta(f)?.let { f to it } }.filter { NpuPrepGuard.isPrepFail(it.second.kind) }

    /** 上次首次准备没完成的原因（[NpuPrepGuard] 的 kind），没有为 null。「分离用 NPU」开关下据此提示并给「重试」 */
    fun prepFailKind(ctx: Context): String? = runCatching { prepMetas(ctx).firstOrNull()?.second?.kind }.getOrNull()

    /** 「重试 NPU 准备」：删掉超时 / 跳过 / 取消的结论，下次分离时再准备。返回是否删了 */
    fun retryPrep(ctx: Context): Boolean {
        val xs = runCatching { prepMetas(ctx) }.getOrDefault(emptyList())
        xs.forEach { it.first.delete() }
        if (xs.isNotEmpty()) L.i("人声分离 NPU：用户点了「重试 NPU 准备」，删除结论 ${xs.joinToString { it.first.name + "（" + it.second.why + "）" }}" +
            if (lingering.get() > 0) "；上次的编译还在后台，这个进程里要等它结束才会再试" else "")
        return xs.isNotEmpty()
    }

    /**
     * test9：「NPU 分离精度诊断」入口只在本机正常路径的 NPU 校验没通过后出现：当前工作目录里、当前后端 + 当前图变体的结论是不通过
     * （SNR 低于阈值、编译 / 试跑 / 校验出错、准备超时；用户自己点的「跳过」「取消」不算），或天玑判定过进程崩溃。没有结论（还没试过）、通过了都不出现。
     */
    fun checkFailed(ctx: Context): Boolean = runCatching {
        if (!supported()) return@runCatching false
        val dir = File(root(ctx), workName(ctx))
        if (!dir.isDirectory) return@runCatching false
        if (mtk() && MtkVocoder.crashedHere(dir) != null) return@runCatching true
        val meta = (if (mtk()) VocalSepMtk.metaFile(dir) else VocalSepQnn.metaFile(dir)) ?: return@runCatching false
        val m = readMeta(meta) ?: return@runCatching false
        !m.ok && m.kind != NpuPrepGuard.KIND_SKIP && m.kind != NpuPrepGuard.KIND_CANCEL
    }.getOrDefault(false)

    /** 本机有没有能试的 NPU（骁龙在 QNN 架构表里，或天玑 + Android 12） */
    fun supported(): Boolean = QnnPack.deviceArch() != null || MtkVocoder.supported

    /** 天玑走 LiteRT（与 FileVcRunner 里其它 NPU 路径同一判定：天玑优先） */
    fun mtk(): Boolean = MtkVocoder.supported

    fun root(ctx: Context) = File(VocalSepStore.dir(ctx), "npu")

    /** 当前模型 + App 版本的工作目录；别的（旧模型、旧版本）删掉 */
    fun workDir(ctx: Context): File {
        val name = workName(ctx)
        val r = root(ctx).also { it.mkdirs() }
        r.listFiles()?.forEach { d -> if (d.name != name) { d.deleteRecursively(); L.i("人声分离 NPU：删除旧的准备结果 ${d.name}") } }
        return File(r, name).also { it.mkdirs() }
    }

    /**
     * 常量折叠：ORT CPU BASIC 级别打开模板，优化后的图存成 [dir]/fold/folded.onnx（权重 ≥1 KB 的放 folded.onnx.data）。
     * 先写到 fold.tmp/ 再改名（中途被杀不留半截）。返回 folded.onnx。
     */
    fun fold(env: OrtEnvironment, tpl: File, dir: File): Pair<File, Long> {
        val fd = File(dir, "fold"); val out = File(fd, "folded.onnx")
        if (out.isFile && out.length() > 0 && File(fd, "folded.onnx.data").isFile) return out to 0L
        val t0 = System.currentTimeMillis()
        val tmp = File(dir, "fold.tmp"); tmp.deleteRecursively(); tmp.mkdirs()
        OrtSession.SessionOptions().use { so ->
            so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            so.setIntraOpNumThreads(2); so.setInterOpNumThreads(1)
            so.setOptimizedModelFilePath(File(tmp, "folded.onnx").absolutePath)
            so.addConfigEntry("session.optimized_model_external_initializers_file_name", "folded.onnx.data")
            so.addConfigEntry("session.optimized_model_external_initializers_min_size_in_bytes", "1024")
            env.createSession(tpl.absolutePath, so).close()
        }
        val f = File(tmp, "folded.onnx")
        if (!f.isFile || f.length() == 0L || !File(tmp, "folded.onnx.data").isFile) { tmp.deleteRecursively(); throw Unavailable(tr("常量折叠没有生成文件")) }
        fd.deleteRecursively()
        if (!tmp.renameTo(fd)) { tmp.deleteRecursively(); throw Unavailable(tr("改名失败：{0}", fd.name)) }
        val ms = System.currentTimeMillis() - t0
        L.i("人声分离 NPU：常量折叠完成 ${out.length() shr 10}KB + 权重 ${File(fd, "folded.onnx.data").length() shr 20}MB，${ms}ms")
        return out to ms
    }

    /** 骁龙 NPU 组件：下载目录 → App 进程能加载的目录 → QnnVocoder.init（同 FileVcRunner.qnnLoad） */
    fun qnnLoad(ctx: Context): File {
        val a = QnnPack.deviceArch() ?: throw Unavailable(tr("本机不是支持的骁龙芯片"))
        val src = SvcNpu.qnnDir(ctx) ?: throw Unavailable(tr("还没有下载 NPU 组件（在 AI 变声页「高级」里下载）"))
        val d = SvcNpu.loadDir(ctx, src, a)
        if (!QnnVocoder.init(d)) throw Unavailable(tr("NPU 组件加载失败"))
        return d
    }

    /**
     * 准备 NPU 后端。[cpu] = 同一个模板的 ORT CPU 会话推理（校验参考，返回新数组）；[gate] = FileVcRunner 的 NPU 锁；
     * [onStage] = 界面进度文字。失败抛 [Unavailable]（原因给日志和界面），调用方用 CPU。
     */
    fun open(ctx: Context, env: OrtEnvironment, tpl: File, cpu: (FloatArray) -> FloatArray, gate: Any, onStage: (String) -> Unit,
             cancelled: () -> Boolean = { false }): Backend {
        if (!supported()) throw Unavailable(tr("本机不支持"))
        val t0 = System.currentTimeMillis()
        val dir = workDir(ctx)
        val first = !File(dir, "fold/folded.onnx").isFile
        if (first) onStage(tr("正在为 NPU 准备人声分离（只需一次）"))
        val (folded, foldMs) = try { fold(env, tpl, dir) } catch (e: Unavailable) { throw e } catch (e: Throwable) {
            L.e("人声分离 NPU：常量折叠失败", e); throw Unavailable(tr("常量折叠失败：{0}", e.message?.take(80) ?: e.javaClass.simpleName))
        }
        val b = if (mtk()) VocalSepMtk.open(dir, folded, cpu, gate, onStage, t0, cancelled)
            else VocalSepQnn.open(env, qnnLoad(ctx), dir, folded, cpu, gate, onStage, t0, cancelled)
        L.i("人声分离 NPU：${b.kind} 就绪，${b.desc}，准备共 ${System.currentTimeMillis() - t0}ms（其中折叠 ${foldMs}ms）")
        return b
    }

    // ---------------------------------------------------------------- 两条路共用的结论文件

    /** 结论：ok / why / snr / rule / ver（App versionCode）/ kind（trial = 试跑失败） */
    class Meta(val ok: Boolean, val why: String, val snr: Double?, val rule: Int, val ver: Long, val kind: String?, val crash: Boolean, val tpl: String? = null)

    fun readMeta(f: File): Meta? = if (!f.isFile) null else runCatching {
        val j = org.json.JSONObject(f.readText())
        Meta(j.optBoolean("ok", false), j.optString("why"), if (j.has("snr")) j.optDouble("snr") else null, j.optInt("rule", 0),
            j.optLong("ver", -1), j.optString("kind").ifEmpty { null }, j.optBoolean("crash", false), j.optString("tpl").ifEmpty { null })
    }.getOrNull()

    fun writeMeta(f: File, ok: Boolean, why: String, snr: Double? = null, kind: String? = null, extra: Map<String, Any> = emptyMap(), vtag: String? = null) {
        runCatching {
            val j = org.json.JSONObject().put("ok", ok).put("why", why).put("rule", VocalSepNpuCheck.RULE).put("ver", BuildConfig.VERSION_CODE.toLong())
            tplTagCache?.let { j.put("tpl", graphTagNow(vtag)) }
            if (snr != null && !snr.isNaN()) j.put("snr", snr)
            if (kind != null) j.put("kind", kind)
            for ((k, v) in extra) j.put(k, v)
            f.writeText(j.toString())
        }
    }

    /**
     * 之前的结论怎么处理：null = 没有结论（要校验）；true = 之前通过（直接用）；抛 [Unavailable] = 之前不通过。
     * 「试跑失败」且 versionCode 变了的作废重试（[NpuTrialVerdict.retry]）；判定规则升级时灰区的旧结论重判（返回 null）。
     */
    fun prior(meta: File, what: String, vtag: String? = null, ctxReady: () -> Boolean = { false }): Boolean? {
        val m = readMeta(meta) ?: return null
        if (NpuPrepGuard.isPrepFail(m.kind)) {
            val ready = ctxReady()
            if (NpuPrepGuard.retry(m.kind, m.ver, BuildConfig.VERSION_CODE.toLong(), ready)) {
                L.i("$what：上次${m.why}（版本 ${m.ver}），${if (ready) "后台已把缓存生成好" else "App 版本变了"}，再试一次"); meta.delete(); return null
            }
            L.i("$what：上次${m.why}，同版本不再自动尝试，直接用 CPU（「分离用 NPU」下可重试）")
            throw Unavailable(tr("上次 NPU 准备没完成，这次直接用 CPU；可在「分离用 NPU」下重试"))
        }
        if (m.ok) return if (m.rule < VocalSepNpuCheck.RULE && (m.snr ?: 99.0) < VocalSepNpuCheck.ON_DB) null else true
        if (NpuTrialVerdict.retry(false, m.why, m.kind, m.crash, m.ver, BuildConfig.VERSION_CODE.toLong())) {
            L.i("$what：上次试跑失败（${m.why}，版本 ${m.ver}），App 版本变了，再试一次"); meta.delete(); return null
        }
        // test5：校验不通过（含灰区 15–20 dB 没有上次通过结论的）按 versionCode + 模板标签记，同版本同模板直接用 CPU，不再编译 / 试跑 / 校验
        // test7：tpl 记「模板标签_图变体」（[graphTagNow]），换默认变体也重新校验
        val tplNow = tplTagCache?.let { graphTagNow(vtag) }
        if (!VocalSepNpuCheck.reuseFail(m.snr, m.rule, m.ver, m.tpl, BuildConfig.VERSION_CODE.toLong(), tplNow)) {
            L.i("$what：上次校验不通过（${m.why}；版本 ${m.ver} 模板 ${m.tpl ?: "?"}），${if (m.rule < VocalSepNpuCheck.RULE) "判定规则升级" else "App 版本或模板变了"}，重新校验")
            meta.delete(); return null
        }
        L.i("$what：同版本（${m.ver}）同模板（${m.tpl ?: "?"}）上次校验不通过（${m.why}），直接用 CPU，不再编译 / 试跑")
        throw Unavailable(tr("这台手机上次分离 NPU 校验不通过，直接用 CPU"))
    }

    /**
     * 首次校验：两组固定种子样本窗，NPU 对 CPU 整窗谱 SNR 取最小值，按滞回判定。返回（是否通过，说明，SNR）。
     */
    fun check(npu: (FloatArray) -> FloatArray, cpu: (FloatArray) -> FloatArray, prev: Boolean?): Triple<Boolean, String, Double> {
        val each = ArrayList<String>()
        var worst = Double.POSITIVE_INFINITY
        for (seed in VocalSepNpuCheck.SEEDS) {
            val x = micmask.core.VocalSepNpuCheck.sampleSpec(seed)
            val ref = cpu(x)
            val got = npu(x).copyOf()
            val s = VocalSepNpuCheck.snrDb(ref, got)
            each += if (s.isNaN()) "NaN" else "%.1f".format(s)
            worst = if (s.isNaN()) Double.NaN else minOf(worst, s)
            if (worst.isNaN()) break
        }
        val ok = VocalSepNpuCheck.verdict(worst, prev)
        val why = "与 ORT CPU fp32 整窗谱 SNR ${if (worst.isNaN()) "NaN" else "%.1f".format(worst)} dB（${each.size} 组固定样本 ${each.joinToString("/")}，取最小；" +
            "启用 ≥${VocalSepNpuCheck.ON_DB}，禁用 <${VocalSepNpuCheck.OFF_DB}）"
        return Triple(ok, why, worst)
    }
}

/**
 * test4：「分离用 NPU」开关下、上次首次准备没完成时的说明（[NpuPrepGuard] 的 kind → 界面文字）。纯逻辑，单测 VocalSepPrepTextTest。
 */
object VocalSepPrepText {
    fun note(kind: String): String = tr("上次 NPU 准备没完成（{0}），现在直接用 CPU 分离。首次准备可能要 1–2 分钟，可点下面「重试 NPU 准备」再试一次", when (kind) {
        NpuPrepGuard.KIND_TIMEOUT -> tr("超过 {0} 秒", NpuPrepGuard.TIMEOUT_MS / 1000)
        NpuPrepGuard.KIND_SKIP -> tr("被跳过")
        else -> tr("被取消")
    })
}
