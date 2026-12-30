package micmask.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 文件变声「分离人声和伴奏」的前后处理（阶段 B11 / 人声分离 V1）。
 *
 * 照 neri-vocal-separation（GPL-3.0，作者 cwuom）的 `nvs/infer.py`、`nvs/separator.py`、`nvs/stft.py`
 * 和 `android/stft/vocalsep/neri_vocalsep_stft.cpp` 重写，数值约定完全一致：
 *  - 44.1 kHz 立体声，每窗 255 × 1024 = 261,120 点（256 帧）；
 *  - 每窗先按 RMS 归一到 0.1（RMS 下限 1e-3），分离后再除回去；
 *  - STFT：4096 点周期汉宁窗，hop 1024，两端反射补 2048 点（torch.stft center=True），只留前 2048 个 bin（去掉 Nyquist）；
 *  - 模型输入 / 输出 [1, 4, 2048, 256]，通道顺序 左实、右实、左虚、右虚；
 *  - iSTFT：缺的 Nyquist bin 当 0，窗函数加权叠加后除以窗平方和；
 *  - 相邻窗线性交叉淡化，第一窗开头和最后一窗结尾不淡化；窗起点 0, step, 2·step, …，最后一窗贴着结尾（n − 窗长）。
 * 伴奏 = 原曲 − 人声（调用方算）。
 *
 * 高质量档（nvs-p-v5，NeriPlayer Ultra）流程完全相同，只是 STFT 参数不同：2048 点 / hop 441 / 1024 bin / 768 帧
 * （每窗 767 × 441 = 338,247 点 ≈ 7.67 s），上游 `nvs/separator.py` 的 `LAYOUTS = {2048: (4096, 1024), 1024: (2048, 441)}` 按 bin 数切换。
 * 所以参数都放进模型描述 [Model]（[STD] / [HQ]），[Codec] / [Separator] 按它取；上面这些 const 仍是 nvs-m-v1 的值，老代码不变。
 *
 * 这里不碰模型：推理由调用方传入（[Separator.infer]），便于单测用假模型核对拼接。
 */
object VocalSep {
    const val SR = 44100
    const val N_FFT = 4096
    const val HOP = 1024
    const val BINS = 2048
    const val FRAMES = 256
    /** 每窗样本数（单声道计） */
    const val WIN = (FRAMES - 1) * HOP
    /** 每窗谱的 float 个数：4 个平面 × 2048 × 256 */
    const val SPEC = 4 * BINS * FRAMES
    const val TARGET_RMS = 0.1f
    const val RMS_FLOOR = 1e-3f
    /** 相邻窗重叠比例（NeriPlayer 默认 6%） */
    const val OVERLAP = 0.06

    /** 模型文件（NeriPlayer 发布页原样，仅限非商用；App 不内置，用户下载或导入） */
    const val MODEL_FILE = "nvs-m-v1.pte"
    const val MODEL_SIZE = 26_636_672L
    const val MODEL_SHA256 = "ec4d847ff9dd4ec3f5d56d9dcb8f80bfca0de9ff04e52a5d8a39749a9a28e756"
    /** 不含权重的 ONNX 模板（APK assets/vocalsep/，GPL-3.0），用外部数据按偏移读同目录的 [MODEL_FILE] */
    const val TEMPLATE_FILE = "nvs-m-v1.onnx"

    /** 校验：null = 通过；"size" / "sha" = 哪一项不符 */
    fun checkModel(size: Long, sha256: String): String? = STD.check(size, sha256)

    /** 推理后端：ORT 跑不含权重的 ONNX 模板（外部数据指向原版 .pte）/ ExecuTorch 直接跑原版 .pte */
    enum class Runtime { ORT_TEMPLATE, EXECUTORCH }

