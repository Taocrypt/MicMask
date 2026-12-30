package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 文件变声 SVC 引擎（feat/file-vc 阶段 B1）：so-vits-svc 4.1 官方 onnx_export.py 导出的合成器，整段算特征、按块合成。
 *
 *  1. 段首尾各补 0.5 s 静音
 *  2. 内容特征：基础模型 hubert_dyn8.onnx 按编码器取输出（50 帧/秒）：vec768l12 取 feat（ContentVec 第 12 层，768 维），
 *     vec256l9 取 feat9（第 9 层 + final_proj，256 维，阶段 B6）
 *  3. 音高：RMVPE（CPU 会话，或调用方给的 [npuF0]），100 帧/秒；给了 [astra]（音高算法选 AstraF0）时改用 AstraF0 CPU 整段，不走 NPU
 *  4. 对齐到 SVC 帧率（Rate / Hop，默认 44.1 kHz / 512 ≈ 86.1 帧/秒）：内容与音高按最近邻展开，无声帧 f0 线性插值，uv = 有声
 *     （[SvcModel.alignContent] / [SvcModel.alignF0]）；带音量嵌入时按帧算均方根音量
 *  4b. 阶段 B4：挂了聚类 / 特征检索文件且占比 > 0 时，在对齐后的内容特征上混合（[mixer]，与官方 get_unit_f0 同一位置，读码）
 *  5. 噪声 noise[1,192,T] = 标准正态 × 噪声比例（默认 0.4），每段用同一个种子生成一次再按块切
 *  6. 合成：T 不超过 [maxFrames] 时整段一次；更长时分块（两边各带 [ctxFrames] 帧上下文，相邻块 [xfFrames] 帧线性交叉淡化）
 *  6b. 阶段 B6 / S2：给了 [split]（骁龙 NPU）时改走拆开的三段：前半图（CPU）+ 图外正弦源 + 固定帧长 dec 分块（[SvcDecChunks]）；
 *      这条路出错就整段改回 6（CPU 整图），原因记在 [splitError]
 *
 *  阶段 B10：
 *   - 分成 [prepare]（HuBERT、检索、音高、噪声）和 [synth]（合成）两步，调用方可以在这一段 dec 跑 NPU 时提前准备下一段（[onDecStart]）；
 *   - HuBERT 可走 [npuHubert]，出错改回 CPU 整段并不再用；
 *     阶段 B12 起 [npuHubert] 是整段图（CPU 卷积前端 + NPU 固定长度编码器，补帧部分用掩码屏蔽），和 CPU 整段逐帧一致；
 *     B10 的 1.02 s 开窗拼接（[windowedFeat]）因为注意力看整段，对 CPU 整段平均余弦只有约 0.68，不再使用（函数留作对照）；
 *   - 音高 [npuF0] 出错一次后这个引擎不再用 NPU（原因记在 [f0Used]）；
 *   - 拆开跑时前半图和正弦源同时算（正弦源不依赖前半图）。
 *
 * 输出：模型采样率（Rate），长度 = 输入长度按采样率换算。不做归一化。
 * 推理代码为本项目自写，只按导出 ONNX 的输入输出约定使用模型。
 */
