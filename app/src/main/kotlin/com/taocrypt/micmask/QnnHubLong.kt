package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer

/**
 * 阶段 B12：文件变声的 HuBERT 上骁龙 NPU，整段一次算（不再开 1.02 s 的窗拼接）。
 *
 * 为什么不开窗（沙箱实测，CPU ORT 跑 hubert_dyn8 和它反量化的 fp32 版，work/b12/hub/）：HuBERT 第 12 层特征强烈依赖整段上下文
 * （注意力看全段）。CPU 自己按 50 帧开窗拼接对 CPU 整段，内置 6 s 人声平均余弦 0.680（真机 NPU 0.6746，同一个数），
 * 30 s 人声 0.705；窗加到 400 帧（8 s）也只有 0.844。帧对齐是对的（错 1 帧余弦反而更低），GroupNorm 换成整段统计量也不改善。
 * 所以开窗再怎么调都到不了 0.98，只能整段过注意力。
 *
 * 做法：
 *  - 卷积前端（7 层卷积 + GroupNorm + LayerNorm，占 CPU HuBERT 约 40%）在 CPU 跑一张按名字取权重写的 fp32 小图（[writeFront]，长度可变，
 *    GroupNorm 用整段统计量，和 CPU 整段完全一致）；
 *  - post_extract_proj + pos_conv + 12 层 Transformer（v1：9 层 + final_proj）写成固定 [T] 帧的静态图（[writeEnc]）交给 QNN HTP fp16：
 *    段长不足 T 帧的部分补 0，用两个掩码让结果和整段 CPU 一致：fm（有效帧 1、补的帧 0）在 pos_conv 前把补的帧清零
 *    （等价于整段时卷积两端补 0），kb（有效帧 0、补的帧 −10000）加到注意力分数上，补的帧不被任何帧注意。
 *  - 一段超过 T 帧时返回 null，这一段用 CPU 整段。阶段 B15 更正：原来以为「段长上限 30 s + 重叠 + 两端 0.5 s 静音 < 32 s」，
 *    其实中间的段左右各带一份重叠（0.8 s × 2），30 s 的段推理长度可到 31.6 s，加两端静音 32.6 s > 32 s（真机 ph-1754 第 6 段 29.5 s：
 *    推理 31.1 s + 1 s 静音 = 32.1 s，约 1604 帧）。现在 NPU HuBERT 打开时段长上限按 [micmask.core.SvcFilePipeline.hubMaxSec] 收紧（默认 29.4 s）。
 *
 * 阶段 B15：第一次生成 QNN 上下文（真机 SM8650 135 s）放在单独的后台线程里（[Gen]），转换线程每 0.2 s 查一次取消、每秒刷新「已 m:ss」。
 * 用户取消时转换立刻结束，编译在后台继续跑完并写好缓存（ORT 的 createSession 没有中途打断的接口，读码 / 推断），下次直接加载；
 * 编译期间再开始转换会接着等同一个编译，不会再开第二个。
 */
object QnnHubLong {
    /** 静态图帧数：32.0 s（段长上限 30 s + 重叠 0.8 s + 两端 0.5 s 静音 ≈ 31.8 s） */
    const val T = 1600
    /** 注意力里补的帧的偏置（fp16 能表示，exp 后为 0） */
    const val MASK = -10000f

