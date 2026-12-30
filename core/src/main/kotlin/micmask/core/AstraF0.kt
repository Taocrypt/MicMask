package micmask.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * AstraF0（KdaiP/AstraF0，PyPI astraf0 0.1.0，MIT）的 log-mel 前端，逐项对齐 astraf0.mel.MelFrontend：
 *  - 16 kHz 单声道，n_fft 1024、hop 160、periodic 汉宁窗，torch.stft(center=True, pad_mode="reflect")
 *  - 128 个 Slaney 刻度梅尔带 + slaney 面积归一化，20–8000 Hz
 *    （= torchaudio.functional.melscale_fbanks(513, 20, 8000, 128, 16000, "slaney", "slaney")）
 *  - 幅度 sqrt(re²+im²+1e-6)，ln(max(·,1e-5))
 *  - 帧数 1+N/160（与 RMVPE 同一帧网格，1.02 s 窗口 103 帧），不补到 32 的倍数
 *  - 输出按 [128][T] 频率在前展平（模型输入 mel [1,128,T]）
 * 与 RMVPE 的 [Mel]（HTK 30–8000、无 eps）和 [FcpeMel]（fmin 0、不居中、eps 1e-9）都不能混用：
 * 喂 RMVPE 的 mel 进 AstraF0，只有约 0.5% 的帧音高在 50 音分以内。
 */
object AstraMel {
    const val SR = 16000
    const val N_FFT = 1024
    const val HOP = 160
    const val N_MELS = 128
    const val FMIN = 20.0
    const val FMAX = 8000.0
    private const val BINS = N_FFT / 2 + 1
    private const val CLAMP = 1e-5
    private const val EPS = 1e-6

    fun frames(n: Int) = n / HOP + 1

    private class Sparse(val start: IntArray, val weights: Array<DoubleArray>)

    private val hann: DoubleArray by lazy { DoubleArray(N_FFT) { 0.5 - 0.5 * cos(2.0 * PI * it / N_FFT) } }

    // torchaudio _hz_to_mel / _mel_to_hz（mel_scale="slaney"）
    private const val F_SP = 200.0 / 3
    private const val MIN_LOG_HZ = 1000.0
    private const val MIN_LOG_MEL = MIN_LOG_HZ / F_SP
    private val LOGSTEP = ln(6.4) / 27.0
    private fun hzToMel(f: Double) = if (f >= MIN_LOG_HZ) MIN_LOG_MEL + ln(f / MIN_LOG_HZ) / LOGSTEP else f / F_SP
    private fun melToHz(m: Double) = if (m >= MIN_LOG_MEL) MIN_LOG_HZ * exp(LOGSTEP * (m - MIN_LOG_MEL)) else F_SP * m

    private val fb: Sparse by lazy {
        val allFreqs = DoubleArray(BINS) { it * (SR / 2.0) / (BINS - 1) }
        val nb = N_MELS + 2
        val lo = hzToMel(FMIN); val hi = hzToMel(FMAX)
        val fPts = DoubleArray(nb) { melToHz(lo + (hi - lo) * it / (nb - 1)) }
        val fDiff = DoubleArray(nb - 1) { fPts[it + 1] - fPts[it] }
        val start = IntArray(N_MELS); val w = Array(N_MELS) { DoubleArray(0) }
        for (m in 0 until N_MELS) {
            var first = -1; var last = -1
            val v = DoubleArray(BINS) { k ->
                val down = (allFreqs[k] - fPts[m]) / fDiff[m]
                val up = (fPts[m + 2] - allFreqs[k]) / fDiff[m + 1]
                max(0.0, min(down, up))
            }
            for (k in 0 until BINS) if (v[k] > 0.0) { if (first < 0) first = k; last = k }
            if (first < 0) continue
            val en = 2.0 / (fPts[m + 2] - fPts[m])
            start[m] = first
            w[m] = DoubleArray(last - first + 1) { v[first + it] * en }
        }
        Sparse(start, w)
    }

    /** 测试用：稠密滤波器组 [128][513] */
    internal fun denseFilterbank(): Array<DoubleArray> = Array(N_MELS) { m ->
        DoubleArray(BINS).also { row -> fb.weights[m].copyInto(row, fb.start[m]) }
    }

