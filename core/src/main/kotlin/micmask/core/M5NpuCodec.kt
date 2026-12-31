package micmask.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * M5 codec 的 NPU 实现（实验，2026-12-31，未真机验证）：骁龙 QNN HTP（[M5CodecNpu]，kind "npu-qnn"）或天玑 NeuroPilot
 * （App 的 M5CodecMtk，kind "npu-mtk"）。[M5Engine.npuOpen] 由宿主建好返回；建失败抛异常，引擎回退 CPU codec。
 *
 * 约定（两家相同）：每块固定 4 帧（[M5NpuRope.FRAMES]），状态（KV 71 帧 + 21 个卷积状态）在 [Run] 里逐块带下去；
 * 最后一块可以不足 4 帧（补 0 码，只取前 n 帧样本，codec 因果）。
 */
interface M5NpuCodec : AutoCloseable {
    /** 日志里的 codec 名："npu-qnn" / "npu-mtk" */
    val kind: String

    fun newRun(): Run

    /** 一次合成的状态；不是线程安全的，一次合成内按顺序调用 */
    interface Run : AutoCloseable {
        /** 解码 codes[from, from+n) 帧（帧优先，每帧 16 码）→ n·1920 样本；n < 4 只允许在最后一块 */
        fun run(codes: IntArray, from: Int, n: Int, last: Boolean): FloatArray
    }

    /**
     * 首次使用校验（[M5Engine.load] 在建好 NPU 后调用）：返回非空时引擎用固定样本码同时跑 CPU codec 与 NPU，
     * 算整段波形 SNR 交给 [M5NpuFirstUseCheck.decide]，返回 false 就关掉 NPU、改用 CPU。null = 不校验（已有结论或宿主不要）。
     */
    fun firstUseCheck(): M5NpuFirstUseCheck? = null
}

/** [codes]：固定样本码（帧优先，取整 4 帧块）；[decide]：snr = null 表示校验中出错（[detail] 是原因），返回是否启用 NPU */
class M5NpuFirstUseCheck(val codes: IntArray, val decide: (snr: Double?, detail: String) -> Boolean)

/**
 * 天玑 M5 codec 图（m5_codec_mtk_f16w.tflite）不含码本查表（联发科编译器不收 GATHER），CPU 侧按 fp16 码本表
 * m5_codebooks_16x2048x256.f16（[books]×[vocab]×[dim]，小端 IEEE half）查出图的两个输入（NWC 布局 [1,1,4,256]，即 [t][c]）：
 *  - q_first[t] = 表[0][code[0,t]]
 *  - q_rest[t]  = Σ_{b=1..15} 表[b][code[b,t]]（fp32 依次累加，与原图 /Add_2…/Add_15 同序）
 * 原图的表是 fp32（/Div_*_output_0），fp16 表与之相对误差约 4e-4（tools/m5mtk_fixture.py）。
 */
class M5Codebooks(private val bits: ShortArray, val books: Int = BOOKS, val vocab: Int = VOCAB, val dim: Int = DIM) {
    companion object {
        const val BOOKS = 16
        const val VOCAB = 2048
        const val DIM = 256
        const val BYTES = BOOKS.toLong() * VOCAB * DIM * 2

        /** 读码本表文件（大小必须是 16×2048×256×2 字节） */
        fun load(f: File): M5Codebooks {
            require(f.length() == BYTES) { "码本表 ${f.name} 大小 ${f.length()} ≠ $BYTES" }
            val s = ShortArray((BYTES / 2).toInt())
            RandomAccessFile(f, "r").use { raf ->
                val mb = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, BYTES).order(ByteOrder.LITTLE_ENDIAN)
                mb.asShortBuffer().get(s)
            }
            return M5Codebooks(s)
        }

        /** IEEE 754 half → float（含非规格化、Inf / NaN） */
        fun halfToFloat(h: Int): Float {
            val s = (h ushr 15) and 1; val e = (h ushr 10) and 0x1f; val m = h and 0x3ff
            val bits = when {
                e == 0 -> if (m == 0) s shl 31 else {
                    var mm = m; var ee = -14
                    while (mm and 0x400 == 0) { mm = mm shl 1; ee-- }
                    (s shl 31) or ((ee + 127) shl 23) or ((mm and 0x3ff) shl 13)
                }
                e == 31 -> (s shl 31) or (0xff shl 23) or (m shl 13)
                else -> (s shl 31) or ((e - 15 + 127) shl 23) or (m shl 13)
            }
            return java.lang.Float.intBitsToFloat(bits)
        }

        private val LUT: FloatArray by lazy { FloatArray(65536) { halfToFloat(it) } }
    }

    init { require(bits.size.toLong() == books.toLong() * vocab * dim) { "码本表长度 ${bits.size} ≠ $books×$vocab×$dim" } }

    /**
     * codes[from, from+n)（帧优先，每帧 [books] 个码）→ [qFirst] / [qRest]（各 frames×dim，[t][c]）。
     * t ≥ n 的帧按码 0 查（与 QNN 路线最后一块补 0 码一致）。码越界抛异常。
     */
    fun lookup(codes: IntArray, from: Int, n: Int, frames: Int, qFirst: FloatArray, qRest: FloatArray) {
        require(n in 1..frames && qFirst.size == frames * dim && qRest.size == frames * dim)
        val lut = LUT
        java.util.Arrays.fill(qRest, 0f)
        for (t in 0 until frames) {
            val o = t * dim
            for (b in 0 until books) {
                val c = if (t < n) codes[(from + t) * books + b] else 0
                require(c in 0 until vocab) { "码越界：第 $b 本 $c" }
                val base = (b * vocab + c) * dim
                if (b == 0) for (i in 0 until dim) qFirst[o + i] = lut[bits[base + i].toInt() and 0xffff]
                else for (i in 0 until dim) qRest[o + i] += lut[bits[base + i].toInt() and 0xffff]
            }
        }
    }
}
