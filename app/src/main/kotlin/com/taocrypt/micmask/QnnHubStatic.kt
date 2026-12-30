package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File

/**
 * HuBERT 上骁龙 NPU（第二版，2.1.4-alpha.7 测试中）。
 *
 * 第一版 [QnnHubert.open] 把 hubert_dyn8 的动态量化矩阵乘改成「int8 权重 DequantizeLinear + MatMul」交给 QNN，
 * 但图里仍有动态形状和不少 HTP 不收的算子，被切成几十个 QNN 分区；vivo V2329A / V2425A（SM8650）每次在第 46–49 个分区
 * 报 6033 执行超时，于是被记成「本机不支持」。
 *
 * 这一版做法同 [QnnRmvpe]：在手机上从 hubert_dyn8.onnx 按名字取权重（反量化成 fp32，同 [MtkHubert]），
 * 直接写一张静态 fp32 onnx（输入固定 [1,16320]，卷积全用 4D NCHW，LayerNormalization，Gelu 用 com.microsoft），
 * 交给 ORT QNN EP（HTP fp16）生成上下文缓存，之后删掉中间 onnx。输出名与 CPU 版相同（feat / feat9），
 * 可直接替换 CPU 会话，调用仍走 [QnnHubert.run]。
 * 沙箱原型 work/q9conv/hub2onnx.py：ORT CPU 跑这张图与 fp32 反量化原图逐位一致（余弦 1.00000），
 * 与 dyn8（激活动态量化）余弦 0.977–0.997。HTP 是否全收未在真机验证。
 */
object QnnHubStatic {
    const val CHECK_COS = 0.95
    const val N = MtkHubert.N_IN
    private const val T = 50

