package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import micmask.core.DecDiag
import micmask.core.DecOnnx
import micmask.core.VocoderSplit
import java.io.File
import java.nio.FloatBuffer

/**
 * 骁龙 NPU（QNN HTP）声码器：与 NEON 声码器共用拆分产物（前半图 + MMVOC16 权重），
 * 把 MMVOC16 里的 NSF-HiFiGAN dec 写成 HTP 能整图接受的 fp32 ONNX（固定形状），由 HTP 以 fp16 执行。
 *
 * 改写（做法移植自 nasuiyile/mobile-rvc，MIT）：
 *  - 谐波源上的 noise_convs（单输入通道、kernel=2s、stride=s）→ 在 CPU 上把 har 按 s 做多相分解，
 *    图里变成 s 个输入通道上的 3 抽头普通卷积，W'[c,p,j] = W[c,(j-1)s+p+s/2]（越界为 0）；
 *  - 48k 重采样尾巴不进图，在 CPU 上做多相 FIR（与 NEON 声码器同一实现）。
 * 首次为某音色 + 块长生成 QNN 上下文缓存（约 5–9 秒），之后从缓存加载（约 0.2 秒）。
 * 首次还会与 fp32 原生声码器比对输出，SNR 不够就判为不可用（回退）。
 *
 * 判定稳定性（2.1.1-alpha.9）：
 *  - 校验输入改为固定种子的多组样本（调用方给），SNR 按总能量合并，同一设备 + 模型 + QNN 版本结果可复现；
 *    以前用随机输入单次比对，同一音色在阈值附近时每次判定可能不同（实测 17.4 dB 被永久判死）。
 *  - 滞回：≥ [CHECK_SNR_DB] 启用，< [FAIL_SNR_DB] 才禁用；中间灰区沿用该缓存之前的结论，没有之前结论按不启用。
 *  - 结论写进 .json（rule=[RULE]），同一进程内同一缓存只判一次，不来回切。
 *  - 旧规则（无 rule 字段）落在灰区的「不可用」结论按新规则重判一次（需重新生成上下文，约 5–9 秒，只此一次）。
 */
object QnnVocoder {
    private const val CHECK_SNR_DB = 20.0
    private const val FAIL_SNR_DB = 15.0
    private const val RULE = 2

    /** 本进程内已下的结论（缓存路径 → 是否可用），同一会话不重判 */
    private val verdicts = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 滞回判定：≥20 启用，<15 禁用，灰区沿用 prev（没有按不启用） */
    internal fun verdict(snr: Double, prev: Boolean?): Boolean = when {
        snr >= CHECK_SNR_DB -> true
        snr < FAIL_SNR_DB -> false
        else -> prev ?: false
    }

    @Volatile private var loadedDir: String? = null
    /** 本进程已从哪个目录加载了 QNN 库（没加载为 null） */
    val loaded: String? get() = loadedDir

    /** 本线程最近一次 [open] 因校验 SNR 不够而返回 null 时的 SNR（其他原因或通过时为 null）。调用方据此判断灰区（rt-overload） */
    private val rejectSnr = ThreadLocal<Double?>()
    fun lastRejectSnr(): Double? = rejectSnr.get()
    fun clearReject() = rejectSnr.set(null)

