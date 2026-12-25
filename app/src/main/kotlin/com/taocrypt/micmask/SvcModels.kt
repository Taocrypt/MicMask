package com.taocrypt.micmask

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.net.Uri
import micmask.core.PthImport
import micmask.core.SvcAux
import micmask.core.SvcImportPlan
import micmask.core.SvcModel
import micmask.core.SvcPthImport
import java.io.File

/**
 * SVC（so-vits-svc 4.1）模型的存放与导入（feat/file-vc 阶段 B1，只给文件变声用）。
 *
 * 存放：files/models/svc/<名字>_SoVits.onnx + <名字>.json（官方 onnx_export.py 导出的原样文件），与 RVC 音色分开，
 * 不出现在实时变声的音色列表里。导入时：
 *  1. 读 json（MoeVS 配置）：只收 so-vits-svc 4、编码器 vec-768-layer-12 或 vec-256-layer-9（阶段 B6）；其它编码器给「暂不支持」；
 *  2. 一起选了训练用 config.json 时再看 speech_encoder（4.0 没写时 ssl_dim = 256 算 vec256l9），要受支持且和 json 一致；
 *  3. 建一次 ORT 会话核对 ONNX 输入（c、f0、mel2ph、uv、noise[1,192,T]、sid，可选 vol）与 json 的 Volume / CharaMix / 说话人数是否一致。
 * 都对才落盘；不对给出具体哪一项不对。
 */
object SvcModels {
    const val ONNX_SUFFIX = "_SoVits.onnx"
    const val PREF_SEL = "file_svc_sel"
    const val PREF_SPK = "file_svc_spk"
    const val PREF_NOISE = "file_svc_noise"
    /** 阶段 B6 / S0：SVC 引擎 CPU 线程（0 / 2 / 4 / 6） */
    const val PREF_THREADS = "file_svc_threads"
    /** 阶段 B6 / S3：SVC 合成器 dec 用骁龙 NPU，默认关 */
    const val PREF_NPU = "file_svc_npu"
    /** 阶段 B4：聚类 / 检索占比（cluster_infer_ratio），默认 0 */
    const val PREF_MIX = "file_svc_mix"
    /** 阶段 B4：两种都挂了时用哪种（cluster / index），默认检索 */
    const val PREF_MIX_MODE = "file_svc_mix_mode"

    fun dir(ctx: Context) = File(ModelStore.internalDir(ctx), "svc")
    fun onnx(ctx: Context, name: String) = File(dir(ctx), name + ONNX_SUFFIX)
    fun json(ctx: Context, name: String) = File(dir(ctx), "$name.json")

    /** 已导入的 SVC 模型（两个文件都在） */
    fun list(ctx: Context): List<String> = dir(ctx).listFiles()
        ?.filter { it.isFile && it.name.endsWith(ONNX_SUFFIX) && it.length() > 1024 }
        ?.map { it.name.removeSuffix(ONNX_SUFFIX) }
        ?.filter { json(ctx, it).isFile }
        ?.sorted() ?: emptyList()

    fun conf(ctx: Context, name: String): SvcModel.Conf? = runCatching { SvcModel.parseConf(json(ctx, name).readText(), name) }
        .onFailure { L.w("SVC 模型 $name 的 json 读不了：${it.message}") }.getOrNull()

    fun delete(ctx: Context, name: String): Boolean {
        val a = onnx(ctx, name).delete(); val b = json(ctx, name).delete()
        val c = auxDir(ctx, name).let { d -> d.exists() && d.deleteRecursively() }
        L.i("SVC 模型 $name 已删除（onnx=$a json=$b 附加文件=$c）")
        return a || b
    }

    fun size(ctx: Context, name: String): Long = onnx(ctx, name).length() + json(ctx, name).length() + auxBytes(ctx, name)

    // ---------------------------------------------------------------- 阶段 B4：聚类 / 特征检索附加文件

    /** files/models/svc/<名字>.aux/clu_<说话人位置>.bin（SVCCLU01）、idx_<说话人位置>.bin（ATRIIDX1） */
    fun auxDir(ctx: Context, name: String) = File(dir(ctx), "$name.aux")
    fun cluFile(ctx: Context, name: String, pos: Int) = File(auxDir(ctx, name), "clu_$pos.bin")
    fun idxFile(ctx: Context, name: String, pos: Int) = File(auxDir(ctx, name), "idx_$pos.bin")