    /** 卷积前端 CPU 小图：输入 source [1,n]（n ≥ 400），输出 h [帧数,512]（hubert.layer_norm 之后）；返回节点数 */
    fun writeFront(src: File, out: File, data: File): Int = with(QnnRmvpe) {
        val o = MtkHubert.Onnx(src)
        var n = 0
        QnnRmvpe.W(data).use { w ->
            fun nd(op: String, ins: List<String>, p: String, attrs: QnnRmvpe.Pb.() -> Unit = {}): String { val y = w.nm(p); w.node(op, ins, y, attrs); n++; return y }
            fun gelu(x: String): String { val y = w.nm("gelu"); w.nodeDom("Gelu", "com.microsoft", listOf(x), y); n++; return y }
            fun rs(x: String, vararg s: Long) = nd("Reshape", listOf(x, w.i64("s", s)), "rs")
            fun vec(p: String, a: FloatArray, dims: IntArray = intArrayOf(a.size)) = w.init(p, dims, a.size) { a[it] }
            var x = rs("source", 1, 1, 1, -1)
            for (i in 0 until 7) {
                val wn = "hubert.feature_extractor.conv_layers.$i.0.weight"
                val t = o.init(wn); val co = t.dims[0]; val ci = t.dims[1]; val k = t.dims[2]
                if (i == 0) require(ci == 1 && k == 10) { "conv0 形状 ${t.dims.toList()} 不是 [512,1,10]" }
                val wf = o.f32(wn)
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
            x = nd("Transpose", listOf(rs(x, 512, -1)), "tr") { ints("perm", intArrayOf(1, 0)) }
            w.node("LayerNormalization", listOf(x, vec("lg", o.f32("hubert.layer_norm.weight")), vec("lb", o.f32("hubert.layer_norm.bias"))), "h") {
                i1("axis", 1); fl("epsilon", 1e-5f)
            }; n++
            out.writeBytes(model(w, "micmask_hubert_front", listOf(vdyn("source", listOf(1, "n"))), listOf(vdyn("h", listOf("t", 512)))))
        }
        n
    }

    /** 静态编码器（给 QNN）：输入 h [t,512]、fm [t,1]、kb [1,1,t]，输出 feat [1,t,768]（v1：feat9 [1,t,256]）；返回节点数 */
    fun writeEnc(src: File, v1: Boolean, out: File, data: File, t: Int = T): Int = with(QnnRmvpe) {
        val o = MtkHubert.Onnx(src)
        var n = 0
        val d = 768
        val tl = t.toLong()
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
            fun fc(x: String, l: MtkHubert.Lin, k: Float = 1f): String {
                val ni = l.nIn; val no = l.nOut; val off = l.q.off; val bb = l.o.b
                val wn = w.init("w", intArrayOf(ni, no), ni * no) { i -> val oo = i % no; (bb.get(off + i) - l.zp[oo]) * l.sc[oo] * k }
                val bn = w.init("b", intArrayOf(no), no) { l.bias[it] * k }
                return nd("Add", listOf(nd("MatMul", listOf(x, wn), "mm"), bn), "fa")
            }
            var x = fc("h", MtkHubert.lin(o, "/post_extract_proj"))                     // [t,768]
            val xm = nd("Mul", listOf(x, "fm"), "fmul")                                  // 补的帧清零（同整段时卷积两端补 0）
            val pt = o.init("hubert.encoder.pos_conv.0.weight"); require(pt.dims.toList() == listOf(768, 48, 128)) { "pos_conv 形状 ${pt.dims.toList()}" }
            val pw = o.f32("hubert.encoder.pos_conv.0.weight"); val pb = o.f32("hubert.encoder.pos_conv.0.bias")
            val pc = nd("Conv", listOf(rs(tr(xm, 1, 0), 1, d.toLong(), 1, tl), w.init("pw", intArrayOf(768, 48, 1, 128), pw.size) { pw[it] }, vec("pb", pb)), "pos") {
                ints("kernel_shape", intArrayOf(1, 128)); i1("group", 16); ints("pads", intArrayOf(0, 64, 0, 63))
            }
            x = nd("Add", listOf(x, tr(rs(gelu(pc), d.toLong(), tl), 1, 0)), "padd")
            x = ln(x, "hubert.encoder.layer_norm.weight", "hubert.encoder.layer_norm.bias")
            val h = 12L; val dh = 64L; val sc = 1f / kotlin.math.sqrt(dh.toFloat())
            for (l in 0 until (if (v1) 9 else 12)) {
                val p = "/encoder/layers.$l"; val pre = "hubert.encoder.layers.$l."
                val q = tr(rs(fc(x, MtkHubert.lin(o, "$p/self_attn", "MatMul", "Add"), sc), tl, h, dh), 1, 0, 2)
                val kk = tr(rs(fc(x, MtkHubert.lin(o, "$p/self_attn", "MatMul_1", "Add_1")), tl, h, dh), 1, 2, 0)
                val v = tr(rs(fc(x, MtkHubert.lin(o, "$p/self_attn", "MatMul_2", "Add_2")), tl, h, dh), 1, 0, 2)
                val sco = nd("Add", listOf(nd("MatMul", listOf(q, kk), "qk"), "kb"), "qkm")
                val a = nd("Softmax", listOf(sco), "sm") { i1("axis", 2) }
                val c = rs(tr(nd("MatMul", listOf(a, v), "av"), 1, 0, 2), tl, d.toLong())
                x = ln(nd("Add", listOf(x, fc(c, MtkHubert.lin(o, "$p/self_attn", "Gemm_MatMul", "Gemm_Add"))), "res"),
                    pre + "self_attn_layer_norm.weight", pre + "self_attn_layer_norm.bias")
                val f = fc(gelu(fc(x, MtkHubert.lin(o, "$p/fc1"))), MtkHubert.lin(o, "$p/fc2"))
                x = ln(nd("Add", listOf(x, f), "res"), pre + "final_layer_norm.weight", pre + "final_layer_norm.bias")
            }
            if (v1) {
                val wt = o.init("final_proj_wT"); require(wt.dims.toList() == listOf(768, 256)) { "final_proj 形状 ${wt.dims.toList()}" }
                val wf = o.f32("final_proj_wT")
                x = nd("Add", listOf(nd("MatMul", listOf(x, w.init("fw", intArrayOf(768, 256), wf.size) { wf[it] }), "mm"), vec("fb", o.f32("final_proj_b"))), "fa")
            }
            w.node("Reshape", listOf(x, w.i64("s", longArrayOf(1, tl, dOut.toLong()))), oname); n++
            out.writeBytes(model(w, "micmask_hubert_long",
                listOf(vdyn("h", listOf(t, 512)), vdyn("fm", listOf(t, 1)), vdyn("kb", listOf(1, 1, t))), listOf(vdyn(oname, listOf(1, t, dOut)))))
        }
        n
    }