    /**
     * 一个分离模型的描述：文件、校验值、STFT 参数、窗函数、输入布局、窗间重叠、推理后端。
     * 输入输出都是 [1, 4, bins, frames] float32，通道顺序 左实、右实、左虚、右虚（上游 `stft_ri`：先所有声道的实部再所有声道的虚部），
     * 窗函数是 nFft 点周期汉宁窗（torch.hann_window），center=True 反射补边。目前两个模型都是这一种，[window] / [layout] 留着做校验。
     */
    class Model(
        val id: String,
        val file: String,
        val size: Long,
        val sha256: String,
        val nFft: Int,
        val hop: Int,
        val bins: Int,
        val frames: Int,
        val runtime: Runtime,
        /** ORT 模板文件名（[Runtime.ORT_TEMPLATE] 才有） */
        val template: String? = null,
        val overlap: Double = OVERLAP,
        val window: String = WINDOW_HANN_PERIODIC,
        val layout: String = LAYOUT_LR_RE_IM,
        /** iSTFT 前丢掉 DC bin 的虚部（= torch.istft / irfft 的做法），见 [Codec.exactC2r]；nvs-m-v1 为了输出逐位不变保持 false */
        val exactC2r: Boolean = false,
    ) {
        /** 每窗样本数（单声道计） */
        val win: Int get() = (frames - 1) * hop
        /** 每窗谱的 float 个数 */
        val spec: Int get() = 4 * bins * frames
        val shape: LongArray get() = longArrayOf(1, 4, bins.toLong(), frames.toLong())
        fun check(size: Long, sha256: String): String? = when {
            size != this.size -> "size"
            !sha256.equals(this.sha256, true) -> "sha"
            else -> null
        }
        fun codec() = Codec(this)
        fun separator(n: Int) = Separator(n, codec(), overlap)
        fun step(): Int = (win * (1 - overlap)).toInt()
        override fun toString() = id
    }

    const val WINDOW_HANN_PERIODIC = "hann-periodic"
    const val LAYOUT_LR_RE_IM = "1x4xFxT:Lre,Rre,Lim,Rim"

    /** 标准档：nvs-m-v1（4096 / 1024 / 2048 / 256，ORT 模板） */
    val STD = Model(MODEL_FILE.removeSuffix(".pte"), MODEL_FILE, MODEL_SIZE, MODEL_SHA256, N_FFT, HOP, BINS, FRAMES, Runtime.ORT_TEMPLATE, TEMPLATE_FILE)

    /**
     * 高质量档：nvs-p-v5（NeriPlayer Ultra，发布页 vocal-separation-v4，CC BY-NC-SA 4.0，不得商用）。
     * ExecuTorch + XNNPACK 单委托，8 位动态量化；2048 / 441 / 1024 / 768；重叠同评估脚本与上游 Separator 默认 6%。
     */
    val HQ = Model("nvs-p-v5", "nvs-p-v5.pte", 109_215_552L, "a2237ef7d292945c6da89a76433feba6029e7d1e0f925a2eeb1472e68ae4dfa2",
        2048, 441, 1024, 768, Runtime.EXECUTORCH, exactC2r = true)

    val MODELS = listOf(STD, HQ)
    fun model(id: String): Model? = MODELS.firstOrNull { it.id == id }

    /**
     * test5（用户 12-28）：官方资源里两个分离模型压缩包的文件名（界面说明里提到；导入按内容校验，任何名字、旧名字
     * MicMask-人声分离模型.zip / nvs-p-v5-model.zip 都能导入）。test6 起英文界面也写网盘里的真实文件名（不另起英文名）。
     */
    const val ZIP_STD = "MicMask-人声分离模型-标准.zip"
    const val ZIP_HQ = "MicMask-人声分离模型-高质量.zip"
    fun zipName(m: Model): String = if (m.id == HQ.id) ZIP_HQ else ZIP_STD

    /**
     * test5：导入时选错档——zip 里没有 [m] 的文件但有另一档的（[zipNames] = 条目名，任意目录），或 .pte 大小正好是另一档的（[size]）→ 另一档；否则 null。
     * 只用于给出「到另一处导入」的说明，不自动改档导入。
     */
    fun otherTier(m: Model, zipNames: Collection<String>? = null, size: Long? = null): Model? {
        val o = if (m.id == HQ.id) STD else HQ
        return when {
            zipNames != null && zipNames.any { it.substringAfterLast('/') == o.file } -> o
            size != null && size == o.size -> o
            else -> null
        }
    }