    /** 写静态图到 out（小 onnx）+ data（权重）；返回节点数 */
    fun write(src: File, v1: Boolean, out: File, data: File): Int = with(QnnRmvpe) {
        val o = MtkHubert.Onnx(src)
        var n = 0
        val d = 768
        val oname = if (v1) "feat9" else "feat"
        val dOut = if (v1) 256 else d
        QnnRmvpe.W(data).use { w ->
            fun nd(op: String, ins: List<String>, p: String, attrs: QnnRmvpe.Pb.() -> Unit = {}): String { val y = w.nm(p); w.node(op, ins, y, attrs); n++; return y }
            fun gelu(x: String): String { val y = w.nm("gelu"); w.nodeDom("Gelu", "com.microsoft", listOf(x), y); n++; return y }
            fun rs(x: String, vararg s: Long) = nd("Reshape", listOf(x, w.i64("s", s)), "rs")
            fun tr(x: String, vararg perm: Int) = nd("Transpose", listOf(x), "tr") { ints("perm", perm) }
            fun vec(p: String, a: FloatArray, dims: IntArray = intArrayOf(a.size)) = w.init(p, dims, a.size) { a[it] }
            fun ln(x: String, g: String, b: String) = nd("LayerNormalization", listOf(x, vec("lg", o.f32(g)), vec("lb", o.f32(b))), "ln") {
                i1("axis", 1); fl("epsilon", 1e-5f)
            }
            /** x [50,in] · W[in,out] + b；W = (q - zp[out]) · scale[out] · k（与源 MatMulInteger 权重同布局 [in][out]） */
            fun fc(x: String, l: MtkHubert.Lin, k: Float = 1f): String {
                val ni = l.nIn; val no = l.nOut; val off = l.q.off; val bb = l.o.b
                val wn = w.init("w", intArrayOf(ni, no), ni * no) { i -> val oo = i % no; (bb.get(off + i) - l.zp[oo]) * l.sc[oo] * k }
                val bn = w.init("b", intArrayOf(no), no) { l.bias[it] * k }
                return nd("Add", listOf(nd("MatMul", listOf(x, wn), "mm"), bn), "fa")
            }

            var x = rs("source", 1, 1, 1, N.toLong())
            for (i in 0 until 7) {
                val wn = "hubert.feature_extractor.conv_layers.$i.0.weight"
                val t = o.init(wn); val co = t.dims[0]; val ci = t.dims[1]; val k = t.dims[2]
                if (i == 0) require(ci == 1 && k == 10) { "conv0 形状 ${t.dims.toList()} 不是 [512,1,10]" }
                val wf = o.f32(wn)
                // [co][ci][k] → [co][ci][1][k]，同序
                x = nd("Conv", listOf(x, w.init("cw", intArrayOf(co, ci, 1, k), wf.size) { wf[it] }), "cv") {
                    ints("kernel_shape", intArrayOf(1, k)); ints("strides", intArrayOf(1, if (i == 0) 5 else 2))
                }
                if (i == 0) {
                    val gm = o.f32(o.initIn("/feature_extractor/conv_layers.0/conv_layers.0.2/Mul"))
                    val bt = o.f32(o.initIn("/feature_extractor/conv_layers.0/conv_layers.0.2/Add"))
                    val m = nd("ReduceMean", listOf(x), "rm") { ints("axes", intArrayOf(3)); i1("keepdims", 1) }
                    val dd = nd("Sub", listOf(x, m), "sub")
                    val v = nd("ReduceMean", listOf(nd("Mul", listOf(dd, dd), "sq")), "rm") { ints("axes", intArrayOf(3)); i1("keepdims", 1) }
                    val nn = nd("Div", listOf(dd, nd("Sqrt", listOf(nd("Add", listOf(v, w.f1("eps", 1e-5f)), "ae")), "sqrt")), "div")
                    x = nd("Add", listOf(nd("Mul", listOf(nn, vec("gg", gm, intArrayOf(1, co, 1, 1))), "gm"), vec("gb", bt, intArrayOf(1, co, 1, 1))), "ga")
                }
                x = gelu(x)
            }
            x = tr(rs(x, 512, T.toLong()), 1, 0)                                 // [50,512]
            x = ln(x, "hubert.layer_norm.weight", "hubert.layer_norm.bias")
            x = fc(x, MtkHubert.lin(o, "/post_extract_proj"))                    // [50,768]
            // pos_conv：分组 16、k=128；左补 64、右补 63 = 两侧各补 64 再去掉最后一帧
            val pt = o.init("hubert.encoder.pos_conv.0.weight"); require(pt.dims.toList() == listOf(768, 48, 128)) { "pos_conv 形状 ${pt.dims.toList()}" }
            val pw = o.f32("hubert.encoder.pos_conv.0.weight"); val pb = o.f32("hubert.encoder.pos_conv.0.bias")
            val pc = nd("Conv", listOf(rs(tr(x, 1, 0), 1, d.toLong(), 1, T.toLong()), w.init("pw", intArrayOf(768, 48, 1, 128), pw.size) { pw[it] }, vec("pb", pb)), "pos") {
                ints("kernel_shape", intArrayOf(1, 128)); i1("group", 16); ints("pads", intArrayOf(0, 64, 0, 63))
            }
            x = nd("Add", listOf(x, tr(rs(gelu(pc), d.toLong(), T.toLong()), 1, 0)), "padd")
            x = ln(x, "hubert.encoder.layer_norm.weight", "hubert.encoder.layer_norm.bias")
            val h = 12L; val dh = 64L; val sc = 1f / kotlin.math.sqrt(dh.toFloat())
            for (l in 0 until (if (v1) 9 else 12)) {
                val p = "/encoder/layers.$l"; val pre = "hubert.encoder.layers.$l."
                val q = tr(rs(fc(x, MtkHubert.lin(o, "$p/self_attn", "MatMul", "Add"), sc), T.toLong(), h, dh), 1, 0, 2)
                val kk = tr(rs(fc(x, MtkHubert.lin(o, "$p/self_attn", "MatMul_1", "Add_1")), T.toLong(), h, dh), 1, 2, 0)
                val v = tr(rs(fc(x, MtkHubert.lin(o, "$p/self_attn", "MatMul_2", "Add_2")), T.toLong(), h, dh), 1, 0, 2)
                val a = nd("Softmax", listOf(nd("MatMul", listOf(q, kk), "qk")), "sm") { i1("axis", 2) }
                val c = rs(tr(nd("MatMul", listOf(a, v), "av"), 1, 0, 2), T.toLong(), d.toLong())
                x = ln(nd("Add", listOf(x, fc(c, MtkHubert.lin(o, "$p/self_attn", "Gemm_MatMul", "Gemm_Add"))), "res"),
                    pre + "self_attn_layer_norm.weight", pre + "self_attn_layer_norm.bias")
                val f = fc(gelu(fc(x, MtkHubert.lin(o, "$p/fc1"))), MtkHubert.lin(o, "$p/fc2"))
                x = ln(nd("Add", listOf(x, f), "res"), pre + "final_layer_norm.weight", pre + "final_layer_norm.bias")
            }
            if (v1) {
                val wt = o.init("final_proj_wT"); require(wt.dims.toList() == listOf(768, 256)) { "final_proj 形状 ${wt.dims.toList()}" }
                val wf = o.f32("final_proj_wT")   // 已是 [in=768][out=256]
                x = nd("Add", listOf(nd("MatMul", listOf(x, w.init("fw", intArrayOf(768, 256), wf.size) { wf[it] }), "mm"), vec("fb", o.f32("final_proj_b"))), "fa")
            }
            w.node("Reshape", listOf(x, w.i64("s", longArrayOf(1, T.toLong(), dOut.toLong()))), oname); n++
            val model = QnnRmvpe.Pb().apply {
                int(1, 8)
                str(2, "micmask")
                msg(7) {
                    this.o.write(w.nodes.o.toByteArray())
                    str(2, "micmask_hubert_qnn")
                    this.o.write(w.inits.o.toByteArray())
                    vinfo(11, "source", intArrayOf(1, N))
                    vinfo(12, oname, intArrayOf(1, T, dOut))
                }
                msg(8) { str(1, ""); int(2, 17) }
                msg(8) { str(1, "com.microsoft"); int(2, 1) }
            }
            out.writeBytes(model.o.toByteArray())
        }
        n
    }

