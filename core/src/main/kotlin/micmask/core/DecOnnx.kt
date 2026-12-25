package micmask.core

import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MMVOC16（[VocoderSplit] 拆出的 NSF-HiFiGAN dec 权重）解析，以及写成固定形状的 fp32 ONNX（手写 protobuf，流式）。
 * 原来在 App 的 QnnVocoder 里（实时 RVC 的骁龙 NPU 声码器），阶段 B6 移到 core：文件变声 SVC 的 NPU 合成器也用它，
 * 沙箱单测可以直接用 ORT CPU 跑写出来的图做对照。
 *
 * 改写（做法移植自 nasuiyile/mobile-rvc，MIT）：
 *  - 谐波源上的 noise_convs（单输入通道、kernel=2s、stride=s）→ 在 CPU 上把 har 按 s 做多相分解，
 *    图里变成 s 个输入通道上的 3 抽头普通卷积，W'[c,p,j] = W[c,(j-1)s+p+s/2]（越界为 0）；
 *  - 48k 重采样尾巴不进图，在 CPU 上做多相 FIR（[tail48]）。SVC 没有尾巴（up = dn = 1）。
 */
object DecOnnx {

    class Conv(val w: FloatArray, val dims: LongArray, val b: FloatArray?, val k: Int, val pad: Int, val stride: Int = 1, val dil: Int = 1)
    class Stage(val rate: Int, val up: Conv, val noise: Conv, val noiseS: Int, val res: List<List<Conv>>)
    class Spec(
        val cin: Int, val c0: Int, val nk: Int, val rb1: Boolean, val upp: Int,
        val pre: Conv, val stages: List<Stage>, val post: Conv,
        val up: Int, val dn: Int, val off: Int, val perFrame: Int, val h: FloatArray,
    )

    private val NO_W = FloatArray(0)

    /**
     * 解析 MMVOC16。[weights]=false 时只读结构（形状、步长、48k 尾巴），卷积权重留空：
     * 已有 QNN / 天玑缓存时运行只用这些，不再把整份 fp32 权重放进 Java 堆
     * （注入进程堆上限 512 MB，热切换时新旧音色并存会 OOM，12-13 iQOO Neo9 Pro 实测）。
     * 文件用 mmap 读，不再 readBytes 整份进堆。
     */
    fun parse(blob: File, weights: Boolean = true): Spec {
        val b = VocoderSplit.map(blob).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { b.get(it) }
        require(String(magic, Charsets.ISO_8859_1) == "MMVOC16\u0000") { "不是 MMVOC16" }
        require(b.int == VocoderSplit.FORMAT) { "MMVOC16 版本不符" }
        fun i() = b.int
        fun f16(n: Int): FloatArray {
            if (!weights) { b.position(b.position() + 2 * n); return NO_W }
            return FloatArray(n) { VocoderSplit.halfToFloat(b.short.toInt() and 0xffff) }
        }
        fun f32(n: Int) = FloatArray(n) { b.float }
        val cin = i(); val c0 = i(); val ns = i(); val nk = i(); val rb1 = i() == 1; val upp = i()
        val pk = i(); val ppad = i()
        val pre = Conv(f16(c0 * cin * pk), longArrayOf(c0.toLong(), cin.toLong(), pk.toLong()), f32(c0), pk, ppad)
        val stages = ArrayList<Stage>()
        var cumul = 1
        for (s in 0 until ns) {
            val rate = i(); val k = i(); val pad = i(); val ci = i(); val co = i()
            val up = Conv(f16(ci * co * k), longArrayOf(ci.toLong(), co.toLong(), k.toLong()), f32(co), k, pad, rate)
            val kn = i(); val st = i(); val np = i()
            val noise = Conv(f16(co * kn), longArrayOf(co.toLong(), 1, kn.toLong()), f32(co), kn, np, st)
            val res = ArrayList<List<Conv>>()
            for (j in 0 until nk) {
                val nc = i()
                res += (0 until nc).map {
                    val kk = i(); val dil = i(); val pp = i()
                    Conv(f16(co * co * kk), longArrayOf(co.toLong(), co.toLong(), kk.toLong()), f32(co), kk, pp, 1, dil)
                }
            }
            cumul *= rate
            stages += Stage(rate, up, noise, st, res)
        }
        val ch = stages.last().up.dims[1].toInt()
        val qk = i(); val qp = i(); val hasB = i() == 1
        val post = Conv(f16(ch * qk), longArrayOf(1, ch.toLong(), qk.toLong()), null, qk, qp).let { c -> if (hasB) Conv(c.w, c.dims, f32(1), c.k, c.pad) else c }
        val up = i(); val dn = i(); val taps = i(); val off = i(); val per = i(); val h = f32(taps)
        return Spec(cin, c0, nk, rb1, upp, pre, stages, post, up, dn, off, per, h)
    }

