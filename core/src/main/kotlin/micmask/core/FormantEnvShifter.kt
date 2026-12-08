package micmask.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 流式共振峰移相器（真包络 warp，实验）：只挪共振峰，不动音高与时长。
 *
 * 思路（参考 RVC 增强功能包「共振峰独立调节」的算法说明与参数，Kotlin 独立实现）：
 *  - STFT：Hann 窗，帧移 hop、窗长 nFft，分析和合成各乘一次窗；重叠相加的分母按窗平方逐相位精确折叠累加，
 *    对任意 (nFft, hop) 都是完备重建，不靠 COLA 常数（常数分母在比值非整数时会留下 1/hop 的周期起伏 =「电音」）。
 *  - 真包络：log|X| 做倒谱低通（保留倒谱 0..lifter 阶）；迭代 [iters] 轮，每轮先把谱谷抬到上一轮包络
 *    （max(log|X|, env)）再低通，曲线逐轮爬到谐波峰的包络线上。单次倒谱会落在谐波谷上、随音高抖动。
 *  - 搬动：env'(f) = env(f/α)，α = 2^(半音/12)；每个 bin 乘 exp(env' − env)，相位与激励（谐波结构）原样保留 → 基频不变。
 *    再减去 (env' − env) 的平均值，让整体响度不变（声源倾斜被一起搬走会造成十几 dB 的整体增益变化）；
 *    若这一帧能量仍然变大（能量集中的频段被抬高），整帧压回原能量（只压不抬），避免削波。
 *  - 往下搬（α<1）时 f/α 会越过 Nyquist：只在会越界的那段（0.7·α·Nyquist ~ α·Nyquist）用升余弦把偏移收到 0，
 *    以上原样不动，高频（齿音、清辅音）不会被冻成一条平线。往上搬不越界，与纯 f/α 一致。
 *  - 帧间包络平滑 [smooth]（一阶递归），压单帧估计抖动。
 *
 * 48 kHz 默认参数：hop = 480（10 ms，等于 RVC 的 UPP，LiveRvc 的块长都是它的整数倍 → 不多一个帧移的缓冲延迟），
 * nFft = 1920（4×hop，40 ms 窗，与参考包 1600/400 @40k 同为 40 ms、重叠比 4），lifter = 48（倒谱 1 ms，
 * 与参考包 40 @40k 同一个倒谱时间），迭代 20 轮，平滑 0.6。算法延迟 = nFft − hop = 1440 样本 = 30 ms。
 * 1920 不是 2 的幂，用 [MixedFft]（基数 4/2/3/5）。若取 2048/512：可用纯 radix-2，但帧移 10.67 ms 与块长
 * （480 的倍数）不对齐，要多垫一个帧移才能保证每块都有足够输出，延迟变成 2048 = 42.7 ms，且帧率不变时每帧更贵；
 * 取 2048/480 则重叠比 4.27 非整数（靠精确分母仍可完备重建），延迟 32.7 ms、FFT 每次约贵 7%，收益不明显。
 *
 * 状态机：
 *  - 旁路（初始 / [reset] 后）：半音 ≈ 0 时输出逐样本等于输入，不做任何变换（只把输入记进一个环形历史，为切入做准备）。
 *  - 切入：半音离开 0 时，用历史补算重叠的前几帧，输出在一个帧移内从直通交叉淡化到「延迟 30 ms 的处理信号」。
 *  - 运行中半音回到 0：先按纯延迟直通（不做 FFT），等到这一块和待输出的延迟段都安静（< −60 dBFS）时直接切回旁路；
 *    一直不安静的话 1 s 后交叉淡化切回。
 * 不是线程安全的：在同一个线程里调 [process] / [reset]；[setSemitones] 可在任意线程调（下一块生效）。
 */
class FormantEnvShifter(
    val sampleRate: Int = 48000,
    val hop: Int = sampleRate / 100,
    val nFft: Int = hop * 4,
    val lifter: Int = (sampleRate / 1000.0).roundToInt().coerceAtLeast(8),
    val iters: Int = 20,
    val smooth: Double = 0.6,
) {
    init {
        require(hop in 1..nFft && nFft % 4 == 0) { "nFft 必须是 4 的倍数且 ≥ hop" }
        require(lifter in 1 until nFft / 4)
    }

    companion object {
        /** |半音| 小于它视为 0（旁路） */
        const val BYPASS_EPS = 0.05f
        const val MAX_SEMIS = 12f
        /** 单 bin 增益上限 ±24 dB（防止包络估计异常时炸音） */
        private const val GAIN_LIM = 24.0 / 20.0 * 2.302585092994046
        private const val QUIET = 1e-3f
    }

    private val m = nFft / 2
    private val nb = m + 1
    /** 运行中的固定延迟（样本）；块长是 hop 的整数倍时就是它 */
    val latencySamples: Int get() = nFft - hop + extraDelay
    val latencyMs: Float get() = latencySamples * 1000f / sampleRate

    private val win = DoubleArray(nFft) { 0.5 - 0.5 * cos(2.0 * PI * it / nFft) }
    private val win2 = DoubleArray(nFft) { win[it] * win[it] }
    private val den = DoubleArray(hop).also { d ->
        var i = 0
        while (i < nFft) { for (k in 0 until minOf(hop, nFft - i)) d[k] += win2[i + k]; i += hop }
        for (k in d.indices) if (d[k] < 1e-8) d[k] = 1e-8
    }
    /** 切入时要补算的历史帧数：与「尚未提交的输出段」重叠的过去帧 */
    private val primeFrames = (nFft - hop + hop - 1) / hop

    private val rfft = RealFft(nFft)
    private val dct = Dct1(m)

    // 输入环形历史（旁路时也写，切入时补算用）
    private val ringSize = Integer.highestOneBit(nFft + primeFrames * hop + hop) shl 1
    private val ring = FloatArray(ringSize)
    private val mask = ringSize - 1
    private var total = 0L

    // 运行状态
    private enum class Mode { BYPASS, ACTIVE }
    private var mode = Mode.BYPASS
    private var nextEnd = 0L
    private val acc = DoubleArray(nFft)
    private var outQ = FloatArray(Integer.highestOneBit(nFft) shl 2)
    private var qHead = 0
    private var qLen = 0
    private var extraDelay = 0
    private var identityHeld = 0L

    // 每帧工作区（不在帧里分配）
    private val fr = DoubleArray(nFft)
    private val sRe = DoubleArray(nb)
    private val sIm = DoubleArray(nb)
    private val lm = DoubleArray(nb)
    private val env = DoubleArray(nb)
    private val tmp = DoubleArray(nb)
    private val cep = DoubleArray(nb)
    private val envPrev = DoubleArray(nb)
    private var envPrevOk = false
    private val nenv = DoubleArray(nb)
    private val wI0 = IntArray(nb)
    private val wFr = DoubleArray(nb)
    private var warpAlpha = Double.NaN
    private val xf = FloatArray(hop) { (0.5 - 0.5 * cos(PI * (it + 0.5) / hop)).toFloat() }

    @Volatile private var target = 0f
    /** 运行中实际使用的半音（块开始时取 [target]） */
    var semitones = 0f; private set
    /** 是否不在旁路（输出带 [latencySamples] 的延迟） */
    val active: Boolean get() = mode == Mode.ACTIVE
    /** 累计算过的帧数（含纯延迟帧） / 输出欠账次数（块长不是 hop 整数倍时可能发生，延迟随之增加） */
    var frames = 0L; private set
    var underflows = 0L; private set

    fun setSemitones(st: Float) { target = if (st.isNaN()) 0f else st.coerceIn(-MAX_SEMIS, MAX_SEMIS) }

    /** 回到旁路、清空所有状态（停止 / 重新开始变声时调用） */
    fun reset() {
        mode = Mode.BYPASS; total = 0L; nextEnd = 0L
        ring.fill(0f); acc.fill(0.0); qHead = 0; qLen = 0; extraDelay = 0; identityHeld = 0L
        envPrevOk = false; semitones = 0f
    }

    /** 原地处理 buf[off, off+len)；输出与输入等长 */
    fun process(buf: FloatArray, off: Int = 0, len: Int = buf.size - off) {
        if (len <= 0) return
        val st = target
        val identity = abs(st) < BYPASS_EPS
        if (mode == Mode.BYPASS) {
            if (identity) { record(buf, off, len); return }
            semitones = st; prepareWarp(st)
            activate()
            val y = runActive(buf, off, len, false)
            // 一个帧移内从直通淡到处理信号
            val n = minOf(hop, len)
            for (i in 0 until len) buf[off + i] = if (i < n) fin(buf[off + i]) * (1f - xf[i * hop / n]) + y[i] * xf[i * hop / n] else y[i]
            return
        }
        // ACTIVE
        semitones = if (identity) 0f else st
        if (!identity) { identityHeld = 0L; prepareWarp(st); val y = runActive(buf, off, len, false); System.arraycopy(y, 0, buf, off, len); return }
        // 半音回到 0：找安静点切回旁路
        if (quiet(buf, off, len)) { record(buf, off, len); toBypass(); return }
        val y = runActive(buf, off, len, true)
        identityHeld += len
        if (identityHeld >= sampleRate) {
            val n = minOf(hop, len)
            for (i in 0 until len) buf[off + i] = if (i < n) y[i] * (1f - xf[i * hop / n]) + fin(buf[off + i]) * xf[i * hop / n] else buf[off + i]
            toBypass()
        } else System.arraycopy(y, 0, buf, off, len)
    }

    // ---------------------------------------------------------------- 内部

    private fun fin(v: Float) = if (v.isNaN() || v.isInfinite()) 0f else v

    private fun record(buf: FloatArray, off: Int, len: Int) {
        var p = (total and mask.toLong()).toInt()
        for (i in 0 until len) { val v = buf[off + i]; ring[p] = fin(v); p = (p + 1) and mask }
        total += len
    }

    private fun toBypass() {
        mode = Mode.BYPASS; acc.fill(0.0); qHead = 0; qLen = 0; extraDelay = 0; identityHeld = 0L; envPrevOk = false
    }

    /** 切入：用历史补算与未提交输出段重叠的过去帧（它们自己的提交丢弃——那段已经直通播过了） */
    private fun activate() {
        mode = Mode.ACTIVE; acc.fill(0.0); qHead = 0; qLen = 0; extraDelay = 0; identityHeld = 0L; envPrevOk = false
        for (j in primeFrames - 1 downTo 0) {
            val e = total - j.toLong() * hop
            computeFrame(e, false)
            shiftAcc(null)
        }
        nextEnd = total + hop
    }

    /** 只在旁路 → 处理切换后的那一块里，输出段要比现在早 latency 开始 */
    private var yBuf = FloatArray(0)

    private fun runActive(buf: FloatArray, off: Int, len: Int, identity: Boolean): FloatArray {
        var i = 0
        while (i < len) {
            val need = (nextEnd - total).toInt()
            val take = minOf(need, len - i)
            record(buf, off + i, take)
            i += take
            if (total == nextEnd) {
                computeFrame(nextEnd, identity)
                shiftAcc(this)
                nextEnd += hop
            }
        }
        if (yBuf.size < len) yBuf = FloatArray(len)
        if (qLen < len) {
            // 欠账：块长不是帧移整数倍。前面补零，延迟永久增加这么多（之后不再欠）
            val miss = len - qLen
            underflows++; extraDelay += miss
            for (k in 0 until miss) yBuf[k] = 0f
            pop(yBuf, miss, qLen)
        } else pop(yBuf, 0, len)
        return yBuf
    }

    private fun pop(dst: FloatArray, at: Int, n: Int) {
        val cap = outQ.size
        for (k in 0 until n) { dst[at + k] = outQ[qHead]; qHead = (qHead + 1) % cap }
        qLen -= n
    }

    /** 提交 acc 最前面的一个帧移并左移；sink 为 null 时丢弃（补算历史帧） */
    private fun shiftAcc(sink: FormantEnvShifter?) {
        if (sink != null) {
            if (qLen + hop > outQ.size) growQ(qLen + hop)
            val cap = outQ.size
            var p = (qHead + qLen) % cap
            for (k in 0 until hop) {
                val v = (acc[k] / den[k]).toFloat()
                outQ[p] = if (v.isNaN()) 0f else v
                p = (p + 1) % cap
            }
            qLen += hop
        }
        System.arraycopy(acc, hop, acc, 0, nFft - hop)
        java.util.Arrays.fill(acc, nFft - hop, nFft, 0.0)
    }

    private fun growQ(need: Int) {
        var c = outQ.size; while (c < need) c = c shl 1
        val q = FloatArray(c)
        for (k in 0 until qLen) q[k] = outQ[(qHead + k) % outQ.size]
        outQ = q; qHead = 0
    }

    private fun quiet(buf: FloatArray, off: Int, len: Int): Boolean {
        for (i in 0 until len) if (abs(buf[off + i]) > QUIET) return false
        // 待输出的延迟段（输入历史里最近 latency 个样本）与 OLA 累积也要安静
        val d = minOf(latencySamples.toLong(), total).toInt()
        var p = ((total - d) and mask.toLong()).toInt()
        for (k in 0 until d) { if (abs(ring[p]) > QUIET) return false; p = (p + 1) and mask }
        for (k in 0 until qLen) if (abs(outQ[(qHead + k) % outQ.size]) > QUIET) return false
        return true
    }

    /** 半音 → 每个 bin 的包络取样位置（α 变了才重算） */
    private fun prepareWarp(st: Float) {
        val alpha = 2.0.pow(st / 12.0)
        if (alpha == warpAlpha) return
        warpAlpha = alpha
        val lnA = ln(alpha)
        for (k in 0 until nb) {
            // 以 bin 为单位：fmax = α·Nyquist = α·m
            var shift = lnA
            if (alpha < 1.0) {
                val fmax = alpha * m; val lo = 0.7 * fmax
                if (k >= fmax) shift = 0.0
                else if (k > lo) shift = lnA * (0.5 + 0.5 * cos(PI * (k - lo) / (fmax - lo)))
            }
            val pos = (k / exp(shift)).coerceIn(0.0, m.toDouble())
            val i0 = minOf(pos.toInt(), m - 1)
            wI0[k] = i0; wFr[k] = pos - i0
        }
    }

    /** 倒谱低通：保留 0..lifter 阶（src → dst，可同一数组） */
    private fun lowpass(src: DoubleArray, dst: DoubleArray) {
        dct.transform(src, cep)
        java.util.Arrays.fill(cep, lifter + 1, nb, 0.0)
        dct.transform(cep, dst)
        val g = 2.0 / m
        for (k in 0 until nb) dst[k] *= g
    }

    /** 以输入位置 end 结尾的一帧，累加进 acc（acc[0] 对齐 end − nFft） */
    private fun computeFrame(end: Long, identity: Boolean) {
        frames++
        var p = ((end - nFft) and mask.toLong()).toInt()
        if (identity) {
            for (i in 0 until nFft) { acc[i] += ring[p] * win2[i]; p = (p + 1) and mask }
            envPrevOk = false
            return
        }
        for (i in 0 until nFft) { fr[i] = ring[p] * win[i]; p = (p + 1) and mask }
        rfft.forward(fr, sRe, sIm)
        for (k in 0 until nb) lm[k] = ln(sqrt(sRe[k] * sRe[k] + sIm[k] * sIm[k]) + 1e-8)
        // 真包络
        lowpass(lm, env)
        repeat(iters) {
            for (k in 0 until nb) tmp[k] = if (lm[k] > env[k]) lm[k] else env[k]
            lowpass(tmp, env)
        }
        if (smooth > 0.0) {
            if (envPrevOk) for (k in 0 until nb) env[k] = smooth * envPrev[k] + (1.0 - smooth) * env[k]
            System.arraycopy(env, 0, envPrev, 0, nb); envPrevOk = true
        }
        var mean = 0.0
        for (k in 0 until nb) {
            val i0 = wI0[k]; val f = wFr[k]
            val v = env[i0] + (env[i0 + 1] - env[i0]) * f
            nenv[k] = v; mean += v - env[k]
        }
        mean /= nb
        var ex = 0.0; var ey = 0.0
        for (k in 0 until nb) {
            val d = (nenv[k] - env[k] - mean).coerceIn(-GAIN_LIM, GAIN_LIM)
            val g = exp(d)
            val p2 = sRe[k] * sRe[k] + sIm[k] * sIm[k]
            ex += p2; ey += p2 * g * g
            tmp[k] = g
        }
        // 对数均值归零只保证「平均增益」为 0 dB；能量集中的频段被抬高时整体会变响（实测 −6 半音峰值 +3.8 dB → 削波）。
        // 这一帧能量变大就整体压回原能量（只压不抬），能量变小则保持原样
        val cap = if (ey > ex && ey > 0.0) sqrt(ex / ey) else 1.0
        for (k in 0 until nb) { val g = tmp[k] * cap; sRe[k] *= g; sIm[k] *= g }
        // 直流与 Nyquist 的虚部必须为 0
        sIm[0] = 0.0; sIm[m] = 0.0
        rfft.inverse(sRe, sIm, fr)
        for (i in 0 until nFft) acc[i] += fr[i] * win[i]
    }
}
