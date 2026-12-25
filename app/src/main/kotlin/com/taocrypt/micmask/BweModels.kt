package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import micmask.core.Resample3
import java.nio.FloatBuffer

/**
 * 高频补全的 ORT 模型封装（不依赖 Android，桌面 ORT 也能跑；会话由调用方建好交进来，关会话也归调用方）。
 *
 * LavaSR v2：mel [1,80,T] → real、imag [1,1025,T]（图里已含 exp、上限 1e3、cos / sin），宿主做梅尔与 ISTFT（[BweDsp]）。
 * NovaSR：16 kHz 波形 [1,1,N] → 48 kHz [1,1,3N−4]，末尾补 4 个点到 3N。输入输出名按会话的第一个输入、第一个输出取。
 */
class LavaModel(private val env: OrtEnvironment, private val s: OrtSession) : BweModel {
    private val inName = s.inputNames.first()
    override fun run(win48: FloatArray, win16: FloatArray): FloatArray {
        require(win48.size % BweDsp.HOP == 0) { "窗口长度须为 512 的倍数" }
        val t = win48.size / BweDsp.HOP
        val mel = BweDsp.mel(win48)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mel), longArrayOf(1, BweDsp.N_MELS.toLong(), t.toLong())).use { x ->
            s.run(mapOf(inName to x)).use { r ->
                val re = (r.get(0) as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
                val im = (r.get(1) as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
                return BweDsp.istft(re, im, t)
            }
        }
    }
}

class NovaModel(private val env: OrtEnvironment, private val s: OrtSession) : BweModel {
    private val inName = s.inputNames.first()
    companion object {
        /** NovaSR 输出比 3N 少的点数（实测 3N−4，上游 PyTorch 同样） */
        const val SHORT = 4
        /**
         * NovaSR 输出相对 Resample3.Up 那一路的超前量（48 kHz 样本，正数 = NovaSR 早）。
         * 沙箱实测（src_male16 前 4 s，低频段互相关峰）：旧 72 抽头 Up 时为 35 = 其群延迟取整，NovaSR 自身与输入对齐；
         * 所以跟着 Up 的群延迟走（192 抽头时 95）。对齐后 8 kHz 附近两路相位才一致。
         */
        const val LEAD = Resample3.GD
    }
    override fun run(win48: FloatArray, win16: FloatArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(win16), longArrayOf(1, 1, win16.size.toLong())).use { x ->
            s.run(mapOf(inName to x)).use { r ->
                val b = (r.get(0) as OnnxTensor).floatBuffer
                val y = FloatArray(b.remaining()).also { b.get(it) }
                // 补齐到 3N 并按 LEAD 对齐到 Up 那一路
                return FloatArray(win48.size) { i -> val j = i - LEAD; if (j in y.indices) y[j] else 0f }
            }
        }
    }
}

/** 离线整段处理（录播转换、提取后试听）：16 kHz → 48 kHz，低频 = Resample3.Up，高频 = [model]，LR4 8 kHz 合并 */
object BweOffline {
    /** 离线块长 ≈ 9.98 s（1536 的倍数）：整段一次跑太长的音频时 T 过大占内存，按块跑、两侧留上下文、交叉淡化 */
    const val BLOCK = 1536 * 312
    const val CTX = 1536 * 10       // 320 ms
    const val XFADE = 1536          // 32 ms
    /**
     * 文件变声（阶段 B5）用的小块 ≈ 2.98 s：中间激活随块长涨（沙箱 30 s 语音：LavaSR fp16 10 s 块原生堆 +212 MB，NovaSR 10 s 块 +1.1 GB），
     * 文件变声一段最长 60 s、可能连着做很多段，用小块把峰值压下来；LavaSR 3 s 块与 10 s 块结果几乎相同（fp16 SNR 170 dB，int8 31 dB，
     * 同样 320 ms 上下文 + 32 ms 淡化），还略快。NovaSR 再小一档，见 [BLOCK_FILE_NOVA]。
     */
    const val BLOCK_FILE = 1536 * 93
    /** 文件变声里 NovaSR 的块 ≈ 0.99 s（沙箱 3 s 块原生堆仍 +0.54 GB；与 3 s 块结果 SNR 67 dB） */
    const val BLOCK_FILE_NOVA = 1536 * 31

    /** [model] 为 null = 普通重采样。返回 3 × 输入个样本。[block] 块长（48 kHz 样本，1536 的倍数），默认 [BLOCK] */
    fun process(pcm16k: FloatArray, model: BweModel?, progress: (Float) -> Unit = {}, block: Int = BLOCK): FloatArray {
        val up = Resample3.Up().process(pcm16k)
        if (model == null) return up
        val geo = BweBlocks(block, CTX, XFADE)
        val hf = geo.runAll(up, { s0, w48 ->
            val w16 = FloatArray(w48.size / 3) { i -> val j = s0 / 3 + i; if (j in 0 until pcm16k.size) pcm16k[j.toInt()] else 0f }
            model.run(w48, w16)
        }, progress)
        return LinkwitzRiley4().merge(up, hf)
    }
}
