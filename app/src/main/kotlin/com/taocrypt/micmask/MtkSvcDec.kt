package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import micmask.core.DecDiag
import micmask.core.DecOnnx
import java.io.File

/**
 * 文件变声 SVC 合成器 dec 的 .tflite 写法（天玑 NPU 用，阶段 B10-MTK）。纯 JVM，单测可直接调用。
 *
 * 和实时 RVC 的 [MtkVocoder.writeTflite] 同一套手写 FlatBuffer（[MtkVocoder.G]，NWC 布局，
 * 只用 CONV_2D / TRANSPOSE_CONV / LEAKY_RELU / ADD / MUL / TANH，[lastMax] 时多一个 MAXIMUM），区别：
 *  - 5 级（8,8,2,2,2）、upp=512、44.1k，没有 48k 尾巴；
 *  - cond 按帧给：输入 cond [1,1,T,c0]，与 conv_pre 输出逐元素相加（不靠广播）；
 *  - conv_post 有 bias（MMVOC16 里有就带上）；
 *  - [lastMax]：conv_post 前的 LeakyRelu(0.01) 写成 MAXIMUM(x, x·0.01)，数学上相同。骁龙 HTP 上这一层被当成 0.1 算
 *    （B9 沙箱模拟吻合，真机 g3 改写后 29.4 dB），天玑上会不会这样不知道，默认也改写；
 *  - [taps]：分级诊断用，各级中间结果也作为输出（名字 "tap_" + [DecOnnx.tapNames] 的标签，布局 NWC [1,1,L,C]），
 *    [lastMax] 时多一个并行的 LEAKY_RELU(0.01) 输出 post.lrelu，直接看 NPU 上这个算子对不对。
 * 输入：z [1,1,T,cin]、cond [1,1,T,c0]?、h<i> [1,1,T·∏rate,s_i]（就是 har 原序，不做多相重排）；输出 y [1,1,T·upp,1]。
 */
internal object MtkSvcGraph {
    private const val MAXIMUM = 55

    class Built(val ops: Int, val taps: List<String>)

