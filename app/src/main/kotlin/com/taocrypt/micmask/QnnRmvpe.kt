package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * RMVPE（音高）上骁龙 NPU（QNN HTP fp16，2.1.4-alpha.7 测试中）。拆法同 [MtkRmvpe]：
 *  - 段一（QNN）：在手机上从 rmvpe_q8.onnx 写一个静态 fp32 NCHW onnx（权重外置 .data）：
 *    mel [1,1,T,128] → U-Net（QLinearConv 反量化成 Conv，ConvTranspose + BN 折进权重，output_padding 1）→ cnn 卷积
 *    → Transpose → [1,T,128,3]。交给 ORT QNN EP 生成上下文缓存（同 QnnHubert），之后删掉中间 onnx。
 *    以前整图上 HTP 失败，是因为 QLinearConv / GRU / 动态形状；这里三样都去掉了。
 *  - 段二（CPU）：与天玑共用 [MtkRmvpe.writeTail] 写的尾段（GRU + fc + Sigmoid）。
 * 沙箱原型 work/q9conv/rmvpe2onnx.py（ORT CPU 跑段一 + 尾段对 rmvpe_q8 全模型：salience 余弦 0.995–0.9998，
 * 有声判定 5 段共 3 帧不同，f0 中位差 0.4–1.7 音分；与天玑 tflite 一致）。HTP 是否全收未在真机验证。
 */
object QnnRmvpe {
    const val CHECK_COS = 0.97

    // ------------------------------------------------------------ 写段一 onnx（权重外置）

    internal class Pb {
        val o = ByteArrayOutputStream()
        fun v(x: Long) { var y = x; while (true) { if (y and 0x7f.inv().toLong() == 0L) { o.write(y.toInt()); return }; o.write(((y and 0x7f) or 0x80).toInt()); y = y ushr 7 } }
        fun tag(num: Int, w: Int) = v(((num shl 3) or w).toLong())
        fun int(num: Int, x: Long) { tag(num, 0); v(x) }
        fun bytes(num: Int, b: ByteArray) { tag(num, 2); v(b.size.toLong()); o.write(b) }
        fun str(num: Int, s: String) = bytes(num, s.toByteArray(Charsets.UTF_8))
        fun msg(num: Int, f: Pb.() -> Unit) = bytes(num, Pb().apply(f).o.toByteArray())
        fun f32(num: Int, x: Float) { tag(num, 5); val b = java.lang.Float.floatToIntBits(x); for (i in 0 until 4) o.write((b ushr (8 * i)) and 0xff) }
    }

    internal class W(val data: File) : java.io.Closeable {
        val nodes = Pb(); val inits = Pb()
        private val os = BufferedOutputStream(FileOutputStream(data), 1 shl 20)
        private var off = 0L; private var k = 0
        private val buf = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
        fun nm(p: String) = "${p}_${++k}"
        /** 写一个 fp32 初始值到 .data（逐个 float 生成，不把整块权重放进 Java 堆） */
        fun init(p: String, dims: IntArray, count: Int, gen: (Int) -> Float): String {
            val name = nm(p); val start = off
            for (i in 0 until count) {
                if (!buf.hasRemaining()) { os.write(buf.array(), 0, buf.position()); buf.clear() }
                buf.putFloat(gen(i))
            }
            os.write(buf.array(), 0, buf.position()); buf.clear()
            off += count * 4L
            inits.msg(5) {
                dims.forEach { int(1, it.toLong()) }; int(2, 1); str(8, name)
                msg(13) { str(1, "location"); str(2, data.name) }
                msg(13) { str(1, "offset"); str(2, start.toString()) }
                msg(13) { str(1, "length"); str(2, (count * 4L).toString()) }
                int(14, 1)
            }
            return name
        }
        fun node(op: String, ins: List<String>, out: String, attrs: Pb.() -> Unit = {}) = nodes.msg(1) {
            ins.forEach { str(1, it) }; str(2, out); str(3, out); str(4, op); attrs()
        }
        fun nodeDom(op: String, dom: String, ins: List<String>, out: String, attrs: Pb.() -> Unit = {}) = nodes.msg(1) {
            ins.forEach { str(1, it) }; str(2, out); str(3, out); str(4, op); attrs(); str(7, dom)
        }
        /** 小常量（形状等）直接嵌在模型里：int64 */
        fun i64(p: String, xs: LongArray): String {
            val name = nm(p); val bb = ByteBuffer.allocate(8 * xs.size).order(ByteOrder.LITTLE_ENDIAN); xs.forEach { bb.putLong(it) }
            inits.msg(5) { int(1, xs.size.toLong()); int(2, 7); str(8, name); bytes(9, bb.array()) }
            return name
        }
        /** 小常量：fp32 标量 */
        fun f1(p: String, x: Float): String {
            val name = nm(p); val bb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(x)
            inits.msg(5) { int(2, 1); str(8, name); bytes(9, bb.array()) }
            return name
        }
        override fun close() = os.close()
    }
    internal fun Pb.ints(name: String, xs: IntArray) = msg(5) { str(1, name); xs.forEach { int(8, it.toLong()) }; int(20, 7) }
    internal fun Pb.i1(name: String, x: Long) = msg(5) { str(1, name); int(3, x); int(20, 2) }
    internal fun Pb.fl(name: String, x: Float) = msg(5) { str(1, name); f32(2, x); int(20, 1) }
    internal fun Pb.vinfo(num: Int, name: String, dims: IntArray) = msg(num) {
        str(1, name); msg(2) { msg(1) { int(1, 1); msg(2) { dims.forEach { d -> msg(1) { int(1, d.toLong()) } } } } }
    }

