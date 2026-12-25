package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 阶段 B6 / S2：SVC 合成器拆成三段跑（方案见 work/svc-npu/PLAN.md）。
 *  1. 前半图（[VocoderSplit.planSvc] 剪出来的 enc_p + flow + 说话人条件，CPU）：按原来的块（每块最多 maxFrames 帧、两侧 ctx 帧上下文）
 *     算 z 与 cond，相邻块重叠处线性交叉淡化，拼成整段；
 *  2. NSF 正弦源整段在图外算（[SvcNsfSource]，固定种子）；
 *  3. dec 用固定帧长 [win] 的图分块跑（[SvcDecChunks]：两侧各 [ctx] 帧上下文、相邻块 [xf] 帧交叉淡化），
 *     图由调用方给（骁龙 HTP fp16，或单测里的 ORT CPU）。
 */
class SvcSplit(
    val front: OrtSession,
    val z: String, val cond: String?,
    val nsfW: FloatArray, val nsfB: Float, val upp: Int,
    /** dec 一块：z[cz·win]、har[win·upp]、cond[c0·win]? → y[win·upp] */
    val dec: (FloatArray, FloatArray, FloatArray?) -> FloatArray,
    val win: Int = WIN, val ctx: Int = CTX, val xf: Int = XF,
    /** 日志用：NPU fp16 V75 · T=256 … */
    val desc: String = "",
) {
    companion object {
        const val WIN = 256
        const val CTX = 8
        const val XF = 8

        /**
         * 阶段 B8：骁龙 HTP 上 dec 图里任何一维（主要是最后两级的时间轴，长 T·upp/2、T·upp）都不超过 [NPU_MAX_LEN]。
         * B7 用 T=256：第 4 级 65536 点、输出 131072 点，真机（vivo V2329A SM8650，QNN 2.42）与同图 CPU fp32 只有 SNR 5.4 dB，
         * 而沙箱 CPU 模拟 fp16 同图同输入 39 dB，所以不是 fp16 精度问题（实测）；实时 RVC 的 NPU 声码器每块只有几十帧，
         * 最长一维远小于 65536，SNR 正常。推断：HTP 上一维长度 ≥ 65536 时越界（16 位下标），未真机验证。
         * 阶段 B9 更正：B8 真机 T=120 SNR 仍是 5.2 dB，这个推断不成立；真正的差异像是 conv_post 前 LeakyRelu(0.01) 在 HTP 上
         * 被当成 0.1（沙箱模拟吻合，推断），改法见 [DecOnnx.writeGraph] lastMax。T=120 保留：编译快、内存小（真机峰值 967 MB，T=256 时 1.9 GB）。
         */
        const val NPU_MAX_LEN = 65535

        /** NPU 用的块长：T·upp ≤ [NPU_MAX_LEN]，取 8 的倍数，最多 [WIN]（upp=512 → 120） */
        fun npuWin(upp: Int): Int = minOf(WIN, (NPU_MAX_LEN / upp.coerceAtLeast(1)) / 8 * 8).coerceAtLeast(2 * CTX + XF + 8)
    }
}

object SvcDecChunks {
    /** 块数（日志用） */
    fun count(t: Int, win: Int, ctx: Int, xf: Int): Int {
        val step = win - 2 * ctx - xf
        require(step > 0) { "块长 $win 太短（上下文 $ctx、交叉淡化 $xf）" }
        return if (t <= 0) 0 else (t + step - 1) / step
    }