    fun write(sp: DecOnnx.Spec, t: Int, hasCond: Boolean, out: File, lastMax: Boolean = true, taps: Boolean = false): Built {
        val g = MtkVocoder.G()
        val tapOut = ArrayList<Pair<Int, String>>()
        val seen = HashSet<Int>()
        fun tap(label: String, x: Int) { if (taps && seen.add(x)) tapOut += x to "tap_$label" }
        val z = g.input("z", intArrayOf(1, 1, t, sp.cin))
        var x = g.conv(z, sp.pre, "pre")
        if (hasCond) x = g.addT(x, g.input("cond", intArrayOf(1, 1, t, sp.c0)))
        tap("pre", x)
        var len = t
        for ((i, st) in sp.stages.withIndex()) {
            len *= st.rate
            val co = st.up.dims[1].toInt()
            val u = g.tconv(g.lrelu(x, 0.1f), st.up, "up$i")
            require(g.len(u) == len) { "up$i 输出长度 ${g.len(u)} ≠ $len" }
            tap("s$i.up", u)
            val s = st.noiseS; val nk = st.noise.k; val nw = st.noise.w
            require(nk == 2 * s || (s == 1 && nk == 1)) { "noise$i：kernel $nk 与步长 $s 不是 2s（或 1/1）" }
            val h = g.input("h$i", intArrayOf(1, 1, len, s))
            // 多相改写：W'[c][j][p] = W[c][(j-1)s+p+s/2]（越界为 0），按 CONV_2D 的 [co][1][k][ci] 填
            val nc = g.conv(h, co, s, 3, 1, st.noise.b, "noise$i") { bb ->
                for (c in 0 until co) for (j in 0 until 3) for (p in 0 until s) {
                    val kk = (j - 1) * s + p + s / 2
                    bb.putFloat(if (kk in 0 until nk) nw[c * nk + kk] else 0f)
                }
            }
            val xn = g.addT(u, nc)
            tap("s$i.src", xn)
            val a1 = g.lrelu(xn, 0.1f)
            var xs = -1
            for ((j, convs) in st.res.withIndex()) {
                var r = xn
                if (sp.rb1) {
                    var m = 0
                    while (m + 1 < convs.size) {
                        val a = if (m == 0) a1 else g.lrelu(r, 0.1f)
                        val c1 = g.conv(a, convs[m], "r${i}_${j}_$m")
                        val c2 = g.conv(g.lrelu(c1, 0.1f), convs[m + 1], "r${i}_${j}_${m + 1}")
                        r = g.addT(c2, r); m += 2
                    }
                } else for ((m, c) in convs.withIndex()) {
                    val a = if (m == 0) a1 else g.lrelu(r, 0.1f)
                    r = g.addT(g.conv(a, c, "r${i}_${j}_$m"), r)
                }
                tap("s$i.rb$j", r)
                xs = if (xs < 0) r else g.addT(xs, r)
            }
            x = if (sp.nk == 1) xs else g.mulC(xs, 1f / sp.nk)
            tap("s$i.out", x)
        }
        val act = if (lastMax) {
            val m = g.mulC(x, 0.01f)
            val y = g.act("max", g.ts[x].shape)
            g.ops += MtkVocoder.Op(MAXIMUM, intArrayOf(x, m), intArrayOf(y), 0, null)
            y
        } else g.lrelu(x, 0.01f)
        tap("post.act", act)
        if (taps && lastMax) tap("post.lrelu", g.lrelu(x, 0.01f))
        val pc = g.conv(act, sp.post, "post")
        tap("post.conv", pc)
        val y = g.tanh(pc)
        require(g.len(y) == t * sp.upp) { "输出长度 ${g.len(y)} ≠ ${t * sp.upp}" }
        MtkVocoder.write(g, y, out, "micmask_svc_dec", tapOut)
        return Built(g.ops.size, tapOut.map { it.second.removePrefix("tap_") })
    }

    /** NWC [L][C] → NCW [C][L]（分级诊断和 CPU 参考对齐用） */
    fun toNcw(a: FloatArray, ch: Int): FloatArray {
        val l = a.size / ch
        val o = FloatArray(a.size)
        for (i in 0 until l) for (c in 0 until ch) o[c * l + i] = a[i * ch + c]
        return o
    }

    /** z 按通道存 [cin][T] → NWC [T][cin] */
    fun zToNwc(z: FloatArray, cin: Int, t: Int, out: FloatArray = FloatArray(cin * t)): FloatArray {
        for (c in 0 until cin) { val b = c * t; for (k in 0 until t) out[k * cin + c] = z[b + k] }
        return out
    }
}

/**
 * 文件变声 SVC 合成器 dec 上天玑 NPU（LiteRT CompiledModel + NeuroPilot，阶段 B10-MTK）。**未经天玑真机验证。**
 *
 * 流程和骁龙（[QnnVocoder.openSvc]）一致：
 *  1. 失败记忆：判定文件 ok=false 就直接返回 null（调用方用 CPU），不写图、不编译；
 *  2. 没有判定时先用同一组固定样本在 ORT CPU fp32 上跑 [DecOnnx.writeGraph] 的同构 ONNX 图（和骁龙路径同一个参考，
 *     与 tflite 写法无关，顺便兜住 tflite 写错），算完关会话；
 *  3. 写 .tflite（[MtkSvcGraph]），LiteRT 在 NPU 上编译（缓存放 .cache/），试跑计时；
 *  4. SNR 判定沿用 [QnnVocoder.verdict]（≥20 dB 启用，<15 dB 禁用，灰区沿用上次）；不通过记下并做一次分级诊断。
 * 崩溃保护（联发科 Neuron 编译器段错误会带走整个进程）沿用 [MtkVocoder.crashEnter]；推理拿 [MtkVocoder.infer] 读锁。
 * 缓存 / 判定文件名：<拆分目录>/dec.mtkg<图版本>.t<T>_<芯片>_<LiteRT 版本>（拆分目录名已含模型名、大小、修改时间和拆分格式）。
 */