    private fun bn(o: MtkHubert.Onnx, n: MtkHubert.Node): Pair<FloatArray, FloatArray> {
        val gm = o.f32(n.inputs[1]); val bt = o.f32(n.inputs[2]); val mu = o.f32(n.inputs[3]); val v = o.f32(n.inputs[4])
        val a = FloatArray(gm.size) { (gm[it] / kotlin.math.sqrt(v[it] + 1e-5f)) }
        return a to FloatArray(gm.size) { bt[it] - mu[it] * a[it] }
    }

    /** 写段一到 out（小 onnx）+ data（权重）；返回节点数 */
    fun writeHead(src: File, t: Int, out: File, data: File): Int {
        val o = MtkHubert.Onnx(src)
        val cons = HashMap<String, MutableList<MtkHubert.Node>>()
        for (n in o.order) for (i in n.inputs) cons.getOrPut(i) { ArrayList() } += n
        val fused = HashSet<MtkHubert.Node>()
        val m = HashMap<String, String>()
        fun tin(name: String) = m[name] ?: error("RMVPE 图：找不到张量 $name")
        var nNodes = 0
        var out0 = ""
        W(data).use { w ->
            fun node(op: String, ins: List<String>, p: String, attrs: Pb.() -> Unit = {}): String { val y = w.nm(p); w.node(op, ins, y, attrs); nNodes++; return y }
            loop@ for (n in o.order) {
                if (n in fused) continue
                when (n.op) {
                    "Constant" -> {}
                    "Transpose", "Unsqueeze" -> {
                        require(n.name == "/Transpose" || n.name == "/Unsqueeze") { "RMVPE 图：没想到的 ${n.op} ${n.name}" }
                        m[n.outputs[0]] = "mel"
                    }
                    "QuantizeLinear", "DequantizeLinear", "Pad" -> m[n.outputs[0]] = tin(n.inputs[0])
                    "BatchNormalization" -> {
                        val (a, c) = bn(o, n); val ch = a.size
                        val y1 = node("Mul", listOf(tin(n.inputs[0]), w.init("bna", intArrayOf(1, ch, 1, 1), ch) { a[it] }), "bnm")
                        m[n.outputs[0]] = node("Add", listOf(y1, w.init("bnb", intArrayOf(1, ch, 1, 1), ch) { c[it] }), "bnb")
                    }
                    "QLinearConv" -> {
                        val xs = o.f32(n.inputs[1])[0]
                        val wI = o.init(n.inputs[3]); val wd = wI.dims; require(wI.type == 3) { "RMVPE 卷积权重不是 int8" }
                        val wi = wI.ints; val wOff = wI.off
                        val wq: (Int) -> Int = if (wi != null) { i -> wi[i].toByte().toInt() } else { i -> o.b.get(wOff + i).toInt() }
                        val co = wd[0]; val ci = wd[1]; val k = wd[2]
                        require(wd.size == 4 && wd[3] == k && (k == 3 || k == 1)) { "RMVPE 卷积 ${n.name} 形状 ${wd.toList()}" }
                        val wsA = o.f32(n.inputs[4]); val ws = FloatArray(co) { wsA[if (wsA.size == 1) 0 else it] }
                        val wzA = o.zp(n.inputs[5]); val wz = FloatArray(co) { wzA[if (wzA.size == 1) 0 else it] }
                        val bias = if (n.inputs.size > 8 && n.inputs[8].isNotEmpty()) o.i32(n.inputs[8]).let { q -> FloatArray(co) { (q[it].toDouble() * xs * ws[it]).toFloat() } } else FloatArray(co)
                        val per = ci * k * k
                        // ONNX Conv 权重 [co][ci][k][k] 与源 QLinearConv 同布局
                        val wn = w.init("w", intArrayOf(co, ci, k, k), co * per) { i -> val oo = i / per; (wq(i) - wz[oo]) * ws[oo] }
                        val bn0 = w.init("b", intArrayOf(co), co) { bias[it] }
                        val p = if (k == 3) 1 else 0
                        var y = node("Conv", listOf(tin(n.inputs[0]), wn, bn0), "cv") { ints("kernel_shape", intArrayOf(k, k)); ints("pads", intArrayOf(p, p, p, p)) }
                        val dq = cons[n.outputs[0]].orEmpty()
                        val rl = if (dq.size == 1 && dq[0].op == "DequantizeLinear") cons[dq[0].outputs[0]].orEmpty().singleOrNull()?.takeIf { it.op == "Relu" } else null
                        if (rl != null) { y = node("Relu", listOf(y), "relu"); m[rl.outputs[0]] = y; fused += rl }
                        m[n.outputs[0]] = y
                        if (n.name == "/cnn/Conv_quant") { out0 = y; break@loop }
                    }
                    "Relu" -> m[n.outputs[0]] = node("Relu", listOf(tin(n.inputs[0])), "relu")
                    "Add" -> m[n.outputs[0]] = node("Add", listOf(tin(n.inputs[0]), tin(n.inputs[1])), "add")
                    "AveragePool" -> m[n.outputs[0]] = node("AveragePool", listOf(tin(n.inputs[0])), "avg") {
                        ints("kernel_shape", intArrayOf(2, 2)); ints("strides", intArrayOf(2, 2))
                    }
                    "ConvTranspose" -> {
                        val wn = n.inputs[1]; val wI = o.init(wn); val wd = wI.dims; val ci = wd[0]; val co = wd[1]
                        require(wd.toList() == listOf(ci, co, 3, 3)) { "RMVPE 反卷积 ${n.name} 形状 ${wd.toList()}" }
                        require(wI.type == 1) { "RMVPE 反卷积权重不是 float" }
                        val bnN = cons[n.outputs[0]].orEmpty().singleOrNull()?.takeIf { it.op == "BatchNormalization" } ?: error("RMVPE：${n.name} 后面不是 BN")
                        val rl = cons[bnN.outputs[0]].orEmpty().singleOrNull()?.takeIf { it.op == "Relu" } ?: error("RMVPE：${bnN.name} 后面不是 Relu")
                        val (a, c) = bn(o, bnN); val wOff = wI.off
                        // ONNX ConvTranspose 权重 [ci][co][3][3]（同源），按输出通道乘 BN 系数
                        val tw = w.init("tw", intArrayOf(ci, co, 3, 3), ci * co * 9) { i -> o.b.getFloat(wOff + 4 * i) * a[(i / 9) % co] }
                        val tb = w.init("tb", intArrayOf(co), co) { c[it] }
                        val y = node("ConvTranspose", listOf(tin(n.inputs[0]), tw, tb), "tc") {
                            ints("kernel_shape", intArrayOf(3, 3)); ints("strides", intArrayOf(2, 2))
                            ints("pads", intArrayOf(1, 1, 1, 1)); ints("output_padding", intArrayOf(1, 1))
                        }
                        m[rl.outputs[0]] = node("Relu", listOf(y), "relu"); fused += bnN; fused += rl
                    }
                    "Concat" -> m[n.outputs[0]] = node("Concat", n.inputs.map { tin(it) }, "cat") { i1("axis", 1) }
                    else -> error("RMVPE 图：不认识的算子 ${n.op}（${n.name}）")
                }
            }
            require(out0.isNotEmpty()) { "RMVPE 图：没找到 /cnn/Conv_quant" }
            w.node("Transpose", listOf(out0), "out") { ints("perm", intArrayOf(0, 2, 3, 1)) }; nNodes++
            val model = Pb().apply {
                int(1, 8)   // ir_version
                str(2, "micmask")
                msg(7) {
                    this.o.write(w.nodes.o.toByteArray())
                    str(2, "micmask_rmvpe_qnn")
                    this.o.write(w.inits.o.toByteArray())
                    vinfo(11, "mel", intArrayOf(1, 1, t, 128))
                    vinfo(12, "out", intArrayOf(1, t, 128, 3))
                }
                msg(8) { str(1, ""); int(2, 17) }   // opset 17
            }
            out.writeBytes(model.o.toByteArray())
        }
        return nNodes
    }

