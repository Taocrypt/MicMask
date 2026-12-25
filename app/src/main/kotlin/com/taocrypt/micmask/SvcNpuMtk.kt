package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import micmask.core.SvcModel
import micmask.core.SvcSplit
import micmask.core.VocoderSplit
import java.io.File

/**
 * 文件变声 SVC 合成器的天玑 NPU 路径（阶段 B10-MTK，**未经天玑真机验证**）。由 [SvcNpu.prepare] 在天玑机型上调用。
 *
 * 和骁龙路径同一套拆分（[VocoderSplit.planSvc]：前半图 enc_p + flow 走 CPU，正弦源 [micmask.core.SvcNsfSource] 在图外算，
 * dec 按 [SvcSplit.npuWin] 帧分块、两侧各 8 帧上下文、8 帧交叉淡化），只是 dec 换成 [MtkSvcDec]（LiteRT + NeuroPilot）。
 * 拆分目录和拆分代码与骁龙共用（[SvcNpu.splitDir] / [SvcNpu.readSplit] / [SvcNpu.writeSplit]，阶段 B11 合并时抽出）。
 * dec 每块和天玑音高每窗都走 FileVcRun 里的同一把 NPU 锁（分段重叠时两个线程不同时向 APU 提交）。
 */
internal object SvcNpuMtk {
    /** 天玑 dec 块长：先沿用骁龙的 T（upp=512 → 120，最长一维 61440 < 65536）；天玑的张量长度限制未知，真机再调 */
    fun win(upp: Int): Int = SvcSplit.npuWin(upp)

    fun prepare(ctx: Context, env: OrtEnvironment, name: String, synF: File, conf: SvcModel.Conf, layout: SvcModel.Layout,
                onStage: (String) -> Unit, frontOpts: () -> OrtSession.SessionOptions): SvcNpu.Ready {
        if (!MtkSvcDec.supported()) throw SvcNpu.Unavailable(tr("本机不是支持的天玑芯片"))
        val t0 = System.nanoTime()
        val d = SvcNpu.splitDir(ctx, name, synF)
        val blob = File(d, "dec.mmvoc")
        var sp = SvcNpu.readSplit(d)
        // 失败记忆：有拆分结果才知道块长
        sp?.let { s0 ->
            MtkSvcDec.prevFail(blob, win(s0.upp))?.let { why ->
                L.i("SVC 天玑 NPU：这个模型上次 NPU 校验不通过（$why），直接用 CPU，不再编译")
                throw SvcNpu.Unavailable(tr("这个模型上次 NPU 校验不通过，直接用 CPU"))
            }
        }
        if (sp == null) sp = SvcNpu.writeSplit(d, name, synF, "SVC 天玑 NPU")
        val front = sp.front; val zName = sp.zName; val condName = sp.condName
        val upp = sp.upp; val nsfW = sp.nsfW; val nsfB = sp.nsfB
        val t = win(upp)
        val closers = ArrayList<AutoCloseable>()
        try {
            val needSamples = !File(MtkSvcDec.base(blob, t).path + ".json").isFile
            val samples = if (!needSamples) emptyList() else frontOpts().let { fo ->
                closers += fo
                env.createSession(front.absolutePath, fo).use { fs -> SvcNpu.samples(env, fs, conf, layout, zName, condName, t, nsfW, nsfB, upp) }
            }
            val dec = MtkSvcDec.open(env, blob, t, condName != null, samples, onStage)
                ?: throw SvcNpu.Unavailable(MtkSvcDec.lastWhy ?: tr("NPU 合成器不可用"))
            closers += dec
            val fo = frontOpts().also { closers += it }
            val fs = env.createSession(front.absolutePath, fo).also { closers += it }
            val desc = "天玑 NPU fp16 ${MtkSvcDec.chip()} T=$t ${MtkSvcDec.lastDesc}（未经真机验证）"
            val split = SvcSplit(fs, zName, condName, nsfW, nsfB, upp, { z, h, c -> dec.run(z, h, c) }, t, SvcSplit.CTX, SvcSplit.XF, desc)
            L.i("SVC 天玑 NPU：$name 就绪 $desc，准备用时 ${(System.nanoTime() - t0) / 1_000_000}ms，原生堆 ${android.os.Debug.getNativeHeapAllocatedSize() shr 20}MB")
            return SvcNpu.Ready(split, desc, closers.reversed())
        } catch (e: Throwable) {
            closers.reversed().forEach { runCatching { it.close() } }
            throw e
        }
    }

    // ------------------------------------------------------------ 界面文案（集中放这里，FilePage 只调用）

    /** 本机只有天玑路径（不是骁龙、天玑判定可用） */
    fun mtkOnly(): Boolean = QnnPack.deviceArch() == null && MtkSvcDec.supported()

    /** 开关标题：不分芯片（阶段 B12：本机不可用时开关置灰，不再在标题里写芯片） */
    fun title(): String = tr("NPU 加速")

    /** 开关说明（阶段 B14：骁龙那条写明 HuBERT 也上 NPU，见 FileVcRun 里 HuBERT 跟随 svcNpu；天玑 HuBERT 不跟，那条不改） */
    fun summary(ok: Boolean, pack: Boolean): String = when {
        !ok && CpuPin.mediaTek && android.os.Build.VERSION.SDK_INT < 31 -> tr("需要 Android 12 及以上")
        !ok -> tr("本机不支持")
        mtkOnly() -> tr("合成最慢的一段放到 NPU 上跑。这类手机还没有真机实测过，第一次要准备约 1 分钟并自动校验；不可用或出错时自动改用 CPU")
        !pack -> tr("先下载 NPU 组件")
        else -> tr("合成器和 HuBERT 放到 NPU 上跑，通常快好几倍。第一次要准备约 3 分钟（其中 HuBERT 约 2 分钟）；不可用或出错时自动改用 CPU")
    }

    /** SVC 引擎介绍里那句「可以打开 NPU 加速」 */
    fun hint(): String = tr("支持的手机可以在高级参数里打开 NPU 加速。")
}