    /** torch F.pad(mode="reflect")：边界样本不重复 */
    private fun reflect(i: Int, n: Int): Int {
        var k = i
        while (k < 0 || k >= n) { if (k < 0) k = -k; if (k >= n) k = 2 * (n - 1) - k }
        return k
    }

    /** 16 kHz 单声道 → log-mel，按 [128][T] 展平（T = [frames]） */
    fun logMel(x: FloatArray): FloatArray = calculate(x, null, IntRange.EMPTY, 0)

    /** 一个特征线程独占。返回的谱只读，下次借用前读完。 */
    class Sliding {
        private var input = FloatArray(0)
        private var spectrum: FloatArray? = null
        private var scratch: Scratch? = null

        fun reset() { spectrum = null; input = FloatArray(0) }

        /** 返回的谱就是内部缓冲：同一线程下次借用前读完 */
        fun borrowLogMel(x: FloatArray, advance: Int): FloatArray {
            val size = frames(x.size) * N_MELS
            val work = scratch?.takeIf { it.out.size == size } ?: Scratch(size).also { scratch = it }
            // 居中 STFT：每帧读 [center-512, center+511]；按降采样后的 PCM 逐位核对（门限 / 降噪改了也不会错用）
            val shared = matchingInteriorFrames(input, x, advance, HOP, N_FFT / 2, N_FFT / 2 - 1)
            // previous 与 work.out 可能是同一缓冲：每行内 copyInto 是 memmove 语义，往前搬安全
            val next = calculate(x, spectrum?.takeIf { it.size == size }, shared, advance / HOP, work)
            if (input.size != x.size) input = FloatArray(x.size)
            x.copyInto(input)
            spectrum = next
            return next
        }
    }

    private class Scratch(size: Int) {
        val out = FloatArray(size)
        val re = DoubleArray(N_FFT)
        val im = DoubleArray(N_FFT)
    }

    private fun calculate(x0: FloatArray, previous: FloatArray?, shared: IntRange, shift: Int,
                          work: Scratch? = null): FloatArray {
        val t = frames(x0.size)
        require(x0.size > 0) { "音频太短" }
        // astraf0：长度 ≤ n_fft/2 时右补零到 n_fft/2+1（reflect 填充要求），输出再截回 1+N/160 帧
        val x = if (x0.size <= N_FFT / 2) x0.copyOf(N_FFT / 2 + 1) else x0
        val n = x.size
        val out = work?.out ?: FloatArray(t * N_MELS)
        if (previous != null && !shared.isEmpty()) {
            // [128][T]：逐行复制
            for (m in 0 until N_MELS) {
                val o = m * t
                previous.copyInto(out, o + shared.first, o + shared.first + shift, o + shared.last + shift + 1)
            }
        }
        val re = work?.re ?: DoubleArray(N_FFT)
        val im = work?.im ?: DoubleArray(N_FFT)
        val window = hann
        val f = fb
        val pad = N_FFT / 2
        for (fr in 0 until t) {
            if (fr in shared) continue
            val base = fr * HOP - pad
            for (i in 0 until N_FFT) {
                val j = base + i
                val s = if (j in 0 until n) x[j] else x[reflect(j, n)]
                re[i] = s.toDouble() * window[i]; im[i] = 0.0
            }
            Fft.fft(re, im)
            for (b in 0 until BINS) re[b] = sqrt(re[b] * re[b] + im[b] * im[b] + EPS)
            for (m in 0 until N_MELS) {
                val row = f.weights[m]
                val idx = m * t + fr
                if (row.isEmpty()) { out[idx] = ln(CLAMP).toFloat(); continue }
                val s0 = f.start[m]
                var acc = 0.0
                for (k in row.indices) acc += row[k] * re[s0 + k]
                out[idx] = ln(max(acc, CLAMP)).toFloat()
            }
        }
        return out
    }
}