class SvcFilePipeline(
    private val env: OrtEnvironment,
    private val hubert: OrtSession,
    private val rmvpe: OrtSession?,
    private val synth: OrtSession,
    val conf: SvcModel.Conf,
    private val layout: SvcModel.Layout,
    /** AstraF0 会话（音高算法选 AstraF0 时）；非 null 时 [rmvpe] 可为 null */
    private val astra: OrtSession? = null,
) {
    init { require(rmvpe != null || astra != null) { "缺音高模型" } }
    @Volatile var npuF0: ((FloatArray) -> FloatArray?)? = null
    /** 阶段 B12：NPU HuBERT 整段（输入整段 16 kHz 采样，输出逐帧特征；段太长返回 null，这一段用 CPU）；null = CPU 整段 */
    @Volatile var npuHubert: ((FloatArray) -> Array<FloatArray>?)? = null
    @Volatile var hubertUsed = "CPU"; private set
    /** 阶段 B10：NPU HuBERT 的说明（日志用） */
    var npuHubertDesc: String? = null
    /** 阶段 B10：dec 开始时回调（在合成线程里），调用方用来提前准备下一段 */
    var onDecStart: (() -> Unit)? = null
    /** 阶段 B4：当前说话人的聚类 / 检索混合器（没挂文件为 null）；占比在 [Params.mix] */
    var mixer: SvcAux.Mixer? = null
    @Volatile var f0Used = "RMVPE CPU"; private set
    /** 阶段 B6 / S2：拆开跑的合成器（NPU dec）；null = 整图 CPU */
    var split: SvcSplit? = null
    /** 上次合成实际用的：「CPU 整图」或「NPU …」 */
    @Volatile var synthUsed = "CPU"; private set
    /** 上次 NPU 合成失败、回到 CPU 的原因（没失败为 null） */
    @Volatile var splitError: String? = null; private set
    /** 用户取消时抛的异常（不当成 NPU 失败、不回退 CPU，原样抛出） */
    var isCancel: (Throwable) -> Boolean = { it is InterruptedException }

    /** 阶段 B10：正弦源的线程数（和前半图同时跑） */
    var nsfThreads = SvcNsfSource.defaultThreads()

    /** 每块最多多少帧（≈ 11.6 s @ 86.1 帧/秒） */
    var maxFrames = 1000
    var ctxFrames = 32
    var xfFrames = 8

    val timings = LinkedHashMap<String, Long>()
    var chunks = 0; private set
    var frames = 0; private set

    /** @param mix 聚类 / 检索占比（so-vits-svc 的 cluster_infer_ratio），0 = 不混合（与 B3 结果相同） */
    class Params(val pitchShift: Float, val speaker: Int, val noiseScale: Float, val seed: Long, val mix: Float = 0f)

    /** 阶段 B10：一段的特征（[prepare] 的结果），带自己的计时 */
    class Prep internal constructor(val x16Size: Int, val t: Int, val c: FloatArray, val f0: FloatArray, val uv: FloatArray,
                                    val vol: FloatArray?, val noise: FloatArray, val timings: Map<String, Long>,
                                    val hubertUsed: String, val f0Used: String)

    fun convert(x16: FloatArray, p: Params, progress: (String, Float) -> Unit = { _, _ -> }): FloatArray = synth(prepare(x16, p, progress), p, progress)

    /** HuBERT、检索、音高、噪声（可以在别的线程里跑；会话本身线程安全，读码 ORT） */
    fun prepare(x16: FloatArray, p: Params, progress: (String, Float) -> Unit = { _, _ -> }): Prep {
        val tm = LinkedHashMap<String, Long>()
        val pad = PAD16
        val x = FloatArray(x16.size + 2 * pad).also { System.arraycopy(x16, 0, it, pad, x16.size) }
        val rate = conf.rate; val hop = conf.hop
        val t = SvcModel.frames(x.size, rate, hop)
        require(t > 0) { "音频太短" }

        progress("HuBERT", 0.02f)
        var t0 = System.nanoTime()
        val (feats, hubWhat) = runHubert(x)
        var c = SvcModel.alignContent(feats, t, conf.dim)
        tm["hubert"] = ms(t0)
        val mx = mixer
        if (mx != null && p.mix > 0f) {
            progress(if (mx.kind == SvcAux.Kind.CLUSTER) "聚类" else "检索", 0.2f)
            t0 = System.nanoTime()
            c = mx.mix(c, t, p.mix.coerceAtMost(1f))
            tm["mix"] = ms(t0)
        }

        progress(if (astra != null) "AstraF0" else "RMVPE", 0.25f)
        t0 = System.nanoTime()
        val (f0raw, f0What) = runF0(x)
        val (f0, uv) = SvcModel.alignF0(f0raw, t, p.pitchShift)
        tm["f0"] = ms(t0)
        val vol = if (layout.vol) SvcModel.volume(x, t, rate, hop) else null

        // 噪声 [192, T]
        val rnd = java.util.Random(p.seed)
        val ch = SvcModel.NOISE_CH
        val noise = FloatArray(ch * t) { (rnd.nextGaussian() * p.noiseScale).toFloat() }
        return Prep(x16.size, t, c, f0, uv, vol, noise, tm, hubWhat, f0What)
    }

    /** 合成（调用线程里跑） */
    fun synth(pr: Prep, p: Params, progress: (String, Float) -> Unit = { _, _ -> }): FloatArray {
        timings.clear(); timings.putAll(pr.timings); chunks = 0
        hubertUsed = pr.hubertUsed; f0Used = pr.f0Used
        val t = pr.t; frames = t
        val rate = conf.rate
        progress("合成", 0.35f)
        val t0 = System.nanoTime()
        splitError = null
        val sp = split
        val out = sp?.let { x ->
            runCatching { runSplit(x, pr.c, pr.f0, pr.uv, pr.vol, pr.noise, t, p, progress) }
                .onFailure { e -> if (isCancel(e)) throw e; splitError = "${e.javaClass.simpleName}: ${e.message}".take(200) }.getOrNull()
        } ?: runWhole(pr.c, pr.f0, pr.uv, pr.vol, pr.noise, t, p, progress)
        timings["synth"] = ms(t0)

        val pad = PAD16
        val padOut = FileSegments.mapPos(pad.toLong(), 16000, rate).toInt()
        val want = FileSegments.mapPos(pr.x16Size.toLong(), 16000, rate).toInt()
        val y = if (padOut < out.size) out.copyOfRange(padOut, minOf(out.size, padOut + want)) else FloatArray(0)
        return FileSegments.fit(y, want)
    }

    /** CPU 整图合成（原来的做法） */
    private fun runWhole(c: FloatArray, f0: FloatArray, uv: FloatArray, vol: FloatArray?, noise: FloatArray, t: Int, p: Params,
                         progress: (String, Float) -> Unit): FloatArray {
        val hop = conf.hop
        synthUsed = "CPU"
        val out = FloatArray(t * hop)
        val plan = SvcModel.chunks(t, maxFrames, ctxFrames, xfFrames)
        for ((k, ck) in plan.withIndex()) {
            val y = runSynth(c, f0, uv, vol, noise, t, ck.a, ck.b, p.speaker)
            chunks++
            val keepB = if (k == plan.size - 1) ck.e else minOf(t, ck.e + xfFrames)
            val from = (ck.s - ck.a) * hop
            val n = (keepB - ck.s) * hop
            val xf = if (k == 0) 0 else xfFrames * hop
            val base = ck.s * hop
            for (i in 0 until n) {
                val src = from + i
                val v = if (src < y.size) y[src] else 0f
                val at = base + i
                if (at >= out.size) break
                out[at] = if (i < xf) { val w = (i + 0.5f) / xf; out[at] * (1f - w) + v * w } else v
            }
            progress("合成", 0.35f + 0.65f * (k + 1) / plan.size)
        }
        return out
    }

    /** 阶段 B6 / S2：前半图 + 图外正弦源 + dec 分块 */
    private fun runSplit(x: SvcSplit, c: FloatArray, f0: FloatArray, uv: FloatArray, vol: FloatArray?, noise: FloatArray, t: Int, p: Params,
                         progress: (String, Float) -> Unit): FloatArray {
        require(x.upp == conf.hop) { "dec 每帧 ${x.upp} 个采样点，和 Hop=${conf.hop} 不符" }
        var t1 = System.nanoTime()
        // 阶段 B10：正弦源只依赖 f0，和前半图（ORT）同时算
        var har: FloatArray? = null; var harErr: Throwable? = null; var nsfMs = 0L
        val nsfTh = Thread({
            val a = System.nanoTime()
            try { har = SvcNsfSource.har(f0, x.nsfW, x.nsfB, conf.rate, x.upp, p.seed xor 0x5eed, threads = nsfThreads) } catch (e: Throwable) { harErr = e }
            nsfMs = ms(a)
        }, "svc-nsf").also { it.start() }
        val fr = try { SvcDecChunks.front(env, x, conf, layout, c, f0, uv, vol, noise, t, p.speaker, maxFrames, ctxFrames, xfFrames) }
            finally { nsfTh.join() }
        timings["front"] = ms(t1)
        timings["nsf"] = nsfMs
        harErr?.let { throw it }
        val harA = har!!
        progress("合成", 0.45f)
        onDecStart?.invoke()
        t1 = System.nanoTime()
        val n = SvcDecChunks.count(t, x.win, x.ctx, x.xf)
        val y = SvcDecChunks.run(fr.z, fr.cz, harA, fr.cond, fr.c0, t, x.upp, x.win, x.ctx, x.xf, x.dec) { k, nn ->
            progress("合成", 0.5f + 0.5f * k / nn)
        }
        timings["dec"] = ms(t1)
        chunks = n
        synthUsed = "${x.desc} 前半图块=${fr.chunks} dec块=$n"
        return y
    }

    private fun runSynth(c: FloatArray, f0: FloatArray, uv: FloatArray, vol: FloatArray?, noise: FloatArray, t: Int, a: Int, b: Int, spk: Int): FloatArray {
        val l = b - a
        val d = conf.dim
        val ch = SvcModel.NOISE_CH
        val cc = c.copyOfRange(a * d, b * d)
        val ff = f0.copyOfRange(a, b)
        val uu = uv.copyOfRange(a, b)
        val mel2ph = LongArray(l) { it + 1L }   // 模型里 c 前面补了一帧 0，下标从 1 开始取
        val nz = FloatArray(ch * l)
        for (k in 0 until ch) System.arraycopy(noise, k * t + a, nz, k * l, l)
        val ins = LinkedHashMap<String, OnnxTensor>()
        try {
            ins["c"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(cc), longArrayOf(1, l.toLong(), d.toLong()))
            ins["f0"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(ff), longArrayOf(1, l.toLong()))
            ins["mel2ph"] = OnnxTensor.createTensor(env, LongBuffer.wrap(mel2ph), longArrayOf(1, l.toLong()))
            ins["uv"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(uu), longArrayOf(1, l.toLong()))
            ins["noise"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(nz), longArrayOf(1, ch.toLong(), l.toLong()))
            ins["sid"] = if (layout.sid == SvcModel.Sid.MIX) {
                val n = conf.characters.size
                OnnxTensor.createTensor(env, FloatBuffer.wrap(SvcModel.mixRows(l, n, spk)), longArrayOf(l.toLong(), n.toLong()))
            } else OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(spk.coerceAtLeast(0).toLong())), longArrayOf(1))
            if (vol != null) ins["vol"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(vol.copyOfRange(a, b)), longArrayOf(1, l.toLong()))
            synth.run(ins).use { r ->
                val fb = (r.get(0) as OnnxTensor).floatBuffer
                return FloatArray(fb.remaining()).also { fb.get(it) }
            }
        } finally { ins.values.forEach { runCatching { it.close() } } }
    }

    /** 返回（逐帧特征，日志说明） */
    private fun runHubert(x: FloatArray): Pair<Array<FloatArray>, String> {
        npuHubert?.let { f ->
            val r = runCatching {
                f(x)?.also { feats -> require(feats.size == hubFrames(x.size) && feats.all { it.size == conf.dim }) { "NPU HuBERT 输出 ${feats.size} 帧，应为 ${hubFrames(x.size)}" } }
            }
            r.getOrNull()?.let { return it to "NPU 整段图" }
            val e = r.exceptionOrNull()
            if (e == null) return runHubertCpu(x) to "CPU（这一段超过 NPU 整段图长度）"
            if (isCancel(e)) throw e
            npuHubert = null
            return runHubertCpu(x) to "CPU（NPU 出错改回，之后不再用：${e.javaClass.simpleName} ${e.message?.take(80)}）"
        }
        return runHubertCpu(x) to "CPU"
    }

    private fun runHubertCpu(x: FloatArray): Array<FloatArray> {
        val inName = hubert.inputNames.first()
        val want = conf.encoder.hubertOut
        require(want in hubert.outputNames) { "HuBERT 没有 $want 输出（${conf.encoder.config} 需要），请更新基础模型" }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, x.size.toLong())).use { tin ->
            hubert.run(mapOf(inName to tin), setOf(want)).use { res ->
                val o = res.get(0) as OnnxTensor
                val sh = (o.info as TensorInfo).shape
                val n = sh[1].toInt(); val d = sh[2].toInt()
                require(d == conf.dim) { "HuBERT 输出 $d 维，SVC 模型（${conf.encoder.config}）需要 ${conf.dim} 维" }
                val flat = FloatArray(n * d); o.floatBuffer.get(flat)
                return Array(n) { i -> flat.copyOfRange(i * d, (i + 1) * d) }
            }
        }
    }

    /** 返回（f0，日志说明） */
    private fun runF0(x: FloatArray): Pair<FloatArray, String> {
        if (astra != null) return AstraF0File.f0(env, astra, x) to "AstraF0 CPU"
        var why = ""
        npuF0?.let { f ->
            val rr = runCatching { f(x) }
            val r = rr.getOrNull()
            if (r != null && r.size >= x.size / 160) return r to "RMVPE NPU"
            rr.exceptionOrNull()?.let { if (isCancel(it)) throw it }
            // 阶段 B10：NPU 出错（或结果长度不对）后这个引擎不再用 NPU 音高
            npuF0 = null
            why = "（NPU 出错改回，之后不再用：${rr.exceptionOrNull()?.let { "${it.javaClass.simpleName} ${it.message?.take(80)}" } ?: "帧数不够"}）"
        }
        return runF0Cpu(x) to "RMVPE CPU$why"
    }

    private fun runF0Cpu(x: FloatArray): FloatArray {
        val rmvpe = rmvpe ?: return AstraF0File.f0(env, astra!!, x)
        val mel = Mel.logMel(x)
        val (flat, total) = Rmvpe.padMel(mel)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, mel.size.toLong(), total.toLong())).use { tin ->
            rmvpe.run(mapOf(rmvpe.inputNames.first() to tin)).use { res ->
                val o = res.get(0) as OnnxTensor
                val dd = (o.info as TensorInfo).shape[2].toInt()
                val all = FloatArray(o.floatBuffer.remaining()); o.floatBuffer.get(all)
                return Rmvpe.decode(all, mel[0].size, dd)
            }
        }
    }

    private fun ms(t: Long) = (System.nanoTime() - t) / 1_000_000

    companion object {
        /** 段首尾补的静音（16 kHz 样本，0.5 s） */
        const val PAD16 = 8000
        const val NOISE_DEFAULT = 0.4f
        /** 阶段 B10：NPU HuBERT 静态图的输入采样数（同实时 QnnHubStatic / MtkHubert）和输出帧数 */
        const val HUB_WIN = 16320
        const val HUB_FRAMES = 50
        /** 每个窗两侧各丢掉多少帧（上下文），每窗留 HUB_FRAMES − 2·HUB_MARGIN 帧 */
        const val HUB_MARGIN = 12
        const val HUB_HOP = 320

        /**
         * 阶段 B15：HuBERT 整段图（固定 [t] 帧）放得下的分段长度上限（秒，0.1 s 取整往下）。
         * 一段送进 HuBERT 的长度 = 段长 + 左右各一份重叠（中间的段两边都有）+ 两端各 [PAD16] 静音，要求 [hubFrames] ≤ [t]。
         * 真机 ph-1754：段长上限 30 s 时第 6 段 29.5 s，推理 31.1 s + 1 s 静音 = 32.1 s（约 1604 帧）> 1600，这一段 HuBERT 回了 CPU。
         * 重叠 0.8 s、t = 1600 时为 29.4 s。
         */
        fun hubMaxSec(overlapSec: Float, t: Int): Float {
            var n = (t + 2) * HUB_HOP + 400
            while (n > 0 && hubFrames(n) > t) n--
            val ov = (FileSegments.clampOverlap(overlapSec) * 16000).toInt()
            val seg = n - 2 * PAD16 - 2 * ov
            return kotlin.math.floor(seg / 1600.0).toFloat() / 10f
        }

        /** HuBERT 卷积前端对 n 个采样输出的帧数（k10 s5，4×k3 s2，2×k2 s2，与整段 CPU 输出逐帧对齐） */
        fun hubFrames(n: Int): Int {
            var l = (n - 10) / 5 + 1
            repeat(4) { l = (l - 3) / 2 + 1 }
            repeat(2) { l = (l - 2) / 2 + 1 }
            return maxOf(l, 0)
        }

        /**
         * 阶段 B10：用固定长度的 HuBERT 静态图（输入 [HUB_WIN] 个采样，输出 [HUB_FRAMES] 帧）算整段特征。
         * 卷积前端步长 320，窗口起点取 320 的整数倍时窗内第 f 帧就是整段第 (起点/320 + f) 帧；每窗两侧各丢 [margin] 帧（注意力上下文），
         * 中间的帧依次拼起来，窗口超出整段的部分补 0（段首尾本来就补了 0.5 s 静音）。帧数与 CPU 整段一致（[hubFrames]）。
         */
        fun windowedFeat(x: FloatArray, dim: Int, margin: Int, run: (FloatArray) -> FloatArray): Array<FloatArray> {
            val total = hubFrames(x.size)
            val keep = HUB_FRAMES - 2 * margin
            require(keep > 0) { "HuBERT 窗口太短" }
            val out = arrayOfNulls<FloatArray>(total)
            val w = FloatArray(HUB_WIN)
            var k = 0
            while (k * keep < total) {
                val ws = k * keep - margin
                val s0 = ws * HUB_HOP
                for (i in 0 until HUB_WIN) { val j = s0 + i; w[i] = if (j in x.indices) x[j] else 0f }
                val f = run(w)
                require(f.size >= HUB_FRAMES * dim) { "NPU HuBERT 输出 ${f.size} 个数，应为 ${HUB_FRAMES * dim}" }
                for (j in margin until margin + keep) {
                    val g = ws + j
                    if (g in 0 until total) out[g] = f.copyOfRange(j * dim, (j + 1) * dim)
                }
                k++
            }
            return Array(total) { out[it] ?: FloatArray(dim) }
        }
    }
}
