package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 文件变声（feat/file-vc）：用当前选中的 RVC 音色的合成器，整段算特征、按窗口合成。
 *
 *  1. HuBERT 整段（16 kHz → 50 帧/秒，v2 取 feat 768 维，v1 取 feat9 256 维）
 *  2. 检索混合（音色的 *_stream_index.bin，比例 indexRate）
 *  3. 最近邻 ×2 → 100 帧/秒
 *  4. 音高整段：RMVPE（CPU 会话；或调用方给的 [npuF0]，如天玑 NPU 按 1.02 s 窗口跑再拼）；
 *     给了 [astra]（音高算法选 AstraF0）时改用 AstraF0 CPU 整段（[AstraF0File]），不用 RMVPE、不走 NPU
 *  5. 变调 → pitch / pitchf；无声段保护（清音帧按 protect 混回未检索特征，与句级管线同口径）
 *  6. 合成：
 *     - 流式合成器（实时同款图，fp32 或 int8）：100 帧窗口、每次取末尾 LEN 帧（48 kHz），窗口每次前进 LEN − 5 帧，
 *       相邻两次 5 帧（50 ms）线性交叉淡化。
 *     - 兼容模式（w-okada 整段模型，fp32）：300 帧窗口取末尾 200 帧，模型采样率 → 48 kHz，交叉淡化同上。
 *  段首尾各补 1 s 静音再算特征，窗口不越界、首尾不用零特征。
 *
 * 输出 48 kHz，长度 = 输入长度 × 3。不做整段归一化（多段拼接时由调用方统一处理）。
 */
