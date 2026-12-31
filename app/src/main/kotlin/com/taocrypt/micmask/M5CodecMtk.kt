package com.taocrypt.micmask

import android.content.Context
import com.google.ai.edge.litert.TensorBuffer
import micmask.core.M5Codebooks
import micmask.core.M5NpuCodec
import micmask.core.M5NpuFirstUseCheck
import micmask.core.M5NpuRope
import java.io.File

/**
 * M5 codec 上天玑 NPU（实验，2026-12-31，**未经真机验证**）。与骁龙路线（[micmask.core.M5CodecNpu]）同一个静态图口径，
 * 只是图预先写成 .tflite（沙箱 /workspace/work/mtknpu/onnx2tfl.py，见 notes/mtk-tts-npu.md），手机上经 LiteRT CompiledModel + 联发科编译插件编译：
 *
 *  - 文件（[M5NpuStore] 天玑分支，M5 目录 npu-mtk/）：m5_codec_mtk_f16w.tflite（fp16 权重，1520 个算子，沙箱 MT6989 离线编译为单分区）、
 *    m5_codebooks_16x2048x256.f16（码本表；联发科编译器不收 GATHER，查表放 CPU：[M5Codebooks]）。
 *  - 输入按名字喂（布局 NWC）：q_first / q_rest [1,1,4,256]、rope_cos / rope_sin [1,1,4,64]、attn_mask [4,75]（[M5NpuRope]）、
 *    past [16,16,71,64]、conv_0..20 [1,1,T_i,C_i]；输出 audio [1,1,7680,1]、present、next_conv_0..20（与输入同形状，原样抄回输入）。
 *  - 编译缓存 files/m5npu/codec.mtk_<tflite sha8>_<LiteRT 版本>.cache/（[TtsNpuSessions.Mtk]：崩溃保护、缓存完整性、读写闸）。
 *  - 第一次与 CPU codec 比 SNR（内置音色的前 16 帧码，[M5NpuCodec.firstUseCheck]，阈值同 QnnVocoder），通过写 .check.json，
 *    不通过 / 出错写 .fail.json（同一 App 版本不再试，用户重新打开开关清掉）并删编译缓存。
 *
 * 每块日志由 [micmask.core.M5Engine] 打（codec=npu-mtk 每块耗时）；这里打编译 / 加载耗时与首块耗时。
 */
