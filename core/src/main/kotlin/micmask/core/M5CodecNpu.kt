package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * M5 codec 的骁龙 NPU（QNN HTP，fp16）静态图 codec_npu4_fp16.onnx 的 CPU 侧输入（实验，2026-12-31，未真机验证）。
 *
 * 图由 tools/m5npu_make.py → m5npu_ropein.py → m5npu_kv4.py → m5npu_fp16.py 从 Lite 的 codec_decoder_cached.onnx 改出：
 * 码固定 [1,16,4]、past 固定 71 帧（= 窗口 72 − 1），KV 为 4 维 [16,16,71,64]（下标 2·层 + k/v，内存布局与原 6 维相同），
 * RoPE cos/sin 与注意力掩码作为 float 输入由这里算（fp16 下位置 × 频率精度不够，放图里 KV 会逐块漂移）。
 * 与 tools/m5npu_cmp.py `rope_inputs` 逐项一致（单测 M5NpuRopeTest，期望值由该函数生成）：
 *  - inv_freq_i = 10000^(−i/32)，i = 0..31；第 t 帧位置 pos = off + t；cos/sin[t] = [cos(pos·f), cos(pos·f)]（64 维，double 算后转 float）
 *  - 掩码 [4, 75]：第 j 个 key 的绝对位置 kpos = off − 71 + j，可见 ⇔ 0 ≤ pos − kpos < 72 且 kpos ≥ 0；可见 0，否则 −1e4
 */
object M5NpuRope {
    const val FRAMES = 4
    const val PAST = 71
    const val WINDOW = 72
    const val HALF = 32
    const val DIM = 64
    const val KEYS = PAST + FRAMES
    const val MASK_OFF = -1e4f
    val INV_FREQ = DoubleArray(HALF) { Math.pow(10000.0, -it / HALF.toDouble()) }

    /** cos / sin 各 [4 × 64]（即 [1,1,4,64] 展平），off = 这一块第一帧的绝对位置 */
    fun cosSin(off: Long, cos: FloatArray, sin: FloatArray) {
        require(cos.size == FRAMES * DIM && sin.size == FRAMES * DIM)
        for (t in 0 until FRAMES) {
            val pos = (off + t).toDouble()
            for (i in 0 until HALF) {
                val a = pos * INV_FREQ[i]
                val c = Math.cos(a).toFloat(); val s = Math.sin(a).toFloat()
                cos[t * DIM + i] = c; cos[t * DIM + HALF + i] = c
                sin[t * DIM + i] = s; sin[t * DIM + HALF + i] = s
            }
        }
    }

    /** 加性掩码 [4 × 75] */
    fun mask(off: Long, out: FloatArray) {
        require(out.size == FRAMES * KEYS)
        for (t in 0 until FRAMES) {
            val pos = off + t
            for (j in 0 until KEYS) {
                val kpos = off - PAST + j
                val d = pos - kpos
                out[t * KEYS + j] = if (d in 0 until WINDOW && kpos >= 0) 0f else MASK_OFF
            }
        }
    }
}

/**
 * NPU codec 会话（[session] 由宿主建好：QNN EP、整图禁回退、上下文缓存）。每次合成用 [newRun] 开一份状态。
 * 输入：codes int64 [1,16,4]、past [16,16,71,64]、conv_0..20、rope_cos / rope_sin [1,1,4,64]、attn_mask [4,75]；
 * 输出：audio [1,1,7680]、present、next_conv_0..20（形状同输入）。卷积状态形状从会话的输入信息读。
 */
class M5CodecNpu(private val env: OrtEnvironment, val session: OrtSession) : M5NpuCodec {
    override val kind: String get() = KIND

    companion object {
        const val KIND = "npu-qnn"
        const val CODES = "codes"
        const val PAST = "past"
        const val COS = "rope_cos"
        const val SIN = "rope_sin"
        const val MASK = "attn_mask"
        const val AUDIO = "audio"
        const val PRESENT = "present"
        const val CONV_STATES = 21
        val KV_SHAPE = longArrayOf(16, 16, M5NpuRope.PAST.toLong(), 64)
    }

    private val convShapes: List<LongArray>
    private val outIndex: IntArray   // [audio, present, next_conv_0..20] 在输出里的下标