    fun sha256(f: java.io.File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun step(overlap: Double = OVERLAP): Int = (WIN * (1 - overlap)).toInt()

    /** 窗起点（单声道样本下标）。n ≤ 窗长时只有一窗（尾部补零） */
    fun starts(n: Int, win: Int = WIN, step: Int = step()): IntArray {
        if (n <= win) return intArrayOf(0)
        val r = ArrayList<Int>()
        var s = 0
        while (s < n - win) { r += s; s += step }
        r += n - win
        return r.toIntArray()
    }

    /** 一窗立体声（交错 L R L R…，长 2·[WIN]）的响度增益 */
    fun gain(stereo: FloatArray, frames: Int = WIN): Float {
        var sum = 0.0
        for (i in 0 until 2 * frames) { val v = stereo[i].toDouble(); sum += v * v }
        val rms = sqrt(sum / (2.0 * frames)).toFloat()
        return TARGET_RMS / max(rms, RMS_FLOOR)
    }

    /**
     * STFT / iSTFT 编解码器（一窗）。实例不是线程安全的：一个线程一个实例。
     * [win] / [frames] 可调小，只给单测用；正式流程用默认值。
     */
    class Codec(val nFft: Int = N_FFT, val hop: Int = HOP, val bins: Int = BINS, val frames: Int = FRAMES,
                /**
                 * true：逆变换前把 DC bin 的虚部当 0（torch.istft 走 irfft，DC / Nyquist 的虚部本来就不参与）。
                 * [RealFft.inverse] 会把 im[0] 也算进去：模型输出 DC 虚部不为 0 时和上游有微小差别。nvs-p-v5 的 DC 虚部较大
                 * （逐窗回放实测不丢时整段人声对上游只有 58.6 dB），所以高质量档打开；nvs-m-v1 维持原样（输出逐位不变，当时整首对上游 ≥ 60 dB）。
                 */
                val exactC2r: Boolean = false) {
        /** 按模型描述取参数（窗函数、布局目前只有一种，不符就报错） */
        constructor(m: Model) : this(m.nFft, m.hop, m.bins, m.frames, m.exactC2r) {
            require(m.window == WINDOW_HANN_PERIODIC) { "不支持的窗函数：${m.window}" }
            require(m.layout == LAYOUT_LR_RE_IM) { "不支持的输入布局：${m.layout}" }
        }
        val win = (frames - 1) * hop
        private val fft = RealFft(nFft)
        private val window = DoubleArray(nFft) { 0.5 - 0.5 * cos(2.0 * PI * it / nFft) }
        private val pad = nFft / 2
        private val padded = DoubleArray(win + nFft)
        private val frame = DoubleArray(nFft)
        private val re = DoubleArray(nFft / 2 + 1)
        private val im = DoubleArray(nFft / 2 + 1)
        private val invEnv = DoubleArray(win)

        init {
            require(hop <= nFft / 2 && bins <= nFft / 2 && win > nFft / 2) { "STFT 参数不合法" }
            val env = DoubleArray(win + nFft)
            for (t in 0 until frames) for (n in 0 until nFft) env[t * hop + n] += window[n] * window[n]
            for (i in 0 until win) invEnv[i] = 1.0 / env[pad + i]
        }

        /** stereo（交错，长 2·win）× gain → spec（[4][bins][frames] 平铺） */
        fun analyze(stereo: FloatArray, gain: Float, spec: FloatArray) {
            val plane = bins * frames
            for (ch in 0 until 2) {
                for (i in 0 until win) padded[pad + i] = stereo[2 * i + ch].toDouble() * gain
                for (i in 0 until pad) {
                    padded[i] = padded[2 * pad - i]
                    padded[pad + win + i] = padded[pad + win - 2 - i]
                }
                val pr = plane * ch; val pi = plane * (2 + ch)
                for (t in 0 until frames) {
                    val o = t * hop
                    for (n in 0 until nFft) frame[n] = padded[o + n] * window[n]
                    fft.forward(frame, re, im)
                    for (b in 0 until bins) {
                        spec[pr + b * frames + t] = re[b].toFloat()
                        spec[pi + b * frames + t] = im[b].toFloat()
                    }
                }
            }
        }

        /** spec → stereo（交错，长 2·win），整体乘 [scale]（= 1 / gain） */
        fun synthesize(spec: FloatArray, scale: Float, stereo: FloatArray) {
            val plane = bins * frames
            for (ch in 0 until 2) {
                java.util.Arrays.fill(padded, 0.0)
                java.util.Arrays.fill(re, 0.0); java.util.Arrays.fill(im, 0.0)
                val pr = plane * ch; val pi = plane * (2 + ch)
                for (t in 0 until frames) {
                    for (b in 0 until bins) { re[b] = spec[pr + b * frames + t].toDouble(); im[b] = spec[pi + b * frames + t].toDouble() }
                    if (exactC2r) im[0] = 0.0
                    fft.inverse(re, im, frame)
                    val o = t * hop
                    for (n in 0 until nFft) padded[o + n] += frame[n] * window[n]
                }
                for (i in 0 until win) stereo[2 * i + ch] = (padded[pad + i] * invEnv[i] * scale).toFloat()
            }
        }
    }

    /**
     * 整首分离：逐窗读入（[read]：从第 start 个样本起读 count 个立体声样本到交错数组，超出结尾补 0）、
     * 归一化、STFT、[infer]、iSTFT、除回增益、交叉淡化，按顺序交给 [emit]（交错立体声，从第 0 个样本起连续）。
     * 同一时间只在内存里留两窗的累加缓冲（约 4 MB），不整首放内存。
     */
    class Separator(
        val n: Int,
        private val codec: Codec = Codec(),
        val overlap: Double = OVERLAP,
    ) {
        val win = codec.win
        val step = (win * (1 - overlap)).toInt()
        val fade = win - step
        val starts = starts(n, win, step)
        val windows get() = starts.size
        /** 每窗耗时：STFT+iSTFT（ms）、推理（ms），日志用 */
        var dspMs = 0L; var inferMs = 0L

        init { require(fade in 0..win / 2) { "重叠比例不合法" } }

        fun run(read: (start: Int, count: Int, dst: FloatArray) -> Unit, infer: (FloatArray) -> FloatArray,
                emit: (FloatArray, Int) -> Unit, onWindow: (Int, Int) -> Unit = { _, _ -> }) {
            val x = FloatArray(2 * win)
            val y = FloatArray(2 * win)
            val spec = FloatArray(4 * codec.bins * codec.frames)
            // 累加缓冲覆盖 [base, base + 2·win)
            val acc = FloatArray(4 * win)
            val wsum = FloatArray(2 * win)
            var base = 0
            val ramp = FloatArray(fade) { (it + 1f) / (fade + 1f) }
            if (n <= win) {
                java.util.Arrays.fill(x, 0f); read(0, n, x)
                one(x, spec, infer, y)
                onWindow(1, 1)
                emit(y, n); return
            }
            for ((k, s) in starts.withIndex()) {
                // [base, s) 不会再有窗加进来：输出
                if (s > base) {
                    val m = s - base
                    val out = FloatArray(2 * m)
                    for (i in 0 until m) { val w = max(wsum[i], 1e-8f); out[2 * i] = acc[2 * i] / w; out[2 * i + 1] = acc[2 * i + 1] / w }
                    emit(out, m)
                    System.arraycopy(acc, 2 * m, acc, 0, acc.size - 2 * m); java.util.Arrays.fill(acc, acc.size - 2 * m, acc.size, 0f)
                    System.arraycopy(wsum, m, wsum, 0, wsum.size - m); java.util.Arrays.fill(wsum, wsum.size - m, wsum.size, 0f)
                    base = s
                }
                java.util.Arrays.fill(x, 0f); read(s, win, x)
                one(x, spec, infer, y)
                val fadeIn = fade > 0 && s > 0
                val fadeOut = fade > 0 && s + win < n
                val o = s - base
                for (i in 0 until win) {
                    var w = 1f
                    if (fadeIn && i < fade) w = ramp[i]
                    if (fadeOut && i >= win - fade) w = ramp[win - 1 - i]
                    acc[2 * (o + i)] += y[2 * i] * w; acc[2 * (o + i) + 1] += y[2 * i + 1] * w
                    wsum[o + i] += w
                }
                onWindow(k + 1, starts.size)
            }
            val m = n - base
            val out = FloatArray(2 * m)
            for (i in 0 until m) { val w = max(wsum[i], 1e-8f); out[2 * i] = acc[2 * i] / w; out[2 * i + 1] = acc[2 * i + 1] / w }
            emit(out, m)
        }

        private fun one(x: FloatArray, spec: FloatArray, infer: (FloatArray) -> FloatArray, y: FloatArray) {
            val t0 = System.nanoTime()
            val g = gain(x, win)
            codec.analyze(x, g, spec)
            val t1 = System.nanoTime()
            val out = infer(spec)
            val t2 = System.nanoTime()
            codec.synthesize(out, 1f / g, y)
            val t3 = System.nanoTime()
            dspMs += (t1 - t0 + t3 - t2) / 1_000_000; inferMs += (t2 - t1) / 1_000_000
        }
    }

    // ------------------------------------------------------------------------------------------ 混合

    /** 混合参数与结果（日志、提示用） */
    class MixStats(val vocalGainDb: Float, val clipScale: Float, val peak: Float) {
        val clipDb: Float get() = (20 * kotlin.math.log10(clipScale.toDouble().coerceAtLeast(1e-9))).toFloat()
    }

    /**
     * 响度匹配增益：只在原人声 [v]（交错立体声）有声的块上（块 RMS 不低于最响块 −40 dB）比较，
     * g = RMS(v) / RMS(v′)，限制在 ±12 dB。v′ 是单声道，和 v 同采样率、同长度（已对齐）。
     * 变声结果的整体响度和原人声无关（各引擎各自归一化），不匹配的话人声会忽大忽小。
     */
    fun matchGain(v: FloatArray, vc: FloatArray, n: Int, block: Int = 2048): Float =
        LoudMatch(block).also { it.add(v, vc, n) }.gain()

    /** [matchGain] 的分块累加版：整首分几次喂进来（每次的样本数是 block 的整数倍，最后一次除外） */
    class LoudMatch(private val block: Int = 2048) {
        private val ev = ArrayList<Double>(); private val ec = ArrayList<Double>()
        private var sv = 0.0; private var sc = 0.0; private var k = 0
        fun add(v: FloatArray, vc: FloatArray, m: Int) {
            for (i in 0 until m) {
                val l = v[2 * i].toDouble(); val r = v[2 * i + 1].toDouble(); sv += (l * l + r * r) / 2
                val c = vc[i].toDouble(); sc += c * c
                if (++k == block) flush()
            }
        }
        private fun flush() { if (k > 0) { ev += sv; ec += sc }; sv = 0.0; sc = 0.0; k = 0 }
        fun gain(): Float {
            flush()
            val mx = ev.maxOrNull() ?: return 1f
            if (mx <= 0.0) return 1f
            val th = mx * 1e-4   // 能量 −40 dB
            var a = 0.0; var b = 0.0
            for (i in ev.indices) if (ev[i] >= th) { a += ev[i]; b += ec[i] }
            if (b <= 0.0) return 1f
            return sqrt(a / b).coerceIn(0.2511886, 3.981072).toFloat()   // ±12 dB
        }
    }

    /** 防削波的整体缩小系数：峰值超过 [limit] 时三条（合并、人声、伴奏）乘同一个系数，只缩小不放大 */
    fun clipScale(peak: Float, limit: Float = 0.98f): Float = if (peak > limit) limit / peak else 1f

    /**
     * 一块的合并：y = volV·g·v′（左右相同）+ volA·a，a = x − v。返回本块合并结果的峰值。
     * x、v、y 交错立体声，vc 单声道。[inst] 不为 null 时顺便写出伴奏（volA·a，交错）。
     */
    fun mixBlock(x: FloatArray, v: FloatArray, vc: FloatArray, m: Int, volV: Float, g: Float, volA: Float,
                 y: FloatArray, inst: FloatArray? = null): Float {
        var pk = 0f
        val gv = volV * g
        for (i in 0 until m) {
            val c = gv * vc[i]
            val al = volA * (x[2 * i] - v[2 * i]); val ar = volA * (x[2 * i + 1] - v[2 * i + 1])
            val l = c + al; val r = c + ar
            y[2 * i] = l; y[2 * i + 1] = r
            if (inst != null) { inst[2 * i] = al; inst[2 * i + 1] = ar }
            pk = max(pk, max(abs(l), abs(r)))
        }
        return pk
    }

    /** 人声能量比原曲低多少 dB（交错立体声整段；没有人声时给提示用） */
    fun vocalDb(x: FloatArray, v: FloatArray, n: Int): Double {
        var ex = 0.0; var ev = 0.0
        for (i in 0 until 2 * n) { ex += x[i].toDouble() * x[i]; ev += v[i].toDouble() * v[i] }
        if (ex <= 0.0) return 0.0
        return 10 * kotlin.math.log10(max(ev, 1e-30) / ex)
    }
}

/**
 * 带限重采样（Kaiser 窗 sinc，预先制表 + 线性插值取系数），给人声分离用：44.1 k ↔ 原采样率、44.1 k → 16 k、
 * 变声结果 → 44.1 k。和 [Resampler] 同一种滤波器（截止 = min(1, 比例)，β≈8），但系数查表，快几十倍；
 * 按「输出第 i 点对应输入位置 i·src/dst」的绝对位置算，所以可以分块算、拼起来和整段一次算完全相同。
 */
class SincResampler(val srcRate: Int, val dstRate: Int, zeros: Int = 16) {
    /** 按下标取输入样本（不装箱） */
    fun interface Src { fun at(i: Long): Float }