    // ------------------------------------------------------------ ONNX 写出（手写 protobuf，流式）

    private sealed class P {
        abstract fun size(): Long
        abstract fun write(o: DataOutputStream)
    }
    private class Varint(val num: Int, val v: Long) : P() {
        override fun size() = vlen(tag(num, 0)) + vlen(v)
        override fun write(o: DataOutputStream) { wv(o, tag(num, 0)); wv(o, v) }
    }
    private class Fixed32(val num: Int, val v: Float) : P() {
        override fun size() = vlen(tag(num, 5)) + 4L
        override fun write(o: DataOutputStream) { wv(o, tag(num, 5)); o.writeInt(Integer.reverseBytes(java.lang.Float.floatToRawIntBits(v))) }
    }
    private class Bytes(val num: Int, val b: ByteArray) : P() {
        override fun size() = vlen(tag(num, 2)) + vlen(b.size.toLong()) + b.size
        override fun write(o: DataOutputStream) { wv(o, tag(num, 2)); wv(o, b.size.toLong()); o.write(b) }
    }
    private class Floats(val num: Int, val f: FloatArray) : P() {
        override fun size() = vlen(tag(num, 2)) + vlen(f.size * 4L) + f.size * 4L
        override fun write(o: DataOutputStream) {
            wv(o, tag(num, 2)); wv(o, f.size * 4L)
            val bb = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            for (x in f) { if (!bb.hasRemaining()) { o.write(bb.array(), 0, bb.position()); bb.clear() }; bb.putFloat(x) }
            o.write(bb.array(), 0, bb.position())
        }
    }
    private class Msg(val num: Int, val parts: List<P>) : P() {
        private var cached = -1L
        fun body(): Long { if (cached < 0) cached = parts.sumOf { it.size() }; return cached }
        override fun size() = vlen(tag(num, 2)) + vlen(body()) + body()
        override fun write(o: DataOutputStream) { wv(o, tag(num, 2)); wv(o, body()); parts.forEach { it.write(o) } }
    }
    private fun tag(num: Int, w: Int) = ((num shl 3) or w).toLong()
    private fun vlen(v: Long): Long { var x = v; var n = 1L; while (x and 0x7fL.inv() != 0L) { x = x ushr 7; n++ }; return n }
    private fun wv(o: DataOutputStream, v: Long) { var x = v; while (x and 0x7fL.inv() != 0L) { o.write(((x and 0x7f) or 0x80).toInt()); x = x ushr 7 }; o.write(x.toInt()) }
    private fun s(num: Int, v: String) = Bytes(num, v.toByteArray(Charsets.UTF_8))

