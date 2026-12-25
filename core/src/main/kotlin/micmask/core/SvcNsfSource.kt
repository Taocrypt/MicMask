package micmask.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tanh

/**
 * so-vits-svc 4.x NSF 正弦源（SourceModuleHnNSF：SineGen 的 onnx 分支 + l_linear + tanh）的图外实现（阶段 B6 / S2）。
 * 合成器上 NPU 时 dec 分块跑，正弦源整段在 CPU 上一次算完再按块切：
 *  - 累加相位用 double（原图是 fp32 CumSum，长音频相位会漂；沙箱对照 work/svc-npu/nsf_src.py，读码 + 实测）；
 *  - 随机初相和噪声用固定种子，结果可复现，分块边界上也不会有各块初相不一致的问题。
 *
 * 与原图一致的做法（按 nsf_src.py 逐步移植）：
 *  rad[t,k] = frac(f0[t]·(k+1)/sr)，k = 0..[harmonics]；第 0 帧加随机初相（基波为 0）；
 *  帧级累加 cs = cumsum(rad)·upp，按 align_corners 线性插值到采样点再取小数 tmp；
 *  采样点上的 rad 按最近邻展开，tmp 回绕处减 1（shift），sines = sin(2π·cumsum(rad + shift))·sineAmp；
 *  uv = f0 > 0；噪声幅度 有声 noiseStd、无声 sineAmp/3；har = tanh(Σ_k (sines·uv + noise)[k]·W[k] + b)。
 *
 * 阶段 B10 提速（读码 + 沙箱实测，见 SvcNsfSourceTest）：
 *  - shift 和 frac 只差整数，sin(2π·x) 以 1 为周期，所以 sines 只取决于 Σrad 的小数部分。采样点 j（帧 i 内第 n 个）的相位
 *    = P_i + (n+1)·rad[i]，P_i = frac(upp·Σ_{i'<i} rad[i'])。每帧开头用 sin/cos 重新同步一次，帧内用复数旋转递推
 *    （每个采样点 4 次乘法），不再逐点 sin、floor 和插值；
 *  - 帧之间互不依赖，按 64 帧一块分给多个线程（谁空谁取，大小核不用均分）；
 *  - 噪声：同一个种子、和 java.util.Random 完全相同的序列（[Lcg]，普通 long 不走 AtomicLong），按采样点先合成
 *    Σ_k W[k]·g，单独一个线程和正弦部分同时算；
 *  - 只分配 out、每采样点一个噪声 float 和每帧的相位表，不装箱。
 * 与原实现（逐点 sin，留在单测里做参照）SNR > 100 dB（沙箱实测，带噪声和不带噪声都是）。
 */
object SvcNsfSource {
    const val HARMONICS = 8
    const val SINE_AMP = 0.1
    const val NOISE_STD = 0.003
    /** 每个工作块多少帧 */
    private const val BLOCK = 64
    /** 噪声：每组多少次极坐标尝试 */
    private const val ATT = 1 shl 15

    /** 默认线程数：可用核数，最多 4 */
    fun defaultThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    /**
     * @param f0 帧级 f0（Hz，0 = 无声），就是送给合成器的那条
     * @param w l_linear 权重（[harmonics]+1 个），[b] 偏置
     * @param rand false 时不加随机初相和噪声（单测对照用）
     * @param threads 正弦部分的线程数（噪声另占一个线程）；1 = 全在调用线程
     * @return 每帧 [upp] 个采样点的 har，长 f0.size·upp
     */
    fun har(f0: FloatArray, w: FloatArray, b: Float, sr: Int, upp: Int, seed: Long, rand: Boolean = true,
            harmonics: Int = HARMONICS, sineAmp: Double = SINE_AMP, noiseStd: Double = NOISE_STD,
            threads: Int = defaultThreads()): FloatArray {
        val t = f0.size; val nh = harmonics + 1
        require(w.size == nh) { "l_linear 权重 ${w.size} 个，应为 $nh" }
        if (t == 0) return FloatArray(0)
        val n = t * upp
        val rnd = Lcg(seed)
        // 帧级 rad（double）与每帧开头的相位 P（取小数）
        val rad = DoubleArray(t * nh)
        for (i in 0 until t) for (k in 0 until nh) rad[i * nh + k] = frac(f0[i].toDouble() * (k + 1) / sr)
        if (rand) for (k in 1 until nh) rad[k] += rnd.nextDouble()
        val p0 = DoubleArray(t * nh)
        for (k in 0 until nh) {
            var p = 0.0
            for (i in 0 until t) { p0[i * nh + k] = p; p = frac(p + rad[i * nh + k] * upp) }
        }
        val wd = DoubleArray(nh) { w[it].toDouble() }
        // 噪声：每采样点 Σ_k W[k]·g（g 的顺序同原实现：采样点外层、谐波内层），幅度按帧有声 / 无声
        val noise = if (rand) gaussNoise(rnd, n, nh, wd, threads) else null
        if (noise != null) {
            val aV = noiseStd.toFloat(); val aU = (sineAmp / 3).toFloat()
            for (i in 0 until t) { val a = if (f0[i] > 0f) aV else aU; val base = i * upp; for (m in 0 until upp) noise[base + m] *= a }
        }
        val out = FloatArray(n)
        val blocks = (t + BLOCK - 1) / BLOCK
        val bd = b.toDouble()
        val twoPi = 2 * PI
        // 正弦部分写进 out（还没加偏置和 tanh）
        val sineBlock: (Int) -> Unit = { bi ->
            val acc = DoubleArray(upp)
            for (i in bi * BLOCK until minOf(t, (bi + 1) * BLOCK)) {
                if (f0[i] > 0f) {
                    java.util.Arrays.fill(acc, 0.0)
                    for (k in 0 until nh) {
                        val r = rad[i * nh + k]
                        val a0 = twoPi * (p0[i * nh + k] + r); val d = twoPi * r
                        var s = sin(a0); var c = cos(a0)
                        val sd = sin(d); val cd = cos(d)
                        val g = sineAmp * wd[k]
                        for (m in 0 until upp) {
                            acc[m] += g * s
                            val s2 = s * cd + c * sd
                            c = c * cd - s * sd; s = s2
                        }
                    }
                    val base = i * upp
                    for (m in 0 until upp) out[base + m] = acc[m].toFloat()
                }
            }
        }
        runParallel(blocks, threads, sineBlock)
        // 合成：tanh(b + 正弦 + 噪声)，同样分块并行
        val finBlock: (Int) -> Unit = { bi ->
            val a = bi * BLOCK * upp; val e = minOf(n, (bi + 1) * BLOCK * upp)
            if (noise != null) for (j in a until e) out[j] = tanh(bd + out[j] + noise[j]).toFloat()
            else for (j in a until e) out[j] = tanh(bd + out[j]).toFloat()
        }
        runParallel(blocks, threads, finBlock)
        return out
    }