    /** 已挂的文件：哪些说话人位置有聚类 / 检索 */
    class Aux(val cluster: Set<Int>, val index: Set<Int>) {
        val any get() = cluster.isNotEmpty() || index.isNotEmpty()
        fun has(pos: Int) = pos in cluster || pos in index
        fun kinds(pos: Int): List<SvcAux.Kind> = listOfNotNull(SvcAux.Kind.CLUSTER.takeIf { pos in cluster }, SvcAux.Kind.INDEX.takeIf { pos in index })
    }

    fun aux(ctx: Context, name: String): Aux {
        val fs = auxDir(ctx, name).listFiles()?.filter { it.isFile && it.length() > 16 } ?: emptyList()
        fun pos(prefix: String) = fs.mapNotNull { f -> Regex("^${prefix}_(\\d+)\\.bin$").find(f.name)?.groupValues?.get(1)?.toIntOrNull() }.toSet()
        return Aux(pos("clu"), pos("idx"))
    }

    fun auxBytes(ctx: Context, name: String): Long = auxDir(ctx, name).listFiles()?.sumOf { it.length() } ?: 0L

    fun removeAux(ctx: Context, name: String): Boolean = auxDir(ctx, name).let { d -> (d.exists() && d.deleteRecursively()).also { L.i("SVC 模型 $name 的聚类 / 检索文件已移除（$it）") } }

    /** 界面一行：聚类 · 检索（多说话人时写几个说话人有） */
    fun describeAux(a: Aux, speakers: Int): String? {
        if (!a.any) return null
        fun one(label: String, s: Set<Int>) = if (s.isEmpty()) null else if (speakers > 1) tr("{0}（{1} 个说话人）", label, s.size) else label
        return listOfNotNull(one(tr("聚类"), a.cluster), one(tr("检索"), a.index)).joinToString(" · ")
    }

    /**
     * 检索向量的内存上限：推理时整份放在 Java 堆里（[micmask.core.FaissIvfIndex]），取堆上限的 1/4、最多 192 MB；
     * 超了导入时按倒排表等比例抽样（Tim_Cook 公开模型 30792 条 ≈ 90 MB，堆上限 512 MB 的机器不用抽样）。
     */
    fun indexMaxBytes(): Long = minOf(192L shl 20, Runtime.getRuntime().maxMemory() / 4)

