package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import micmask.core.VocalSep
import micmask.core.VocalSepNpuGraph
import java.io.File
import java.nio.FloatBuffer

/**
 * 人声分离上骁龙 NPU（ORT QNN EP，HTP fp16），由 [VocalSepNpu.open] 调用。
 *
 * 输入是 [VocalSepNpu.fold] 折叠出的静态图（folded.onnx + folded.onnx.data，外部数据由 ORT 本身读，QNN EP 拿到的是内存里的常量）。
 * test7：编译的是 [VocalSepNpu.npuGraph] 写出的图变体 fold/npu_<变体>.onnx（GELU 改写），校验参考仍是原模板的 ORT CPU。
 * 首次用 ORT 的 EP 上下文功能生成 fold/sep.vsnpu_qnn_<架构>_<QNN 版本>_o<finalization>_t<模板标签>_<变体>.ctx.onnx（QNN 二进制内嵌；留在 CPU 的节点也写在里面，
 * 它们的常量可能仍按相对路径指向 folded.onnx.data，所以上下文和折叠结果放同一目录），
 * 之后直接从它加载，不再编译。会话选项：burst、fp16；**finalization 优化用 [FINALIZE]（1），不是 [QnnRmvpe] / SVC 的 3**（见下）。
 * 首次与 ORT CPU 比 SNR（[VocalSepNpu.check]），结论写 .json；编译 / 试跑前写「进行中」标记（[MtkVocoder.crashEnter]，进程崩溃两次就不再试）。
 *
 * test4（test3 真机 vivo V2329A / SM8650 / V75 / QNN 2.42.0 反馈「一直卡在正在为 NPU 准备人声分离」）：
 *  - observed：日志停在 QNN EP 建会话（HTP skel 已打开、dspqueue 建好）之后，41 s / 54 s 没有任何输出也没有报错，取消无效；
 *    同进程 SVC / RMVPE / HuBERT 用同样选项（含 finalization 3）都正常——但它们是从缓存加载，首次编译时的图也小得多。
 *  - inferred：分离图 944 节点、全静态，最大激活 [1,192,84,256]（fp16 约 7.5 MB，一窗里几十个这样的张量），超出 V75 VTCM 8 MB，
 *    HTP 在 finalization 3 下要为每个算子搜切块 / 溢出方案，主机侧单线程准备可能要几分钟（无法在沙箱测，没有 HTP）。
 *    所以降到 1（准备最快、图稍不优；只影响首次准备与每窗速度，不影响数值精度）；模式进上下文文件名，改模式会重新生成。
 *  - 无论根因：编译放到 [VocalSepNpu.guarded]（独立线程、120 s 超时、可跳过 / 取消，超时写结论同版本不再自动试）。
 *    编译线程不拿 FileVcRunner 的 NPU 锁（只有之后的试跑 / 校验 / 推理拿），被放弃也不会卡住后面的 SVC NPU。
 *
 * qnnshim-test2 / 3.0.2-alpha.3（用户 12-29 19:47 批准）：首选方案 [PRIMARY] = s5-mask + 首次编译加 HTP 图配置 16=1（高精度 Sigmoid，经 [QnnShim]），
 * 文件名 / 结论 tpl 标记 s5-mask_g161（旧 _as-mask 结论不复用）。以下情况本次改用 [FALLBACK]（as-mask，不加配置，即之前的默认，原流程），日志写清原因，
 * 不判 NPU 不可用：QNN 垫片不可用（[QnnShim.broken]）、带配置编译出错（含垫片没给图加上配置）、上次带配置编译出错（结论里记着）、
 * 带配置编译连续让进程退出。首选的上下文缓存已在时直接加载（不需要垫片）。仍走 20 dB 校验，不过就回 CPU（同之前）。
 * 带配置的编译拿 [QnnShim.locked] 写锁（在编译线程里拿，120 s 超时后在后台继续的编译同样持锁到结束）。
 * 真机 qnnshim-test1 诊断（SM8650，observed）：s5-mask+16=1 31.1 dB / 101 ms / 编译 103 s；as-mask 29.1 / 116。
 */