    /**
     * 噪声并行生成（与 java.util.Random 的 nextGaussian 序列逐个相同）：
     * 极坐标法每次尝试固定用 4 个 LCG 步（两个 nextDouble），接受与否只看这次尝试自己的数，
     * 所以把尝试按 [ATT] 个一组切开，每组的起始状态用 LCG 跳步算出；第一遍各组并行数接受次数，前缀和定出每组的第一个高斯下标，
     * 第二遍各组并行算 log / sqrt 并按采样点加权求和。跨组的采样点（每组最多首尾两个）最后串行补上。
     * @return 每采样点 Σ_k W[k]·g（还没乘幅度）
     */
    private fun gaussNoise(rnd: Lcg, n: Int, nh: Int, wd: DoubleArray, threads: Int): FloatArray {
        val total = n.toLong() * nh                         // 要多少个高斯
        val pairs = (total + 1) / 2
        // 接受率 π/4；多估 2% 再加 2 组，不够再补
        var groups = ((pairs / 0.77) / ATT).toInt() + 2
        val start = rnd.state()
        val (aJ, cJ) = Lcg.jump(4L * ATT)
        val states = ArrayList<Long>()
        val counts = ArrayList<Int>()
        fun grow(g: Int) {
            var st = if (states.isEmpty()) start else Lcg.adv(states.last(), aJ, cJ)
            val from = states.size
            while (states.size < g) { states += st; counts += 0; st = Lcg.adv(st, aJ, cJ) }
            val cnt = IntArray(g - from)
            runParallel(g - from, threads) { b -> cnt[b] = Lcg.countAccepted(states[from + b], ATT) }
            for (b in cnt.indices) counts[from + b] = cnt[b]
        }
        grow(groups)
        while (counts.sumOf { it.toLong() } < pairs) { groups += 4; grow(groups) }
        // 用到哪一组为止
        val first = LongArray(groups)
        var acc = 0L
        var used = 0
        for (g in 0 until groups) { first[g] = acc; acc += counts[g]; used = g + 1; if (acc >= pairs) break }
        val out = FloatArray(n)
        val edgeJ = IntArray(used * 2) { -1 }; val edgeV = DoubleArray(used * 2)
        runParallel(used, threads) { g ->
            val g0 = first[g] * 2                           // 这一组第一个高斯的下标
            val g1 = minOf(total, (first[g] + counts[g]) * 2)
            if (g0 >= g1) return@runParallel
            val l = Lcg(0); l.setState(states[g])
            var gi = g0
            val j0 = (g0 / nh).toInt()
            var j = j0; var k = (g0 % nh).toInt()
            val headPartial = k != 0
            var cur = 0.0
            var second = false
            var v = 0.0
            // 不用局部函数：被捕获的 var 会装进 Ref 对象，慢
            while (gi < g1) {
                if (!second) { v = l.nextPair(); second = true } else { v = l.pairB; second = false }
                gi++
                cur += v * wd[k]
                if (++k == nh) {
                    if (headPartial && j == j0) { edgeJ[2 * g] = j; edgeV[2 * g] = cur } else out[j] = cur.toFloat()
                    cur = 0.0; k = 0; j++
                }
            }
            if (k != 0) {                                   // 末尾采样点只算了一部分（或首尾是同一个采样点）
                if (headPartial && j == j0) { edgeJ[2 * g] = j; edgeV[2 * g] = cur }
                else { edgeJ[2 * g + 1] = j; edgeV[2 * g + 1] = cur }
            }
        }
        val edges = HashMap<Int, Double>()
        for (e in edgeJ.indices) if (edgeJ[e] >= 0) edges[edgeJ[e]] = (edges[edgeJ[e]] ?: 0.0) + edgeV[e]
        for ((j, v) in edges) out[j] = v.toFloat()
        return out
    }