    /** [cfg] 非空（首次编译带 HTP 图配置）时 backend_path 指向 QNN 垫片（[QnnShimUse.backend]），否则真库 */
    internal fun opts(dir: File, gen: File?, cfg: String? = null): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(2); setInterOpNumThreads(1)
        addQnn(mapOf(
            "backend_path" to QnnShimUse.backend(dir, cfg),
            "htp_performance_mode" to "burst",
            "enable_htp_fp16_precision" to "1",
            "htp_graph_finalization_optimization_mode" to "3",
        ))
        if (gen != null) {
            addConfigEntry("ep.context_enable", "1")
            addConfigEntry("ep.context_file_path", gen.absolutePath)
            addConfigEntry("ep.context_embed_mode", "1")
        }
    }

    private fun cosine(a: FloatArray, b: Array<FloatArray>, dim: Int): Double {
        var sum = 0.0; val frames = minOf(a.size / dim, b.size)
        for (i in 0 until frames) {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (j in 0 until dim) { val x = a[i * dim + j].toDouble(); val y = b[i][j].toDouble(); ab += x * y; aa += x * x; bb += y * y }
            sum += ab / kotlin.math.sqrt(aa * bb + 1e-30)
        }
        return sum / maxOf(frames, 1)
    }

    class Opened(val session: OrtSession, val desc: String)

    /**
     * 打开骁龙 NPU 版 HuBERT（静态图）。samples = 校验用 16320 采样的几段人声，ref = CPU 版输出（扁平 [T*dim]）。
     * 文件：<hubert 文件名>.qnnhub2_<v1|v2>_<arch>_<QNN 版本>.ctx.onnx / .json（中间 .head.onnx(.data) 生成后删除；
     * 有节点留在 CPU 时 .data 保留给它们读）
     */
    /** feat/qnn-shim：[cfg]（HTP 图配置，如关激活融合 15=0）非空时文件名加 [QnnShim.tag]（_g150），不和不带配置的缓存混用 */
    private fun baseOf(src: File, dim: Int, cfg: String? = QnnShim.hubCfg()): File? {
        val arch = QnnPack.deviceArch() ?: return null
        return File(src.parentFile, src.name.removeSuffix(".onnx") + ".qnnhub2_${if (dim == 256) "v1" else "v2"}_${arch}_${QnnPack.VERSION}${QnnShim.tag(cfg)}")
    }
    private fun ctxOk(base: File?) = base != null && File(base.path + ".ctx.onnx").let { it.isFile && it.length() > 0 }

    /** 这个维度的上下文缓存已生成且校验通过（热切换音色时只在这种情况下当场换 NPU，不当场生成） */
    fun ready(src: File, dim: Int): Boolean {
        val base = baseOf(src, dim) ?: return false
        val ctx = File(base.path + ".ctx.onnx"); val meta = File(base.path + ".json")
        return ctx.isFile && ctx.length() > 0 && meta.isFile && runCatching { org.json.JSONObject(meta.readText()).optBoolean("ok", false) }.getOrDefault(false)
    }

    /**
     * feat/qnn-shim：「HuBERT NPU 关激活融合」开着（[QnnShim.hubCfg]）且垫片就绪时，首次编译经垫片加 HTP 图配置 15=0，缓存名带 _g150；
     * 垫片不可用就照旧（不带配置的缓存名）；带配置编译失败时改用不带配置的再来一次（NPU 路径不因此整体失效）。
     */
    fun open(env: OrtEnvironment, dir: File, src: File, dim: Int, samples: List<FloatArray>, ref: (FloatArray) -> FloatArray): Opened? {
        val want = QnnShim.hubCfg()
        val cfg = QnnShimUse.effective(dir, want) { ctxOk(baseOf(src, dim, want)) }
        L.i("骁龙 NPU HuBERT：关激活融合（实验）${QnnShimUse.stateLine(want, cfg)}")
        val r = openCfg(env, dir, src, dim, samples, ref, cfg)
        if (r == null && cfg != null && baseOf(src, dim, cfg)?.let { QnnShimUse.genFailed(File(it.path + ".json")) } == true) {
            L.w("骁龙 NPU HuBERT：带图配置 $cfg 编译失败，改用不带配置的（原样）")
            return openCfg(env, dir, src, dim, samples, ref, null)
        }
        return r
    }

    private fun openCfg(env: OrtEnvironment, dir: File, src: File, dim: Int, samples: List<FloatArray>, ref: (FloatArray) -> FloatArray, cfg: String?): Opened? {
        val base = baseOf(src, dim, cfg) ?: return null
        val tag = if (dim == 256) "v1" else "v2"
        val meta = File(base.path + ".json")
        if (!MtkVocoder.crashEnter(base, meta, "骁龙 NPU HuBERT")) return null
        try { return openBody(env, dir, src, dim, tag, base, meta, samples, ref, cfg) } finally { MtkVocoder.crashExit(base) }
    }

    private fun openBody(env: OrtEnvironment, dir: File, src: File, dim: Int, tag: String, base: File, meta: File,
                         samples: List<FloatArray>, ref: (FloatArray) -> FloatArray, cfg: String?): Opened? {
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        if (mj?.optBoolean("ok", true) == false) { L.w("骁龙 NPU HuBERT：之前判定不可用（${mj.optString("why")}）；删除 ${meta.name} 可重试"); return null }
        val soc = QnnPack.deviceSoc() ?: "?"
        val ctx = File(base.path + ".ctx.onnx")
        val headF = File(base.path + ".head.onnx"); val dataF = File(base.path + ".head.onnx.data")
        val outName = if (dim == 256) "feat9" else "feat"
        fun bad(why: String, e: Throwable? = null): Opened? {
            if (e != null) L.e("骁龙 NPU HuBERT：$why", e) else L.w("骁龙 NPU HuBERT：$why")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", false).put("why", why + (e?.message?.take(160)?.let { "：$it" } ?: "")).put("soc", soc).toString()) }
            return null
        }
        var genMs = 0L
        if (!ctx.isFile || ctx.length() == 0L) {
            val t0 = System.nanoTime()
            val nNodes = try { write(src, dim == 256, headF, dataF) } catch (e: Throwable) { headF.delete(); dataF.delete(); return bad("写图失败", e) }
            L.i("骁龙 NPU HuBERT：已写出 ${headF.name}（$nNodes 个节点，权重 ${dataF.length() shr 20} MB，${(System.nanoTime() - t0) / 1_000_000}ms）")
            val tmp = File(ctx.path + ".tmp"); tmp.delete()
            try { QnnShimUse.compile(cfg, "骁龙 NPU HuBERT 编译") { env.createSession(headF.absolutePath, opts(dir, tmp, cfg)).close() } } catch (e: Throwable) {
                tmp.delete(); headF.delete(); dataF.delete(); return bad("生成 QNN 上下文失败（$soc${if (cfg != null) "，图配置 $cfg" else ""}）", e)
            }
            if (!tmp.isFile || tmp.length() == 0L || !tmp.renameTo(ctx)) { tmp.delete(); headF.delete(); dataF.delete(); return bad("没生成 QNN 上下文文件") }
            genMs = (System.nanoTime() - t0) / 1_000_000
            val sum = QnnHubert.ctxSummaryOf(ctx)
            L.i("骁龙 NPU HuBERT：已生成 QNN 上下文 ${ctx.name}（${ctx.length() shr 20} MB，${genMs}ms）；$sum")
            headF.delete()
            if (Regex("CPU 节点 0 个").containsMatchIn(sum)) dataF.delete()
        }
        val t1 = System.nanoTime()
        val s = try { QnnShim.locked(null, "骁龙 NPU HuBERT 加载") { env.createSession(ctx.absolutePath, opts(dir, null)) } } catch (e: Throwable) {
            L.e("骁龙 NPU HuBERT：从缓存加载失败，删缓存下次重建", e); ctx.delete(); dataF.delete(); return null
        }
        val loadMs = (System.nanoTime() - t1) / 1_000_000
        val runMs = try {
            val x = samples.first(); QnnHubert.run(env, s, x, outName)
            List(3) { val a = System.nanoTime(); QnnHubert.run(env, s, x, outName); (System.nanoTime() - a) / 1e6 }.sorted()[1]
        } catch (e: Throwable) { runCatching { s.close() }; return bad("试跑失败（$soc）${QnnHubert.qnnErrName(e.message).let { if (it.isEmpty()) "" else " $it" }}", e) }
        val desc = "骁龙 NPU 静态图（QNN ${QnnPack.VERSION} HTP）fp16 · $soc · $tag · 关激活融合 ${if (cfg != null) "开（$cfg）" else "关"} · " + (if (genMs > 0) "首次生成 ${genMs}ms" else "从缓存加载 ${loadMs}ms") +
            " · 单次 %.1fms".format(runMs)
        L.i("骁龙 NPU HuBERT：$desc")
        if (mj == null) {
            val each = ArrayList<String>(); val snrs = ArrayList<Double>()
            val cos = try { samples.map { x ->
                    val r = ref(x); val g = QnnHubert.run(env, s, x, outName)
                    snrs += QnnShimUse.snrDb(r, QnnShimUse.flat(g))
                    cosine(r, g, dim).also { each += "%.4f".format(it) } }.average() }
                catch (e: Throwable) { runCatching { s.close() }; return bad("校验出错 ${QnnHubert.qnnErrName(e.message)}", e) }
            val ok = cos >= CHECK_COS
            val snr = snrs.minOrNull() ?: Double.NaN
            val why = "与 CPU 版平均余弦 ${"%.4f".format(cos)}（${samples.size} 组 ${each.joinToString("/")}，阈值 $CHECK_COS），SNR 最低 ${"%.1f".format(snr)} dB（${snrs.joinToString("/") { "%.1f".format(it) }}），关激活融合 ${if (cfg != null) "开" else "关"}"
            L.i("骁龙 NPU HuBERT 校验：$why → ${if (ok) "通过" else "不通过"}")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("cos", cos).put("snr", snr).put("cfg", cfg ?: "").put("soc", soc).put("runMs", runMs).toString()) }
            if (!ok) { runCatching { s.close() }; ctx.delete(); dataF.delete(); return null }
        } else L.i("骁龙 NPU HuBERT 校验（已记）：${mj.optString("why")}")
        return Opened(s, desc)
    }
}