internal object MtkSvcDec {
    /** 图版本：图写法改了加 1。1 = 首版（cond 按帧、conv_post 前 MAXIMUM、无尾巴） */
    const val GRAPH = 1
    /** conv_post 前 LeakyRelu(0.01) 写成 MAXIMUM（见 [MtkSvcGraph]）；改这个值要同时加 [GRAPH] */
    const val LAST_MAX = true
    private const val RULE = 1

    private val verdicts = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    @Volatile var lastWhy: String? = null; private set
    @Volatile var lastDesc: String = ""; private set

    /** 天玑 + Android 12 及以上（同实时声码器的判定） */
    fun supported(): Boolean = MtkVocoder.supported

    /** 芯片名进缓存名：SOC_MODEL（如 MT6989），只留字母数字 */
    fun chip(): String = runCatching {
        (if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE).replace(Regex("[^A-Za-z0-9]"), "")
    }.getOrDefault("").ifEmpty { "mtk" }.take(24)

    fun base(blob: File, t: Int): File = File(blob.parentFile, "dec.mtkg${GRAPH}.t${t}_${chip()}_${MtkVocoder.VERSION}")

    /** 上次判定为不通过时返回原因（失败记忆）；没有判定或通过时 null */
    fun prevFail(blob: File, t: Int): String? {
        val meta = File(base(blob, t).path + ".json")
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        if (MtkVocoder.crashedHere(blob.parentFile ?: return null) != null) return "本机之前在天玑 NPU 编译时进程崩溃"
        return if (mj != null && !mj.optBoolean("ok", true)) mj.optString("why").ifEmpty { "?" } else null
    }