    private val ratio = dstRate.toDouble() / srcRate
    private val cutoff = min(1.0, ratio)
    /** 核半宽（输入样本数） */
    val half: Double = zeros / cutoff
    private val res = 512
    private val tab: FloatArray

    init {
        val beta = 0.1102 * (80.0 - 8.7)
        val n = (zeros * res) + 2
        tab = FloatArray(n) { k ->
            val u = k.toDouble() / res            // 以截止后的零点为单位
            if (u >= zeros) 0f else {
                val s = if (u < 1e-9) 1.0 else kotlin.math.sin(PI * u) / (PI * u)
                val t = u / zeros
                val w = i0(beta * sqrt(max(0.0, 1 - t * t))) / i0(beta)
                (s * w).toFloat()
            }
        }
    }

    private fun i0(x: Double): Double {
        var sum = 1.0; var term = 1.0; var k = 1
        while (k < 64) { term *= (x / (2.0 * k)) * (x / (2.0 * k)); sum += term; if (term < 1e-16 * sum) break; k++ }
        return sum
    }

    /** 输入 n 点对应的输出点数 */
    fun outLen(n: Long): Long = n * dstRate / srcRate

    // ---- 阶段 B12：多相表。输出第 o 点的位置 c = o·src/dst = q·S + c_r（o = q·P + r），每个相位 r 的抽头位置和权重固定，
    // 预先算好并归一化（等于原来逐点 acc / ws），每个输出只剩一次点积。真机 B11「整理」8.2 s 主要就是逐抽头查表插值（推断）。
    private val gcd = run { var a = srcRate; var b = dstRate; while (b != 0) { val t = a % b; a = b; b = t }; a }
    /** 相位数 P 和每周期输入步长 S */
    private val period = dstRate / gcd
    private val step = srcRate / gcd
    private val phJ0: IntArray?
    private val phW: Array<FloatArray>?
    init {
        if (period <= 4096) {
            val inv = srcRate.toDouble() / dstRate; val scale = res * cutoff
            val j0s = IntArray(period)
            phW = Array(period) { r ->
                val c = r * inv
                val j0 = kotlin.math.ceil(c - half).toInt(); val j1 = kotlin.math.floor(c + half).toInt()
                j0s[r] = j0
                val w = DoubleArray(j1 - j0 + 1) { k ->
                    val p = abs(c - (j0 + k)) * scale; val ip = p.toInt()
                    if (ip + 1 >= tab.size) 0.0 else { val f = p - ip; tab[ip] + (tab[ip + 1] - tab[ip]) * f }
                }
                val ws = w.sum()
                FloatArray(w.size) { k -> if (ws > 1e-12) (w[k] / ws).toFloat() else 0f }
            }
            phJ0 = j0s
        } else { phJ0 = null; phW = null }
    }