    private class G {
        val nodes = ArrayList<P>(); val inits = ArrayList<P>(); val ins = ArrayList<P>(); val outs = ArrayList<P>()
        var n = 0
        fun t(p: String) = "${p}_${n++}"
        fun init(name: String, dims: LongArray, f: FloatArray): String {
            inits += Msg(5, dims.map { Varint(1, it) } + listOf(Varint(2, 1), s(8, name), Floats(9, f))); return name
        }
        fun vi(num: Int, name: String, dims: LongArray) = Msg(num, listOf(s(1, name), Msg(2, listOf(Msg(1, listOf(Varint(1, 1), Msg(2, dims.map { Msg(1, listOf(Varint(1, it)))})))))))
        fun attrI(name: String, v: Long) = Msg(5, listOf(s(1, name), Varint(3, v), Varint(20, 2)))
        fun attrF(name: String, v: Float) = Msg(5, listOf(s(1, name), Fixed32(2, v), Varint(20, 1)))
        fun attrIs(name: String, v: List<Long>) = Msg(5, listOf(s(1, name)) + v.map { Varint(8, it) } + listOf(Varint(20, 7)))
        fun node(op: String, inputs: List<String>, attrs: List<P> = emptyList()): String {
            val out = t(op.lowercase())
            nodes += Msg(1, inputs.map { s(1, it) } + listOf(s(2, out), s(3, out), s(4, op)) + attrs); return out
        }
        fun conv(x: String, c: Conv, pfx: String, transpose: Boolean = false): String {
            val w = init("${pfx}_w", c.dims, c.w)
            val ins = mutableListOf(x, w); c.b?.let { ins += init("${pfx}_b", longArrayOf(it.size.toLong()), it) }
            val a = mutableListOf(attrIs("kernel_shape", listOf(c.k.toLong())), attrIs("pads", listOf(c.pad.toLong(), c.pad.toLong())), attrIs("strides", listOf(c.stride.toLong())))
            if (!transpose) a += attrIs("dilations", listOf(c.dil.toLong()))
            return node(if (transpose) "ConvTranspose" else "Conv", ins, a)
        }
        fun lrelu(x: String, a: Float) = node("LeakyRelu", listOf(x), listOf(attrF("alpha", a)))
    }

    /** 多相改写后的 noise_conv 权重 [co][s][3] */
    private fun noiseW(c: Conv, s: Int): FloatArray {
        val co = c.dims[0].toInt(); val k = c.k
        val w = FloatArray(co * s * 3)
        for (ch in 0 until co) for (p in 0 until s) for (j in 0 until 3) {
            val kk = (j - 1) * s + p + s / 2
            if (kk in 0 until k) w[(ch * s + p) * 3 + j] = c.w[ch * k + kk]
        }
        return w
    }