    /**
     * 整段 z[cz·T]（按通道存：z[c·T + i]）、har[T·upp]、cond[c0·T]?（同样按通道），按固定 [win] 帧分块跑 [dec]，拼回 y[T·upp]。
     * 第 i 块的有效区从 a = i·step 开始（step = win − 2·ctx − xf），送进图的是 [a − ctx, a − ctx + win)，但不越出 [0, t)
     * （第一块从 0 开始，最后几块右端对齐 t；整段不足 win 帧时从 0 开始、右边补 0）；
     * 保留 [a, a + step + xf)，开头 xf 帧与上一块线性交叉淡化（最后一块保留到结尾）。
     */
    fun run(z: FloatArray, cz: Int, har: FloatArray, cond: FloatArray?, c0: Int, t: Int, upp: Int,
            win: Int, ctx: Int, xf: Int, dec: (FloatArray, FloatArray, FloatArray?) -> FloatArray,
            onChunk: (Int, Int) -> Unit = { _, _ -> }): FloatArray {
        val step = win - 2 * ctx - xf
        require(step > 0) { "块长 $win 太短（上下文 $ctx、交叉淡化 $xf）" }
        require(z.size == cz * t && har.size >= t * upp) { "z / har 长度不符" }
        val out = FloatArray(t * upp)
        val n = count(t, win, ctx, xf)
        val zw = FloatArray(cz * win); val hw = FloatArray(win * upp); val cw = if (cond != null) FloatArray(c0 * win) else null
        for (k in 0 until n) {
            // 窗口：有效区左边留 ctx 帧；整段够长时窗口不越出 [0, t)（越界补 0 会和整图在开头 / 结尾的卷积补零不一样，
            // 沙箱实测开头几帧误差到 0.15），所以第一块从 0 开始、最后几块靠右对齐到 t
            val a = k * step; val ws = if (t >= win) (a - ctx).coerceIn(0, t - win) else 0
            java.util.Arrays.fill(zw, 0f); java.util.Arrays.fill(hw, 0f); cw?.let { java.util.Arrays.fill(it, 0f) }
            val lo = maxOf(0, ws); val hi = minOf(t, ws + win)
            if (hi > lo) {
                for (c in 0 until cz) System.arraycopy(z, c * t + lo, zw, c * win + (lo - ws), hi - lo)
                System.arraycopy(har, lo * upp, hw, (lo - ws) * upp, (hi - lo) * upp)
                if (cond != null && cw != null) for (c in 0 until c0) System.arraycopy(cond, c * t + lo, cw, c * win + (lo - ws), hi - lo)
            }
            val y = dec(zw, hw, cw)
            require(y.size >= win * upp) { "dec 输出 ${y.size} 个采样点，应为 ${win * upp}" }
            val last = k == n - 1
            val keepE = if (last) t else minOf(t, a + step + xf)
            val fade = if (k == 0) 0 else xf * upp
            val from = (a - ws) * upp
            for (i in 0 until (keepE - a) * upp) {
                val at = a * upp + i
                val v = y[from + i]
                out[at] = if (i < fade) { val w = (i + 0.5f) / fade; out[at] * (1f - w) + v * w } else v
            }
            onChunk(k + 1, n)
        }
        return out
    }