    // ------------------------------------------------------------ 运行

    class Rm internal constructor(private val ort: OrtEnvironment, private val head: OrtSession, val tail: OrtSession,
                                  override val t: Int, override var desc: String, private val closeTail: (OrtSession) -> Unit) : NpuRmvpe {
        private val tr = FloatArray(t * 128)
        @Synchronized override fun run(flat: FloatArray): FloatArray {
            require(flat.size == 128 * t) { "RMVPE NPU 输入 ${flat.size} ≠ ${128 * t}" }
            for (mm in 0 until 128) { val o = mm * t; for (f in 0 until t) tr[f * 128 + mm] = flat[o + f] }
            val h = OnnxTensor.createTensor(ort, FloatBuffer.wrap(tr), longArrayOf(1, 1, t.toLong(), 128)).use { x ->
                head.run(mapOf(head.inputNames.first() to x)).use { res -> (res.get(0) as OnnxTensor).floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } } }
            }
            OnnxTensor.createTensor(ort, FloatBuffer.wrap(h), longArrayOf(1, t.toLong(), 128, 3)).use { x ->
                tail.run(mapOf("x" to x)).use { res -> return (res.get(0) as OnnxTensor).floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } } }
            }
        }
        override fun close() { runCatching { head.close() }; runCatching { closeTail(tail) } }
    }

    private fun cosine(a: FloatArray, b: FloatArray, frames: Int): Double {
        var sum = 0.0
        for (i in 0 until frames) {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (j in 0 until 360) { val x = a[i * 360 + j].toDouble(); val y = b[i * 360 + j].toDouble(); ab += x * y; aa += x * x; bb += y * y }
            sum += ab / kotlin.math.sqrt(aa * bb + 1e-30)
        }
        return sum / maxOf(frames, 1)
    }

    private fun opts(dir: File, gen: File?, threads: Int = 2): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(threads); setInterOpNumThreads(1)
        addQnn(mapOf(
            "backend_path" to File(dir, "libQnnHtp.so").absolutePath,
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

    /**
     * 打开骁龙 NPU 版 RMVPE。参数同 [MtkRmvpe.open]；dir = QNN 运行库目录。
     * 文件：<stem>.qnnrmv<T>_<arch>_<QNN 版本>.ctx.onnx / .tail.onnx / .json（中间 .head.onnx(.data) 生成后删除；
     * 若有节点留在 CPU，.data 要保留给它们读，文件名同前缀）
     */
    fun open(env: OrtEnvironment, dir: File, src: File, t: Int, mels: List<FloatArray>, frames: Int, ref: (FloatArray) -> FloatArray,
             mkTail: (File) -> OrtSession, closeTail: (OrtSession) -> Unit, tag: String = ""): Rm? {
        val arch = QnnPack.deviceArch() ?: return null
        val base = File(src.parentFile, src.name.removeSuffix(".onnx") + ".qnnrmv${t}_${arch}_${QnnPack.VERSION}")
        val meta = File(base.path + ".json")
        if (!MtkVocoder.crashEnter(base, meta, "骁龙 NPU 音高$tag")) return null
        try { return openBody(env, dir, src, t, base, meta, mels, frames, ref, mkTail, closeTail, tag) } finally { MtkVocoder.crashExit(base) }
    }

    private fun openBody(env: OrtEnvironment, dir: File, src: File, t: Int, base: File, meta: File, mels: List<FloatArray>, frames: Int,
                         ref: (FloatArray) -> FloatArray, mkTail: (File) -> OrtSession, closeTail: (OrtSession) -> Unit, tag: String): Rm? {
        val mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        if (mj?.optBoolean("ok", true) == false) { L.w("骁龙 NPU 音高$tag：之前判定不可用（${mj.optString("why")}）；删除 ${meta.name} 可重试"); return null }
        val soc = QnnPack.deviceSoc() ?: "?"
        val ctx = File(base.path + ".ctx.onnx"); val tailF = File(base.path + ".tail.onnx")
        val headF = File(base.path + ".head.onnx"); val dataF = File(base.path + ".head.onnx.data")
        fun bad(why: String, e: Throwable? = null): Rm? {
            if (e != null) L.e("骁龙 NPU 音高$tag：$why", e) else L.w("骁龙 NPU 音高$tag：$why")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", false).put("why", why + (e?.message?.take(160)?.let { "：$it" } ?: "")).put("soc", soc).toString()) }
            return null
        }
        if (!tailF.isFile || tailF.length() == 0L) {
            try { MtkVocoder.atomicWrite(tailF) { MtkRmvpe.writeTail(src, t, it) } } catch (e: Throwable) { return bad("写尾段失败", e) }
        }
        var genMs = 0L
        if (!ctx.isFile || ctx.length() == 0L) {
            val t0 = System.nanoTime()
            val nNodes = try { writeHead(src, t, headF, dataF) } catch (e: Throwable) { headF.delete(); dataF.delete(); return bad("写图失败", e) }
            L.i("骁龙 NPU 音高$tag：已写出 ${headF.name}（$nNodes 个节点，权重 ${dataF.length() shr 20} MB，${(System.nanoTime() - t0) / 1_000_000}ms）")
            val tmp = File(ctx.path + ".tmp"); tmp.delete()
            try { QnnShim.locked(null, "骁龙 NPU 音高编译") { env.createSession(headF.absolutePath, opts(dir, tmp)).close() } } catch (e: Throwable) {
                tmp.delete(); headF.delete(); dataF.delete(); return bad("生成 QNN 上下文失败（$soc）", e)
            }
            if (!tmp.isFile || tmp.length() == 0L || !tmp.renameTo(ctx)) { tmp.delete(); headF.delete(); dataF.delete(); return bad("没生成 QNN 上下文文件") }
            genMs = (System.nanoTime() - t0) / 1_000_000
            val sum = QnnHubert.ctxSummaryOf(ctx)
            L.i("骁龙 NPU 音高$tag：已生成 QNN 上下文 ${ctx.name}（${ctx.length() shr 20} MB，${genMs}ms）；$sum")
            headF.delete()
            // 全上 NPU 时中间权重不再需要；有节点留在 CPU 时它们还要读 .data
            if (Regex("CPU 节点 0 个").containsMatchIn(sum)) dataF.delete()
        }
        val tail = try { mkTail(tailF) } catch (e: Throwable) { tailF.delete(); return bad("尾段（GRU）建会话失败", e) }
        val t1 = System.nanoTime()
        val head = try { QnnShim.locked(null, "骁龙 NPU 音高加载") { env.createSession(ctx.absolutePath, opts(dir, null)) } } catch (e: Throwable) {
            closeTail(tail); L.e("骁龙 NPU 音高$tag：从缓存加载失败，删缓存下次重建", e); ctx.delete(); dataF.delete(); return null
        }
        val loadMs = (System.nanoTime() - t1) / 1_000_000
        val rm = Rm(env, head, tail, t, "", closeTail)
        val runMs = try {
            val x = mels.first(); rm.run(x)
            List(3) { val a = System.nanoTime(); rm.run(x); (System.nanoTime() - a) / 1e6 }.sorted()[1]
        } catch (e: Throwable) { rm.close(); return bad("试跑失败（$soc）${QnnHubert.qnnErrName(e.message).let { if (it.isEmpty()) "" else " $it" }}", e) }
        rm.desc = "骁龙 NPU（QNN ${QnnPack.VERSION} HTP）fp16 · $soc · T=$t · " + (if (genMs > 0) "首次生成 ${genMs}ms" else "从缓存加载 ${loadMs}ms") +
            " · 单次（含 CPU 尾段）%.1fms".format(runMs)
        L.i("骁龙 NPU 音高$tag：${rm.desc}")
        if (mj == null) {
            val each = ArrayList<String>()
            val cos = try { mels.map { x -> cosine(ref(x), rm.run(x), frames).also { each += "%.4f".format(it) } }.average() }
                catch (e: Throwable) { rm.close(); return bad("校验出错", e) }
            val ok = cos >= CHECK_COS
            val why = "与 CPU 版 salience 平均余弦 ${"%.4f".format(cos)}（${mels.size} 组 ${each.joinToString("/")}，阈值 $CHECK_COS）"
            L.i("骁龙 NPU 音高校验$tag：$why → ${if (ok) "通过" else "不通过"}")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("cos", cos).put("soc", soc).put("runMs", runMs).toString()) }
            if (!ok) { rm.close(); ctx.delete(); dataF.delete(); return null }
        }
        return rm
    }
}