    /**
     * 写 dec 图：输入 z[1,cin,T]、(cond[1,c0,1]，[condFrames] 时 cond[1,c0,T])、h<i>[1,s_i,T·∏rate]；输出 y[1,1,T·upp]（tanh 之后，不含 48k 尾巴）。
     * [condFrames]：SVC 文件变声统一按帧给 cond（CharaMix 模型的说话人条件逐帧变化；普通模型在 CPU 上把 [1,c0,1] 铺开）。
     *
     * [lastMax]（阶段 B9，SVC 图 g3 起用）：conv_post 前那个 LeakyRelu(0.01) 写成 Max(x, 0.01·x)，数学上完全相同。
     * 原因（推断）：真机 HTP（vivo SM8650 V75，QNN 2.42）SVC 输出与同图 CPU 的差异，和「这一层的 alpha 被当成 0.1」的沙箱模拟
     * 在相关系数、增益比、均值偏移、RMS、最大值上都吻合（相关 0.949/0.953 对 0.949/0.954）；图里其余 LeakyRelu 都是 0.1。
     * 实时 RVC 的声码器不改（[lastMax] 默认 false），保持真机已验证的图。
     *
     * [taps]（阶段 B9，诊断用）：把各级中间结果也作为输出（名字见 [tapNames]），NPU 和 CPU 各跑一次逐级比对；
     * [lastMax] 时还多一个并行的 LeakyRelu(0.01) 输出 post.lrelu，直接看 HTP 上这个算子对不对。
     */
    fun writeGraph(sp: Spec, t: Int, hasCond: Boolean, out: File, condFrames: Boolean = false, lastMax: Boolean = false, taps: Boolean = false) {
        val g = G()
        val tapOuts = ArrayList<Pair<String, LongArray>>()
        fun tap(label: String, x: String, ch: Long, len: Int) {
            if (!taps) return
            val name = "tap_$label"
            g.nodes += Msg(1, listOf(s(1, x), s(2, name), s(3, name + "_id"), s(4, "Identity")))
            tapOuts += name to longArrayOf(1, ch, len.toLong())
        }
        g.ins += g.vi(11, "z", longArrayOf(1, sp.cin.toLong(), t.toLong()))
        var x = g.conv("z", sp.pre, "pre")
        if (hasCond) { g.ins += g.vi(11, "cond", longArrayOf(1, sp.c0.toLong(), if (condFrames) t.toLong() else 1)); x = g.node("Add", listOf(x, "cond")) }
        tap("pre", x, sp.c0.toLong(), t)
        var len = t
        val invNk = g.init("inv_nk", LongArray(0), floatArrayOf(1f / sp.nk))
        for ((i, st) in sp.stages.withIndex()) {
            len *= st.rate
            val co = st.up.dims[1]
            val u = g.conv(g.lrelu(x, 0.1f), st.up, "up$i", transpose = true)
            tap("s$i.up", u, co, len)
            val hn = "h$i"
            g.ins += g.vi(11, hn, longArrayOf(1, st.noiseS.toLong(), len.toLong()))
            val nc = Conv(noiseW(st.noise, st.noiseS), longArrayOf(co, st.noiseS.toLong(), 3), st.noise.b, 3, 1)
            val xn = g.node("Add", listOf(u, g.conv(hn, nc, "noise$i")))
            tap("s$i.src", xn, co, len)
            val a1 = g.lrelu(xn, 0.1f)
            var xs: String? = null
            for ((j, convs) in st.res.withIndex()) {
                var r = xn
                if (sp.rb1) {
                    var m = 0
                    while (m + 1 < convs.size) {
                        val a = if (m == 0) a1 else g.lrelu(r, 0.1f)
                        val c1 = g.conv(a, convs[m], "r${i}_${j}_$m")
                        val c2 = g.conv(g.lrelu(c1, 0.1f), convs[m + 1], "r${i}_${j}_${m + 1}")
                        r = g.node("Add", listOf(c2, r)); m += 2
                    }
                } else for ((m, c) in convs.withIndex()) {
                    val a = if (m == 0) a1 else g.lrelu(r, 0.1f)
                    r = g.node("Add", listOf(g.conv(a, c, "r${i}_${j}_$m"), r))
                }
                tap("s$i.rb$j", r, co, len)
                xs = if (xs == null) r else g.node("Add", listOf(xs, r))
            }
            x = if (sp.nk == 1) xs!! else g.node("Mul", listOf(xs!!, invNk))
            tap("s$i.out", x, co, len)
        }
        val ch = sp.stages.last().up.dims[1]
        val act = if (lastMax) {
            val a = g.init("post_alpha", LongArray(0), floatArrayOf(0.01f))
            g.node("Max", listOf(x, g.node("Mul", listOf(x, a))))
        } else g.lrelu(x, 0.01f)
        tap("post.act", act, ch, len)
        if (taps && lastMax) tap("post.lrelu", g.lrelu(x, 0.01f), ch, len)
        val pc = g.conv(act, sp.post, "post")
        tap("post.conv", pc, 1, len)
        val y = g.node("Tanh", listOf(pc))
        val yo = g.node("Identity", listOf(y))
        // 把最后一个节点的输出名改成 "y"：直接再加一个 Identity 命名 y
        g.nodes += Msg(1, listOf(s(1, yo), s(2, "y"), s(3, "y_out"), s(4, "Identity")))
        g.outs += g.vi(12, "y", longArrayOf(1, 1, (t * sp.upp).toLong()))
        for ((n, d) in tapOuts) g.outs += g.vi(12, n, d)
        val graph = Msg(7, g.nodes + listOf(s(2, "micmask_dec")) + g.inits + g.ins + g.outs)
        val model = listOf(Varint(1, 8), s(2, "micmask"), Msg(8, listOf(s(1, ""), Varint(2, 17))), graph)
        val tmp = File(out.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered(1 shl 20)).use { o -> model.forEach { it.write(o) } }
        out.delete(); require(tmp.renameTo(out)) { "写 ${out.name} 失败" }
    }

    /** [writeGraph] 在 taps=true 时多出的输出（按图里的顺序，不含 y）；名字是 "tap_" + 标签 */
    fun tapNames(sp: Spec, hasCond: Boolean, lastMax: Boolean): List<String> {
        val l = ArrayList<String>()
        l += "pre"
        for ((i, st) in sp.stages.withIndex()) {
            l += "s$i.up"; l += "s$i.src"
            for (j in st.res.indices) l += "s$i.rb$j"
            l += "s$i.out"
        }
        l += "post.act"; if (lastMax) l += "post.lrelu"; l += "post.conv"
        return l
    }