    /** 输出 [o0, o0+count) 用到的输入下标范围（已夹到 [0, inN)） */
    fun inRange(o0: Long, count: Int, inN: Long): LongRange {
        val inv = srcRate.toDouble() / dstRate
        val a = kotlin.math.ceil(o0 * inv - half).toLong() - 1
        val b = kotlin.math.floor((o0 + count - 1) * inv + half).toLong() + 1
        return a.coerceAtLeast(0)..b.coerceAtMost(inN - 1)
    }

    /**
     * 算输出 [o0, o0+count) 点。输入用 [get]（下标越界返回 0 由调用方保证；这里只在 [0, inN) 内取）。
     * 交错多声道时调用方按声道各调一次。
     */
    fun process(get: Src, inN: Long, o0: Long, count: Int, out: FloatArray, outOff: Int = 0, outStride: Int = 1) {
        val inv = srcRate.toDouble() / dstRate
        val scale = res * cutoff
        for (k in 0 until count) {
            val o = o0 + k
            if (phW != null) {
                val q = o / period; val r = (o - q * period).toInt()
                val j0 = q * step + phJ0!![r]; val w = phW[r]
                if (j0 >= 0 && j0 + w.size - 1 <= inN - 1) {
                    var acc = 0.0
                    for (t in w.indices) acc += get.at(j0 + t) * w[t]
                    out[outOff + k * outStride] = acc.toFloat()
                    continue
                }
            }
            val c = o * inv
            val j0 = kotlin.math.ceil(c - half).toLong().coerceAtLeast(0)
            val j1 = kotlin.math.floor(c + half).toLong().coerceAtMost(inN - 1)
            var acc = 0.0; var ws = 0.0
            var j = j0
            while (j <= j1) {
                val p = abs(c - j) * scale
                val ip = p.toInt()
                val w = if (ip + 1 >= tab.size) 0.0 else { val f = p - ip; tab[ip] + (tab[ip + 1] - tab[ip]) * f }
                acc += get.at(j) * w; ws += w
                j++
            }
            out[outOff + k * outStride] = if (ws > 1e-12) (acc / ws).toFloat() else 0f
        }
    }