    /** 值信息：整数 = 固定维，字符串 = 符号维 */
    private class VInfo(val name: String, val dims: List<Any>)
    private fun vdyn(name: String, dims: List<Any>) = VInfo(name, dims)

    private fun model(w: QnnRmvpe.W, graph: String, ins: List<VInfo>, outs: List<VInfo>): ByteArray {
        fun QnnRmvpe.Pb.vi(num: Int, v: VInfo) = msg(num) {
            str(1, v.name)
            msg(2) { msg(1) { int(1, 1); msg(2) { v.dims.forEach { dd -> msg(1) { if (dd is Int) int(1, dd.toLong()) else str(2, dd.toString()) } } } } }
        }
        return QnnRmvpe.Pb().apply {
            int(1, 8)
            str(2, "micmask")
            msg(7) {
                this.o.write(w.nodes.o.toByteArray())
                str(2, graph)
                this.o.write(w.inits.o.toByteArray())
                ins.forEach { vi(11, it) }
                outs.forEach { vi(12, it) }
            }
            msg(8) { str(1, ""); int(2, 17) }
            msg(8) { str(1, "com.microsoft"); int(2, 1) }
        }.o.toByteArray()
    }

    /** 补到 [t] 帧的编码器输入和两个掩码（有效 [n] 帧）；单测和运行共用 */
    fun pad(h: FloatArray, n: Int, t: Int = T): Triple<FloatArray, FloatArray, FloatArray> {
        require(n <= t) { "帧数 $n 超过静态图 $t" }
        val hh = FloatArray(t * 512); System.arraycopy(h, 0, hh, 0, n * 512)
        val fm = FloatArray(t) { if (it < n) 1f else 0f }
        val kb = FloatArray(t) { if (it < n) 0f else MASK }
        return Triple(hh, fm, kb)
    }