    /** 48k 尾巴（ConvTranspose(stride=up) + Slice(off::dn)），与原生声码器同一写法；天玑 NPU 声码器（MtkVocoder）共用 */
    fun tail48(sp: Spec, t: Int, o: FloatArray): FloatArray {
        val nout = t * sp.perFrame
        if (sp.up == sp.dn) return if (o.size == nout) o else o.copyOf(nout)
        val taps = sp.h.size; val h = sp.h; val up = sp.up.toLong(); val L = o.size
        val out = FloatArray(nout)
        for (j in 0 until nout) {
            val pos = sp.off + j.toLong() * sp.dn
            val mlo = if (pos - taps + 1 <= 0) 0L else (pos - taps + 1 + up - 1) / up
            val mhi = minOf(L - 1L, pos / up)
            var acc = 0f
            var m = mlo
            while (m <= mhi) { acc += o[m.toInt()] * h[(pos - m * up).toInt()]; m++ }
            out[j] = acc
        }
        return out
    }

    // ------------------------------------------------------------ 运行（ORT 会话：CPU 对照或 QNN HTP）

    /**
     * 跑 [writeGraph] 写出的 dec 图：har 在 CPU 上按各级步长做多相分解后送入。
     * 返回 tanh 之后的 y[T·upp]（不含 48k 尾巴；SVC 本来就没有尾巴）。
     */
    class Runner(
        private val env: ai.onnxruntime.OrtEnvironment, private val s: ai.onnxruntime.OrtSession, private val sp: Spec,
        val t: Int, private val hasCond: Boolean, private val condFrames: Boolean,
    ) : java.io.Closeable {
        private val lens = IntArray(sp.stages.size).also { var l = t; for ((i, st) in sp.stages.withIndex()) { l *= st.rate; it[i] = l } }
        private val poly = Array(sp.stages.size) { i -> FloatArray(sp.stages[i].noiseS * lens[i]) }
        val upp: Int get() = sp.upp
        val cin: Int get() = sp.cin
        val c0: Int get() = sp.c0

        /** z[cin·T]、har[T·upp]、cond[c0·T]（[condFrames]）或 [c0] */
        private fun feeds(z: FloatArray, har: FloatArray, cond: FloatArray?): LinkedHashMap<String, ai.onnxruntime.OnnxTensor> {
            val ins = LinkedHashMap<String, ai.onnxruntime.OnnxTensor>()
            try {
                ins["z"] = ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(z), longArrayOf(1, sp.cin.toLong(), t.toLong()))
                if (hasCond) {
                    val ct = if (condFrames) t else 1
                    ins["cond"] = ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(cond ?: FloatArray(sp.c0 * ct)), longArrayOf(1, sp.c0.toLong(), ct.toLong()))
                }
                for ((i, st) in sp.stages.withIndex()) {
                    val sN = st.noiseS; val lo = lens[i]; val p = poly[i]
                    for (m in 0 until lo) { val base = m * sN; for (ph in 0 until sN) p[ph * lo + m] = har[base + ph] }
                    ins["h$i"] = ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(p), longArrayOf(1, sN.toLong(), lo.toLong()))
                }
            } catch (e: Throwable) { ins.values.forEach { runCatching { it.close() } }; throw e }
            return ins
        }

        @Synchronized fun run(z: FloatArray, har: FloatArray, cond: FloatArray?): FloatArray {
            val ins = feeds(z, har, cond)
            try {
                s.run(ins).use { res ->
                    val o = res.get("y").orElse(res.get(0)) as ai.onnxruntime.OnnxTensor
                    val fb = o.floatBuffer
                    return FloatArray(fb.remaining()).also { fb.get(it) }
                }
            } finally { ins.values.forEach { runCatching { it.close() } } }
        }

        /** 阶段 B9 诊断：跑 taps=true 的图，返回全部输出（y 和各级中间结果，按输出名） */
        @Synchronized fun runAll(z: FloatArray, har: FloatArray, cond: FloatArray?): LinkedHashMap<String, FloatArray> {
            val ins = feeds(z, har, cond)
            try {
                s.run(ins).use { res ->
                    val m = LinkedHashMap<String, FloatArray>()
                    for ((n, v) in res) { val fb = (v as ai.onnxruntime.OnnxTensor).floatBuffer; m[n] = FloatArray(fb.remaining()).also { fb.get(it) } }
                    return m
                }
            } finally { ins.values.forEach { runCatching { it.close() } } }
        }

        override fun close() { runCatching { s.close() } }
    }
}
