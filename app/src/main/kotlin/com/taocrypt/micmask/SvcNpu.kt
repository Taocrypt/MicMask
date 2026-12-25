package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import micmask.core.DecOnnx
import micmask.core.SvcModel
import micmask.core.SvcNsfSource
import micmask.core.SvcSplit
import micmask.core.VocoderSplit
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 文件变声 SVC 合成器的骁龙 NPU 加速（阶段 B6 / S3，方案 work/svc-npu/PLAN.md）。
 *
 * 只把 dec（NSF-HiFiGAN 主干，占合成九成以上耗时）放到 QNN HTP 上以 fp16 跑，固定 256 帧一块；
 * 前半图（enc_p + flow）留在 CPU，正弦源在图外算（[SvcNsfSource]）。拆分产物和 QNN 上下文缓存放在
 * files/svcnpu/<模型名>__<大小>_<修改时间>/，首次生成上下文要编译十几秒（推断），之后直接加载。
 * 首次还用固定种子的两块样本和 ORT CPU fp32 比 SNR，判定沿用实时 RVC 的滞回规则（[QnnVocoder.verdict]）。
 * 用的 QNN 库就是 AI 变声页下载的 NPU 组件（不进仓库、不进 APK）；没有组件、不是受支持的骁龙、判定不通过时返回原因，调用方用 CPU。
 */
internal object SvcNpu {
    /** 本机芯片在 QNN 架构表里（骁龙，V73 / V75 / V79 / V81），或天玑 NPU 可用（阶段 B10-MTK，[SvcNpuMtk]，未经真机验证） */
    fun supported(): Boolean = QnnPack.deviceArch() != null || MtkSvcDec.supported()

    /** 已下载的 NPU 组件目录；没有为 null */
    fun qnnDir(ctx: Context): File? = QnnPack.deviceArch()?.let { a -> QnnPack.installedDir(QnnPack.appDirs(ctx, a, allowInternal = true), a) }

    /**
     * 阶段 B7：App 进程里能 dlopen 的目录。实时 AI 变声的 QNN 在注入进程里加载：Shizuku / ROOT 是 shell 进程，
     * 组件复制到 /data/local/tmp/micmask-models/ 再加载；系统权限模式在 App 进程里，复制到 no_backup/injector-models/
     * （[QnnPack.shellDir]），从来不从外部存储直接加载。文件变声在 App 进程里跑，原来直接 System.load 外部目录里的库，
     * 被类加载器命名空间拒绝（12-22 vivo SM8650 实测 not accessible for the namespace "clns-4"）。
     * 现在：本进程已加载过 QNN（系统权限模式下实时变声先加载了）就沿用那个目录；下载目录本身就在 App 内部（系统权限模式的备用目录）直接用；
     * 否则复制到 no_backup/qnn-load/qnn-<版本>-<架构>/（[QnnPack.localCopy]，大小或版本变了才重新复制，SHA-256 校验）。
     */
    internal fun loadDir(ctx: Context, src: File, arch: String): File {
        QnnVocoder.loaded?.let { return File(it).also { d -> L.i("SVC NPU：本进程已从 ${d.path} 加载 QNN，沿用") } }
        val data = runCatching { ctx.dataDir.canonicalPath }.getOrDefault(ctx.dataDir.absolutePath)
        if (runCatching { src.canonicalPath }.getOrDefault(src.absolutePath).startsWith(data + "/")) {
            L.i("SVC NPU：NPU 组件在 App 内部目录 ${src.path}，直接加载"); return src
        }
        val (d, why) = try { QnnPack.localCopy(src, QnnPack.appLoadRoot(ctx), arch, inUse = { it.absolutePath == QnnVocoder.loaded }) }
            catch (e: Throwable) {
                L.e("SVC NPU：复制 NPU 组件到 App 内部目录失败", e)
                throw Unavailable(tr("复制 NPU 组件失败：{0}", e.message?.take(80) ?: ""))
            }
        L.i("SVC NPU：App 进程不能从外部存储加载原生库，改从 App 内部目录 ${d.path} 加载（$why）")
        return d
    }

