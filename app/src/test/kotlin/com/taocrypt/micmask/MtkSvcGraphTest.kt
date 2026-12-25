package com.taocrypt.micmask

import micmask.core.DecOnnx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.tanh

/**
 * 阶段 B10-MTK：文件变声 SVC dec 的天玑 .tflite 写法（[MtkSvcGraph]）。
 *
 * 1. 小号合成 dec（5 级 8/8/2/2/2、upp=512、ResBlock1、cond 按帧、conv_post 有 bias）：把写出来的 .tflite 用这里的
 *    迷你 FlatBuffer 读取器读回来，按 TFLite 的算子语义（NWC、CONV_2D SAME、TRANSPOSE_CONV SAME、多相噪声卷积）逐算子跑，
 *    和按 so-vits 原始定义（NCW、noise_convs 原式 kernel=2s stride=s pad=s/2、ConvTranspose pad=p）直接算的参考比，
 *    核对图结构、NWC 转置、ConvTranspose 的 padding、多相改写、cond 按帧、bias；
 * 2. taps（分级诊断）图：y 不变、tap 齐全、post.act 与并行 post.lrelu 一致；
 * 3. 真模型导出（MICMASK_MTK_DUMP = B8/B9 的 /tmp/npudump120，MICMASK_MTK_OUT = 输出目录，CI 跳过）：
 *    写出 T=120 的 tflite 给沙箱的 Python（ai-edge-litert）对 ONNX CPU 参考算 SNR（work/mtk-svc/verify.py）。
 */
class MtkSvcGraphTest {

    // ------------------------------------------------------------ 小号 dec

    private fun spec(seed: Long, cin: Int = 4, c0: Int = 32): DecOnnx.Spec {
        val r = java.util.Random(seed)
        fun w(n: Int, sc: Double) = FloatArray(n) { (r.nextGaussian() * sc).toFloat() }
        val rates = intArrayOf(8, 8, 2, 2, 2); val ks = intArrayOf(16, 16, 4, 4, 4); val pads = intArrayOf(4, 4, 1, 1, 1)
        val upp = rates.reduce { a, b -> a * b }
        val pre = DecOnnx.Conv(w(c0 * cin * 7, 0.3), longArrayOf(c0.toLong(), cin.toLong(), 7), w(c0, 0.1), 7, 3)
        var ch = c0; var cum = 1
        val stages = ArrayList<DecOnnx.Stage>()
        val rk = intArrayOf(3, 7, 11); val dl = intArrayOf(1, 3, 5)
        for (i in rates.indices) {
            val co = ch / 2
            val up = DecOnnx.Conv(w(ch * co * ks[i], 0.25), longArrayOf(ch.toLong(), co.toLong(), ks[i].toLong()), w(co, 0.1), ks[i], pads[i], rates[i])
            cum *= rates[i]
            val s = upp / cum
            val kn = if (s == 1) 1 else 2 * s
            val noise = DecOnnx.Conv(w(co * kn, 0.3), longArrayOf(co.toLong(), 1, kn.toLong()), w(co, 0.1), kn, s / 2, s)
            val res = rk.indices.map { j ->
                dl.flatMap { d -> listOf(
                    DecOnnx.Conv(w(co * co * rk[j], 0.2), longArrayOf(co.toLong(), co.toLong(), rk[j].toLong()), w(co, 0.05), rk[j], (rk[j] - 1) * d / 2, 1, d),
                    DecOnnx.Conv(w(co * co * rk[j], 0.2), longArrayOf(co.toLong(), co.toLong(), rk[j].toLong()), w(co, 0.05), rk[j], (rk[j] - 1) / 2, 1, 1),
                ) }
            }
            stages += DecOnnx.Stage(rates[i], up, noise, s, res)
            ch = co
        }
        val post = DecOnnx.Conv(w(ch * 7, 0.3), longArrayOf(1, ch.toLong(), 7), floatArrayOf(-0.0104f), 7, 3)
        return DecOnnx.Spec(cin, c0, 3, true, upp, pre, stages, post, 1, 1, 0, upp, FloatArray(0))
    }