    init {
        val info = session.inputInfo
        fun shape(n: String): LongArray = ((info[n] ?: throw IllegalArgumentException("NPU codec 缺输入 $n")).info as TensorInfo).shape
        require(shape(CODES).contentEquals(longArrayOf(1, M5Engine.CODEBOOKS.toLong(), M5NpuRope.FRAMES.toLong()))) { "codes 形状 ${shape(CODES).toList()}" }
        require(shape(PAST).contentEquals(KV_SHAPE)) { "past 形状 ${shape(PAST).toList()}" }
        require(shape(MASK).contentEquals(longArrayOf(M5NpuRope.FRAMES.toLong(), M5NpuRope.KEYS.toLong()))) { "attn_mask 形状 ${shape(MASK).toList()}" }
        shape(COS); shape(SIN)
        convShapes = (0 until CONV_STATES).map { shape("conv_$it") }
        val outs = session.outputNames.toList()
        outIndex = (listOf(AUDIO, PRESENT) + (0 until CONV_STATES).map { "next_conv_$it" })
            .map { n -> outs.indexOf(n).also { require(it >= 0) { "NPU codec 缺输出 $n" } } }.toIntArray()
    }

    override fun newRun(): Run = Run()

    /** 一次合成的状态。不是线程安全的，一次合成内按顺序调用（与 CPU codec 一样在 codec 线程上） */
    inner class Run : M5NpuCodec.Run {
        private var off = 0L
        private var prev: OrtSession.Result? = null
        private val init: List<OnnxTensor> = ArrayList<OnnxTensor>().also { l ->
            l += OnnxTensor.createTensor(env, FloatBuffer.allocate(KV_SHAPE.fold(1L) { a, b -> a * b }.toInt()), KV_SHAPE)
            for (s in convShapes) l += OnnxTensor.createTensor(env, FloatBuffer.allocate(s.fold(1L) { a, b -> a * b }.toInt()), s)
        }
        private val cos = FloatArray(M5NpuRope.FRAMES * M5NpuRope.DIM)
        private val sin = FloatArray(M5NpuRope.FRAMES * M5NpuRope.DIM)
        private val mask = FloatArray(M5NpuRope.FRAMES * M5NpuRope.KEYS)

        /**
         * 解码 codes[from, from+n) 帧（帧优先，每帧 16 码）→ n·1920 样本。n < 4 只允许在最后一块（尾部补 0 码，只取前 n 帧的样本；
         * codec 因果，前 n 帧输出不受补的码影响（推断：CPU 图按任意块长流式与整段逐样本相同），之后状态作废）。
         */
        override fun run(codes: IntArray, from: Int, n: Int, last: Boolean): FloatArray {
            require(n in 1..M5NpuRope.FRAMES) { "NPU codec 每块 1–4 帧，实为 $n" }
            require(n == M5NpuRope.FRAMES || last) { "NPU codec 只有最后一块可以不足 4 帧（$n）" }
            val fr = M5NpuRope.FRAMES
            val c = LongArray(M5Engine.CODEBOOKS * fr)
            for (t in 0 until n) for (k in 0 until M5Engine.CODEBOOKS) c[k * fr + t] = codes[(from + t) * M5Engine.CODEBOOKS + k].toLong()
            M5NpuRope.cosSin(off, cos, sin); M5NpuRope.mask(off, mask)
            val states: List<OnnxTensor> = prev?.let { p -> (1 until outIndex.size).map { p.get(outIndex[it]) as OnnxTensor } } ?: init
            val small = ArrayList<OnnxTensor>(4)
            val r = try {
                val feed = LinkedHashMap<String, OnnxTensor>()
                feed[CODES] = OnnxTensor.createTensor(env, LongBuffer.wrap(c), longArrayOf(1, M5Engine.CODEBOOKS.toLong(), fr.toLong())).also { small += it }
                feed[PAST] = states[0]
                for (k in 0 until CONV_STATES) feed["conv_$k"] = states[1 + k]
                val rs = longArrayOf(1, 1, fr.toLong(), M5NpuRope.DIM.toLong())
                feed[COS] = OnnxTensor.createTensor(env, FloatBuffer.wrap(cos), rs).also { small += it }
                feed[SIN] = OnnxTensor.createTensor(env, FloatBuffer.wrap(sin), rs).also { small += it }
                feed[MASK] = OnnxTensor.createTensor(env, FloatBuffer.wrap(mask), longArrayOf(fr.toLong(), M5NpuRope.KEYS.toLong())).also { small += it }
                session.run(feed)
            } finally { small.forEach { runCatching { it.close() } } }
            prev?.close() ?: init.forEach { it.close() }
            prev = r
            off += fr
            val fb = (r.get(outIndex[0]) as OnnxTensor).floatBuffer
            val all = FloatArray(fb.remaining()).also { fb.get(it) }
            return if (n == fr) all else all.copyOf(n * M5Engine.HOP)
        }

        override fun close() { prev?.close() ?: init.forEach { runCatching { it.close() } }; prev = null }
    }

    override fun close() { runCatching { session.close() } }
}