    /** 预加载 QNN 库并设置 DSP 搜索路径；同进程只做一次 */
    @Synchronized fun init(dir: File): Boolean {
        if (loadedDir == dir.absolutePath) return true
        if (loadedDir != null) { L.w("QNN 已从 $loadedDir 加载，忽略 ${dir.path}"); return true }
        runCatching { android.system.Os.setenv("ADSP_LIBRARY_PATH", "${dir.absolutePath};/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp", true) }
        // Stub 依赖厂商库 libcdsprpc.so：App 进程靠清单 uses-native-library 放行；shell(app_process) 进程的命名空间里找不到它时，
        // 依次试 loadLibrary、绝对路径、复制到组件目录再加载（一加 SM8750 / Android 17 实测 shell 里 not found）
        if (runCatching { System.loadLibrary("cdsprpc") }.isFailure) {
            val sys = listOf("/vendor/lib64/libcdsprpc.so", "/system/vendor/lib64/libcdsprpc.so", "/odm/lib64/libcdsprpc.so").map(::File).firstOrNull { it.isFile }
            val e1 = sys?.let { f -> runCatching { System.load(f.absolutePath) }.exceptionOrNull() }
            if (sys == null) L.w("QNN：找不到 libcdsprpc.so")
            else if (e1 != null) {
                val cp = File(dir, "libcdsprpc.so")
                val e2 = runCatching { if (!cp.isFile || cp.length() != sys.length()) sys.copyTo(cp, true); System.load(cp.absolutePath) }.exceptionOrNull()
                if (e2 != null) L.w("QNN：加载 libcdsprpc.so 失败（${e1.message}；复制后：${e2.message}）")
                else L.i("QNN：libcdsprpc.so 已从组件目录加载（直接加载失败：${e1.message}）")
            } else L.i("QNN：libcdsprpc.so 已从 ${sys.path} 加载")
        }
        val stubs = dir.listFiles()?.map { it.name }?.filter { Regex("libQnnHtpV\\d+Stub\\.so").matches(it) }.orEmpty()
        for (n in listOf("libQnnSystem.so") + stubs + listOf("libQnnHtp.so", "libQnnHtpPrepare.so")) {
            val f = File(dir, n)
            if (!f.isFile) continue
            try { System.load(f.absolutePath) } catch (t: Throwable) { L.e("QNN 预加载 $n 失败", t); return false }
        }
        loadedDir = dir.absolutePath
        L.i("QNN 库已加载：${dir.path}")
        return true
    }

    // ------------------------------------------------------------ MMVOC16 解析与 ONNX 写出：阶段 B6 移到 core（[DecOnnx]），SVC 文件变声共用

    // ------------------------------------------------------------ 运行

    class Dec internal constructor(
        private val env: OrtEnvironment, private val s: OrtSession, private val sp: DecOnnx.Spec, val t: Int, private val hasCond: Boolean,
        val desc: String,
    ) : java.io.Closeable {
        private val lens = IntArray(sp.stages.size).also { var l = t; for ((i, st) in sp.stages.withIndex()) { l *= st.rate; it[i] = l } }
        private val poly = Array(sp.stages.size) { i -> FloatArray(sp.stages[i].noiseS * lens[i]) }

        /** 与 NeonVocoder.Dec.run 同样的接口：z[C*T] har[T*upp] cond[c0]? → 48k 波形 [T*480] */
        @Synchronized fun run(z: FloatArray, tt: Int, har: FloatArray, cond: FloatArray?): FloatArray {
            require(tt == t) { "块长 $tt 与 NPU 图 $t 不符" }
            val ins = LinkedHashMap<String, OnnxTensor>()
            try {
                ins["z"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(z), longArrayOf(1, sp.cin.toLong(), t.toLong()))
                if (hasCond) ins["cond"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(cond ?: FloatArray(sp.c0)), longArrayOf(1, sp.c0.toLong(), 1))
                for ((i, st) in sp.stages.withIndex()) {
                    val sN = st.noiseS; val lo = lens[i]; val p = poly[i]
                    for (m in 0 until lo) { val base = m * sN; for (ph in 0 until sN) p[ph * lo + m] = har[base + ph] }
                    ins["h$i"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(p), longArrayOf(1, sN.toLong(), lo.toLong()))
                }
                s.run(ins).use { res ->
                    val fb = (res.get(0) as OnnxTensor).floatBuffer
                    val y = FloatArray(fb.remaining()); fb.get(y)
                    return tail(y)
                }
            } finally { ins.values.forEach { runCatching { it.close() } } }
        }

        private fun tail(o: FloatArray): FloatArray = DecOnnx.tail48(sp, t, o)

        override fun close() { runCatching { s.close() } }
    }