    /** 清掉旧图版本 / 旧 LiteRT 版本 / 别的块长的缓存和判定 */
    fun cleanOld(dir: File, keep: File) {
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("dec.mtkg") && !f.name.startsWith(keep.name + ".")) f.deleteRecursively()
        }
    }

    private fun heap(): String = "原生堆 ${android.os.Debug.getNativeHeapAllocatedSize() shr 20}MB"

    class Runner internal constructor(
        private val env: Environment, private val m: CompiledModel, private val sp: DecOnnx.Spec, val t: Int, private val hasCond: Boolean,
    ) : java.io.Closeable {
        private val ins = m.createInputBuffers()
        private val outs = m.createOutputBuffers()
        private val zt = FloatArray(sp.cin * t)
        private val nOut = outs.size

        init { require(ins.size == 1 + (if (hasCond) 1 else 0) + sp.stages.size) { "LiteRT 输入个数 ${ins.size} 不对" } }

        private fun feed(z: FloatArray, har: FloatArray, cond: FloatArray?) {
            var k = 0
            ins[k++].writeFloat(MtkSvcGraph.zToNwc(z, sp.cin, t, zt))
            if (hasCond) {
                val c0 = sp.c0
                val c = cond ?: FloatArray(c0 * t)
                // cond 按通道存 [c0][T] → NWC [T][c0]
                ins[k++].writeFloat(MtkSvcGraph.zToNwc(c, c0, t))
            }
            val n = t * sp.upp
            val h = if (har.size == n) har else har.copyOf(n)
            for (i in sp.stages.indices) ins[k++].writeFloat(h)
        }

        /** z[cin·T]、har[T·upp]、cond[c0·T]? → y[T·upp] */
        @Synchronized fun run(z: FloatArray, har: FloatArray, cond: FloatArray?): FloatArray {
            feed(z, har, cond)
            MtkVocoder.infer { m.run(ins, outs) }
            return outs[0].readFloat()
        }

        /** 分级诊断：全部输出（y 和各 tap，tap 已转回 NCW），名字由调用方按写图顺序给 */
        @Synchronized fun runAll(z: FloatArray, har: FloatArray, cond: FloatArray?, names: List<String>, chans: List<Int>): LinkedHashMap<String, FloatArray> {
            feed(z, har, cond)
            MtkVocoder.infer { m.run(ins, outs) }
            val r = LinkedHashMap<String, FloatArray>()
            r["y"] = outs[0].readFloat()
            for (k in 1 until nOut) { val n = names.getOrNull(k - 1) ?: continue; r[n] = MtkSvcGraph.toNcw(outs[k].readFloat(), chans[k - 1]) }
            return r
        }

        override fun close() {
            ins.forEach { runCatching { it.close() } }; outs.forEach { runCatching { it.close() } }
            runCatching { m.close() }; runCatching { env.close() }
        }
    }

    private fun compile(tfl: File, cache: File, fresh: Boolean, what: String): Pair<Environment, CompiledModel> {
        val lib = MtkVocoder.libDir() ?: throw IllegalStateException("找不到 LiteRT 联发科库（libLiteRtDispatch_MediaTek.so）")
        runCatching { android.system.Os.setenv("TMPDIR", File(cache.parentFile, ".npu_tmp").apply { mkdirs() }.absolutePath, true) }
        val held = MtkVocoder.loadGate(fresh, what)
        try {
            val opts = mapOf(Environment.Option.DispatchLibraryDir to lib, Environment.Option.CompilerPluginLibraryDir to lib)
            val env = Environment.create(MtkVocoder.CacheCtx(cache), opts, true)
            val m = try { CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env) } catch (e: Throwable) { runCatching { env.close() }; throw e }
            return env to m
        } finally { MtkVocoder.unloadGate(held) }
    }

    /**
     * 准备 dec（固定 [t] 帧）。失败返回 null，原因在 [lastWhy]；成功时 [lastDesc] 是日志说明。
     * [samples] 为空时（已有判定）不校验。
     */
    fun open(env: OrtEnvironment, blob: File, t: Int, hasCond: Boolean,
             samples: List<Triple<FloatArray, FloatArray, FloatArray?>>, onStage: (String) -> Unit = {}): Runner? {
        lastWhy = null; lastDesc = ""
        if (!supported()) { lastWhy = tr("本机不是支持的天玑芯片"); return null }
        val base = base(blob, t)
        val tfl = File(base.path + ".tflite"); val meta = File(base.path + ".json"); val cache = File(base.path + ".cache")
        blob.parentFile?.let { cleanOld(it, base) }
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        val prevOk: Boolean? = mj?.optBoolean("ok", true)
        if (prevOk == false || verdicts[base.path] == false) {
            lastWhy = tr("这个模型上次 NPU 校验不通过，直接用 CPU")
            L.w("SVC 天玑 NPU 合成器：之前判定不可用（${mj?.optString("why")}）"); return null
        }
        if (!MtkVocoder.crashEnter(base, meta, "SVC 天玑 NPU 合成器")) { lastWhy = tr("本机天玑 NPU 之前编译时崩溃过，直接用 CPU"); return null }
        try { return openBody(env, blob, t, hasCond, samples, onStage, base, tfl, meta, cache, mj, prevOk) }
        finally { MtkVocoder.crashExit(base) }
    }

    private fun openBody(env: OrtEnvironment, blob: File, t: Int, hasCond: Boolean, samples: List<Triple<FloatArray, FloatArray, FloatArray?>>,
                         onStage: (String) -> Unit, base: File, tfl: File, meta: File, cache: File, mj: org.json.JSONObject?, prevOk: Boolean?): Runner? {
        val soc = MtkVocoder.soc()
        val needCheck = mj == null && verdicts[base.path] == null && samples.isNotEmpty()
        // 1. CPU 参考（与骁龙路径同一张 ONNX 图），先算完、关会话
        val refs: List<FloatArray>? = if (!needCheck) null else runCatching {
            val g = File(base.path + ".ref.onnx")
            try {
                DecOnnx.writeGraph(DecOnnx.parse(blob, weights = true), t, hasCond, g, condFrames = true, lastMax = true)
                OrtSession.SessionOptions().use { so ->
                    so.setIntraOpNumThreads(2)
                    DecOnnx.Runner(env, env.createSession(g.absolutePath, so), DecOnnx.parse(blob, weights = false), t, hasCond, true).use { ref ->
                        samples.map { (z, har, cond) -> ref.run(z, har, cond) }
                    }
                }
            } finally { g.delete() }
        }.onFailure { L.e("SVC 天玑 NPU 合成器：CPU 参考出错", it) }.getOrNull()
        if (needCheck && refs == null) { lastWhy = tr("NPU 合成器校验出错"); return null }
        // 2. 写 tflite
        var writeMs = 0L
        if (!tfl.isFile || tfl.length() == 0L) {
            val t0 = System.nanoTime()
            try {
                val b = MtkSvcGraph.write(DecOnnx.parse(blob, weights = true), t, hasCond, tfl, LAST_MAX)
                writeMs = (System.nanoTime() - t0) / 1_000_000
                L.i("SVC 天玑 NPU 合成器：已写出 ${tfl.name}（${tfl.length() shr 10} KB，${b.ops} 个算子，${writeMs}ms，T=$t，图 g$GRAPH，末层 ${if (LAST_MAX) "MAXIMUM" else "LEAKY_RELU"}）")
            } catch (e: Throwable) {
                tfl.delete()
                L.e("SVC 天玑 NPU 合成器：写图失败", e)
                meta.writeText(org.json.JSONObject().put("ok", false).put("why", "写图失败：${e.message?.take(160)}").put("soc", soc).toString())
                lastWhy = tr("生成 NPU 图失败：{0}", e.message?.take(80) ?: ""); return null
            }
            cache.deleteRecursively()
        }
        // 3. 编译 / 从缓存加载
        MtkVocoder.cacheGuard(cache, "SVC 天玑 NPU 合成器")
        cache.mkdirs()
        val fresh = cache.listFiles().isNullOrEmpty()
        if (fresh) onStage(tr("首次准备 NPU，大约需要 1 分钟"))
        L.i("SVC 天玑 NPU 合成器：${if (fresh) "开始编译" else "从缓存加载"}（$soc，T=$t，tflite ${tfl.length() shr 20}MB），${heap()}")
        val t1 = System.nanoTime()
        val (lenv, m) = try { compile(tfl, cache, fresh, "SVC 天玑 NPU 合成器") } catch (e: Throwable) {
            L.e("SVC 天玑 NPU 合成器：建模型失败（$soc），删缓存", e); cache.deleteRecursively()
            // 编译失败（不支持的算子 / 张量太大等）记成不通过，下次不再试
            meta.writeText(org.json.JSONObject().put("ok", false).put("why", "编译失败：${e.javaClass.simpleName}: ${e.message?.take(160)}").put("soc", soc)
                .put("graph", GRAPH).put("t", t).toString())
            verdicts[base.path] = false
            lastWhy = tr("生成 NPU 图失败：{0}", e.message?.take(80) ?: ""); return null
        }
        val loadMs = (System.nanoTime() - t1) / 1_000_000
        val sp = DecOnnx.parse(blob, weights = false)
        val dec = try { Runner(lenv, m, sp, t, hasCond) } catch (e: Throwable) {
            L.e("SVC 天玑 NPU 合成器：建输入输出缓冲失败", e); runCatching { m.close() }; runCatching { lenv.close() }
            lastWhy = tr("NPU 合成器不可用"); return null
        }
        L.i("SVC 天玑 NPU 合成器：${if (fresh) "首次编译" else "从缓存加载"} ${loadMs}ms，缓存 ${cache.walkTopDown().filter { it.isFile }.sumOf { it.length() } shr 10} KB，${heap()}")
        var snrDesc = mj?.optDouble("snr")?.takeIf { !it.isNaN() }?.let { "SNR ${"%.1f".format(it)}dB" } ?: ""
        var runMs = -1.0
        if (needCheck) {
            onStage(tr("校验 NPU 结果"))
            val each = ArrayList<String>(); val diags = ArrayList<String>()
            val snr = runCatching {
                var sig = 0.0; var err = 0.0
                for ((k, smp) in samples.withIndex()) {
                    val (z, har, cond) = smp
                    val a = refs!![k]
                    val t2 = System.nanoTime()
                    val b = dec.run(z, har, cond)
                    val ms = (System.nanoTime() - t2) / 1e6
                    if (k == samples.size - 1) runMs = ms
                    var s1 = 0.0; var e1 = 0.0
                    for (i in 0 until minOf(a.size, b.size)) { val d = (a[i] - b[i]).toDouble(); s1 += a[i].toDouble() * a[i]; e1 += d * d }
                    each += "%.1f".format(10 * kotlin.math.log10(s1 / maxOf(e1, 1e-30)))
                    sig += s1; err += e1
                    val dg = DecDiag.compare(a, b)
                    diags += dg.toString()
                    L.i("SVC 天玑 NPU 合成器诊断 样本${k + 1}：$dg；单块 %.1fms".format(ms))
                }
                10 * kotlin.math.log10(sig / maxOf(err, 1e-30))
            }.onFailure { L.e("SVC 天玑 NPU 合成器校验出错（$soc）", it) }.getOrNull()
            if (snr == null || snr.isNaN()) {
                dec.close(); cache.deleteRecursively()
                meta.writeText(org.json.JSONObject().put("ok", false).put("why", "试跑出错").put("soc", soc).put("graph", GRAPH).put("t", t).toString())
                verdicts[base.path] = false
                lastWhy = tr("NPU 合成器校验出错"); return null
            }
            val ok = QnnVocoder.verdict(snr, prevOk)
            val why = "与 CPU fp32 同构图 SNR ${"%.1f".format(snr)} dB（${samples.size} 组固定样本 ${each.joinToString("/")}；启用 ≥20，禁用 <15；T=$t 图 mtk g$GRAPH）"
            L.i("SVC 天玑 NPU 合成器校验：$why → ${if (ok) "通过" else "不通过（已记住，下次这个模型直接用 CPU，不再编译）"}")
            meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("snr", snr).put("rule", RULE).put("soc", soc)
                .put("litert", MtkVocoder.VERSION).put("graph", GRAPH).put("t", t).put("runMs", runMs).put("lastMax", LAST_MAX)
                .put("diag", org.json.JSONArray(diags)).toString())
            verdicts[base.path] = ok
            if (!ok) {
                dec.close(); cache.deleteRecursively(); tfl.delete()
                val st = runCatching { stageDiag(env, blob, t, hasCond, samples.first(), base, onStage) }
                    .onFailure { L.e("SVC 天玑 NPU 分级诊断出错", it) }.getOrNull()
                if (st != null) runCatching { meta.writeText(org.json.JSONObject(meta.readText()).put("stages", org.json.JSONArray(st)).toString()) }
                lastWhy = tr("NPU 精度不够（SNR {0} dB）", "%.1f".format(snr)); return null
            }
            snrDesc = "SNR ${"%.1f".format(snr)}dB"
        }
        verdicts.putIfAbsent(base.path, true)
        MtkVocoder.cacheOk(cache)
        lastDesc = listOf(if (fresh) "首次编译 ${loadMs}ms" else "加载 ${loadMs}ms", if (writeMs > 0) "写图 ${writeMs}ms" else "",
            if (runMs >= 0) "单块 %.0fms".format(runMs) else "", snrDesc).filter { it.isNotEmpty() }.joinToString(" ")
        return dec
    }

    /**
     * 分级诊断（思路同骁龙 B9 的 [QnnVocoder] svcStageDiag）：tflite 写成多输出（taps），NPU 编译一次；
     * CPU 参考是同构 ONNX 图（taps=true）在 ORT CPU 上的各级输出（NCW），NPU 的 tap（NWC）转回 NCW 后逐级比。
     * 日志「SVC 天玑 NPU 分级诊断 k/N …」与汇总行，返回每级一行（写进判定文件 stages）。
     */
    private fun stageDiag(env: OrtEnvironment, blob: File, t: Int, hasCond: Boolean,
                          smp: Triple<FloatArray, FloatArray, FloatArray?>, base: File, onStage: (String) -> Unit): List<String> {
        onStage(tr("NPU 校验没通过，逐级诊断一次（约 1 分钟，以后不再做）"))
        val t0 = System.nanoTime()
        val g = File(base.path + ".diag.onnx"); val tfl = File(base.path + ".diag.tflite"); val cache = File(base.path + ".diag.cache")
        try {
            val sp = DecOnnx.parse(blob, weights = true)
            val (z, har, cond) = smp
            DecOnnx.writeGraph(sp, t, hasCond, g, condFrames = true, lastMax = true, taps = true)
            val spS = DecOnnx.parse(blob, weights = false)
            val ref = OrtSession.SessionOptions().use { so ->
                so.setIntraOpNumThreads(2)
                DecOnnx.Runner(env, env.createSession(g.absolutePath, so), spS, t, hasCond, true).use { it.runAll(z, har, cond) }
            }
            g.delete()
            val built = MtkSvcGraph.write(sp, t, hasCond, tfl, LAST_MAX, taps = true)
            val names = built.taps.map { "tap_$it" }
            val chans = built.taps.map { lbl -> ref["tap_$lbl"]?.let { it.size / tapLen(spS, t, lbl) } ?: 1 }
            cache.deleteRecursively(); cache.mkdirs()
            val t1 = System.nanoTime()
            val got = compile(tfl, cache, true, "SVC 天玑 NPU 分级诊断").let { (le, m) ->
                Runner(le, m, spS, t, hasCond).use { it.runAll(z, har, cond, names, chans) }
            }
            val npuMs = (System.nanoTime() - t1) / 1_000_000
            val order = DecOnnx.tapNames(spS, hasCond, LAST_MAX).map { "tap_$it" } + "y"
            val stages = order.mapNotNull { n ->
                val a = ref[n]; val b = got[n]
                if (a == null || b == null) null else DecDiag.stage(n.removePrefix("tap_"), a, b)
            }
            val lines = stages.map { it.toString() }
            for ((k, l) in lines.withIndex()) L.i("SVC 天玑 NPU 分级诊断 ${k + 1}/${lines.size} $l")
            val bad = DecDiag.firstBad(stages)
            val prev = bad?.let { b -> stages.getOrNull(stages.indexOf(b) - 1) }
            val sum = if (bad == null) "各级 SNR 都 ≥${DecDiag.STAGE_OK_DB.toInt()} dB（单独看每一级都正常）"
                else if (prev == null) "第一级 ${bad.label} 就变差（SNR %.1f dB）".format(bad.snr)
                else "最先变差的是 ${bad.label}（SNR %.1f dB，上一级 ${prev.label} %.1f dB）".format(bad.snr, prev.snr)
            L.i("SVC 天玑 NPU 分级诊断：$sum；共 ${stages.size} 级，NPU 编译 + 运行 ${npuMs}ms，总用时 ${(System.nanoTime() - t0) / 1_000_000}ms，图 mtk g$GRAPH T=$t ${MtkVocoder.soc()}")
            return lines + sum
        } finally { g.delete(); tfl.delete(); cache.deleteRecursively() }
    }

    /** tap 的时间长度（pre = T；s<i>.* = T·∏rate[0..i]；post.* = T·upp） */
    private fun tapLen(sp: DecOnnx.Spec, t: Int, label: String): Int {
        if (label == "pre") return t
        if (label.startsWith("post")) return t * sp.upp
        val i = label.removePrefix("s").substringBefore('.').toIntOrNull() ?: return t * sp.upp
        var l = t; for (k in 0..i) l *= sp.stages[k].rate
        return l
    }
}