    /** 同 [process]，输入是数组 [x]（存的是输入下标 [xStart] 起的一段，须覆盖 [inRange]），不走接口调用 */
    fun processArr(x: FloatArray, xStart: Long, inN: Long, o0: Long, count: Int, out: FloatArray, outOff: Int = 0) {
        if (phW == null) { process({ i -> x[(i - xStart).toInt()] }, inN, o0, count, out, outOff); return }
        for (k in 0 until count) {
            val o = o0 + k
            val q = o / period; val r = (o - q * period).toInt()
            val j0 = q * step + phJ0!![r]; val w = phW[r]
            if (j0 >= 0 && j0 + w.size - 1 <= inN - 1) {
                var acc = 0.0; var b = (j0 - xStart).toInt()
                for (t in w.indices) { acc += x[b] * w[t]; b++ }
                out[outOff + k] = acc.toFloat()
            } else process({ i -> x[(i - xStart).toInt()] }, inN, o, 1, out, outOff + k)
        }
    }

    /** 整段（单声道数组） */
    fun convert(x: FloatArray): FloatArray {
        if (srcRate == dstRate) return x.copyOf()
        val n = outLen(x.size.toLong()).toInt()
        val out = FloatArray(n)
        process({ i -> x[i.toInt()] }, x.size.toLong(), 0, n, out)
        return out
    }
}
