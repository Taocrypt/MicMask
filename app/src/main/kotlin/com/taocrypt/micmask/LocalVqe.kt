package com.taocrypt.micmask

import java.io.File

/**
 * LocalVQE 回声消除（localai-org/LocalVQE，Apache-2.0；推理 ggml，MIT），软件回声消除的实验后端。
 *
 * 模型 localvqe-v1.4-aec-200K-f32.gguf（约 2.9 MB，LocalAI-io/LocalVQE，Apache-2.0）：16 kHz、帧移 256（16 ms），
 * 需要参考信号。原生库 libmicmask_lvqe.so 由 app/src/main/cpp 在 CI 编译（按固定提交拉 LocalVQE 源码）。
 *
 * [Bridge] 把 AEC 的 10 ms / 16 kHz（160 样本）帧攒成 256 的 hop 交给模型，输出再按 160 取回：
 * 输出最前面补 256 个零，之后延迟固定 = 256 样本（16 ms）+ 模型自身的帧延迟。非线程安全。
 */
class LocalVqe private constructor(private val h: Long) : AutoCloseable {
    companion object {
        const val MODEL = "localvqe-v1.4-aec-200K-f32.gguf"
        const val SR = 16000
        val available: Boolean by lazy { runCatching { System.loadLibrary("micmask_lvqe"); true }.getOrDefault(false) }
        fun open(f: File, threads: Int = 1): LocalVqe? {
            if (!available || !f.isFile) return null
            val h = runCatching { nNew(f.absolutePath, threads) }.getOrDefault(0L)
            return if (h == 0L) null else LocalVqe(h)
        }
        @JvmStatic private external fun nNew(path: String, threads: Int): Long
        @JvmStatic private external fun nFree(h: Long)
        @JvmStatic private external fun nHop(h: Long): Int
        @JvmStatic private external fun nRate(h: Long): Int
        @JvmStatic private external fun nFrame(h: Long, mic: FloatArray, ref: FloatArray, out: FloatArray): Int
        @JvmStatic private external fun nReset(h: Long)
        @JvmStatic private external fun nError(h: Long): String
    }

    val hop = nHop(h)
    val rate = nRate(h)
    private var closed = false
    fun frame(mic: FloatArray, ref: FloatArray, out: FloatArray): Int = nFrame(h, mic, ref, out)
    fun reset() = nReset(h)
    fun error(): String = nError(h)
    override fun close() { if (!closed) { closed = true; nFree(h) } }

    /** 160 样本进、160 样本出（int16 刻度的 float，内部换成 −1..1） */
    class Bridge(private val m: LocalVqe) {
        private val hop = m.hop
        private val mic = FloatArray(hop); private val ref = FloatArray(hop); private val out = FloatArray(hop)
        private var fill = 0
        private val refQ = FloatArray(hop * 8); private var refN = 0; private var refR = 0
        private val outQ = FloatArray(hop * 4); private var outN = hop       // 先补一个 hop 的零
        var lastRc = 0; private set
        val latency16 get() = hop

        fun render(r: FloatArray) {
            val n = r.size
            if (refN + n > refQ.size) { val drop = refN + n - refQ.size; System.arraycopy(refQ, drop, refQ, 0, refN - drop); refN -= drop }
            for (i in 0 until n) refQ[refN + i] = r[i] / 32768f
            refN += n
        }

        /** [x] 160 个麦克风样本 → [y] 160 个处理后样本（int16 刻度）。返回 false = 模型报错（本帧 y 为原样） */
        fun capture(x: FloatArray, y: FloatArray): Boolean {
            var ok = true
            var i = 0
            while (i < x.size) {
                val k = minOf(hop - fill, x.size - i)
                for (j in 0 until k) {
                    mic[fill + j] = x[i + j] / 32768f
                    ref[fill + j] = if (refR < refN) refQ[refR++] else 0f
                }
                fill += k; i += k
                if (fill == hop) {
                    lastRc = m.frame(mic, ref, out)
                    if (lastRc != 0) { ok = false; System.arraycopy(mic, 0, out, 0, hop) }
                    if (outN + hop <= outQ.size) { System.arraycopy(out, 0, outQ, outN, hop); outN += hop }
                    fill = 0
                }
            }
            if (refR > 0) { System.arraycopy(refQ, refR, refQ, 0, refN - refR); refN -= refR; refR = 0 }
            val n = minOf(y.size, outN)
            for (j in 0 until n) y[j] = outQ[j] * 32768f
            for (j in n until y.size) y[j] = 0f
            System.arraycopy(outQ, n, outQ, 0, outN - n); outN -= n
            return ok
        }
    }
}