    /** 读一个附加文件（聚类 .pt / 检索 .pkl / 单独 .index），转成手机格式放在 [work] 下 */
    private fun readAux(ctx: Context, s: Src, work: File, tick: (String) -> Unit): List<SvcAux.Part> {
        val cr = ctx.contentResolver
        val head = open(cr, s).use { i -> ByteArray(16).also { var o = 0; while (o < 16) { val r = i.read(it, o, 16 - o); if (r < 0) break; o += r } } }
        val kind = SvcAux.kindOf(s.name, head) ?: throw IllegalArgumentException(tr("{0}：不是 so-vits-svc 的聚类模型或特征检索文件", s.name))
        val t0 = android.os.SystemClock.elapsedRealtime()
        val mem = PthImport.MemWatch(); mem.mark("开始")
        tick(tr("{0} · 读取", s.name))
        val parts = when {
            kind == SvcAux.Kind.CLUSTER -> {
                // .pt 要随机读（zip 目录在文件尾）：zip 里解压出来的直接用，直接选的复制到缓存
                val f = s.file ?: File(work, "in_${System.nanoTime()}.pt").also { f -> cr.openInputStream(s.uri!!)!!.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 20) } } }
                SvcAux.importCluster(f, File(work, "aux_${System.nanoTime()}"))
            }
            String(head, 0, 4, Charsets.ISO_8859_1).let { it == "IwFl" || it == "IvFl" || it == "IwSq" || it == "IvSQ" } ->
                listOf(open(cr, s).use { SvcAux.importRawIndex(it, s.name, File(work, "aux_${System.nanoTime()}"), indexMaxBytes()) })
            else -> open(cr, s).use { SvcAux.importIndexPkl(it, File(work, "aux_${System.nanoTime()}"), indexMaxBytes()) }
        }
        mem.mark("读完")
        L.i("SVC 附加文件 ${s.name}：${if (kind == SvcAux.Kind.CLUSTER) "聚类" else "检索"} ${parts.joinToString("，") { p ->
            "${p.key ?: "?"}=${p.rows}×${p.dim}" + (if (p.kind == SvcAux.Kind.INDEX && p.capped) "（按内存上限 ${indexMaxBytes() shr 20}MB 从 ${p.total} 条抽样）" else "") }}；" +
            "耗时 ${android.os.SystemClock.elapsedRealtime() - t0}ms；内存 $mem")
        return parts
    }

    /**
     * 把读出来的各份挂到模型 [name] 上（按说话人对，见 [SvcAux.assign]），同类同说话人的旧文件被替换。
     * 返回给界面的一句话；对不上的写进 [errs]。
     */
    private fun attachParts(ctx: Context, name: String, parts: List<SvcAux.Part>, spkIds: Map<String, Int>?, errs: MutableList<String>, src: String): String? {
        val c = conf(ctx, name) ?: throw IllegalStateException(tr("SVC 模型 {0} 的文件不全或已损坏，请重新导入", name))
        val a = SvcAux.assign(parts, c.characters, spkIds, c.dim)
        val d = auxDir(ctx, name).also { it.mkdirs() }
        fun put(p: SvcAux.Part, dst: File) { dst.delete(); if (!p.file.renameTo(dst)) { p.file.inputStream().use { i -> dst.outputStream().use { i.copyTo(it, 1 shl 20) } }; p.file.delete() } }
        a.cluster.forEach { (pos, p) -> put(p, cluFile(ctx, name, pos)) }
        a.index.forEach { (pos, p) -> put(p, idxFile(ctx, name, pos)) }
        if (a.badDim.isNotEmpty()) errs += tr("{0}：维度是 {1}，这个模型要 {2} 维（{3}）", src, a.badDim.first().dim, c.dim, c.encoder.config)
        if (a.unmatched.isNotEmpty()) errs += tr("{0}：{1} 对不上模型里的说话人", src, a.unmatched.joinToString("、") { it.key ?: "?" })
        L.i("SVC 模型 $name 附加 $src：聚类→说话人 ${a.cluster.keys.sorted()} 检索→说话人 ${a.index.keys.sorted()} 对不上 ${a.unmatched.map { it.key }} 维度不对 ${a.badDim.size}" +
            "（说话人编号${if (spkIds != null) "按 config 的 spk" else "按顺序"}）；附加目录共 ${d.listFiles()?.sumOf { it.length() }?.shr(20) ?: 0}MB")
        val got = listOfNotNull(tr("聚类").takeIf { a.cluster.isNotEmpty() }, tr("检索").takeIf { a.index.isNotEmpty() })
        return if (got.isEmpty()) null else tr("{0} 已附加{1}", name, got.joinToString(tr("和")))
    }

    /** 已导入的模型上「附加聚类 / 检索文件」：可多选，可带训练用 config.json（多说话人时按它的 spk 编号对检索文件），也可以选 zip */
    fun attach(ctx: Context, name: String, uris: List<Uri>, nameOf: (Uri) -> String, tick: (String) -> Unit): ImportResult {
        val cr = ctx.contentResolver
        val errs = ArrayList<String>(); val ok = ArrayList<String>()
        val work = java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(), "svcaux-").toFile()
        try {
            val srcs = ArrayList<Src>()
            uris.forEachIndexed { i, u ->
                val n = nameOf(u)
                if (n.endsWith(".zip", true)) {
                    tick(tr("{0} · 解压", n))
                    runCatching { cr.openInputStream(u)!!.use { ins -> SvcImportPlan.extractZip(ins, File(work, "z$i")) { en, b -> tick(tr("{0} · 解压 {1}（{2} MB）", n, en, b shr 20)) } } }
                        .onSuccess { l -> l.forEach { e -> srcs += Src(e.name, "$n/${e.dir}", null, e.file) } }
                        .onFailure { errs += tr("{0}：解压失败（{1}）", n, it.message ?: it.javaClass.simpleName) }
                } else srcs += Src(n, "", u, null)
            }
            var spk: Map<String, Int>? = null
            val auxs = ArrayList<Src>()
            for (s in srcs) when (SvcImportPlan.kindOfName(s.name)) {
                SvcImportPlan.Kind.CLUSTER, SvcImportPlan.Kind.INDEX -> auxs += s
                null -> runCatching { open(cr, s).use { it.readBytes() }.takeIf { it.size < 1 shl 20 }?.let { SvcAux.spkIds(String(it, Charsets.UTF_8)) } }.getOrNull()?.let { spk = it }
                else -> if (s.uri != null) errs += tr("{0}：不是聚类模型（kmeans_xxx.pt）或特征检索文件（feature_and_index.pkl）", s.name)
            }
            if (auxs.isEmpty() && errs.isEmpty()) errs += tr("没选到聚类模型（kmeans_xxx.pt）或特征检索文件（feature_and_index.pkl）")
            for (s in auxs) {
                try { attachParts(ctx, name, readAux(ctx, s, work, tick), spk, errs, s.name)?.let { ok += it } }
                catch (t: Throwable) {
                    L.e("SVC 附加 ${s.name} 失败", t)
                    errs += "${s.name}：" + (if (t is OutOfMemoryError) tr("内存不足") else (t.message ?: t.javaClass.simpleName))
                }
            }
        } finally { work.deleteRecursively() }
        return ImportResult(ok.distinct(), errs)
    }

    /** 界面用的一行说明：44.1 kHz · 3 个说话人 · 带音量嵌入 */
    fun describe(c: SvcModel.Conf): String = listOfNotNull(
        "%.1f kHz".format(c.rate / 1000.0),
        c.encoder.config,
        if (c.characters.size > 1) tr("{0} 个说话人", c.characters.size) else null,
        if (c.volume) tr("带音量嵌入") else null,
    ).joinToString(" · ")

    // ---------------------------------------------------------------- 认文件

    /** 文件名看起来是 SVC 导出的合成器（<名字>_SoVits.onnx） */
    fun isSvcOnnxName(n: String) = n.endsWith(ONNX_SUFFIX, ignoreCase = true)

    /** ORT 输入输出 → 核对用的描述 */
    fun ports(m: Map<String, ai.onnxruntime.NodeInfo>): List<SvcModel.Port> = m.map { (k, v) ->
        val ti = v.info as? TensorInfo
        val t = when (ti?.type) { OnnxJavaType.FLOAT -> "float"; OnnxJavaType.INT64 -> "int64"; null -> "?"; else -> ti.type.name.lowercase() }
        SvcModel.Port(k, t, ti?.shape ?: LongArray(0))
    }

    /** 打开 ONNX 核对输入；不对抛 [SvcModel.Problem] */
    fun checkOnnxFile(f: File, c: SvcModel.Conf): SvcModel.Layout {
        val env = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { so ->
            so.setIntraOpNumThreads(1)
            so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            env.createSession(f.absolutePath, so).use { s -> return SvcModel.checkOnnx(ports(s.inputInfo), ports(s.outputInfo), c) }
        }
    }

    /** 核对问题 → 界面文字 */
    fun msg(p: SvcModel.Problem): String {
        val a = p.args
        return when (p.code) {
            SvcModel.Code.NOT_JSON -> tr("json 文件读不了（{0}）", a.getOrElse(0) { "" })
            SvcModel.Code.NOT_SOVITS -> tr("这个 json 不是 so-vits-svc 4 用 onnx_export.py 导出的配置")
            SvcModel.Code.MISSING_FIELD -> tr("json 里缺少 {0}", a.getOrElse(0) { "" })
            SvcModel.Code.BAD_RATE -> tr("json 里的采样率 Rate={0} 不对", a.getOrElse(0) { "" })
            SvcModel.Code.BAD_HOP -> tr("json 里的 Hop={0} 不对", a.getOrElse(0) { "" })
            SvcModel.Code.ENCODER -> tr("暂不支持编码器 {0}：目前只支持 vec768l12 和 vec256l9（json 里 Hubert 为 vec-768-layer-12 或 vec-256-layer-9）", a.getOrElse(0) { "" })
            SvcModel.Code.CONFIG_ENCODER -> tr("暂不支持编码器 {0}：config.json 里 speech_encoder 要是 vec768l12 或 vec256l9", a.getOrElse(0) { "" })
            SvcModel.Code.ENCODER_MISMATCH -> tr("config.json 的编码器是 {0}，和 json 的 {1} 对不上。请用同一个模型的文件", a.getOrElse(0) { "" }, a.getOrElse(1) { "" })
            SvcModel.Code.NO_CHARACTERS -> tr("json 里没有说话人（Characters 为空）")
            SvcModel.Code.MISSING_INPUT -> tr("模型缺少输入 {0}，不是 so-vits-svc 4.1 导出的 ONNX", a.getOrElse(0) { "" })
            SvcModel.Code.EXTRA_INPUT -> tr("模型多了不认识的输入 {0}，不是官方 onnx_export.py 导出的", a.getOrElse(0) { "" })
            SvcModel.Code.BAD_TYPE -> tr("模型输入 {0} 的类型应为 {1}，实际是 {2}", a.getOrElse(0) { "" }, a.getOrElse(1) { "" }, a.getOrElse(2) { "" })
            SvcModel.Code.BAD_SHAPE -> tr("模型输入 {0} 的形状应为 {1}，实际是 {2}", a.getOrElse(0) { "" }, a.getOrElse(1) { "" }, a.getOrElse(2) { "" })
            SvcModel.Code.VOL_MISMATCH -> tr("json 和模型对不上：json 的 Volume 是 {0}，而模型{1}。请用同一次导出的两个文件", a.getOrElse(0) { "" },
                if (a.getOrElse(1) { "" } == "true") tr("有音量输入 vol") else tr("没有音量输入 vol"))
            SvcModel.Code.MIX_MISMATCH -> tr("json 和模型对不上：json 的 CharaMix 是 {0}，模型的 sid 是 {1}。请用同一次导出的两个文件", a.getOrElse(0) { "" }, a.getOrElse(1) { "" })
            SvcModel.Code.NO_OUTPUT -> tr("模型没有音频输出")
            SvcModel.Code.UNSUPPORTED_CONFIG -> tr("这个配置暂不支持直接导入（{0} = {1}），请用电脑端导出 ONNX 后导入", a.getOrElse(0) { "" }, a.getOrElse(1) { "" })
            SvcModel.Code.NOT_SVC_PTH -> if (a.getOrElse(0) { "" } == "RVC") tr("这是 RVC 模型，请在「导入模型」里导入")
                else tr("不是 so-vits-svc 4.1 训练出来的 G 模型（{0}）", a.getOrElse(0) { "" })
            SvcModel.Code.PTH_MISMATCH -> tr("模型和 config.json 对不上：{0} {1}。请用训练这个模型时的 config.json", a.getOrElse(0) { "" }, a.getOrElse(1) { "" })
            SvcModel.Code.NEED_CONFIG -> tr("{0}：还要选训练时用的 config.json（或 <名字>_config.json）", a.getOrElse(0) { "" })
        }
    }

    // ---------------------------------------------------------------- 导入

    class ImportResult(val ok: List<String>, val errs: List<String>)

    /** 「导入模型」里遇到 SVC 的 G_xxx.pth：不按 RVC 转，交给调用方弹窗指去文件变声页 */
    class SvcPthHere : IllegalArgumentException("SVC pth")

    /** 选到的一个文件：直接选的（[uri]）或从 zip 里解压出来的（[file]） */
    private class Src(val name: String, val dir: String, val uri: Uri?, val file: File?)

    /**
     * 文件变声页「导入 SVC 模型」。可以一次多选，也可以选 zip（流式解压到临时目录，里面可以有多组）：
     *  - 电脑导出的 <名字>_SoVits.onnx + <名字>.json（可附训练用 config，核对 speech_encoder）；
     *  - 阶段 B3：训练出来的 G_xxx.pth（或 release.pth）+ 训练用 config，手机上按模板包 svckit 转成 ONNX。
     * 训练用 config 文件名不限（config.json、<名字>_config.json…），按内容认。分组规则见 core SvcImportPlan。
     */
    fun import(ctx: Context, uris: List<Uri>, nameOf: (Uri) -> String, tick: (String) -> Unit): ImportResult {
        val cr = ctx.contentResolver
        val errs = ArrayList<String>(); val ok = ArrayList<String>()
        val work = java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(), "svcimport-").toFile()
        try {
            // 1) 收集文件：zip 先解压
            val srcs = ArrayList<Src>()
            uris.forEachIndexed { i, u ->
                val n = nameOf(u)
                if (n.endsWith(".zip", true)) {
                    tick(tr("{0} · 解压", n))
                    val got = runCatching { cr.openInputStream(u)!!.use { ins ->
                        SvcImportPlan.extractZip(ins, File(work, "z$i")) { en, b -> tick(tr("{0} · 解压 {1}（{2} MB）", n, en, b shr 20)) } } }
                        .onFailure { L.e("SVC 导入：解压 $n 失败", it) }
                    got.exceptionOrNull()?.let { errs += tr("{0}：解压失败（{1}）", n, it.message ?: it.javaClass.simpleName); return@forEachIndexed }
                    val list = got.getOrThrow()
                    L.i("SVC 导入：$n 解压出 ${list.size} 个文件（${list.joinToString(",") { (if (it.dir.isEmpty()) "" else it.dir + "/") + it.name }.take(300)}）")
                    if (list.isEmpty()) errs += tr("{0}：压缩包里没有 SVC 模型文件（.onnx / .pth / .json）", n)
                    list.forEach { e -> srcs += Src(e.name, "$n/${e.dir}", null, e.file) }
                } else srcs += Src(n, "", u, null)
            }
            // 2) 分类：json 按内容分 MoeVS / 训练用 config
            val texts = HashMap<Int, String>()
            val items = ArrayList<SvcImportPlan.Item>()
            srcs.forEachIndexed { i, s ->
                val k = SvcImportPlan.kindOfName(s.name) ?: run {
                    val t = runCatching { open(cr, s).use { ins -> ins.readBytes().let { b -> if (b.size > 1 shl 20) null else String(b, Charsets.UTF_8) } } }.getOrNull()
                    when {
                        t == null -> { errs += tr("{0}：读不了或太大", s.name); null }
                        SvcModel.configEncoder(t) != null || SvcPthImport.isTrainConfig(t) -> { texts[i] = t; SvcImportPlan.Kind.CONFIG }
                        SvcModel.looksLikeMoeVs(t) -> { texts[i] = t; SvcImportPlan.Kind.MOEVS }
                        s.uri == null -> SvcImportPlan.Kind.OTHER   // zip 里的其它 json（如说明）不管
                        else -> { errs += tr("{0}：不是 SVC 的 json（要电脑导出的 <名字>.json 或训练用的 config.json）", s.name); null }
                    }
                } ?: return@forEachIndexed
                items += SvcImportPlan.Item(s.name, s.dir, k, i)
            }
            val plan = SvcImportPlan.group(items)
            for ((it, why) in plan.issues) errs += when (why) {
                SvcImportPlan.Issue.NO_JSON -> tr("{0}：还要选同一次导出的 {1}.json", it!!.name, SvcImportPlan.onnxStem(it.name))
                SvcImportPlan.Issue.NO_CONFIG -> tr("{0}：还要选训练时用的 config.json（或 <名字>_config.json）", it!!.name)
                SvcImportPlan.Issue.ORPHAN_JSON -> tr("{0}：没有对应的 _SoVits.onnx", it!!.name)
                SvcImportPlan.Issue.NOTHING -> tr("还要选同一次导出的 <名字>_SoVits.onnx，或训练出来的 G_xxx.pth")
                SvcImportPlan.Issue.UNKNOWN -> tr("{0}：不是 SVC 模型文件（要 <名字>_SoVits.onnx 和 <名字>.json，或 G_xxx.pth 和 config.json，或装着它们的 zip）", it!!.name)
                SvcImportPlan.Issue.AUX_ALONE, SvcImportPlan.Issue.AUX_AMBIGUOUS -> continue
            }
            if (srcs.isEmpty() && errs.isEmpty()) errs += tr("没选到文件")
            for ((it, why) in plan.issues) when (why) {
                SvcImportPlan.Issue.AUX_ALONE -> errs += tr("{0}：聚类 / 检索文件要和模型一起选，或选中模型后点「附加文件」", it!!.name)
                SvcImportPlan.Issue.AUX_AMBIGUOUS -> errs += tr("{0}：一次导入了好几个模型，分不清它属于哪个，请导入后选中模型再点「附加文件」", it!!.name)
                else -> {}
            }
            val named = HashMap<Any, String>()   // 分组 → 导入后的模型名（挂附加文件用）
            // 3) 电脑导出的 onnx + json
            for (g in plan.onnx) {
                val s = srcs[g.onnx.ref]; val n = s.name
                val jsonText = texts.getValue(g.json.ref)
                val tmp = File(dir(ctx).also { it.mkdirs() }, "import_${System.nanoTime()}.part")
                try {
                    val c = SvcModel.parseConf(jsonText, g.stem)
                    g.config?.let { cf -> SvcModel.checkConfigEncoder(texts.getValue(cf.ref), c.encoder) }
                    val name = safeName(c.name).ifEmpty { safeName(g.stem) }.ifEmpty { "svc" }
                    tick(n)
                    if (s.file != null) { if (!s.file.renameTo(tmp)) { s.file.inputStream().use { i -> tmp.outputStream().use { i.copyTo(it, 1 shl 20) } } } }
                    else cr.openInputStream(s.uri!!)!!.use { i -> tmp.outputStream().use { i.copyTo(it, 1 shl 20) } }
                    ModelCheck.onnxProblem(tmp)?.let { why -> throw IllegalStateException(tr("{0} 文件不完整或已损坏（{1}）", n, why)) }
                    tick(tr("{0} · 核对输入", n))
                    val lay = checkOnnxFile(tmp, c)
                    val dst = onnx(ctx, name)
                    dst.delete()
                    if (!tmp.renameTo(dst)) throw java.io.IOException(tr("改名失败：{0}", dst.name))
                    json(ctx, name).writeText(jsonText)
                    ok += name; named[g] = name
                    L.i("SVC 导入 $n + ${g.json.name}${g.config?.let { " + " + it.name } ?: ""} → $name：${c.rate}Hz hop=${c.hop} 编码器=${c.hubert} 说话人=${c.characters.size}（${c.characters.joinToString(",").take(80)}） " +
                        "CharaMix=${c.charaMix}/sid=${lay.sid} 音量=${c.volume} ${dst.length() shr 20}MB")
                } catch (p: SvcModel.Problem) {
                    L.w("SVC 导入 $n 失败：${p.code} ${p.args.joinToString(",")}")
                    errs += "$n：" + msg(p)
                } catch (t: Throwable) {
                    L.e("SVC 导入 $n 失败", t)
                    errs += "$n：" + (if (t is OutOfMemoryError) tr("内存不足") else (t.message ?: t.javaClass.simpleName))
                } finally { tmp.delete() }
            }
            // 4) 阶段 B3：训练出来的 pth + config，手机上转 ONNX
            for (g in plan.pth) {
                val s = srcs[g.pth.ref]
                try {
                    ok += importPth(ctx, s, texts.getValue(g.config.ref), g.config.name, g.nameHint, work, tick).also { named[g] = it }
                } catch (p: SvcModel.Problem) {
                    L.w("SVC pth 导入 ${s.name} 失败：${p.code} ${p.args.joinToString(",")}")
                    errs += "${s.name}：" + msg(p)
                } catch (t: Throwable) {
                    L.e("SVC pth 导入 ${s.name} 失败", t)
                    errs += "${s.name}：" + (if (t is OutOfMemoryError) tr("内存不足，转换失败（本机给 App 的内存上限 {0} MB）", PthImport.heapMaxMb()) else (t.message ?: t.javaClass.simpleName))
                }
            }
            // 5) 阶段 B4：一起选的聚类 / 检索文件挂到对应的模型上
            for (ln in plan.aux) {
                val g: Any = ln.onnx ?: ln.pth ?: continue
                val name = named[g] ?: continue   // 模型没导入成功，附加文件也不挂
                val s = srcs[ln.item.ref]
                val cfgText = (ln.onnx?.config ?: ln.pth?.config)?.let { texts[it.ref] }
                try { attachParts(ctx, name, readAux(ctx, s, work, tick), SvcAux.spkIds(cfgText), errs, s.name) }
                catch (t: Throwable) {
                    L.e("SVC 附加 ${s.name} 失败", t)
                    errs += "${s.name}：" + (if (t is OutOfMemoryError) tr("内存不足") else (t.message ?: t.javaClass.simpleName))
                }
            }
        } finally { work.deleteRecursively() }
        return ImportResult(ok, errs)
    }

    private fun open(cr: android.content.ContentResolver, s: Src): java.io.InputStream =
        s.file?.inputStream() ?: cr.openInputStream(s.uri!!) ?: throw java.io.IOException(tr("打不开 {0}", s.name))

    /**
     * 阶段 B3：G_xxx.pth + 训练用 config → <名字>_SoVits.onnx + <名字>.json。
     * 先核对 config（编码器 vec768l12 或 vec256l9，结构要在模板覆盖范围内），再读 pth 的 model 字典（不读优化器状态），
     * 按 svckit 模板与配方逐个张量写出 fp32 ONNX，最后与电脑导出的模型一样建会话核对输入。
     */
    private fun importPth(ctx: Context, s: Src, cfgText: String, cfgName: String, hint: String?, work: File, tick: (String) -> Unit): String {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val mem = PthImport.MemWatch(); mem.mark("开始")
        val c = SvcPthImport.parseConfig(cfgText)
        val name = safeName(hint ?: (if (c.speakers.size == 1) c.speakers.first().first else null) ?: s.name.substringBeforeLast('.')).ifEmpty { "svc" }
        L.i("SVC pth 导入 ${s.name} + $cfgName → $name：模板 ${c.key} 编码器=${c.encoder} 说话人=${c.speakers.size}（${c.speakers.joinToString(",") { "${it.first}=${it.second}" }.take(80)}） " +
            "音量=${c.vol} n_speakers=${c.nSpeakers}；堆上限 ${PthImport.heapMaxMb()}MB")
        // 直接选的 .pth：能随机读就原地读（/proc/self/fd），省一次几百 MB 的复制；不行再复制到缓存
        val pfd = if (s.file == null) runCatching { ctx.contentResolver.openFileDescriptor(s.uri!!, "r") }.getOrNull() else null
        val direct = pfd?.let { d -> File("/proc/self/fd/${d.fd}").takeIf { f ->
            runCatching { java.io.RandomAccessFile(f, "r").use { r -> r.length() > 0 && r.length() == d.statSize } }.getOrDefault(false) } }
        val pthFile = s.file ?: direct ?: File(work, "in_${System.nanoTime()}.pth").also { f ->
            tick(tr("{0} · 读取", s.name))
            ctx.contentResolver.openInputStream(s.uri!!)!!.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 20) } }
        }
        L.i("SVC pth 导入 ${s.name}：${pthFile.length() shr 20}MB，${if (s.file != null) "zip 解压" else if (direct != null) "原地读" else "复制到缓存"}")
        val tCopy = android.os.SystemClock.elapsedRealtime()
        val kitDir = File(work, "kit_${c.key}").also { it.mkdirs() }
        val (tpl, plan) = ctx.assets.open("svckit/" + SvcPthImport.KIT).use { SvcPthImport.readKit(it, c.key, kitDir) }
        val out = File(dir(ctx).also { it.mkdirs() }, "import_${System.nanoTime()}.onnx")
        try {
            val r = PthImport.openPth(pthFile).use { p ->
                mem.mark("读入 pkl")
                if (!SvcPthImport.isSvcPth(p)) throw SvcModel.Problem(SvcModel.Code.NOT_SVC_PTH, if ((p.root as? Map<*, *>)?.containsKey("weight") == true) "RVC" else "")
                tpl.inputStream().use { ti ->
                    SvcPthImport.build(p, c, plan, ti, out) { i, n -> if (i % 40 == 0 || i == n) { mem.sample(); tick(tr("{0} · 生成 ONNX {1}/{2}", s.name, i, n)) } }
                }
            }
            mem.mark("写完")
            val tBuild = android.os.SystemClock.elapsedRealtime()
            val jsonText = SvcPthImport.moeVsJson(name, c)
            val conf = SvcModel.parseConf(jsonText, name)
            tick(tr("{0} · 核对输入", s.name))
            val lay = checkOnnxFile(out, conf)
            val dst = onnx(ctx, name)
            dst.delete()
            if (!out.renameTo(dst)) throw java.io.IOException(tr("改名失败：{0}", dst.name))
            json(ctx, name).writeText(jsonText)
            val t1 = android.os.SystemClock.elapsedRealtime()
            L.i("SVC pth 导入完成 $name：${r.tensors} 个张量（pth ${r.dtype}）→ ${dst.length() shr 20}MB fp32 ONNX，sid=${lay.sid} 音量=${lay.vol}；" +
                "耗时 复制 ${tCopy - t0}ms 生成 ${tBuild - tCopy}ms 核对 ${t1 - tBuild}ms 合计 ${t1 - t0}ms；内存 $mem")
            return name
        } catch (e: Throwable) {
            L.w("SVC pth 导入 ${s.name} 中止：${e.javaClass.simpleName} ${e.message}；内存 $mem")
            throw e
        } finally { out.delete(); runCatching { pfd?.close() } }
    }

    fun safeName(s: String) = s.replace(Regex("[^\\p{L}\\p{N}_.-]+"), "_").trim('_', '.').take(60)
}