    // so-vits 原始定义（NCW）
    private class A(val c: Int, val l: Int, val d: FloatArray = FloatArray(c * l))
    private fun conv(x: A, c: DecOnnx.Conv): A {
        val co = c.dims[0].toInt(); val ci = c.dims[1].toInt(); val k = c.k
        val lo = (x.l + 2 * c.pad - c.dil * (k - 1) - 1) / c.stride + 1
        val y = A(co, lo)
        for (o in 0 until co) for (t in 0 until lo) {
            var s = c.b?.get(o)?.toDouble() ?: 0.0
            for (i in 0 until ci) for (kk in 0 until k) {
                val p = t * c.stride - c.pad + kk * c.dil
                if (p in 0 until x.l) s += c.w[(o * ci + i) * k + kk].toDouble() * x.d[i * x.l + p]
            }
            y.d[o * lo + t] = s.toFloat()
        }
        return y
    }
    private fun convT(x: A, c: DecOnnx.Conv): A {
        val ci = c.dims[0].toInt(); val co = c.dims[1].toInt(); val k = c.k; val s = c.stride
        val lo = (x.l - 1) * s - 2 * c.pad + k
        val acc = DoubleArray(co * lo)
        for (i in 0 until ci) for (t in 0 until x.l) for (o in 0 until co) for (kk in 0 until k) {
            val p = t * s + kk - c.pad
            if (p in 0 until lo) acc[o * lo + p] += x.d[i * x.l + t].toDouble() * c.w[(i * co + o) * k + kk]
        }
        val y = A(co, lo)
        for (o in 0 until co) for (p in 0 until lo) y.d[o * lo + p] = (acc[o * lo + p] + (c.b?.get(o) ?: 0f)).toFloat()
        return y
    }
    private fun lrelu(x: A, a: Float) = A(x.c, x.l, FloatArray(x.d.size) { val v = x.d[it]; if (v >= 0) v else a * v })
    private fun add(a: A, b: A) = A(a.c, a.l, FloatArray(a.d.size) { a.d[it] + b.d[it] })

    private fun reference(sp: DecOnnx.Spec, t: Int, z: FloatArray, har: FloatArray, cond: FloatArray, taps: MutableMap<String, FloatArray>? = null): FloatArray {
        var x = add(conv(A(sp.cin, t, z), sp.pre), A(sp.c0, t, cond))
        taps?.put("pre", x.d)
        val h = A(1, har.size, har)
        for ((i, st) in sp.stages.withIndex()) {
            x = convT(lrelu(x, 0.1f), st.up)
            taps?.put("s$i.up", x.d)
            val n = conv(h, st.noise)
            assertEquals("noise$i 长度", x.l, n.l)
            x = add(x, n)
            taps?.put("s$i.src", x.d)
            var xs: A? = null
            for ((j, convs) in st.res.withIndex()) {
                var r = x
                var m = 0
                while (m + 1 < convs.size) { r = add(conv(lrelu(conv(lrelu(r, 0.1f), convs[m]), 0.1f), convs[m + 1]), r); m += 2 }
                taps?.put("s$i.rb$j", r.d)
                xs = if (xs == null) r else add(xs, r)
            }
            x = A(xs!!.c, xs.l, FloatArray(xs.d.size) { xs.d[it] / sp.nk })
            taps?.put("s$i.out", x.d)
        }
        val pc = conv(lrelu(x, 0.01f), sp.post)
        taps?.put("post.conv", pc.d)
        return FloatArray(pc.d.size) { tanh(pc.d[it].toDouble()).toFloat() }
    }

    // ------------------------------------------------------------ 迷你 tflite 读取器 + 解释器（TFLite 语义，NWC）

    private class Fb(val b: ByteBuffer) {
        fun u32(p: Int) = b.getInt(p)
        fun ind(p: Int) = p + b.getInt(p)
        /** 表 tp 的第 f 个字段的绝对位置；没有为 -1 */
        fun field(tp: Int, f: Int): Int {
            val vt = tp - b.getInt(tp); val vl = b.getShort(vt).toInt()
            if (4 + 2 * f >= vl) return -1
            val o = b.getShort(vt + 4 + 2 * f).toInt()
            return if (o == 0) -1 else tp + o
        }
        fun tab(tp: Int, f: Int) = field(tp, f).let { if (it < 0) -1 else ind(it) }
        fun vec(tp: Int, f: Int): Pair<Int, Int> = field(tp, f).let { if (it < 0) 0 to 0 else { val v = ind(it); v + 4 to b.getInt(v) } }
        fun ints(tp: Int, f: Int): IntArray { val (p, n) = vec(tp, f); return IntArray(n) { b.getInt(p + 4 * it) } }
        fun int(tp: Int, f: Int, d: Int) = field(tp, f).let { if (it < 0) d else b.getInt(it) }
        fun byte(tp: Int, f: Int, d: Int) = field(tp, f).let { if (it < 0) d else b.get(it).toInt() }
        fun float(tp: Int, f: Int, d: Float) = field(tp, f).let { if (it < 0) d else b.getFloat(it) }
        fun str(tp: Int, f: Int): String { val p = ind(field(tp, f)); val n = b.getInt(p); return String(ByteArray(n) { b.get(p + 4 + it) }, Charsets.UTF_8) }
        fun tabs(tp: Int, f: Int): List<Int> { val (p, n) = vec(tp, f); return List(n) { ind(p + 4 * it) } }
    }