    private fun qnnOpts(dir: File, gen: File?): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(1); setInterOpNumThreads(1)
        addQnn(mapOf(
            "backend_path" to File(dir, "libQnnHtp.so").absolutePath,
            "htp_performance_mode" to "burst",
            "enable_htp_fp16_precision" to "1",
            "htp_graph_finalization_optimization_mode" to "3",
        ))
        addConfigEntry("session.disable_cpu_ep_fallback", "1")
        if (gen != null) {
            addConfigEntry("ep.context_enable", "1")
            addConfigEntry("ep.context_file_path", gen.absolutePath)
            addConfigEntry("ep.context_embed_mode", "1")
        }
    }

    /**
     * 为拆分产物准备 NPU 声码器。t = 前半图 z 的帧数（块长相关）。
     * 缓存：<拆分目录>/<stem>.qnn<T>_<架构>.ctx.onnx；校验结论 .qnn<T>_<架构>.json（不通过就不再试）。
     * ref = fp32 参考实现（原生声码器），用于首次校验；为 null 时跳过校验。
     */
    fun open(env: OrtEnvironment, dir: File, split: NeonVocoder.Split, t: Int, samples: List<Triple<FloatArray, FloatArray, FloatArray?>>?,
             ref: ((FloatArray, Int, FloatArray, FloatArray?) -> FloatArray)?): Dec? {
        rejectSnr.set(null)
        val arch = QnnPack.deviceArch() ?: return null
        val stem = split.blob.name.removeSuffix(".mmvoc")
        val base = File(split.blob.parentFile, "$stem.qnn${t}_${arch}_${QnnPack.VERSION}")
        val ctx = File(base.path + ".ctx.onnx"); val meta = File(base.path + ".json")
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        val prevOk: Boolean? = mj?.optBoolean("ok", true)
        val prevSnr: Double? = mj?.let { j -> j.optDouble("snr").takeIf { !it.isNaN() }
            ?: Regex("SNR (-?[0-9.]+) dB").find(j.optString("why"))?.groupValues?.get(1)?.toDoubleOrNull() }
        // 旧规则（随机输入单次比对）落在灰区的「不可用」：按新规则重判一次
        val recheck = mj != null && prevOk == false && mj.optInt("rule", 1) < RULE && prevSnr != null && prevSnr >= FAIL_SNR_DB
        val sessionNo = verdicts[base.path] == false
        if (sessionNo || (prevOk == false && !recheck)) {
            L.w("NPU 声码器：之前判定不可用（${mj?.optString("why") ?: "本次运行已判定"}）")
            rejectSnr.set(prevSnr); return null
        }
        if (recheck) L.i("NPU 声码器：旧结论 SNR ${"%.1f".format(prevSnr)} dB 在灰区（${FAIL_SNR_DB}–${CHECK_SNR_DB}），按新规则（固定样本 + 滞回）重判一次")
        val hasCond = split.cond != null
        val t0 = System.nanoTime()
        var genMs = 0L
        if (!ctx.isFile || ctx.length() == 0L) {
            val g = File(base.path + ".dec.onnx")
            try {
                DecOnnx.writeGraph(DecOnnx.parse(split.blob, weights = true), t, hasCond, g)
                QnnShim.locked(null, "NPU 声码器编译") { env.createSession(g.absolutePath, qnnOpts(dir, ctx)).close() }
            } catch (e: Throwable) {
                ctx.delete()
                L.e("NPU 声码器：生成 QNN 上下文失败", e)
                meta.writeText(org.json.JSONObject().put("ok", false).put("why", "生成失败：${e.message?.take(160)}").toString())
                return null
            } finally { g.delete() }
            genMs = (System.nanoTime() - t0) / 1_000_000
            L.i("NPU 声码器：已生成 QNN 上下文 ${ctx.name}（${ctx.length() shr 10} KB，${genMs}ms）")
        }
        val sp = DecOnnx.parse(split.blob, weights = false)   // 运行只要结构，权重已在 QNN 上下文里
        val t1 = System.nanoTime()
        val s = try { QnnShim.locked(null, "NPU 声码器加载") { env.createSession(ctx.absolutePath, qnnOpts(dir, null)) } } catch (e: Throwable) {
            L.e("NPU 声码器：从缓存加载失败，删缓存下次重建", e); ctx.delete(); return null
        }
        val loadMs = (System.nanoTime() - t1) / 1_000_000
        val dec = Dec(env, s, sp, t, hasCond, "QNN HTP fp16 $arch · T=$t · 加载 ${loadMs}ms${if (genMs > 0) " · 首次编译 ${genMs}ms" else ""}")
        if (!samples.isNullOrEmpty() && ref != null && (!meta.isFile || recheck) && verdicts[base.path] == null) {
            val each = ArrayList<String>()
            val snr = runCatching {
                var sig = 0.0; var err = 0.0
                for ((z, har, cond) in samples) {
                    val a = ref(z, t, har, cond); val b = dec.run(z, t, har, cond)
                    var s1 = 0.0; var e1 = 0.0
                    for (i in 0 until minOf(a.size, b.size)) { val d = (a[i] - b[i]).toDouble(); s1 += a[i].toDouble() * a[i]; e1 += d * d }
                    each += "%.1f".format(10 * kotlin.math.log10(s1 / maxOf(e1, 1e-30)))
                    sig += s1; err += e1
                }
                10 * kotlin.math.log10(sig / maxOf(err, 1e-30))
            }.onFailure { L.e("NPU 声码器校验出错", it) }.getOrNull()
            if (snr == null || snr.isNaN()) { dec.close(); return null }   // 出错不记结论
            // 重判旧灰区结论时不拿旧的「不可用」当滞回前态（那是随机输入下的结论），只按新阈值判
            val ok = verdict(snr, if (recheck) null else prevOk)
            val why = "与 fp32 原生声码器 SNR ${"%.1f".format(snr)} dB（${samples.size} 组固定样本 ${each.joinToString("/")}；启用 ≥$CHECK_SNR_DB，禁用 <$FAIL_SNR_DB）"
            L.i("NPU 声码器校验：$why → ${if (ok) "通过" else "不通过"}")
            meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("snr", snr).put("rule", RULE)
                .put("arch", arch).put("qnn", QnnPack.VERSION).toString())
            verdicts[base.path] = ok
            if (!ok) { dec.close(); ctx.delete(); rejectSnr.set(snr); return null }
        }
        verdicts.putIfAbsent(base.path, true)
        return dec
    }

    // ------------------------------------------------------------ 文件变声 SVC（阶段 B6 / S3，B8 改）

    /** 最近一次 [openSvc] 返回 null 的原因 / 成功时的说明（日志、界面用） */
    @Volatile var lastSvcWhy: String? = null; private set
    @Volatile var lastSvcDesc: String = ""; private set

    /**
     * SVC dec 图的版本（阶段 B8）：写进上下文缓存和判定文件名。图或块长改了就加 1，旧缓存、旧的「不通过」判定自然失效。
     * 1 = B6/B7（T=256，最长一维 131072，真机 SNR 5.4 dB）；2 = B8（T 由 [micmask.core.SvcSplit.npuWin] 定，最长一维 < 65536，真机 SNR 5.2 dB，
     * 和 T=256 几乎一样，所以「≥65536 越界」的推断不成立）；3 = B9（conv_post 前的 LeakyRelu(0.01) 改写成 Max(x, 0.01·x)，见 [DecOnnx.writeGraph] lastMax）。
     */
    const val SVC_GRAPH = 3

    /** SVC 图用 Max 写最后一个激活（g3 起） */
    private const val SVC_LAST_MAX = true

    /** 缓存 / 判定文件名前缀：<拆分目录>/dec.g<图版本>.qnn<T>_<架构>_<QNN 版本>（拆分目录名已含模型名、大小、修改时间和 MMVOC16 格式） */
    fun svcBase(blob: File, t: Int, arch: String): File = File(blob.parentFile, "dec.g${SVC_GRAPH}.qnn${t}_${arch}_${QnnPack.VERSION}")

    /** 上次判定为不通过时返回原因（「失败记忆」，下次直接用 CPU，不再编译）；没有判定或通过时 null */
    fun svcPrevFail(blob: File, t: Int, arch: String): String? {
        val meta = File(svcBase(blob, t, arch).path + ".json")
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        return if (mj != null && !mj.optBoolean("ok", true)) mj.optString("why").ifEmpty { "?" } else null
    }

    private fun heap(): String = "原生堆 ${android.os.Debug.getNativeHeapAllocatedSize() shr 20}MB VmRSS ${vmRssMb()}MB"
    private fun vmRssMb(): Long = runCatching {
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()?.let { it shr 10 } ?: -1L
    }.getOrDefault(-1L)

    /**
     * SVC 合成器的 dec 上 HTP（fp16，整图禁回退）。图：[DecOnnx.writeGraph]（cond 按帧给），固定 [t] 帧。
     * 缓存：[svcBase].ctx.onnx；判定 .json（ok / snr / rule / diag）。
     * 首次（没有判定）用 [samples] 和同一张图的 ORT CPU fp32 比 SNR，规则同实时声码器（≥20 dB 启用，<15 dB 禁用，灰区沿用上次）。
     *
     * 阶段 B8 内存：先用 CPU 会话把参考输出算完并关掉，再编译 QNN（以前编译时 CPU 参考图、前半图、整图会话同时驻留，
     * 真机原生堆峰值 1.9 GB）；编译前后在日志里写原生堆和 VmRSS。
     * 校验不通过时日志写 [DecDiag] 诊断（输出统计、互相关延迟、增益比、分段 SNR 和归类），也写进判定文件。
     */
    fun openSvc(env: OrtEnvironment, dir: File, blob: File, t: Int, hasCond: Boolean,
                samples: List<Triple<FloatArray, FloatArray, FloatArray?>>, onStage: (String) -> Unit = {}): DecOnnx.Runner? {
        lastSvcWhy = null; lastSvcDesc = ""
        val arch = QnnPack.deviceArch() ?: run { lastSvcWhy = tr("本机不是支持的骁龙芯片"); return null }
        val base = svcBase(blob, t, arch)
        val ctx = File(base.path + ".ctx.onnx"); val meta = File(base.path + ".json")
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        val prevOk: Boolean? = mj?.optBoolean("ok", true)
        if (prevOk == false || verdicts[base.path] == false) {
            lastSvcWhy = tr("这个模型上次 NPU 校验不通过，直接用 CPU")
            L.w("SVC NPU 合成器：之前判定不可用（${mj?.optString("why")}）"); return null
        }
        val needCheck = mj == null && verdicts[base.path] == null
        val needGen = !ctx.isFile || ctx.length() == 0L
        val g = File(base.path + ".dec.onnx")
        var genMs = 0L
        try {
            if (needGen || needCheck) DecOnnx.writeGraph(DecOnnx.parse(blob, weights = true), t, hasCond, g, condFrames = true, lastMax = SVC_LAST_MAX)
            // 1. CPU 参考：先算完、关会话，再编译 QNN
            val refs: List<FloatArray>? = if (!needCheck) null else runCatching {
                OrtSession.SessionOptions().use { so ->
                    so.setIntraOpNumThreads(2)
                    // Runner 关会话（不要再套 use，会重复关闭报错）
                    DecOnnx.Runner(env, env.createSession(g.absolutePath, so), DecOnnx.parse(blob, weights = false), t, hasCond, true).use { ref ->
                        samples.map { (z, har, cond) -> ref.run(z, har, cond) }
                    }
                }
            }.onFailure { L.e("SVC NPU 合成器：CPU 参考出错", it) }.getOrNull()
            if (needCheck && refs == null) { lastSvcWhy = tr("NPU 合成器校验出错"); return null }
            // 2. 编译 QNN 上下文
            if (needGen) {
                onStage(tr("首次准备 NPU，大约需要 1 分钟"))
                L.i("SVC NPU 合成器：开始编译 QNN 上下文（T=$t，图 ${g.length() shr 20}MB），编译前 ${heap()}")
                val t0 = System.nanoTime()
                try { QnnShim.locked(null, "SVC NPU 合成器编译") { env.createSession(g.absolutePath, qnnOpts(dir, ctx)).close() } } catch (e: Throwable) {
                    ctx.delete()
                    L.e("SVC NPU 合成器：生成 QNN 上下文失败", e)
                    meta.writeText(org.json.JSONObject().put("ok", false).put("why", "生成失败：${e.message?.take(160)}").toString())
                    lastSvcWhy = tr("生成 NPU 图失败：{0}", e.message?.take(80) ?: ""); return null
                }
                genMs = (System.nanoTime() - t0) / 1_000_000
                L.i("SVC NPU 合成器：已生成 QNN 上下文 ${ctx.name}（${ctx.length() shr 10} KB，${genMs}ms），编译后 ${heap()}")
            }
            g.delete()
            val t1 = System.nanoTime()
            val s = try { QnnShim.locked(null, "SVC NPU 合成器加载") { env.createSession(ctx.absolutePath, qnnOpts(dir, null)) } } catch (e: Throwable) {
                L.e("SVC NPU 合成器：从缓存加载失败，删缓存下次重建", e); ctx.delete()
                lastSvcWhy = tr("加载 NPU 图失败：{0}", e.message?.take(80) ?: ""); return null
            }
            val loadMs = (System.nanoTime() - t1) / 1_000_000
            val dec = DecOnnx.Runner(env, s, DecOnnx.parse(blob, weights = false), t, hasCond, true)
            var snrDesc = mj?.optDouble("snr")?.takeIf { !it.isNaN() }?.let { "SNR ${"%.1f".format(it)}dB" } ?: ""
            if (needCheck) {
                onStage(tr("校验 NPU 结果"))
                val each = ArrayList<String>(); val diags = ArrayList<String>()
                val snr = runCatching {
                    var sig = 0.0; var err = 0.0
                    for ((k, smp) in samples.withIndex()) {
                        val (z, har, cond) = smp
                        val a = refs!![k]; val b = dec.run(z, har, cond)
                        var s1 = 0.0; var e1 = 0.0
                        for (i in 0 until minOf(a.size, b.size)) { val d = (a[i] - b[i]).toDouble(); s1 += a[i].toDouble() * a[i]; e1 += d * d }
                        each += "%.1f".format(10 * kotlin.math.log10(s1 / maxOf(e1, 1e-30)))
                        sig += s1; err += e1
                        val dg = DecDiag.compare(a, b)
                        diags += dg.toString()
                        L.i("SVC NPU 合成器诊断 样本${k + 1}：$dg")
                    }
                    10 * kotlin.math.log10(sig / maxOf(err, 1e-30))
                }.onFailure { L.e("SVC NPU 合成器校验出错", it) }.getOrNull()
                if (snr == null || snr.isNaN()) { dec.close(); lastSvcWhy = tr("NPU 合成器校验出错"); return null }
                val ok = verdict(snr, prevOk)
                val why = "与 CPU fp32 同图 SNR ${"%.1f".format(snr)} dB（${samples.size} 组固定样本 ${each.joinToString("/")}；启用 ≥$CHECK_SNR_DB，禁用 <$FAIL_SNR_DB；T=$t 图 g$SVC_GRAPH）"
                L.i("SVC NPU 合成器校验：$why → ${if (ok) "通过" else "不通过（已记住，下次这个模型直接用 CPU，不再编译）"}")
                meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("snr", snr).put("rule", RULE)
                    .put("arch", arch).put("qnn", QnnPack.VERSION).put("graph", SVC_GRAPH).put("t", t)
                    .put("diag", org.json.JSONArray(diags)).toString())
                verdicts[base.path] = ok
                if (!ok) {
                    dec.close(); ctx.delete()
                    // 阶段 B9：不通过时逐级诊断一次（多输出图编译一次，NPU / CPU 各跑一次），结果写日志和判定文件；
                    // 判定文件里已记 ok=false，下次失败记忆直接回 CPU，不会重跑
                    val st = runCatching { svcStageDiag(env, dir, blob, t, hasCond, samples.first(), base, onStage) }
                        .onFailure { L.e("SVC NPU 分级诊断出错", it) }.getOrNull()
                    if (st != null) runCatching { meta.writeText(org.json.JSONObject(meta.readText()).put("stages", org.json.JSONArray(st)).toString()) }
                    lastSvcWhy = tr("NPU 精度不够（SNR {0} dB）", "%.1f".format(snr)); return null
                }
                snrDesc = "SNR ${"%.1f".format(snr)}dB"
            }
            verdicts.putIfAbsent(base.path, true)
            lastSvcDesc = listOf("加载 ${loadMs}ms", if (genMs > 0) "首次编译 ${genMs}ms" else "", snrDesc).filter { it.isNotEmpty() }.joinToString(" ")
            return dec
        } finally { g.delete() }
    }

    /**
     * 阶段 B9：SVC dec 分级诊断。把 dec 图各级中间结果都作为输出（[DecOnnx.writeGraph] taps=true），
     * 只编译一次：CPU fp32 先跑完关会话，再在 HTP 上编译、跑同一组样本，逐级比 SNR、增益比、均值差，写日志。
     * 级：pre（conv_pre + cond）、s<i>.up（上采样 ConvTranspose 后）、s<i>.src（加谐波源后）、s<i>.rb<j>（每个 ResBlock 后）、
     * s<i>.out（÷num_kernels 后）、post.act（conv_post 前的激活）、post.lrelu（同一位置的原 LeakyRelu(0.01)，对照用）、
     * post.conv（tanh 前）、y（tanh 后）。返回每级一行（写进判定文件 stages）。
     */
    private fun svcStageDiag(env: OrtEnvironment, dir: File, blob: File, t: Int, hasCond: Boolean,
                             smp: Triple<FloatArray, FloatArray, FloatArray?>, base: File, onStage: (String) -> Unit): List<String> {
        onStage(tr("NPU 校验没通过，逐级诊断一次（约 1 分钟，以后不再做）"))
        val t0 = System.nanoTime()
        val g = File(base.path + ".diag.onnx")
        try {
            val sp = DecOnnx.parse(blob, weights = true)
            DecOnnx.writeGraph(sp, t, hasCond, g, condFrames = true, lastMax = SVC_LAST_MAX, taps = true)
            val spS = DecOnnx.parse(blob, weights = false)
            val (z, har, cond) = smp
            val ref = OrtSession.SessionOptions().use { so ->
                so.setIntraOpNumThreads(2)
                DecOnnx.Runner(env, env.createSession(g.absolutePath, so), spS, t, hasCond, true).use { it.runAll(z, har, cond) }
            }
            val t1 = System.nanoTime()
            val got = DecOnnx.Runner(env, QnnShim.locked(null, "SVC NPU 合成器逐层对比") { env.createSession(g.absolutePath, qnnOpts(dir, null)) }, spS, t, hasCond, true).use { it.runAll(z, har, cond) }
            val npuMs = (System.nanoTime() - t1) / 1_000_000
            val order = DecOnnx.tapNames(sp, hasCond, SVC_LAST_MAX).map { "tap_$it" } + "y"
            val stages = order.mapNotNull { n ->
                val a = ref[n]; val b = got[n]
                if (a == null || b == null) null else DecDiag.stage(n.removePrefix("tap_"), a, b)
            }
            val lines = stages.map { it.toString() }
            for ((k, l) in lines.withIndex()) L.i("SVC NPU 分级诊断 ${k + 1}/${lines.size} $l")
            val bad = DecDiag.firstBad(stages)
            val prev = bad?.let { b -> stages.getOrNull(stages.indexOf(b) - 1) }
            val sum = if (bad == null) "各级 SNR 都 ≥${DecDiag.STAGE_OK_DB.toInt()} dB（单独看每一级都正常）"
                else if (prev == null) "第一级 ${bad.label} 就变差（SNR %.1f dB）".format(bad.snr)
                else "最先变差的是 ${bad.label}（SNR %.1f dB，上一级 ${prev.label} %.1f dB）".format(bad.snr, prev.snr)
            L.i("SVC NPU 分级诊断：$sum；共 ${stages.size} 级，HTP 编译 + 运行 ${npuMs}ms，总用时 ${(System.nanoTime() - t0) / 1_000_000}ms，图 g$SVC_GRAPH T=$t")
            return lines + sum
        } finally { g.delete() }
    }
}