internal object VocalSepQnn {
    /** htp_graph_finalization_optimization_mode：1 = 准备最快（QNN 文档：1 快、2 较优、3 最优但准备最久） */
    const val FINALIZE = "1"
    /** 首选：s5-mask + 高精度 Sigmoid（16=1） */
    val PRIMARY: VocalSepNpuGraph.QnnPlan = VocalSepNpuGraph.QNN_PRIMARY
    /** 回退：as-mask，不加图配置 */
    val FALLBACK: VocalSepNpuGraph.QnnPlan = VocalSepNpuGraph.QNN_FALLBACK
    /** 本进程最近一次就绪的方案（日志 / 诊断用），没开过为 null */
    @Volatile var planUsed: VocalSepNpuGraph.QnnPlan? = null; private set
    private val shape = longArrayOf(1, 4, VocalSep.BINS.toLong(), VocalSep.FRAMES.toLong())

    /** 带配置的那次编译出错（含进程崩溃判定）：调用方本次改用 [FALLBACK] */
    private class CfgFailed(msg: String) : VocalSepNpu.Unavailable(msg)

    private fun opts(backend: String, gen: File?): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(2); setInterOpNumThreads(1)
        addQnn(mapOf(
            "backend_path" to backend,
            "htp_performance_mode" to "burst",
            "enable_htp_fp16_precision" to "1",
            "htp_graph_finalization_optimization_mode" to FINALIZE,
        ))
        if (gen != null) {
            addConfigEntry("ep.context_enable", "1")
            addConfigEntry("ep.context_file_path", gen.absolutePath)
            addConfigEntry("ep.context_embed_mode", "1")
        }
    }

    private class Be(private val env: OrtEnvironment, private val s: OrtSession, private val so: OrtSession.SessionOptions, private val gate: Any,
                     override var desc: String, override val prepMs: Long) : VocalSepNpu.Backend {
        override val kind = "骁龙 QNN"
        private val inName = s.inputNames.first()
        private val out = FloatArray(VocalSep.SPEC)
        override fun run(spec: FloatArray): FloatArray = synchronized(gate) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(spec), shape).use { t ->
                s.run(mapOf(inName to t)).use { r -> (r.get(0) as OnnxTensor).floatBuffer.get(out) }
            }
            out
        }
        override fun close() { runCatching { s.close() }; runCatching { so.close() } }
    }

    /** 结论 / 上下文文件名前缀（架构、QNN 版本、finalization、模板标签、方案标记：s5-mask_g161 / as-mask） */
    private fun base(dir: File, arch: String, plan: VocalSepNpuGraph.QnnPlan) =
        File(dir, "sep.vsnpu_qnn_${arch}_${QnnPack.VERSION}_o${FINALIZE}_t${VocalSepNpu.tplTagNow()}_${plan.tag}")
    private fun metaOf(dir: File, arch: String, plan: VocalSepNpuGraph.QnnPlan) = File(base(dir, arch, plan).path + ".json")

    /**
     * 当前正常路径的结论文件（诊断入口判定用），非骁龙为 null：首选的结论；首选带配置编译出错 / 崩溃（之后走回退）且回退有结论时用回退的
     */
    fun metaFile(dir: File): File? = QnnPack.deviceArch()?.let { a ->
        val p = metaOf(dir, a, PRIMARY); val f = metaOf(dir, a, FALLBACK)
        if (f.isFile && (!p.isFile || cfgFailedBefore(p))) f else p
    }

    /** 首选方案上次带配置编译出错或判定崩溃（结论里记着）→ 同版本直接走回退 */
    internal fun cfgFailedBefore(meta: File): Boolean = QnnShimUse.genFailed(meta) ||
        (meta.isFile && runCatching { org.json.JSONObject(meta.readText()).optBoolean("crash", false) }.getOrDefault(false))

    /**
     * 选方案（纯逻辑，单测 VocalSepQnnPlanTest）：返回 null = 用首选，否则 = 改用回退的原因。
     * [ctxReady] 首选上下文缓存已在（加载不需要垫片）；[failedBefore] 首选上次带配置编译出错 / 崩溃；[shimBroken] 垫片不可用的原因（就绪为 null）。
     */
    internal fun fallbackWhy(ctxReady: Boolean, failedBefore: String?, shimBroken: () -> String?): String? = when {
        failedBefore != null -> "上次带图配置编译没成功（$failedBefore）"
        ctxReady -> null
        else -> shimBroken()?.let { "QNN 垫片不可用（$it）" }
    }

    fun open(env: OrtEnvironment, qnnDir: File, dir: File, folded: File, cpu: (FloatArray) -> FloatArray, gate: Any,
             onStage: (String) -> Unit, t0: Long, cancelled: () -> Boolean = { false }): VocalSepNpu.Backend {
        val arch = QnnPack.deviceArch() ?: throw VocalSepNpu.Unavailable(tr("本机不是支持的骁龙芯片"))
        val what = "人声分离 骁龙 NPU"
        val pMeta = metaOf(dir, arch, PRIMARY)
        val pCtx = File(folded.parentFile, base(dir, arch, PRIMARY).name + ".ctx.onnx")
        val failed = if (cfgFailedBefore(pMeta)) VocalSepNpu.readMeta(pMeta)?.why?.take(120) ?: "?" else null
        val why = fallbackWhy(pCtx.isFile && pCtx.length() > 0, failed) { if (QnnShim.shimPath(qnnDir) == null) QnnShim.broken ?: "?" else null }
        if (why == null) {
            L.i("$what：方案 ${PRIMARY.tag}（${PRIMARY.v.label} + HTP 图配置 ${QnnShim.describe(PRIMARY.cfg)}，经 QNN 垫片）")
            try { return openPlan(PRIMARY, env, qnnDir, dir, folded, cpu, gate, onStage, t0, cancelled, arch, what) }
            catch (e: CfgFailed) {
                L.w("$what：带图配置 ${PRIMARY.cfg} 的编译没成功（${e.message}），本次改用 ${FALLBACK.tag}（${FALLBACK.v.label}，不加图配置）；不判定 NPU 不可用")
            }
        } else L.w("$what：$why，本次改用 ${FALLBACK.tag}（${FALLBACK.v.label}，不加图配置）；不判定 NPU 不可用")
        return openPlan(FALLBACK, env, qnnDir, dir, folded, cpu, gate, onStage, t0, cancelled, arch, what)
    }

    private fun openPlan(plan: VocalSepNpuGraph.QnnPlan, env: OrtEnvironment, qnnDir: File, dir: File, folded: File, cpu: (FloatArray) -> FloatArray, gate: Any,
                         onStage: (String) -> Unit, t0: Long, cancelled: () -> Boolean, arch: String, what: String): VocalSepNpu.Backend {
        val base = base(dir, arch, plan)
        val meta = File(base.path + ".json")
        // 上下文放在 folded.onnx 同一目录：留在 CPU 的节点的常量在生成的上下文模型里可能仍按相对路径指向 folded.onnx.data
        val ctxF = File(folded.parentFile, base.name + ".ctx.onnx")
        val prev = VocalSepNpu.prior(meta, what, vtag = plan.tag) { ctxF.isFile && ctxF.length() > 0 }
        if (!MtkVocoder.crashEnter(base, meta, what)) {
            if (plan.cfg != null) throw CfgFailed("带图配置编译 / 试跑时进程连续退出")
            throw VocalSepNpu.Unavailable(tr("这台手机之前准备 NPU 时进程退出，直接用 CPU"))
        }
        // 编译被放弃时「进行中」标记交给后台的编译线程，它跑完再清（进程在那之前崩溃照样算崩溃）
        var handed = false
        try { return body(plan, env, qnnDir, base, meta, ctxF, folded, cpu, gate, onStage, t0, prev, arch, what, cancelled).also { planUsed = plan } }
        catch (e: VocalSepNpu.PrepAbandoned) { handed = true; throw e }
        finally { if (!handed) MtkVocoder.crashExit(base) }
    }

    private fun body(plan: VocalSepNpuGraph.QnnPlan, env: OrtEnvironment, qnnDir: File, base: File, meta: File, ctxF: File, folded: File, cpu: (FloatArray) -> FloatArray, gate: Any,
                     onStage: (String) -> Unit, t0: Long, prev: Boolean?, arch: String, what: String, cancelled: () -> Boolean): VocalSepNpu.Backend {
        val soc = QnnPack.deviceSoc() ?: "?"
        val cfg = plan.cfg
        fun bad(why: String, e: Throwable? = null, kind: String? = null, cfgFail: Boolean = false): Nothing {
            if (e != null) L.e("$what：$why", e) else L.w("$what：$why")
            VocalSepNpu.writeMeta(meta, false, why + (e?.message?.take(160)?.let { "：$it" } ?: ""), kind = kind, extra = mapOf("soc" to soc), vtag = plan.tag)
            if (cfgFail) throw CfgFailed(why)
            throw VocalSepNpu.Unavailable(why)
        }
        var genMs = 0L
        // test7：编译用 NPU 图变体（GELU 改写，见 VocalSepNpuGraph），CPU 参考仍是原模板
        val (npuF, variantDesc) = try { VocalSepNpu.npuGraph(folded, plan.v) } catch (e: VocalSepNpu.Unavailable) { bad(e.message ?: "NPU 图改写失败") } catch (e: Throwable) {
            bad("NPU 图改写失败", e)
        }
        L.i("$what：用 $variantDesc（${npuF.name}），方案 ${plan.tag}")
        if (!ctxF.isFile || ctxF.length() == 0L) {
            val tmp = File(ctxF.path + ".tmp"); tmp.delete()
            // 带配置：backend_path 必须是垫片（不能悄悄按不带配置的编译出 _g161 缓存）
            val backend = if (cfg == null) QnnShimUse.real(qnnDir) else QnnShim.shimPath(qnnDir)
                ?: throw CfgFailed("QNN 垫片不可用（${QnnShim.broken ?: "?"}）")
            L.i("$what：会话选项 backend=HTP${if (cfg != null) "（经 QNN 垫片，HTP 图配置 $cfg ${QnnShim.describe(cfg)}）" else ""} perf=burst fp16=1 finalization=$FINALIZE ep.context_enable=1 embed=1（$soc · $arch · QNN ${QnnPack.VERSION}），" +
                "模板 ${VocalSepNpu.tplTagNow()} 图 g${VocalSepNpu.GRAPH}（LayerNorm fp16 安全）+ 变体 ${plan.v.tag}（${plan.v.label}），" +
                "图 ${npuF.name} ${npuF.length() shr 10}KB + 权重 ${File(folded.path + ".data").length() shr 20}MB")
            // 生成：只建会话（ORT 写出上下文）再关掉，在独立线程里跑；放弃等待后线程跑完时把 .tmp 改名留作缓存（下次直接加载）
            // 带配置的编译在这个线程里拿 QnnShim 写锁，超时被放弃后继续在后台持锁到编译结束
            fun gen(): Long {
                val tg = System.currentTimeMillis()
                var applied = -1
                try {
                    QnnShimUse.compile(cfg, "人声分离 骁龙 NPU 编译（${plan.tag}）", onCount = { applied = it }) {
                        opts(backend, tmp).use { so -> env.createSession(npuF.absolutePath, so).close() }
                    }
                } catch (e: Throwable) { tmp.delete(); throw e }
                if (cfg != null && applied == 0) { tmp.delete(); throw IllegalStateException("QNN 垫片没给图加上图配置 $cfg，没生成 QNN 上下文文件") }
                if (!tmp.isFile || tmp.length() == 0L || !tmp.renameTo(ctxF)) { tmp.delete(); throw IllegalStateException("没生成 QNN 上下文文件") }
                return System.currentTimeMillis() - tg
            }
            genMs = try {
                VocalSepNpu.guarded(what, meta, soc, cancelled, onStage, onLate = { r, ms ->
                    MtkVocoder.crashExit(base)
                    r.fold({ L.i("$what：被放弃的 QNN 编译（${plan.tag}）在开始后 ${ms / 1000} 秒完成，上下文已留作缓存 ${ctxF.name}（${ctxF.length() shr 20} MB）；" +
                        "下次打开时直接从缓存加载（同版本的超时结论随之作废）") },
                        { e ->
                            L.w("$what：被放弃的 QNN 编译（${plan.tag}）在开始后 ${ms / 1000} 秒以失败结束：${e.message?.take(160)}")
                            // 带配置的后台编译出错：记下来，下次直接走回退方案
                            if (cfg != null) VocalSepNpu.writeMeta(meta, false, "后台编译出错（带图配置 $cfg）：${e.message?.take(160) ?: ""}", extra = mapOf("soc" to soc), vtag = plan.tag)
                        })
                }, vtag = plan.tag) { gen() }
            } catch (e: VocalSepNpu.Unavailable) { throw e } catch (e: Throwable) {
                bad("生成 QNN 上下文失败（$soc）${QnnHubert.qnnErrName(e.message).let { if (it.isEmpty()) "" else " $it" }}", e, cfgFail = cfg != null)
            }
            L.i("$what：编译完成，已生成 QNN 上下文 ${ctxF.name}（${ctxF.length() shr 20} MB，${genMs}ms）；${QnnHubert.ctxSummaryOf(ctxF)}")
        }
        onStage(tr("准备 NPU"))
        val tl = System.currentTimeMillis()
        // 从上下文加载不调用 graphCreate，用真库即可（不依赖垫片）
        val so = opts(QnnShimUse.real(qnnDir), null)
        val s = try { QnnShim.locked(null, "人声分离 骁龙 NPU 加载") { env.createSession(ctxF.absolutePath, so) } } catch (e: Throwable) {
            so.close(); ctxF.delete(); L.e("$what：从缓存加载失败，删缓存下次重建", e)
            throw VocalSepNpu.Unavailable(tr("加载 NPU 图失败：{0}", e.message?.take(80) ?: ""))
        }
        val loadMs = System.currentTimeMillis() - tl
        L.i("$what：从上下文加载 ${loadMs}ms，开始试跑")
        val be = Be(env, s, so, gate, "", 0)
        val runMs = try {
            val x = micmask.core.VocalSepNpuCheck.sampleSpec(micmask.core.VocalSepNpuCheck.SEEDS[0])
            be.run(x)
            List(2) { val a = System.nanoTime(); be.run(x); (System.nanoTime() - a) / 1_000_000 }.minOrNull() ?: 0
        } catch (e: Throwable) { be.close(); bad("试跑失败（$soc）${QnnHubert.qnnErrName(e.message).let { if (it.isEmpty()) "" else " $it" }}", e, NpuTrialVerdict.KIND_TRIAL) }
        var snrDesc = ""
        if (prev != true) {
            onStage(tr("校验 NPU 结果"))
            L.i("$what：试跑单窗 ${runMs}ms，开始校验 SNR（方案 ${plan.tag}）")
            val (ok, why, snr) = try { VocalSepNpu.check({ be.run(it) }, cpu, prev) } catch (e: Throwable) { be.close(); bad("校验出错", e) }
            L.i("$what 校验（${plan.tag}）：$why → ${if (ok) "通过" else "不通过"}")
            VocalSepNpu.writeMeta(meta, ok, why, snr, extra = mapOf("soc" to soc, "runMs" to runMs), vtag = plan.tag)
            if (!ok) { be.close(); ctxF.delete(); throw VocalSepNpu.Unavailable(tr("NPU 精度不够（SNR {0} dB）", "%.1f".format(snr))) }
            snrDesc = " · SNR %.1f dB".format(snr)
        } else VocalSepNpu.readMeta(meta)?.snr?.let { snrDesc = " · SNR %.1f dB（上次校验）".format(it) }
        val prep = System.currentTimeMillis() - t0
        return Be(env, s, so, gate, "骁龙 NPU（QNN ${QnnPack.VERSION} HTP）fp16 · 图变体 ${plan.tag}" +
            (if (cfg != null) "（HTP 图配置 $cfg ${QnnShim.describe(cfg)}）" else "") + " · $soc · $arch · " +
            (if (genMs > 0) "首次生成上下文 ${genMs}ms" else "从缓存加载 ${loadMs}ms") + " · 试跑单窗 ${runMs}ms$snrDesc", prep)
    }
}