    class Model(val names: List<String>, val shapes: List<IntArray>, val ins: IntArray, val outs: IntArray, val run: (Map<String, FloatArray>) -> Map<String, FloatArray>, val opCodes: List<Int>)

    private fun load(f: File): Model {
        val fb = Fb(ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN))
        val root = fb.ind(0)
        assertEquals("TFL3", String(ByteArray(4) { fb.b.get(4 + it) }))
        val codes = fb.tabs(root, 1).map { c -> maxOf(fb.byte(c, 0, 0), fb.int(c, 3, 0)) }
        val bufs = fb.tabs(root, 4)
        val sg = fb.tabs(root, 2).single()
        val tens = fb.tabs(sg, 0)
        val names = tens.map { fb.str(it, 3) }; val shapes = tens.map { fb.ints(it, 0) }
        val data = tens.map { t -> val bi = fb.int(t, 2, 0); val (p, n) = fb.vec(bufs[bi], 0); if (n == 0) null else (p to n) }
        val ins = fb.ints(sg, 1); val outs = fb.ints(sg, 2)
        val ops = fb.tabs(sg, 3)
        fun const(i: Int): FloatArray? = data[i]?.let { (p, n) -> FloatArray(n / 4) { fb.b.getFloat(p + 4 * it) } }
        val opCodes = ops.map { codes[fb.int(it, 0, 0)] }
        val run: (Map<String, FloatArray>) -> Map<String, FloatArray> = { feed ->
            val v = arrayOfNulls<FloatArray>(tens.size)
            for (i in tens.indices) v[i] = const(i)
            for (i in ins) v[i] = feed.getValue(names[i]).also { assertEquals(names[i], shapes[i].fold(1) { a, b -> a * b }, it.size) }
            for ((k, op) in ops.withIndex()) {
                val oi = fb.ints(op, 1); val oo = fb.ints(op, 2); val opt = fb.tab(op, 4)
                val osh = shapes[oo[0]]; val W = osh[2]; val C = osh[3]
                val out = FloatArray(W * C)
                when (opCodes[k]) {
                    3 -> { // CONV_2D：in [1,1,Wi,Ci]，w [Co,1,K,Ci]，SAME，stride 1
                        val x = v[oi[0]]!!; val w = v[oi[1]]!!; val b = v[oi[2]]!!
                        val ci = shapes[oi[0]][3]; val wi = shapes[oi[0]][2]; val kk = shapes[oi[1]][2]
                        assertEquals(0, fb.byte(opt, 0, 0)); assertEquals(1, fb.int(opt, 1, 1)); assertEquals(1, fb.int(opt, 2, 1))
                        val d = fb.int(opt, 4, 1)
                        val pad = ((wi - 1) + (kk - 1) * d + 1 - wi) / 2
                        for (p in 0 until W) for (o in 0 until C) {
                            var s = b[o].toDouble()
                            for (q in 0 until kk) { val xp = p - pad + q * d; if (xp !in 0 until wi) continue
                                for (i in 0 until ci) s += w[(o * kk + q) * ci + i].toDouble() * x[xp * ci + i] }
                            out[p * C + o] = s.toFloat()
                        }
                    }
                    67 -> { // TRANSPOSE_CONV：(output_shape, w [Co,1,K,Ci], in, bias)，SAME
                        val shp = fb.vec(bufs[fb.int(tens[oi[0]], 2, 0)], 0).let { (p, _) -> IntArray(4) { fb.b.getInt(p + 4 * it) } }
                        assertTrue(shp.contentEquals(osh))
                        val w = v[oi[1]]!!; val x = v[oi[2]]!!; val b = v[oi[3]]!!
                        val ci = shapes[oi[2]][3]; val wi = shapes[oi[2]][2]; val kk = shapes[oi[1]][2]
                        val s = fb.int(opt, 1, 0); assertEquals(0, fb.byte(opt, 0, 0))
                        val total = maxOf((wi - 1) * s + kk - W, 0); val pad = total / 2
                        val acc = DoubleArray(W * C)
                        for (p in 0 until wi) for (q in 0 until kk) { val op2 = p * s + q - pad; if (op2 !in 0 until W) continue
                            for (o in 0 until C) { var a = 0.0; for (i in 0 until ci) a += w[(o * kk + q) * ci + i].toDouble() * x[p * ci + i]; acc[op2 * C + o] += a } }
                        for (p in 0 until W) for (o in 0 until C) out[p * C + o] = (acc[p * C + o] + b[o]).toFloat()
                    }
                    98 -> { val a = fb.float(opt, 0, 0f); val x = v[oi[0]]!!; for (i in out.indices) out[i] = if (x[i] >= 0) x[i] else a * x[i] }
                    0 -> { val a = v[oi[0]]!!; val b = v[oi[1]]!!; assertEquals(a.size, b.size); for (i in out.indices) out[i] = a[i] + b[i] }
                    18 -> { val a = v[oi[0]]!!; val c = v[oi[1]]!!; assertEquals(1, c.size); for (i in out.indices) out[i] = a[i] * c[0] }
                    55 -> { val a = v[oi[0]]!!; val b = v[oi[1]]!!; for (i in out.indices) out[i] = maxOf(a[i], b[i]) }
                    28 -> { val a = v[oi[0]]!!; for (i in out.indices) out[i] = tanh(a[i].toDouble()).toFloat() }
                    else -> error("意外算子 ${opCodes[k]}")
                }
                v[oo[0]] = out
            }
            outs.associate { names[it] to v[it]!! }
        }
        return Model(names, shapes, ins, outs, run, opCodes)
    }

    private fun snr(a: FloatArray, b: FloatArray): Double {
        var s = 0.0; var e = 0.0
        for (i in a.indices) { val d = a[i] - b[i].toDouble(); s += a[i].toDouble() * a[i]; e += d * d }
        return 10 * log10(maxOf(s, 1e-30) / maxOf(e, 1e-30))
    }

    private fun inputs(sp: DecOnnx.Spec, t: Int, seed: Long): Triple<FloatArray, FloatArray, FloatArray> {
        val r = java.util.Random(seed)
        val z = FloatArray(sp.cin * t) { r.nextGaussian().toFloat() }
        val har = FloatArray(t * sp.upp) { i -> (0.1 * kotlin.math.sin(i * 0.031) + 0.003 * r.nextGaussian()).toFloat() }
        val cond = FloatArray(sp.c0 * t) { (r.nextGaussian() * 0.3).toFloat() }
        return Triple(z, har, cond)
    }

    private fun feed(m: Model, sp: DecOnnx.Spec, t: Int, z: FloatArray, har: FloatArray, cond: FloatArray): Map<String, FloatArray> {
        val f = HashMap<String, FloatArray>()
        f["z"] = MtkSvcGraph.zToNwc(z, sp.cin, t); f["cond"] = MtkSvcGraph.zToNwc(cond, sp.c0, t)
        for (i in sp.stages.indices) f["h$i"] = har
        return f
    }

    @Test fun smallDecMatchesReference() {
        val sp = spec(7); val t = 6
        val tmp = kotlin.io.path.createTempDirectory("mtksvc").toFile()
        try {
            for (lastMax in listOf(true, false)) {
                val f = File(tmp, "d$lastMax.tflite")
                val b = MtkSvcGraph.write(sp, t, true, f, lastMax)
                val m = load(f)
                // 结构：输入 z / cond / h0..h4，形状 NWC；输出 y [1,1,T·upp,1]；只有允许的算子
                assertEquals(listOf("z", "cond", "h0", "h1", "h2", "h3", "h4"), m.ins.map { m.names[it] })
                assertTrue(m.shapes[m.ins[0]].contentEquals(intArrayOf(1, 1, t, sp.cin)))
                assertTrue(m.shapes[m.ins[1]].contentEquals(intArrayOf(1, 1, t, sp.c0)))
                val ss = intArrayOf(64, 8, 4, 2, 1); val ls = intArrayOf(8, 64, 128, 256, 512)
                for (i in 0 until 5) assertTrue("h$i", m.shapes[m.ins[2 + i]].contentEquals(intArrayOf(1, 1, t * ls[i], ss[i])))
                assertEquals(listOf("y"), m.outs.map { m.names[it] })
                assertTrue(m.shapes[m.outs[0]].contentEquals(intArrayOf(1, 1, t * 512, 1)))
                val allowed = setOf(0, 3, 18, 28, 67, 98) + (if (lastMax) setOf(55) else emptySet())
                assertTrue(m.opCodes.toSet().toString(), allowed.containsAll(m.opCodes.toSet()))
                assertEquals(lastMax, 55 in m.opCodes)
                assertEquals(5, m.opCodes.count { it == 67 })
                assertEquals(b.ops, m.opCodes.size)
                for (seed in listOf(1L, 2L)) {
                    val (z, har, cond) = inputs(sp, t, seed)
                    val ref = reference(sp, t, z, har, cond)
                    val y = m.run(feed(m, sp, t, z, har, cond)).getValue("y")
                    val s = snr(ref, y)
                    println("B10-MTK 小号 dec lastMax=$lastMax 种子 $seed：tflite（迷你解释器）对原始定义 SNR %.1f dB，${b.ops} 个算子".format(s))
                    assertTrue("SNR $s", s > 100)
                }
            }
        } finally { tmp.deleteRecursively() }
    }

    @Test fun tapsGraph() {
        val sp = spec(9); val t = 6
        val tmp = kotlin.io.path.createTempDirectory("mtksvct").toFile()
        try {
            val f0 = File(tmp, "y.tflite"); MtkSvcGraph.write(sp, t, true, f0, true)
            val f1 = File(tmp, "t.tflite"); val b = MtkSvcGraph.write(sp, t, true, f1, true, taps = true)
            assertEquals(DecOnnx.tapNames(sp, true, true), b.taps)
            val m0 = load(f0); val m1 = load(f1)
            assertEquals(listOf("y") + b.taps.map { "tap_$it" }, m1.outs.map { m1.names[it] })
            val (z, har, cond) = inputs(sp, t, 3)
            val y0 = m0.run(feed(m0, sp, t, z, har, cond)).getValue("y")
            val all = m1.run(feed(m1, sp, t, z, har, cond))
            assertTrue(y0.contentEquals(all.getValue("y")))
            assertTrue(all.getValue("tap_post.act").contentEquals(all.getValue("tap_post.lrelu")))
            // tap 转回 NCW 后与原始定义的各级一致
            val rt = HashMap<String, FloatArray>(); reference(sp, t, z, har, cond, rt)
            for ((lbl, r) in rt) {
                val g = all["tap_$lbl"] ?: error("缺 tap_$lbl")
                val ch = m1.shapes[m1.outs[m1.outs.indexOfFirst { m1.names[it] == "tap_$lbl" }]][3]
                val s = snr(r, MtkSvcGraph.toNcw(g, ch))
                assertTrue("$lbl SNR $s", s > 100)
            }
            println("B10-MTK 分级诊断图：${b.taps.size} 个 tap，与原始定义逐级 > 100 dB")
        } finally { tmp.deleteRecursively() }
    }

    /** 真模型导出给沙箱 Python 验证（CI 跳过） */
    @Test fun dumpRealModel() {
        val d = System.getenv("MICMASK_MTK_DUMP")?.let { File(it) }
        val out = System.getenv("MICMASK_MTK_OUT")?.let { File(it) }
        assumeTrue("未设 MICMASK_MTK_DUMP / MICMASK_MTK_OUT", d?.isDirectory == true && out != null)
        out!!.mkdirs()
        val sp = DecOnnx.parse(File(d, "dec.mmvoc"))
        val t = micmask.core.SvcSplit.npuWin(sp.upp)
        for ((nm, lm, tp) in listOf(Triple("svc_g1", true, false), Triple("svc_lrelu", false, false), Triple("svc_g1_taps", true, true))) {
            val f = File(out, "$nm.T$t.tflite")
            val b = MtkSvcGraph.write(sp, t, true, f, lm, tp)
            println("B10-MTK 导出 ${f.name}：${f.length() shr 10} KB，${b.ops} 个算子，taps=${b.taps.size}，stages=${sp.stages.joinToString { "×${it.rate}/s${it.noiseS}/k${it.up.k}p${it.up.pad}" }}，post bias=${sp.post.b?.toList()}")
        }
        // 同时导出 NWC 布局的输入（Python 直接喂）
        for (k in 0..1) {
            val z = f32(File(d, "s${k}_z.f32")); val cond = f32(File(d, "s${k}_cond.f32"))
            wf(File(out, "s${k}_z_nwc.f32"), MtkSvcGraph.zToNwc(z, sp.cin, t)); wf(File(out, "s${k}_cond_nwc.f32"), MtkSvcGraph.zToNwc(cond, sp.c0, t))
        }
    }

    private fun f32(f: File) = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }
    private fun wf(f: File, a: FloatArray) { val bb = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN); bb.asFloatBuffer().put(a); f.writeBytes(bb.array()) }
}