    class Ready(val split: SvcSplit, val desc: String, private val closers: List<AutoCloseable>) : AutoCloseable {
        override fun close() { closers.forEach { runCatching { it.close() } } }
    }

    class Unavailable(msg: String) : Exception(msg)

    /**
     * 准备拆开跑的合成器。失败抛 [Unavailable]（原因给日志和界面），调用方回 CPU。
     * [frontOpts] = 前半图的 CPU 会话选项（跟随 SVC 推理线程设置）。[onStage] = 界面进度文字。
     *
     * 阶段 B8：
     *  - 块长改由 [SvcSplit.npuWin] 定（upp=512 时 120 帧，图里最长一维 < 65536），图版本 [QnnVocoder.SVC_GRAPH] 进缓存名；
     *  - 失败记忆：同一模型（拆分目录含名字、大小、修改时间、拆分格式）+ 图版本 + 块长 + 架构 + QNN 版本上次校验不通过，
     *    一开始就返回，不加载 QNN、不拆分、不编译；
     *  - 内存：前半图会话只在算校验样本时开一下，编译 QNN 时不驻留，编译完再开。
     */
    fun prepare(ctx: Context, env: OrtEnvironment, name: String, synF: File, conf: SvcModel.Conf, layout: SvcModel.Layout,
                onStage: (String) -> Unit = {}, frontOpts: () -> OrtSession.SessionOptions): Ready {
        // 阶段 B10-MTK：天玑走 LiteRT + NeuroPilot（拆分、校验、失败记忆、回退 CPU 与骁龙一致）
        if (QnnPack.deviceArch() == null && MtkSvcDec.supported()) return SvcNpuMtk.prepare(ctx, env, name, synF, conf, layout, onStage, frontOpts)
        val arch = QnnPack.deviceArch() ?: throw Unavailable(tr("本机不是支持的骁龙芯片"))
        val src = qnnDir(ctx) ?: throw Unavailable(tr("还没有下载 NPU 组件（在 AI 变声页「高级」里下载）"))
        val t0 = System.nanoTime()
        val d = splitDir(ctx, name, synF)
        val blob = File(d, "dec.mmvoc")
        // 旧图版本的缓存和判定（B7 的 dec.qnn256_*）删掉，省存储
        d.listFiles()?.forEach { f -> if (f.name.startsWith("dec.qnn") || (f.name.startsWith("dec.g") && !f.name.startsWith("dec.g${QnnVocoder.SVC_GRAPH}."))) f.delete() }
        var sp = readSplit(d)
        // 失败记忆：拆分结果里有 upp 才知道块长；没有拆分结果就不可能有判定
        sp?.let { s0 ->
            QnnVocoder.svcPrevFail(blob, SvcSplit.npuWin(s0.upp), arch)?.let { why ->
                L.i("SVC NPU：这个模型上次 NPU 校验不通过（$why），直接用 CPU，不再编译")
                throw Unavailable(tr("这个模型上次 NPU 校验不通过，直接用 CPU"))
            }
        }
        val dir = loadDir(ctx, src, arch)
        if (!QnnVocoder.init(dir)) throw Unavailable(tr("NPU 组件加载失败"))
        L.i("SVC NPU：QNN 库加载目录 ${QnnVocoder.loaded ?: dir.path}（下载目录 ${src.path}）")
        if (sp == null) sp = writeSplit(d, name, synF, "SVC NPU")
        val front = sp.front; val zName = sp.zName; val condName = sp.condName
        val upp = sp.upp; val nsfW = sp.nsfW; val nsfB = sp.nsfB
        val t = SvcSplit.npuWin(upp)
        val closers = ArrayList<AutoCloseable>()
        try {
            // 校验样本只在没有判定时要；前半图会话用完就关，不和 QNN 编译同时驻留
            val needSamples = !File(QnnVocoder.svcBase(blob, t, arch).path + ".json").isFile
            val samples = if (!needSamples) emptyList() else frontOpts().let { fo ->
                closers += fo
                env.createSession(front.absolutePath, fo).use { fs -> samples(env, fs, conf, layout, zName, condName, t, nsfW, nsfB, upp) }
            }
            val dec = QnnVocoder.openSvc(env, dir, blob, t, condName != null, samples, onStage) ?: throw Unavailable(QnnVocoder.lastSvcWhy ?: tr("NPU 合成器不可用"))
            closers += dec
            val fo = frontOpts().also { closers += it }
            val fs = env.createSession(front.absolutePath, fo).also { closers += it }
            val desc = "NPU fp16 $arch T=$t ${QnnVocoder.lastSvcDesc}"
            val split = SvcSplit(fs, zName, condName, nsfW, nsfB, upp, { z, h, c -> dec.run(z, h, c) }, t, SvcSplit.CTX, SvcSplit.XF, desc)
            L.i("SVC NPU：$name 就绪 $desc，准备用时 ${(System.nanoTime() - t0) / 1_000_000}ms，原生堆 ${android.os.Debug.getNativeHeapAllocatedSize() shr 20}MB")
            return Ready(split, desc, closers.reversed())
        } catch (e: Throwable) {
            closers.reversed().forEach { runCatching { it.close() } }
            throw e
        }
    }