    /**
     * 前半图按块跑（块的划分同整图合成：[SvcModel.chunks]），z / cond 在重叠处交叉淡化后拼成整段。
     * 返回 (z[cz·T], cond[c0·T]?, cz, c0)。cond 是 [1,c0,1] 时铺满每一帧。
     */
    fun front(env: OrtEnvironment, sp: SvcSplit, conf: SvcModel.Conf, layout: SvcModel.Layout,
              c: FloatArray, f0: FloatArray, uv: FloatArray, vol: FloatArray?, noise: FloatArray, t: Int, spk: Int,
              maxFrames: Int, ctxFrames: Int, xfFrames: Int): Front {
        var zAll: FloatArray? = null; var cAll: FloatArray? = null; var cz = 0; var c0 = 0
        val plan = SvcModel.chunks(t, maxFrames, ctxFrames, xfFrames)
        val d = conf.dim; val ch = SvcModel.NOISE_CH
        for ((k, ck) in plan.withIndex()) {
            val l = ck.b - ck.a
            val ins = LinkedHashMap<String, OnnxTensor>()
            try {
                val names = sp.front.inputNames
                fun put(n: String, mk: () -> OnnxTensor) { if (n in names) ins[n] = mk() }
                put("c") { OnnxTensor.createTensor(env, FloatBuffer.wrap(c.copyOfRange(ck.a * d, ck.b * d)), longArrayOf(1, l.toLong(), d.toLong())) }
                put("f0") { OnnxTensor.createTensor(env, FloatBuffer.wrap(f0.copyOfRange(ck.a, ck.b)), longArrayOf(1, l.toLong())) }
                put("mel2ph") { OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(l) { it + 1L }), longArrayOf(1, l.toLong())) }
                put("uv") { OnnxTensor.createTensor(env, FloatBuffer.wrap(uv.copyOfRange(ck.a, ck.b)), longArrayOf(1, l.toLong())) }
                put("noise") {
                    val nz = FloatArray(ch * l); for (q in 0 until ch) System.arraycopy(noise, q * t + ck.a, nz, q * l, l)
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(nz), longArrayOf(1, ch.toLong(), l.toLong()))
                }
                put("sid") {
                    if (layout.sid == SvcModel.Sid.MIX) { val n = conf.characters.size; OnnxTensor.createTensor(env, FloatBuffer.wrap(SvcModel.mixRows(l, n, spk)), longArrayOf(l.toLong(), n.toLong())) }
                    else OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(spk.coerceAtLeast(0).toLong())), longArrayOf(1))
                }
                if (vol != null) put("vol") { OnnxTensor.createTensor(env, FloatBuffer.wrap(vol.copyOfRange(ck.a, ck.b)), longArrayOf(1, l.toLong())) }
                val want = listOfNotNull(sp.z, sp.cond).toSet()
                sp.front.run(ins, want).use { r ->
                    val zt = r.get(sp.z).get() as OnnxTensor
                    val zs = (zt.info as TensorInfo).shape
                    cz = zs[1].toInt(); require(zs[2].toInt() == l) { "前半图 z 帧数 ${zs[2]} ≠ $l" }
                    val zb = FloatArray(cz * l); zt.floatBuffer.get(zb)
                    val za = zAll ?: FloatArray(cz * t).also { zAll = it }
                    blend(za, zb, cz, t, l, ck, k == 0, k == plan.size - 1, xfFrames)
                    if (sp.cond != null) {
                        val ct = r.get(sp.cond).get() as OnnxTensor
                        val cs = (ct.info as TensorInfo).shape
                        c0 = cs[1].toInt(); val cl = cs[2].toInt()
                        val cb = FloatArray(c0 * cl); ct.floatBuffer.get(cb)
                        // [1,c0,1] → 铺满 l 帧；[1,c0,l] 原样
                        val cfull = if (cl == l) cb else FloatArray(c0 * l).also { o -> for (q in 0 until c0) java.util.Arrays.fill(o, q * l, (q + 1) * l, cb[q * cl]) }
                        val ca = cAll ?: FloatArray(c0 * t).also { cAll = it }
                        blend(ca, cfull, c0, t, l, ck, k == 0, k == plan.size - 1, xfFrames)
                    }
                }
            } finally { ins.values.forEach { runCatching { it.close() } } }
        }
        return Front(zAll ?: FloatArray(0), cAll, cz, c0, plan.size)
    }

    class Front(val z: FloatArray, val cond: FloatArray?, val cz: Int, val c0: Int, val chunks: Int)

    /** 块 [ck] 的结果 b[ch·l]（帧 ck.a..ck.b）写进整段 dst[ch·t]：保留 [s, e(+xf))，开头 xf 帧与上一块交叉淡化 */
    private fun blend(dst: FloatArray, b: FloatArray, ch: Int, t: Int, l: Int, ck: SvcModel.Chunk, first: Boolean, last: Boolean, xf: Int) {
        val keepE = if (last) ck.e else minOf(t, ck.e + xf)
        val fade = if (first) 0 else xf
        for (c in 0 until ch) for (i in ck.s until keepE) {
            val v = b[c * l + (i - ck.a)]
            val j = i - ck.s
            dst[c * t + i] = if (j < fade) { val w = (j + 0.5f) / fade; dst[c * t + i] * (1f - w) + v * w } else v
        }
    }
}
