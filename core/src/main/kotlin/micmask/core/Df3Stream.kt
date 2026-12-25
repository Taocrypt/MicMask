package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer

/**
 * DeepFilterNet3 流式降噪（48 kHz 全频带，实验）。
 *
 * 模型：DeepFilterNet v0.5.6 发布的 checkpoint（model_120.ckpt.best，MIT / Apache-2.0，© Hendrik Schröter），
 * 用 maxwhipw/marmalade-stt-android 的 tools/df3-export（Apache-2.0）导出成一张有状态的 ONNX 图：
 *   输入 audio [n]（48 kHz，整 480 样本帧）、state [31240]（全 0 = 新流）、atten_lim_db [1]
 *   输出 enhanced [n]、new_state [31240]、lsnr
 * STFT / ERB 特征 / 三个网络 / deep filter / 衰减上限都在图里，宿主只管喂帧、传状态。
 * 图自身延迟 [GRAPH_DELAY] = 1440 样本（30 ms：STFT 480 + 两帧前瞻）。
 *
 * [process] 原地处理任意长度：凑满 480 的整数倍就推理，输出队列不够时在最前面补零（只在块长不是 480 倍数时发生一次，
 * 之后延迟固定）。总延迟 = 1440 + 补零量，见 [delaySamples]。非线程安全：一条线程一个实例。
 */
class Df3Stream(private val env: OrtEnvironment, file: File, threads: Int = 1) : AutoCloseable {
    companion object {
        const val SR = 48_000
        const val HOP = 480
        const val STATE = 31_240
        const val GRAPH_DELAY = 1440
        const val FILE = "df3_stream.onnx"
        /** 一次推理最多帧数（每次调用有固定开销，Pixel 6a 上 10 帧一批约 4–5 ms / 100 ms） */
        private const val MAX_FRAMES = 20
    }

    private val session: OrtSession = env.createSession(file.absolutePath, OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads); setInterOpNumThreads(1)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    })
    private val nIn = session.inputNames.toList()
    private val inAudio = nIn.firstOrNull { it.contains("audio") } ?: nIn[0]
    private val inState = nIn.firstOrNull { it.contains("state") } ?: nIn[1]
    private val inLim = nIn.firstOrNull { it.contains("atten") || it.contains("lim") } ?: nIn[2]

    /** 衰减上限（dB）：100 = 不限；调小保留更多原声底噪、少「水声」 */
    @Volatile var attenLimDb = 100f
    private var state = FloatArray(STATE)
    private var inQ = FloatArray(HOP * MAX_FRAMES * 2); private var inN = 0
    private var outQ = FloatArray(HOP * MAX_FRAMES * 4); private var outN = 0
    /** 为凑齐输出在最前面补过的零（样本） */
    var padded = 0; private set
    val delaySamples get() = GRAPH_DELAY + padded
    val delayMs get() = delaySamples * 1000 / SR
    /** 最近一次推理的 lsnr（模型估的局部信噪比，dB） */
    var lsnr = 0f; private set
    var frames = 0L; private set

    fun reset() { state = FloatArray(STATE); inN = 0; outN = 0; padded = 0 }

    private fun grow(a: FloatArray, need: Int) = if (a.size >= need) a else a.copyOf(maxOf(need, a.size * 2))

    /** 原地处理 x[off, off+n)。输出比输入晚 [delaySamples] 个样本 */
    fun process(x: FloatArray, off: Int = 0, n: Int = x.size) {
        inQ = grow(inQ, inN + n)
        System.arraycopy(x, off, inQ, inN, n); inN += n
        var used = 0
        while (inN - used >= HOP) {
            val k = minOf((inN - used) / HOP, MAX_FRAMES) * HOP
            run(inQ, used, k); used += k
        }
        if (used > 0) { System.arraycopy(inQ, used, inQ, 0, inN - used); inN -= used }
        if (outN < n) {      // 只有块长不是 480 倍数时：最前面补零，之后延迟固定
            val pad = n - outN
            outQ = grow(outQ, outN + pad)
            System.arraycopy(outQ, 0, outQ, pad, outN); java.util.Arrays.fill(outQ, 0, pad, 0f)
            outN += pad; padded += pad
        }
        System.arraycopy(outQ, 0, x, off, n)
        System.arraycopy(outQ, n, outQ, 0, outN - n); outN -= n
    }

    private fun run(src: FloatArray, from: Int, len: Int) {
        val a = OnnxTensor.createTensor(env, FloatBuffer.wrap(src, from, len), longArrayOf(len.toLong()))
        val s = OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(STATE.toLong()))
        val l = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(attenLimDb)), longArrayOf(1))
        try {
            session.run(mapOf(inAudio to a, inState to s, inLim to l)).use { r ->
                val y = (r.get(0) as OnnxTensor).floatBuffer
                val ns = (r.get(1) as OnnxTensor).floatBuffer
                outQ = grow(outQ, outN + len)
                var bad = false
                for (i in 0 until len) { val v = y.get(i); if (!v.isFinite()) bad = true; outQ[outN + i] = v }
                if (bad) { System.arraycopy(src, from, outQ, outN, len); state = FloatArray(STATE) }    // 出非有限值：本批用原声、状态清零
                else { val st = FloatArray(STATE); ns.get(st); state = st }
                outN += len
                if (r.size() > 2) runCatching { lsnr = (r.get(2) as OnnxTensor).floatBuffer.get(0) }
            }
        } finally { a.close(); s.close(); l.close() }
        frames += len / HOP
    }

    override fun close() { runCatching { session.close() } }
}