    /** 拆好的 dec 权重、前半图和正弦源参数（骁龙、天玑共用，阶段 B11 从两份 prepare 里抽出来） */
    internal class Split(val dir: File, val blob: File, val front: File, val zName: String, val condName: String?,
                         val upp: Int, val nsfW: FloatArray, val nsfB: Float)

    /**
     * 拆分目录 files/svcnpu/<模型名>__<大小>_<修改时间>_f<格式>/；同一模型的旧拆分（模型重新导入过）删掉。
     * 骁龙和天玑不会出现在同一台手机上，同一个目录不会互相覆盖；图缓存前缀不同（dec.g* / dec.mtkg*）。
     */
    internal fun splitDir(ctx: Context, name: String, synF: File): File {
        val root = File(ctx.filesDir, "svcnpu").also { it.mkdirs() }
        val stem = "${safe(name)}__${synF.length()}_${synF.lastModified()}_f${VocoderSplit.FORMAT}"
        root.listFiles()?.forEach { d -> if (d.name.startsWith(safe(name) + "__") && d.name != stem) d.deleteRecursively() }
        return File(root, stem).also { it.mkdirs() }
    }

    /** 读已有的拆分结果；不完整或读不了为 null */
    internal fun readSplit(d: File): Split? {
        val blob = File(d, "dec.mmvoc"); val front = File(d, "front.onnx"); val meta = File(d, "split.json")
        if (!(meta.isFile && blob.isFile && front.isFile)) return null
        return runCatching { parse(d, org.json.JSONObject(meta.readText())) }.getOrNull()
    }

    /** 拆分并写出 dec.mmvoc / front.onnx / split.json；[tag] 是日志前缀 */
    internal fun writeSplit(d: File, name: String, synF: File, tag: String): Split {
        val t0 = System.nanoTime()
        val blob = File(d, "dec.mmvoc"); val front = File(d, "front.onnx")
        val plan = try { VocoderSplit.planSvc(VocoderSplit.map(synF), blob) } catch (e: VocoderSplit.Unsupported) {
            throw Unavailable(tr("这个模型的结构拆不开（{0}）", e.message ?: ""))
        }
        VocoderSplit.write(plan, front, pruned = true)
        val mj = org.json.JSONObject().put("z", plan.z).put("cond", plan.cond ?: "").put("upp", plan.upp)
            .put("w", org.json.JSONArray(plan.nsfW!!.map { it.toDouble() })).put("b", plan.nsfB.toDouble()).put("summary", plan.summary)
        File(d, "split.json").writeText(mj.toString())
        L.i("$tag：已拆分 $name：${plan.summary}，前半图 ${front.length() shr 20}MB，用时 ${(System.nanoTime() - t0) / 1_000_000}ms")
        return parse(d, mj)
    }

