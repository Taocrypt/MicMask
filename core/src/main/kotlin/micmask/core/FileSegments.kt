package micmask.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * 长音频分段 + 段间交叉淡化拼接（文件变声用，与具体模型无关：RVC 文件变声和以后的 SVC 共用）。
 *
 * 思路参考 w-okada voice-changer（MIT）与 RVC WebUI 的「在安静处下刀、两边带上下文推理、重叠区淡化拼接」，
 * 这里是按 MicMask 的需求重新写的实现，没有复制它们的代码。
 *
 * 用法：
 *  1. [cuts] 在 16 kHz 输入上找切点：每段不超过 maxSec，在每段末尾 searchSec 窗口内找 20 ms 能量最小处下刀；
 *  2. [plan] 给每段加上左右各 overlap 的上下文，得到推理区间；
 *  3. 每段推理得到输出（任意采样率），交给 [Stitcher]：以切点为中心做 overlap 长度的升余弦交叉淡化，
 *     淡化区外直接写出。Stitcher 只留一段淡化尾巴在内存里，整段结果流式交给 sink（写盘）。
 */
object FileSegments {

    /** 一段：核心区间 [a, b)（相邻段首尾相接），推理区间 [ctxA, ctxB)（含左右上下文），单位都是输入样本 */
    data class Seg(val index: Int, val a: Int, val b: Int, val ctxA: Int, val ctxB: Int) {
        val ctxLen get() = ctxB - ctxA
    }

    /** 段长上限可调范围（秒）与默认值 */
    const val MAX_SEC_MIN = 10f
    const val MAX_SEC_MAX = 60f
    const val MAX_SEC_DEFAULT = 30f
    /** 段间重叠（秒）：两边各带这么多上下文，切点两侧共淡化这么长 */
    const val OVERLAP_MIN = 0.5f
    const val OVERLAP_MAX = 1.0f
    const val OVERLAP_DEFAULT = 0.8f

    fun clampMaxSec(v: Float) = if (v.isNaN()) MAX_SEC_DEFAULT else v.coerceIn(MAX_SEC_MIN, MAX_SEC_MAX)
    fun clampOverlap(v: Float) = if (v.isNaN()) OVERLAP_DEFAULT else v.coerceIn(OVERLAP_MIN, OVERLAP_MAX)

    /**
     * 找切点（升序，均在 (0, n) 内）。每段长度在 [minLen, maxLen] 内，最后一段 ≤ maxLen；
     * 在 [last + maxLen − search, last + maxLen] 里找 20 ms 窗口绝对值和最小的位置（10 ms 步进）。
     * 剩余不足 maxLen 就不再切。minLen 至少 2 × overlap，保证相邻段的上下文不越过再前一个切点。
     */
    fun cuts(x: FloatArray, sr: Int, maxSec: Float, overlapSec: Float = OVERLAP_DEFAULT, searchSec: Float = 5f): IntArray {
        val n = x.size
        val maxLen = (clampMaxSec(maxSec) * sr).toInt()
        if (n <= maxLen) return IntArray(0)
        val ov = (clampOverlap(overlapSec) * sr).toInt()
        val minLen = maxOf(2 * ov + sr / 10, maxLen - (searchSec * sr).toInt(), maxLen / 2)
        val half = maxOf(1, sr / 100)
        val step = maxOf(1, sr / 100)
        val pre = DoubleArray(n + 1)
        for (i in 0 until n) pre[i + 1] = pre[i] + abs(x[i])
        val out = ArrayList<Int>()
        var last = 0
        val minAbs = 2 * ov + sr / 10
        while (n - last > maxLen) {
            // 正常：在 [last + minLen, last + maxLen] 里找，且给最后一段留够 minLen
            var lo = maxOf(last + minLen, half)
            var hi = minOf(last + maxLen, n - minLen, n - half)
            if (lo > hi) {
                // 剩下的不到两段正常长度：放宽到「两边都不短于 2 × 重叠」，在能让两段都不超长的范围里找最安静处
                lo = maxOf(last + minAbs, n - maxLen, half)
                hi = minOf(last + maxLen, n - minAbs, n - half)
                if (lo > hi) break
            }
            var best = hi; var bv = Double.MAX_VALUE; var i = hi
            // 从右往左找：同样安静时取更靠后的点（段更长、段数更少）
            while (i >= lo) {
                val v = pre[minOf(n, i + half)] - pre[maxOf(0, i - half)]
                if (v < bv) { bv = v; best = i }
                i -= step
            }
            out += best; last = best
        }
        return out.toIntArray()
    }

    /** 切点 → 段（带上下文）。上下文 = overlap 样本数，按文件首尾截断 */
    fun plan(n: Int, cuts: IntArray, overlap: Int): List<Seg> {
        val b = IntArray(cuts.size + 2).also { it[0] = 0; for (i in cuts.indices) it[i + 1] = cuts[i]; it[it.size - 1] = n }
        return (0 until b.size - 1).map { k ->
            val a = b[k]; val e = b[k + 1]
            Seg(k, a, e, if (k == 0) 0 else maxOf(0, a - overlap), if (k == b.size - 2) n else minOf(n, e + overlap))
        }
    }

    /** 输入样本位置 → 输出样本位置（四舍五入，单调） */
    fun mapPos(p: Long, inSr: Int, outSr: Int): Long = (p * outSr + inSr / 2) / inSr

    /** 升余弦淡入权重（第 i 个样本，共 len 个），淡出 = 1 − 淡入，两者相加恒为 1 */
    fun fadeIn(i: Int, len: Int): Float = (0.5 - 0.5 * cos(PI * (i + 0.5) / len)).toFloat()