class RvcFilePipeline(
    private val env: OrtEnvironment,
    private val hubert: OrtSession,
    private val rmvpe: OrtSession?,
    private val synth: OrtSession,
    private val index: FaissIvfIndex?,
    /** AstraF0 会话（音高算法选 AstraF0 时）；非 null 时 [rmvpe] 可为 null */
    private val astra: OrtSession? = null,
) {
    init { require(rmvpe != null || astra != null) { "缺音高模型" } }
    /** 可选的 NPU 音高：16 kHz 段 → f0（100 帧/秒，长度 n/160+1）；返回 null 或抛异常就用 CPU 会话 */
    var npuF0: ((FloatArray) -> FloatArray?)? = null
    /** 最近一段音高实际用的是什么（日志用） */
    @Volatile var f0Used = "RMVPE CPU"; private set

    val compat: Boolean = "feats" in synth.inputInfo && "p_len" in synth.inputInfo
    val emb: Int = embOf(synth)
    private val compatSr: Int = if (!compat) 48000 else runCatching {
        jsonInt(synth.metadata.customMetadata["metadata"], "samplingRate")?.takeIf { it > 0 }
    }.getOrNull() ?: 40000

    /** 上一段各阶段耗时（ms）与合成窗口次数 */
    val timings = LinkedHashMap<String, Long>()
    var windows = 0; private set
    /** 流式合成器每次输出的帧数（首次运行时得到） */
    var outFrames = 0; private set

    class Params(val pitchShift: Float, val indexRate: Float, val protect: Float)

    fun convert(x16: FloatArray, p: Params, progress: (String, Float) -> Unit = { _, _ -> }): FloatArray {
        timings.clear(); windows = 0
        val pad = SR16
        val x = FloatArray(x16.size + 2 * pad).also { System.arraycopy(x16, 0, it, pad, x16.size) }
        val padF = pad / HOP16            // 100 帧
        val nF = (x16.size + HOP16 - 1) / HOP16

        progress("HuBERT", 0.02f)
        var t = System.nanoTime()
        val raw = runHubert(x)
        timings["hubert"] = ms(t)
        var cur = raw
        if (index != null && p.indexRate > 0.01f) {
            progress("检索", 0.2f)
            t = System.nanoTime()
            cur = index.mix(raw, p.indexRate)
            timings["index"] = ms(t)
        }
        val up = Rmvpe.nearestUp2(cur)
        val upRaw = if (cur !== raw && p.protect < 0.5f) Rmvpe.nearestUp2(raw) else null

        progress(if (astra != null) "AstraF0" else "RMVPE", 0.3f)
        t = System.nanoTime()
        val f0 = runF0(x)
        timings["f0"] = ms(t)
        val (pitchAll, pitchfAll) = Rmvpe.f0ToPitch(f0, p.pitchShift)
        val tf = minOf(up.size, pitchAll.size)
        val d = emb
        // 展平特征 + 保护
        val phone = FloatArray(tf * d)
        for (i in 0 until tf) {
            val a = up[i]
            if (upRaw != null && pitchfAll[i] <= 0f) {
                val b = upRaw[i]; val w = p.protect.coerceIn(0f, 0.5f)
                for (j in 0 until d) phone[i * d + j] = a[j] * w + b[j] * (1f - w)
            } else System.arraycopy(a, 0, phone, i * d, d)
        }

        progress("合成", 0.4f)
        t = System.nanoTime()
        val y = synthAll(phone, pitchAll, pitchfAll, tf, padF, nF) { pc -> progress("合成", 0.4f + 0.6f * pc) }
        timings["synth"] = ms(t)
        return FileSegments.fit(y, x16.size * 3)
    }

    // ------------------------------------------------------------------ 合成

    /**
     * 合成窗口并发数（1 = 串行）。窗口之间没有依赖（每窗输入都从整段特征里切），同一会话并发 run 是 ORT 支持的用法；
     * 单次 run 用不满所有核（句级管线实测约 3.5 核），并发能把剩下的核用起来。结果按窗口顺序拼接，与串行逐位相同。
     */
    var parallelism: Int = 2

    private fun synthAll(phone: FloatArray, pitch: LongArray, pitchf: FloatArray, tf: Int, startF: Int, nF: Int,
                         progress: (Float) -> Unit): FloatArray {
        val win = if (compat) COMPAT_WIN else T
        val d = emb
        fun inputs(f: Int, len: Int): Triple<FloatArray, LongArray, FloatArray> {
            // 本次输出帧 [startF + f, startF + f + len)，窗口末端对齐输出末端
            val ws = startF + f + len - win
            val ph = FloatArray(win * d); val pi = LongArray(win) { 1L }; val pf = FloatArray(win)
            for (k in 0 until win) {
                val g = ws + k
                if (g < 0 || g >= tf) continue
                System.arraycopy(phone, g * d, ph, k * d, d); pi[k] = pitch[g]; pf[k] = pitchf[g]
            }
            return Triple(ph, pi, pf)
        }
        fun run(i: Triple<FloatArray, LongArray, FloatArray>) = if (compat) runCompat(i.first, i.second, i.third, win) else runStream(i.first, i.second, i.third)
        // 流式图每次输出多少帧要跑一次才知道（标准档 35 / 省电档 55）
        if (!compat && outFrames == 0) { outFrames = (run(inputs(0, T)).size / UPP).coerceIn(XF + 1, T); windows++ }
        val len = if (compat) COMPAT_OUT else outFrames
        val step = len - XF
        val starts = ArrayList<Int>(); var f = 0
        while (f < nF) { starts += f; f += step }
        val out = FloatArray((nF + T) * UPP)
        val n = len * UPP; val xf = XF * UPP
        var prevTail: FloatArray? = null
        val nThr = parallelism.coerceIn(1, maxOf(1, starts.size))
        val pool = if (nThr > 1) java.util.concurrent.Executors.newFixedThreadPool(nThr) { r -> Thread(r, "filevc-synth").also { it.isDaemon = true } } else null
        try {
            // 按批提交，内存里最多 2 × nThr 个窗口的结果
            var next = 0
            val pending = java.util.ArrayDeque<java.util.concurrent.Future<FloatArray>>()
            fun submit() { val s0 = starts[next++]; pending.addLast(pool!!.submit<FloatArray> { run(inputs(s0, len)) }) }
            for ((idx, s0) in starts.withIndex()) {
                val y0 = if (pool == null) run(inputs(s0, len)) else {
                    while (next < starts.size && pending.size < 2 * nThr) submit()
                    try { pending.removeFirst().get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                }
                windows++
                val y = FileSegments.fit(y0, n)
                val o = s0 * UPP
                val tail = prevTail
                for (i in 0 until n) {
                    val at = o + i; if (at >= out.size) break
                    out[at] = if (tail != null && i < xf) tail[i] * (1f - (i + 0.5f) / xf) + y[i] * ((i + 0.5f) / xf) else y[i]
                }
                prevTail = y.copyOfRange(n - xf, n)
                progress(minOf(1f, (idx + 1).toFloat() / starts.size))
            }
        } finally { pool?.shutdownNow() }
        return out
    }

    private fun runStream(ph: FloatArray, pi: LongArray, pf: FloatArray): FloatArray {
        val n = T.toLong()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(ph), longArrayOf(1, n, (ph.size / T).toLong())).use { a ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(pi), longArrayOf(1, n)).use { b ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(pf), longArrayOf(1, n)).use { c ->
                    val ins = HashMap<String, OnnxTensor>(); ins["phone"] = a; ins["pitch"] = b; ins["pitchf"] = c
                    // 相位锁定改写版多一个 ph0 输入：文件模式不用相位锁定，给 0
                    var ph0: OnnxTensor? = null
                    if ("ph0" in synth.inputNames) { ph0 = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(0f)), longArrayOf(1, 1, 1)); ins["ph0"] = ph0 }
                    try {
                        synth.run(ins).use { r -> return (r.get(0) as OnnxTensor).floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } } }
                    } finally { ph0?.close() }
                }
            }
        }
    }

    private fun runCompat(ph: FloatArray, pi: LongArray, pf: FloatArray, win: Int): FloatArray {
        val n = win.toLong(); val d = (ph.size / win).toLong()
        val ins = LinkedHashMap<String, OnnxTensor>()
        try {
            ins["feats"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(ph), longArrayOf(1, n, d))
            ins["p_len"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(n)), longArrayOf(1))
            ins["pitch"] = OnnxTensor.createTensor(env, LongBuffer.wrap(pi), longArrayOf(1, n))
            ins["pitchf"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(pf), longArrayOf(1, n))
            if ("sid" in synth.inputNames) ins["sid"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(0)), longArrayOf(1))
            synth.run(ins).use { r ->
                val fb = (r.get(0) as OnnxTensor).floatBuffer
                val y = FloatArray(fb.remaining()).also { fb.get(it) }
                val hop = compatSr / 100
                val seg = y.copyOfRange(maxOf(0, y.size - (COMPAT_OUT + 8) * hop), y.size)
                val r48 = Resampler.convert(seg, compatSr, 48000)
                val want = COMPAT_OUT * UPP
                return if (r48.size >= want) r48.copyOfRange(r48.size - want, r48.size) else FloatArray(want - r48.size) + r48
            }
        } finally { ins.values.forEach { runCatching { it.close() } } }
    }

    // ------------------------------------------------------------------ 特征

    private fun runHubert(x: FloatArray): Array<FloatArray> {
        val inName = hubert.inputNames.first()
        val want = (if (emb == 256) "feat9" else "feat").takeIf { it in hubert.outputNames } ?: hubert.outputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, x.size.toLong())).use { tin ->
            hubert.run(mapOf(inName to tin), setOf(want)).use { res ->
                val o = res.get(0) as OnnxTensor
                val sh = (o.info as TensorInfo).shape
                val t = sh[1].toInt(); val d = sh[2].toInt()
                require(d == emb) { "HuBERT 输出 $d 维，与音色 $emb 维不符" }
                val flat = FloatArray(t * d); o.floatBuffer.get(flat)
                return Array(t) { i -> flat.copyOfRange(i * d, (i + 1) * d) }
            }
        }
    }

    private fun runF0(x: FloatArray): FloatArray {
        if (astra != null) { f0Used = "AstraF0 CPU"; return AstraF0File.f0(env, astra, x) }
        npuF0?.let { f ->
            val r = runCatching { f(x) }.getOrNull()
            if (r != null && r.size >= x.size / HOP16) { f0Used = "RMVPE NPU"; return r }
        }
        f0Used = "RMVPE CPU"
        return cpuF0(x)
    }

    /** CPU 会话整段 RMVPE（与句级管线 RvcPipeline 相同） */
    fun cpuF0(x: FloatArray): FloatArray {
        val rmvpe = rmvpe ?: return AstraF0File.f0(env, astra!!, x)
        val mel = Mel.logMel(x)
        val (flat, total) = Rmvpe.padMel(mel)
        val inName = rmvpe.inputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, mel.size.toLong(), total.toLong())).use { tin ->
            rmvpe.run(mapOf(inName to tin)).use { res ->
                val o = res.get(0) as OnnxTensor
                val dd = (o.info as TensorInfo).shape[2].toInt()
                val all = FloatArray(o.floatBuffer.remaining()); o.floatBuffer.get(all)
                return Rmvpe.decode(all, mel[0].size, dd)
            }
        }
    }

    private fun ms(t: Long) = (System.nanoTime() - t) / 1_000_000

    companion object {
        const val SR16 = 16000
        const val HOP16 = 160
        const val T = 100
        const val UPP = 480
        const val XF = 5
        const val COMPAT_WIN = 300
        const val COMPAT_OUT = 200

        /** 从元数据 JSON 文本里取一个整数字段（core 不依赖 org.json） */
        fun jsonInt(j: String?, key: String): Int? =
            j?.let { Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }

        /** 合成器特征维度：转换器写的元数据，没有就看 phone / feats 输入形状 */
        fun embOf(s: OrtSession): Int {
            for (k in listOf("micmask", "metadata")) runCatching {
                val j = s.metadata.customMetadata[k]
                val e = jsonInt(j, "embChannels") ?: 0; if (e == 256 || e == 768) return e
            }
            runCatching {
                val dd = ((s.inputInfo["phone"]?.info ?: s.inputInfo["feats"]?.info) as? TensorInfo)?.shape?.getOrNull(2)?.toInt() ?: 0
                if (dd == 256 || dd == 768) return dd
            }
            return 768
        }

        /**
         * 按固定窗口跑音高再拼起来（NPU 图是固定帧数的）：窗口 [winSamples] 个 16k 样本（对应 mel 帧数 wf），
         * 每窗两边各丢 [margin] 帧，只用中间部分；窗口步进 wf − 2·margin 帧。[run] 输入窗口音频、输出该窗口的 f0（wf 帧）。
         * 返回整段 f0（n/160+1 帧）。
         */
        fun windowedF0(x: FloatArray, winSamples: Int, margin: Int, run: (FloatArray) -> FloatArray): FloatArray {
            val total = x.size / HOP16 + 1
            val wf = winSamples / HOP16 + 1
            val hop = wf - 2 * margin
            require(hop > 0) { "窗口太短" }
            val out = FloatArray(total)
            var k = 0
            while (k * hop < total) {
                val ws = k * hop - margin             // 窗口起始帧（可为负）
                val s0 = ws * HOP16
                val w = FloatArray(winSamples) { i -> val j = s0 + i; if (j in x.indices) x[j] else 0f }
                val f = run(w)
                for (j in margin until margin + hop) {
                    val g = ws + j
                    if (g in 0 until total && j < f.size) out[g] = f[j]
                }
                k++
            }
            return out
        }
    }
}