/** AstraF0 概率 [T][360]（模型输出已过 sigmoid）→ f0（Hz，0 = 清音）；argmax ±4 格加权平均音分，同 astraf0 包 / RVC local average */
object AstraF0 {
    const val N_CLASS = 360
    /** astraf0 包默认阈值 */
    const val THRESH = 0.06f
    /** 模型文件名（模型仓库清单 pitch 段） */
    const val FILE = "astraf0_fp32.onnx"
    const val INPUT = "mel"

    /** cent 表：linspace(1200·log2(3.27), 1200·log2(197.55), 360) */
    private const val CENTS_A = 2051.1487628680297
    private const val CENTS_STEP = 19.777548970585904
    private val cents = DoubleArray(N_CLASS) { CENTS_A + CENTS_STEP * it }

    /**
     * [prob] 按 [T][stride] 展平（stride ≥ 360）；峰值 ≤ [thr] 判清音；±4 格越界时截断窗口（不补边）。
     * [conf] 非空时写入每帧峰值。
     */
    fun decode(prob: FloatArray, t: Int, thr: Float = THRESH, stride: Int = N_CLASS, conf: FloatArray? = null): FloatArray {
        require(stride >= N_CLASS && t.toLong() * stride <= prob.size)
        val c = cents
        val f0 = FloatArray(t)
        for (f in 0 until t) {
            val o = f * stride
            var best = 0; var bv = prob[o]
            for (i in 1 until N_CLASS) if (prob[o + i] > bv) { bv = prob[o + i]; best = i }
            if (conf != null) conf[f] = bv
            if (bv <= thr) continue
            var ps = 0.0; var ws = 0.0
            for (i in max(0, best - 4)..min(N_CLASS - 1, best + 4)) {
                val s = prob[o + i].toDouble()
                ps += s * c[i]; ws += s
            }
            if (ws <= 0.0 || ps.isNaN()) continue
            f0[f] = (10.0 * 2.0.pow(ps / ws / 1200.0)).toFloat()
        }
        return f0
    }
}

/**
 * 整段（文件变声）AstraF0：对齐 astraf0 包 AstraF0.forward 的分块方式——每块 [CHUNK] 帧，两边各带 [CONTEXT] 帧上下文
 * （块边界处 mel 照样居中 reflect），只取块内帧。返回 f0（n/160+1 帧，Hz，0 = 清音）。
 * 会话输入 mel [1,128,T]（T 可变）→ prob [1,T,360]。
 */
object AstraF0File {
    const val CHUNK = 1600
    const val CONTEXT = 296

    fun f0(env: ai.onnxruntime.OrtEnvironment, s: ai.onnxruntime.OrtSession, x: FloatArray, thr: Float = AstraF0.THRESH,
           checkCancel: () -> Unit = {}): FloatArray {
        val hop = AstraMel.HOP
        val length = AstraMel.frames(x.size)
        val out = FloatArray(length)
        val inName = s.inputNames.firstOrNull { it == AstraF0.INPUT } ?: s.inputNames.first()
        var start = 0
        while (start < length) {
            checkCancel()
            val end = minOf(start + CHUNK, length)
            val left = maxOf(0, start - CONTEXT)
            val a = left * hop; val b = minOf(x.size, (end + CONTEXT) * hop)
            val chunk = x.copyOfRange(a, b)
            val t = AstraMel.frames(chunk.size)
            val mel = AstraMel.logMel(chunk)
            val prob = run(env, s, inName, mel, t)
            val f = AstraF0.decode(prob, t, thr)
            for (i in start until end) { val j = i - left; if (j < t) out[i] = f[j] }
            start = end
        }
        return out
    }

    /** mel 按 [128][t] 展平 → prob 按 [t][360] 展平 */
    fun run(env: ai.onnxruntime.OrtEnvironment, s: ai.onnxruntime.OrtSession, inName: String, mel: FloatArray, t: Int): FloatArray =
        ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(mel), longArrayOf(1, AstraMel.N_MELS.toLong(), t.toLong())).use { tin ->
            s.run(mapOf(inName to tin)).use { res ->
                val o = res.get(0) as ai.onnxruntime.OnnxTensor
                val fb = o.floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }.also { require(it.size >= t * AstraF0.N_CLASS) { "AstraF0 输出形状不对" } }
            }
        }
}