    /**
     * 流式拼接器（输出样本域）。按顺序 [push] 每段推理结果，切点处以 fade 长度交叉淡化，其余部分立刻交给 [sink]。
     * 内存里只留上一段淡化区那一截（fade 个样本）。
     *
     * @param total 输出总长度（样本），[finish] 时补齐 / 截断到这个长度
     */
    class Stitcher(private val total: Long, private val fade: Int, private val sink: (FloatArray, Int, Int) -> Unit) {
        private var written = 0L
        private var tail: FloatArray? = null
        private var tailStart = 0L
        val position get() = written

        /**
         * @param y 本段输出，y[0] 对应输出位置 [start]
         * @param leftCut 与上一段的切点（输出位置），第一段传 -1
         * @param rightCut 与下一段的切点（输出位置），最后一段传 -1
         */
        fun push(y: FloatArray, start: Long, leftCut: Long, rightCut: Long) {
            val h = fade / 2
            fun at(p: Long): Float { val i = p - start; return if (i in 0 until y.size) y[i.toInt()] else 0f }
            // 1) 与上一段的淡化区 [leftCut - h, leftCut - h + fade)
            val prev = tail
            if (leftCut >= 0 && prev != null) {
                val f0 = tailStart
                require(f0 == written) { "拼接位置错乱：$f0 ≠ $written" }
                val buf = FloatArray(prev.size)
                for (i in prev.indices) { val w = fadeIn(i, prev.size); buf[i] = prev[i] * (1f - w) + at(f0 + i) * w }
                emit(buf, buf.size)
            }
            tail = null
            // 2) 中间直接写出，到下一个淡化区开头为止
            val end = if (rightCut >= 0) rightCut - h else total
            if (end > written) {
                val n = (end - written).toInt()
                val buf = FloatArray(n) { at(written + it) }
                emit(buf, n)
            }
            // 3) 留下与下一段的淡化区
            if (rightCut >= 0) {
                tailStart = written
                tail = FloatArray(fade) { at(written + it) }
            }
        }

        private fun emit(buf: FloatArray, n: Int) {
            val m = minOf(n.toLong(), total - written).toInt()
            if (m > 0) sink(buf, 0, m)
            written += maxOf(0, m)
        }

        /** 收尾：还没写够 total（理论上不会）就补静音 */
        fun finish() {
            tail?.let { emit(it, it.size); tail = null }
            while (written < total) {
                val n = minOf(65536L, total - written).toInt()
                emit(FloatArray(n), n)
            }
        }
    }

    /** 把模型输出长度对齐到期望长度：长了截尾、短了补零（不同合成器输出长度有一两帧的出入） */
    fun fit(y: FloatArray, want: Int): FloatArray = when {
        y.size == want -> y
        y.size > want -> y.copyOf(want)
        else -> y.copyOf(want)
    }
}

/**
 * 文件变声的内存判断（纯函数，单测覆盖）：要 fp32 时，按「合成器文件大小 × 系数 + 单段工作内存 + 余量」
 * 估算需要的内存，和系统可用内存比；不够就退回 int8。
 */
object FileVcMem {
    /** fp32 合成器常驻内存 ≈ 文件大小 × 1.6（权重 + ORT 预打包 / arena） */
    const val FP32_FACTOR = 1.6
    /** 至少留给系统和其他应用的余量 */
    const val HEADROOM = 200L shl 20

    /**
     * 单段工作内存估算（字节）：16k 输入 + 特征（100 帧/秒 × emb × 4 字节 × 3 份：原始 / 检索 / 保护后）
     * + 输出（outSr × 4 字节 × 2 份）+ 音高等零头。
     */
    fun segmentWork(segSec: Float, emb: Int, outSr: Int): Long {
        val s = segSec.toDouble()
        return (s * 16000 * 4 * 2 + s * 100 * emb * 4 * 3 + s * outSr * 4 * 2 + s * 100 * 64).toLong()
    }

    /** fp32 需要的内存（不含已在内存里的 HuBERT / RMVPE） */
    fun fp32Need(fp32Bytes: Long, segSec: Float, emb: Int, outSr: Int): Long =
        (fp32Bytes * FP32_FACTOR).toLong() + segmentWork(segSec, emb, outSr)

    enum class Why { OK, SWITCH_OFF, NO_FP32_FILE, LOW_RAM_DEVICE, NOT_ENOUGH_MEMORY }

    /**
     * @param want 开关（文件模式 fp32）
     * @param hasFp32 本音色有可用的 fp32 文件
     * @param lowRam 系统报低内存设备（ActivityManager.isLowRamDevice）
     * @param availBytes 系统可用内存（MemoryInfo.availMem − threshold）
     */
    fun decide(want: Boolean, hasFp32: Boolean, lowRam: Boolean, fp32Bytes: Long, availBytes: Long,
               segSec: Float, emb: Int, outSr: Int): Why = when {
        !want -> Why.SWITCH_OFF
        !hasFp32 -> Why.NO_FP32_FILE
        lowRam -> Why.LOW_RAM_DEVICE
        availBytes < fp32Need(fp32Bytes, segSec, emb, outSr) + HEADROOM -> Why.NOT_ENOUGH_MEMORY
        else -> Why.OK
    }

    /** 抛出的异常是不是内存不足（Java OOM，或 ORT 原生分配失败） */
    fun isOom(t: Throwable?): Boolean {
        var e = t; var depth = 0
        while (e != null && depth < 8) {
            if (e is OutOfMemoryError) return true
            val m = e.message?.lowercase() ?: ""
            if ("failed to allocate" in m || "bad_alloc" in m || "out of memory" in m || "std::bad_alloc" in m) return true
            e = e.cause; depth++
        }
        return false
    }
}