class M5CodecMtk private constructor(
    private val mm: TtsNpuSessions.MtkModel, private val books: M5Codebooks, private val base: File, private val checkCodes: IntArray?,
) : M5NpuCodec {
    companion object {
        const val KIND = "npu-mtk"
        const val CONV_STATES = 21
        /** 各卷积状态的元素数（[1,1,T,C] 的 T·C，来自转换器报告 m5_codec_mtk_f16w.json） */
        val CONV_SIZES = intArrayOf(1024, 6144, 6144, 6144, 6144, 4608, 13824, 41472, 1920, 2304, 6912, 20736, 768, 1152, 3456, 10368, 288, 576, 1728, 5184, 576)
        const val KV_SIZE = 16 * 16 * M5NpuRope.PAST * 64
        const val AUDIO = M5NpuRope.FRAMES * micmask.core.M5Engine.HOP
        const val CHECK_FRAMES = 16
        private const val WHAT = "M5 codec 天玑 NPU"

        fun cacheDir(ctx: Context) = File(ctx.filesDir, "m5npu")
        fun base(ctx: Context) = File(cacheDir(ctx), "codec.mtk_${M5NpuStore.MTK_MODELS[0].sha256.take(8)}_${MtkVocoder.VERSION}")

        /** 建天玑 NPU codec（加载线程上；首次编译可能要几分钟）。不能用时抛异常（消息进日志），引擎回退 CPU */
        fun open(ctx: Context): M5CodecMtk {
            check(M5NpuStore.ready(ctx, M5NpuStore.Vendor.MTK)) { "天玑 NPU 模型文件不全（缺 ${M5NpuStore.missing(ctx, M5NpuStore.Vendor.MTK).joinToString { it.file }}）" }
            val d = M5NpuStore.dir(ctx, M5NpuStore.Vendor.MTK)
            val tl = System.nanoTime()
            val books = M5Codebooks.load(File(d, M5NpuStore.MTK_BOOKS))
            val bookMs = (System.nanoTime() - tl) / 1_000_000
            val b = base(ctx)
            val mm = TtsNpuSessions.Mtk.open(File(d, M5NpuStore.MTK_TFL), b, WHAT)
            val need = !TtsNpuVerdict.passed(b)
            val codes = if (need) runCatching { M5Voices.load(ctx, M5Voices.BUILTIN).codes }.getOrNull()?.let { c ->
                val f = minOf(CHECK_FRAMES, c.size / micmask.core.M5Engine.CODEBOOKS) / M5NpuRope.FRAMES * M5NpuRope.FRAMES
                c.copyOf(f * micmask.core.M5Engine.CODEBOOKS)
            } else null
            val codec = try { M5CodecMtk(mm, books, b, codes) } catch (t: Throwable) {
                L.e("$WHAT：建输入输出缓冲失败；${LiteRtDiag.chain(t)}", t)
                TtsNpuSessions.Mtk.markFail(b, "建输入输出缓冲失败：${t.message?.take(160)}"); mm.settled(false); mm.close()
                throw IllegalStateException("天玑 NPU 建输入输出缓冲失败：${t.message}", t)
            }
            if (!need) mm.settled(true)
            else if (codes == null || codes.isEmpty()) { L.w("$WHAT：读不到内置音色的码，跳过首次校验"); mm.settled(true) }
            L.i("$WHAT：${mm.desc} · 码本表 ${bookMs}ms" + if (need) " · 待首次校验" else " · 已校验过")
            return codec
        }
    }

    override val kind: String get() = KIND

    private val m = mm.model
    private val inNames = listOf("q_first", "q_rest", "rope_cos", "rope_sin", "attn_mask", "past") + (0 until CONV_STATES).map { "conv_$it" }
    private val outNames = listOf("audio", "present") + (0 until CONV_STATES).map { "next_conv_$it" }
    private val ins: Map<String, TensorBuffer> = LinkedHashMap<String, TensorBuffer>().also { mp -> for (n in inNames) mp[n] = m.createInputBuffer(n) }
    private val outs: Map<String, TensorBuffer> = LinkedHashMap<String, TensorBuffer>().also { mp -> for (n in outNames) mp[n] = m.createOutputBuffer(n) }
    private val lock = Any()

    override fun newRun(): M5NpuCodec.Run = Run()

    override fun firstUseCheck(): M5NpuFirstUseCheck? {
        val c = checkCodes?.takeIf { it.isNotEmpty() } ?: return null
        return M5NpuFirstUseCheck(c) { snr, detail ->
            val ok = TtsNpuVerdict.record(base, WHAT, snr, "$detail · ${mm.desc}", TtsNpuSessions.Mtk.failFile(base))
            if (!ok) runCatching { TtsNpuSessions.Mtk.cache(base).deleteRecursively() }
            mm.settled(ok)
            ok
        }
    }

    private inner class Run : M5NpuCodec.Run {
        private var off = 0L
        private var first = true
        private val fr = M5NpuRope.FRAMES
        private val qf = FloatArray(fr * M5Codebooks.DIM)
        private val qr = FloatArray(fr * M5Codebooks.DIM)
        private val cos = FloatArray(fr * M5NpuRope.DIM)
        private val sin = FloatArray(fr * M5NpuRope.DIM)
        private val mask = FloatArray(fr * M5NpuRope.KEYS)

        override fun run(codes: IntArray, from: Int, n: Int, last: Boolean): FloatArray = synchronized(lock) {
            require(n in 1..fr) { "NPU codec 每块 1–4 帧，实为 $n" }
            require(n == fr || last) { "NPU codec 只有最后一块可以不足 4 帧（$n）" }
            if (first) {
                // 一次合成开始：状态清零（输入缓冲是模型共用的，上一次合成留下的状态不能带过来）
                ins.getValue("past").writeFloat(FloatArray(KV_SIZE))
                for (k in 0 until CONV_STATES) ins.getValue("conv_$k").writeFloat(FloatArray(CONV_SIZES[k]))
                first = false
            }
            books.lookup(codes, from, n, fr, qf, qr)
            M5NpuRope.cosSin(off, cos, sin); M5NpuRope.mask(off, mask)
            ins.getValue("q_first").writeFloat(qf); ins.getValue("q_rest").writeFloat(qr)
            ins.getValue("rope_cos").writeFloat(cos); ins.getValue("rope_sin").writeFloat(sin)
            ins.getValue("attn_mask").writeFloat(mask)
            MtkVocoder.infer { m.run(ins, outs) }
            val a = outs.getValue("audio").readFloat()
            require(a.size >= AUDIO) { "NPU 输出 ${a.size} 样本 < $AUDIO" }
            if (!last) {
                ins.getValue("past").writeFloat(outs.getValue("present").readFloat())
                for (k in 0 until CONV_STATES) ins.getValue("conv_$k").writeFloat(outs.getValue("next_conv_$k").readFloat())
            }
            off += fr
            if (n == fr && a.size == AUDIO) a else a.copyOf(n * micmask.core.M5Engine.HOP)
        }

        override fun close() {}
    }

    override fun close() {
        synchronized(lock) {
            ins.values.forEach { runCatching { it.close() } }; outs.values.forEach { runCatching { it.close() } }
            mm.close()
        }
    }
}