    /** 把 nBlocks 个块分给 threads 个线程（含调用线程，谁空谁取） */
    private fun runParallel(nBlocks: Int, threads: Int, job: (Int) -> Unit) {
        val th = threads.coerceIn(1, maxOf(1, nBlocks))
        val next = java.util.concurrent.atomic.AtomicInteger()
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val work = Runnable {
            try { while (true) { val b = next.getAndIncrement(); if (b >= nBlocks || err.get() != null) break; job(b) } }
            catch (e: Throwable) { err.compareAndSet(null, e) }
        }
        val pool = ArrayList<Thread>()
        for (i in 1 until th) pool += Thread(work, "nsf-$i")
        pool.forEach { it.isDaemon = true; it.start() }
        work.run()
        for (p in pool) p.join()
        err.get()?.let { throw it }
    }

    private fun frac(x: Double) = x - floor(x)

    /**
     * 与 java.util.Random 同一算法、同一序列（48 位线性同余 + 极坐标法高斯），但状态是普通 long：
     * java.util.Random 每次取数走 AtomicLong 比较交换，高斯又是 synchronized，单线程里也慢（读码）。
     * 单测逐个核对与 java.util.Random 完全相同。
     */
    class Lcg(seed: Long) {
        private var s = (seed xor MULT) and MASK
        private var haveNext = false
        private var nextG = 0.0
        private fun next(bits: Int): Int { s = (s * MULT + 0xBL) and MASK; return (s ushr (48 - bits)).toInt() }
        fun nextDouble(): Double = ((next(26).toLong() shl 27) + next(27)) * DOUBLE_UNIT
        fun nextGaussian(): Double {
            if (haveNext) { haveNext = false; return nextG }
            var v1: Double; var v2: Double; var q: Double
            do {
                v1 = 2 * nextDouble() - 1; v2 = 2 * nextDouble() - 1
                q = v1 * v1 + v2 * v2
            } while (q >= 1 || q == 0.0)
            val mul = StrictMath.sqrt(-2 * StrictMath.log(q) / q)
            nextG = v2 * mul; haveNext = true
            return v1 * mul
        }
        fun state(): Long = s
        fun setState(v: Long) { s = v; haveNext = false }
        /** 一次被接受的极坐标尝试的第二个高斯（[nextPair] 之后读，不装箱） */
        var pairB = 0.0; private set
        /** 一次被接受的极坐标尝试给出的两个高斯：返回第一个，第二个在 [pairB]（同 nextGaussian 连取两次，前提是没有缓存的第二个） */
        fun nextPair(): Double {
            var v1: Double; var v2: Double; var q: Double
            do {
                v1 = 2 * nextDouble() - 1; v2 = 2 * nextDouble() - 1
                q = v1 * v1 + v2 * v2
            } while (q >= 1 || q == 0.0)
            val mul = StrictMath.sqrt(-2 * StrictMath.log(q) / q)
            pairB = v2 * mul
            return v1 * mul
        }
        companion object {
            private const val MULT = 0x5DEECE66DL
            private const val MASK = (1L shl 48) - 1
            private const val DOUBLE_UNIT = 1.0 / (1L shl 53)
            /** 跳 k 步：新状态 = A·x + C（mod 2^48） */
            fun jump(k: Long): Pair<Long, Long> {
                var a = 1L; var c = 0L; var am = MULT; var cm = 0xBL; var kk = k
                while (kk > 0) {
                    if (kk and 1L == 1L) { a = (a * am) and MASK; c = (c * am + cm) and MASK }
                    cm = ((am + 1) * cm) and MASK; am = (am * am) and MASK
                    kk = kk ushr 1
                }
                return a to c
            }
            fun adv(x: Long, a: Long, c: Long): Long = (a * x + c) and MASK
            /** 从状态 st 起做 att 次尝试（各 4 步），数被接受的次数 */
            fun countAccepted(st: Long, att: Int): Int {
                var x = st; var n = 0
                for (i in 0 until att) {
                    x = (x * MULT + 0xBL) and MASK; val a1 = (x ushr 22)
                    x = (x * MULT + 0xBL) and MASK; val b1 = (x ushr 21)
                    x = (x * MULT + 0xBL) and MASK; val a2 = (x ushr 22)
                    x = (x * MULT + 0xBL) and MASK; val b2 = (x ushr 21)
                    val v1 = 2 * (((a1 shl 27) + b1) * DOUBLE_UNIT) - 1
                    val v2 = 2 * (((a2 shl 27) + b2) * DOUBLE_UNIT) - 1
                    val q = v1 * v1 + v2 * v2
                    if (!(q >= 1 || q == 0.0)) n++
                }
                return n
            }
        }
    }
}