    /** 打开好的长图：CPU 前端 + NPU 编码器 */
    class Opened(private val env: OrtEnvironment, val front: OrtSession, val enc: OrtSession, private val opts: List<OrtSession.SessionOptions>,
                 val dim: Int, val desc: String) : java.io.Closeable {
        private val outName = if (dim == 256) "feat9" else "feat"
        /** 前端（CPU）：[n] 个 16 kHz 采样 → [帧数·512] */
        fun front(x: FloatArray): Pair<FloatArray, Int> =
            OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, x.size.toLong())).use { tin ->
                front.run(mapOf("source" to tin)).use { r ->
                    val o = r.get(0) as OnnxTensor
                    val f = (o.info as TensorInfo).shape[0].toInt()
                    FloatArray(f * 512).also { o.floatBuffer.get(it) } to f
                }
            }
        /** 编码器（NPU）：前端结果 → 逐帧特征（只留有效帧）；[gate] 包住 NPU 调用（文件变声的 NPU 锁） */
        fun enc(h: FloatArray, n: Int, gate: (() -> FloatArray) -> FloatArray = { it() }): Array<FloatArray> {
            val (hh, fm, kb) = pad(h, n)
            val flat = gate {
                OnnxTensor.createTensor(env, FloatBuffer.wrap(hh), longArrayOf(T.toLong(), 512)).use { a ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(fm), longArrayOf(T.toLong(), 1)).use { b ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(kb), longArrayOf(1, 1, T.toLong())).use { c ->
                            enc.run(mapOf("h" to a, "fm" to b, "kb" to c), setOf(outName)).use { r ->
                                val o = r.get(0) as OnnxTensor
                                FloatArray(o.floatBuffer.remaining()).also { o.floatBuffer.get(it) }
                            }
                        }
                    }
                }
            }
            return Array(n) { i -> flat.copyOfRange(i * dim, (i + 1) * dim) }
        }
        /** 整段；超过 [T] 帧返回 null（调用方用 CPU 整段） */
        fun run(x: FloatArray, gate: (() -> FloatArray) -> FloatArray = { it() }): Array<FloatArray>? {
            if (micmask.core.SvcFilePipeline.hubFrames(x.size) > T) return null
            val (h, n) = front(x)
            return enc(h, n, gate)
        }
        override fun close() { runCatching { enc.close() }; runCatching { front.close() }; opts.forEach { runCatching { it.close() } } }
    }

    /** feat/qnn-shim：[cfg]（HTP 图配置）非空时文件名加 [QnnShim.tag]（_g150） */
    private fun baseOf(src: File, dim: Int, cfg: String? = QnnShim.hubCfg()): File? {
        val arch = QnnPack.deviceArch() ?: return null
        return File(src.parentFile, src.name.removeSuffix(".onnx") + ".qnnhubL${T}_${if (dim == 256) "v1" else "v2"}_${arch}_${QnnPack.VERSION}${QnnShim.tag(cfg)}")
    }

    /**
     * feat/qnn-shim：这次实际用的 HTP 图配置（「HuBERT NPU 关激活融合」开着、且带配置的缓存已在或垫片就绪 → 15=0，否则 null）。
     * 整段图的卷积前端在 CPU，QNN 上只有编码器（MatMul→GELU，沙箱模拟里 15=0 对这类无效，inferred 文件路径基本无变化）。
     */
    fun cfgNow(dir: File, src: File, dim: Int): String? {
        val want = QnnShim.hubCfg()
        val eff = QnnShimUse.effective(dir, want) { baseOf(src, dim, want)?.let { File(it.path + ".ctx.onnx").let { f -> f.isFile && f.length() > 0 } } == true }
        L.i("骁龙 NPU HuBERT 整段图：关激活融合（实验）${QnnShimUse.stateLine(want, eff)}")
        return eff
    }

    /** 带 [cfg] 的那次生成失败了（.gen.json 记 ok=false 且原因是编译）：调用方改用不带配置的 */
    fun genFailed(src: File, dim: Int, cfg: String?): Boolean = cfg != null && baseOf(src, dim, cfg)?.let { QnnShimUse.genFailed(File(it.path + ".gen.json")) } == true

    /** 阶段 B15：第一次生成时的进度文字（实测约 135 s，写「约 2 分钟」）；[ms] ≥ 1 s 时后面加「已 m:ss」 */
    fun genStage(ms: Long): String = tr("正在为 NPU 准备 HuBERT（只需一次，约 2 分钟）") + if (ms >= 1000) " · " + tr("已 {0}", mmss(ms)) else ""
    fun mmss(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

    /** 阶段 B15：一次后台编译（写编码器图 + 生成 QNN 上下文）。[detached] = 等它的转换已经取消，编译完由编译线程自己收尾 */
    private class Gen(val base: File, val t0: Long) {
        val done = java.util.concurrent.CountDownLatch(1)
        @Volatile var genMs = 0L
        @Volatile var failed = false
        var finished = false
        var detached = false
    }
    private val gens = HashMap<String, Gen>()
    private fun running(base: File): Gen? = synchronized(gens) { gens[base.path] }

    /**
     * 等后台编译：每 0.2 s 查一次取消（[checkCancel] 抛异常就交给调用方），每秒刷新一次进度文字。
     * 取消时如果编译还没完，标成 detached（编译线程跑完后自己删「进行中」标记、写日志）并把异常抛出去。
     */
    private fun await(g: Gen, onStage: (String) -> Unit, checkCancel: () -> Unit, what: String) {
        var lastSec = -1L
        while (!g.done.await(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            val ms = (System.nanoTime() - g.t0) / 1_000_000
            if (ms / 1000 != lastSec) { lastSec = ms / 1000; onStage(genStage(ms)) }
            try { checkCancel() } catch (c: Throwable) {
                val det = synchronized(g) { if (!g.finished) { g.detached = true; true } else false }
                if (det) L.i("骁龙 NPU HuBERT 整段图：${what}取消时 QNN 上下文还在编译（已 ${ms / 1000} s）；QNN 编译不能中途打断，" +
                    "放在后台继续跑完并写好缓存，下次直接用（转换已结束）")
                throw c
            }
        }
    }

    /** 后台线程：写编码器图 → 生成 QNN 上下文（tmp 改名，失败时删干净、记 ok=false）。返回立刻，结果在 [Gen] 里 */
    private fun startGen(env: OrtEnvironment, dir: File, src: File, dim: Int, base: File, meta: File, soc: String, cfg: String?): Gen {
        val g = Gen(base, System.nanoTime())
        val ctx = File(base.path + ".ctx.onnx")
        val headF = File(base.path + ".head.onnx"); val dataF = File(base.path + ".head.onnx.data")
        Thread({
            var ok = false
            try {
                val nNodes = try { writeEnc(src, dim == 256, headF, dataF) } catch (e: Throwable) { headF.delete(); dataF.delete(); failMeta(meta, "写图失败", e, soc); null }
                if (nNodes != null) {
                    L.i("骁龙 NPU HuBERT 整段图：已写出 ${headF.name}（$nNodes 个节点，T=$T，权重 ${dataF.length() shr 20} MB，${(System.nanoTime() - g.t0) / 1_000_000}ms）")
                    val tmp = File(ctx.path + ".tmp"); tmp.delete()
                    val err = try { QnnShimUse.compile(cfg, "骁龙 NPU HuBERT 整段图编译") { env.createSession(headF.absolutePath, QnnHubStatic.opts(dir, tmp, cfg)).close() }; null } catch (e: Throwable) { e }
                    if (err != null) { tmp.delete(); headF.delete(); dataF.delete(); failMeta(meta, "生成 QNN 上下文失败（$soc）", err, soc) }
                    else if (!tmp.isFile || tmp.length() == 0L || !tmp.renameTo(ctx)) { tmp.delete(); headF.delete(); dataF.delete(); failMeta(meta, "没生成 QNN 上下文文件", null, soc) }
                    else {
                        g.genMs = (System.nanoTime() - g.t0) / 1_000_000
                        val sum = QnnHubert.ctxSummaryOf(ctx)
                        L.i("骁龙 NPU HuBERT 整段图：已生成 QNN 上下文 ${ctx.name}（${ctx.length() shr 20} MB，${g.genMs}ms）；$sum")
                        headF.delete()
                        if (Regex("CPU 节点 0 个").containsMatchIn(sum)) dataF.delete()
                        ok = true
                    }
                }
            } catch (e: Throwable) {
                File(ctx.path + ".tmp").delete(); headF.delete(); dataF.delete(); failMeta(meta, "后台编译出错", e, soc)
            } finally {
                g.failed = !ok
                val det = synchronized(g) { g.finished = true; g.detached }
                synchronized(gens) { gens.remove(base.path) }
                if (det) {
                    MtkVocoder.crashExit(base)
                    L.i("骁龙 NPU HuBERT 整段图：后台编译${if (ok) "完成（转换取消后继续跑完），缓存已写好，下次直接加载，用时 ${g.genMs}ms" else "失败（转换已取消），原因见上一行"}")
                }
                g.done.countDown()
            }
        }, "qnn-hubL-gen").apply { isDaemon = true }.start()
        return g
    }

    private fun failMeta(meta: File, why: String, e: Throwable?, soc: String) {
        if (e != null) L.e("骁龙 NPU HuBERT 整段图：$why", e) else L.w("骁龙 NPU HuBERT 整段图：$why")
        runCatching { meta.writeText(org.json.JSONObject().put("ok", false).put("why", why + (e?.message?.take(160)?.let { "：$it" } ?: "")).put("soc", soc).toString()) }
    }

    /** 编码器的 QNN 上下文已经生成（准备时据此提示「只需一次」） */
    fun ctxReady(src: File, dim: Int, cfg: String? = QnnShim.hubCfg()): Boolean = baseOf(src, dim, cfg)?.let { File(it.path + ".ctx.onnx").let { f -> f.isFile && f.length() > 0 } } ?: false

    /**
     * 打开（必要时生成）。[cpuOpts] 给前端 CPU 会话的选项（调用方负责线程设置，这里登记后由 [Opened.close] 关）。
     * 生成失败、加载失败或试跑失败返回 null（原因写日志）；对 CPU 整段的校验由调用方做（[FileVcRunner] 记结论）。
     */
    fun open(env: OrtEnvironment, dir: File, src: File, dim: Int, cpuOpts: () -> OrtSession.SessionOptions, onStage: (String) -> Unit = {},
             checkCancel: () -> Unit = {}, cfg: String? = null): Opened? {
        val base = baseOf(src, dim, cfg) ?: return null
        val meta = File(base.path + ".gen.json")
        // 阶段 B15：上一次转换取消后留在后台的编译还没完：接着等它（「进行中」标记归编译线程管，这里不重复登记）
        running(base)?.let { g ->
            L.i("骁龙 NPU HuBERT 整段图：上次取消后后台编译还在进行（已 ${(System.nanoTime() - g.t0) / 1_000_000_000} s），接着等它")
            await(g, onStage, checkCancel, "再次")
        }
        if (!MtkVocoder.crashEnter(base, meta, "骁龙 NPU HuBERT 整段图")) return null
        val handed = booleanArrayOf(false)
        try { return openBody(env, dir, src, dim, base, meta, cpuOpts, onStage, checkCancel, handed, cfg) } finally { if (!handed[0]) MtkVocoder.crashExit(base) }
    }

    private fun openBody(env: OrtEnvironment, dir: File, src: File, dim: Int, base: File, meta: File,
                         cpuOpts: () -> OrtSession.SessionOptions, onStage: (String) -> Unit, checkCancel: () -> Unit, handed: BooleanArray, cfg: String?): Opened? {
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        if (mj?.optBoolean("ok", true) == false) { L.w("骁龙 NPU HuBERT 整段图：之前生成失败（${mj.optString("why")}）；删除 ${meta.name} 可重试"); return null }
        val soc = QnnPack.deviceSoc() ?: "?"
        val ctx = File(base.path + ".ctx.onnx")
        val frontF = File(base.path + ".front.onnx"); val frontD = File(base.path + ".front.onnx.data")
        val headF = File(base.path + ".head.onnx"); val dataF = File(base.path + ".head.onnx.data")
        fun bad(why: String, e: Throwable? = null): Opened? {
            if (e != null) L.e("骁龙 NPU HuBERT 整段图：$why", e) else L.w("骁龙 NPU HuBERT 整段图：$why")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", false).put("why", why + (e?.message?.take(160)?.let { "：$it" } ?: "")).put("soc", soc).toString()) }
            return null
        }
        val opts = ArrayList<OrtSession.SessionOptions>()
        var genMs = 0L
        if (!ctx.isFile || ctx.length() == 0L) {
            // 阶段 B15：放到后台线程编译，这里等（可取消，取消后编译继续跑完写缓存）
            onStage(genStage(0))
            val g = synchronized(gens) { gens[base.path] ?: startGen(env, dir, src, dim, base, meta, soc, cfg).also { gens[base.path] = it } }
            try { await(g, onStage, checkCancel, "") } catch (c: Throwable) { if (synchronized(g) { g.detached }) handed[0] = true; throw c }
            if (g.failed) return null
            genMs = g.genMs
        }
        if (!frontF.isFile || !frontD.isFile) {
            val t0 = System.nanoTime()
            try { writeFront(src, frontF, frontD) } catch (e: Throwable) { frontF.delete(); frontD.delete(); L.e("骁龙 NPU HuBERT 整段图：写前端失败", e); return null }
            L.i("骁龙 NPU HuBERT 整段图：已写出 CPU 前端 ${frontF.name}（${frontD.length() shr 20} MB，${(System.nanoTime() - t0) / 1_000_000}ms）")
        }
        val t1 = System.nanoTime()
        val enc = try { QnnShim.locked(null, "骁龙 NPU HuBERT 整段图加载") { env.createSession(ctx.absolutePath, QnnHubStatic.opts(dir, null).also { opts += it }) } } catch (e: Throwable) {
            L.e("骁龙 NPU HuBERT 整段图：从缓存加载失败，删缓存下次重建", e); ctx.delete(); dataF.delete(); opts.forEach { runCatching { it.close() } }; return null
        }
        val front = try { env.createSession(frontF.absolutePath, cpuOpts().also { opts += it }) } catch (e: Throwable) {
            runCatching { enc.close() }; opts.forEach { runCatching { it.close() } }; frontF.delete(); frontD.delete()
            L.e("骁龙 NPU HuBERT 整段图：CPU 前端打开失败", e); return null
        }
        val loadMs = (System.nanoTime() - t1) / 1_000_000
        val op = Opened(env, front, enc, opts, dim, "")
        val runMs = try {
            val h = FloatArray(10 * 512)
            op.enc(h, 10)
            val a = System.nanoTime(); op.enc(h, 10); (System.nanoTime() - a) / 1e6
        } catch (e: Throwable) { op.close(); return bad("试跑失败（$soc）${QnnHubert.qnnErrName(e.message).let { if (it.isEmpty()) "" else " $it" }}", e) }
        val desc = "骁龙 NPU 整段图（QNN ${QnnPack.VERSION} HTP）fp16 · $soc · T=$T · 关激活融合 ${if (cfg != null) "开（$cfg）" else "关"} · " + (if (genMs > 0) "首次生成 ${genMs}ms" else "从缓存加载 ${loadMs}ms") +
            " · 编码器单次 %.0fms · 前端 CPU".format(runMs)
        L.i("骁龙 NPU HuBERT 整段图：$desc")
        return Opened(env, front, enc, opts, dim, desc)
    }
}