    private fun parse(d: File, mj: org.json.JSONObject): Split {
        val wa = mj.getJSONArray("w")
        return Split(d, File(d, "dec.mmvoc"), File(d, "front.onnx"), mj.getString("z"), mj.optString("cond").ifEmpty { null },
            mj.getInt("upp"), FloatArray(wa.length()) { wa.getDouble(it).toFloat() }, mj.getDouble("b").toFloat())
    }

    /**
     * 校验样本：前半图在固定种子的合成输入上跑 [t] 帧，得到 z / cond，har 用图外正弦源（固定种子）。两组，f0 不同。
     */
    internal fun samples(env: OrtEnvironment, fs: OrtSession, conf: SvcModel.Conf, layout: SvcModel.Layout, zName: String, condName: String?,
                        t: Int, nsfW: FloatArray, nsfB: Float, upp: Int): List<Triple<FloatArray, FloatArray, FloatArray?>> =
        listOf(170f to 11L, 260f to 23L).map { (base, seed) ->
            val r = java.util.Random(seed)
            val f0 = FloatArray(t) { i -> base + 40f * kotlin.math.sin(i / 20.0).toFloat() }
            val ins = LinkedHashMap<String, OnnxTensor>()
            try {
                val names = fs.inputNames
                val d = conf.dim
                fun put(n: String, mk: () -> OnnxTensor) { if (n in names) ins[n] = mk() }
                put("c") { OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t * d) { (r.nextGaussian() * 0.5).toFloat() }), longArrayOf(1, t.toLong(), d.toLong())) }
                put("f0") { OnnxTensor.createTensor(env, FloatBuffer.wrap(f0), longArrayOf(1, t.toLong())) }
                put("mel2ph") { OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(t) { it + 1L }), longArrayOf(1, t.toLong())) }
                put("uv") { OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t) { 1f }), longArrayOf(1, t.toLong())) }
                put("noise") { OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(SvcModel.NOISE_CH * t) { (r.nextGaussian() * 0.4).toFloat() }), longArrayOf(1, SvcModel.NOISE_CH.toLong(), t.toLong())) }
                put("sid") {
                    if (layout.sid == SvcModel.Sid.MIX) { val n = conf.characters.size; OnnxTensor.createTensor(env, FloatBuffer.wrap(SvcModel.mixRows(t, n, 0)), longArrayOf(t.toLong(), n.toLong())) }
                    else OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(0)), longArrayOf(1))
                }
                if (layout.vol) put("vol") { OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t) { 0.1f }), longArrayOf(1, t.toLong())) }
                fs.run(ins, listOfNotNull(zName, condName).toSet()).use { res ->
                    val zt = res.get(zName).get() as OnnxTensor
                    val z = FloatArray(zt.floatBuffer.remaining()).also { zt.floatBuffer.get(it) }
                    val cond = condName?.let { cn ->
                        val ct = res.get(cn).get() as OnnxTensor
                        val sh = (ct.info as TensorInfo).shape; val c0 = sh[1].toInt(); val cl = sh[2].toInt()
                        val cb = FloatArray(c0 * cl).also { ct.floatBuffer.get(it) }
                        if (cl == t) cb else FloatArray(c0 * t) { k -> cb[(k / t) * cl] }
                    }
                    Triple(z, SvcNsfSource.har(f0, nsfW, nsfB, conf.rate, upp, seed), cond)
                }
            } finally { ins.values.forEach { runCatching { it.close() } } }
        }

    internal fun safe(n: String) = n.replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]"), "_").take(40)
}
