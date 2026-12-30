package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.ActivityManager
import android.content.Context
import micmask.core.FaissIvfIndex
import micmask.core.FileSegments
import micmask.core.FileVcMem
import micmask.core.FileVcOrt
import micmask.core.FileVcPick
import micmask.core.Mel
import micmask.core.Mv2File
import micmask.core.PthImport
import micmask.core.Rmvpe
import micmask.core.RvcFilePipeline
import micmask.core.SvcFilePipeline
import micmask.core.SvcModel
import micmask.core.SolaPitchShifter
import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 文件变声的执行（feat/file-vc）：引擎选择、按静音分段、逐段推理、段间交叉淡化、流式写盘、内存不足回退、日志。
 *
 * 引擎（阶段 B5 起三种，原「亚托莉句级」已移除）：
 *  - RVC 音色（默认）：[RvcFilePipeline] + 所选音色的合成器（文件页可单独选，默认当前音色）。精度 fp32（文件模式 fp32 / 官方流式 fp32 / 兼容模式本身）
 *    或 int8（实时同款 QDQ）。fp32 开关关、没有 fp32 文件、低内存设备或内存估算不够时用 int8；fp32 加载或推理时内存不足，
 *    自动换 int8 重做这一段并提示。
 *  - 声纹音色（MeanVC2，阶段 B5）：把实时的流式推理离线跑完每一段（[Mv2File]），几段同时跑（各自一份流式状态、共用会话）；
 *    高频补全按当前设置（开着就整段补到 48 kHz，关着输出 16 kHz）；「变调」对输出整体移调（与实时的音高偏移同一个算法）。
 *  - SVC 模型（so-vits-svc 4.1）：[SvcFilePipeline]。
 * 结果先逐段写进临时 f32 文件（内存里只有当前段），最后统一归一化写成 16 bit WAV。
 */
internal class FileVcRunner(private val ctx: Context) : java.io.Closeable {

    class Opts(
        /** [FileVcPick.RVC] / [FileVcPick.VOICEPRINT] / [FileVcPick.SVC] */
        val engine: String,
        /** RVC 音色或声纹音色的名字（调用方按「单独选的 → 当前音色 → 这一类第一个」选好），没有这类音色时 null */
        val voice: String?,
        val pitch: Float, val indexRate: Float, val protect: Float,
        val maxSec: Float, val overlapSec: Float, val threads: Int, val fp32: Boolean, val npuF0: Boolean,
        /** 声纹音色：高频补全用的文件（开关关着时 null，按当前设置取，见 [BweSr.offlineFiles]） */
        val bwe: BweSr.OfflineFiles? = null,
        /** 引擎为 SVC 时用这个 SVC 模型（so-vits-svc 4.1，阶段 B1） */
        val svc: String? = null, val svcSpk: Int = 0, val svcNoise: Float = SvcFilePipeline.NOISE_DEFAULT,
        /** 阶段 B4：聚类 / 检索占比（0 = 不用）与方式（cluster / index；只挂了一种时用挂了的那种） */
        val svcMix: Float = 0f, val svcMixMode: String? = null,
        /** 阶段 B6 / S0：SVC 引擎的 CPU 线程，0 = 自动，2 / 4 / 6 = 绑到最高频的几个核（[micmask.core.SvcThreads]） */
        val svcThreads: Int = 0,
        /** 阶段 B6 / S3：SVC 合成器的 dec 用骁龙 NPU（fp16，失败自动回 CPU） */
        val svcNpu: Boolean = false,
        /** 阶段 B11：分离人声和伴奏（关着为 null） */
        val sep: VocalSepRun.Opts? = null,
        /** 音高算法（RVC 音色、SVC 模型）："rmvpe" / "astraf0"（调用方已确认模型在；AstraF0 只走 CPU，[npuF0] 应为 false） */
        val f0: String = "rmvpe",
    )

    class Out(val file: File, val display: String, val seconds: Float, val ms: Long, val sampleRate: Int,
              val engine: String, val precision: String, val segments: Int, val fallback: String?, val notice: String?,
              /** 阶段 B11：另存的变声人声、伴奏（没开或没分离成为空） */
              val extras: List<File> = emptyList(),
              /** 阶段 B11：这次实际分离了人声 */
              val separated: Boolean = false,
              /** 阶段 B12：分离结果来源（新分离 / 缓存 / Music/MicMask 已校验），没分离为 null */
              val sepFrom: String? = null)

    class Cancelled : RuntimeException("cancelled")

    private val env = OrtEnvironment.getEnvironment()

    /** 缓存的音色引擎（同音色、同文件、同设置时复用，省掉每次 3–10 s 加载）；[rmvpe] = 音高会话（RMVPE 或 AstraF0） */
    private class VoiceEng(val key: String, val hubert: OrtSession, val rmvpe: OrtSession, val synth: OrtSession,
                           val pipe: RvcFilePipeline, val npu: NpuRmvpe?, private val opts: List<OrtSession.SessionOptions>) : java.io.Closeable {
        override fun close() {
            runCatching { npu?.close() }
            runCatching { synth.close() }; runCatching { hubert.close() }; runCatching { rmvpe.close() }
            opts.forEach { runCatching { it.close() } }
        }
    }
    private var eng: VoiceEng? = null

    /** 缓存的 SVC 引擎（同模型、同设置时复用）；[rmvpe] = 音高会话（RMVPE 或 AstraF0） */
    private class SvcEng(val key: String, val hubert: OrtSession, val rmvpe: OrtSession, val synth: OrtSession,
                         val pipe: SvcFilePipeline, val npu: NpuRmvpe?, private val opts: List<OrtSession.SessionOptions>,
                         /** 日志用：线程数和实际用的核（阶段 B6 / S0） */
                         val threadsDesc: String = "auto",
                         /** 阶段 B6 / S3：NPU 合成器（没开或不可用为 null）和日志说明 */
                         val npuSynth: SvcNpu.Ready? = null, val synthDesc: String = "CPU",
                         /** 阶段 B10 / B12：NPU HuBERT 整段图（没开或不可用为 null）和日志说明 */
                         val hubNpu: QnnHubLong.Opened? = null, val hubDesc: String = "CPU") : java.io.Closeable {
        /** 阶段 B4：当前说话人的聚类 / 检索混合器（按 文件 + 方式 + 线程 缓存） */
        var mixKey: String? = null
        override fun close() {
            runCatching { pipe.mixer?.close() }; pipe.mixer = null
            pipe.split = null; runCatching { npuSynth?.close() }
            pipe.npuHubert = null; runCatching { hubNpu?.close() }
            runCatching { npu?.close() }
            runCatching { synth.close() }; runCatching { hubert.close() }; runCatching { rmvpe.close() }
            opts.forEach { runCatching { it.close() } }
        }
    }
    private var svcEng: SvcEng? = null

    /** 缓存的声纹音色引擎（阶段 B5）：一组 MeanVC2 会话（文件模式）+ 每个工作线程一份流式状态 + 高频补全模型（按文件缓存） */
    private class Mv2Eng(val key: String, val base: MeanVc2Stream, val threads: Int) : java.io.Closeable {
        val states = arrayListOf(base)
        fun states(n: Int): List<MeanVc2Stream> { while (states.size < n) states += base.fork(); return states.subList(0, n) }
        var bweKey: String? = null
        var bwe: BweSr.Models? = null
        fun closeBwe() { runCatching { bwe?.close() }; bwe = null; bweKey = null }
        override fun close() {
            closeBwe()
            states.drop(1).forEach { runCatching { it.close() } }
            runCatching { base.close() }
        }
    }
    private var mv2Eng: Mv2Eng? = null
    val loaded get() = eng != null || svcEng != null || mv2Eng != null

    override fun close() { eng?.close(); eng = null; closeSvc(); closeMv2() }
    private fun closeVoice() { eng?.close(); eng = null }
    private fun closeSvc() { svcEng?.close(); svcEng = null }
    private fun closeMv2() { mv2Eng?.close(); mv2Eng = null }

    // ---------------------------------------------------------------- 内存采样

    /**
     * 原生堆 / Java 堆峰值：进度回调时采一次，另有后台线程每 100 ms 采一次（只读 mallinfo，开销很小）。
     * [beforeMb] = 本次开始前的原生堆，A/B 对比看「原生堆峰值 − 开始前原生堆」。
     */
    private class MemPeak : java.io.Closeable {
        val beforeMb: Long = heapMb()
        @Volatile var nativeMb: Long = beforeMb; @Volatile var javaMb: Long = 0L
        @Volatile private var on = true
        private val th = Thread({ while (on) { sample(); try { Thread.sleep(100) } catch (_: InterruptedException) { break } } }, "filevc-mem")
            .also { it.isDaemon = true; it.start() }
        fun sample() {
            nativeMb = maxOf(nativeMb, heapMb())
            val r = Runtime.getRuntime(); javaMb = maxOf(javaMb, (r.totalMemory() - r.freeMemory()) shr 20)
        }
        override fun close() { on = false; th.interrupt() }
        companion object { fun heapMb(): Long = android.os.Debug.getNativeHeapAllocatedSize() shr 20 }
    }

    /**
     * /proc/self/status 的 VmHWM（进程常驻内存峰值，MB）；读不到返回 -1。
     * 这是进程启动以来的峰值（含之前的实时变声、上一次转换），不是本次的：vivo 等机型写 /proc/self/clear_refs 清零会被拒，所以不再尝试清零。
     */
    private fun vmHwmMb(): Long = runCatching {
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()?.let { it shr 10 } ?: -1L
    }.getOrDefault(-1L)

    private fun availBytes(): Pair<Long, Boolean> = runCatching {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        (mi.availMem - mi.threshold) to am.isLowRamDevice
    }.getOrDefault(Long.MAX_VALUE to false)

    // ---------------------------------------------------------------- 主流程

    fun run(audio: FloatArray, srcName: String, o: Opts, stage: (String, Float) -> Unit, cancelled: () -> Boolean): Out {
        val t0 = System.currentTimeMillis()
        val mem = MemPeak()
        try { return runInner(audio, srcName, o, stage, cancelled, t0, mem) } finally { mem.close() }
    }

    private fun runInner(audio0: FloatArray, srcName: String, o: Opts, stage: (String, Float) -> Unit, cancelled: () -> Boolean,
                         t0: Long, mem: MemPeak): Out {
        var audio = audio0
        var notice: String? = null
        // ---- 阶段 B11：分离人声和伴奏（先于加载变声引擎；分离会话用完即关，不和变声引擎同时驻留） ----
        // 阶段 B12：先找复用（内部缓存 / Music/MicMask 已校验），命中就不分离、也不动已加载的变声引擎；
        // 真要分离时，已加载的变声引擎一律先释放（B11 只在可用内存 < 1.5 GB 时释放），保证「先分离、再加载变声」
        var sep: VocalSepRun.Sep? = null
        if (o.sep != null) {
            val r = runCatching {
                if (!VocalSepStore.ready(ctx)) throw IllegalStateException(tr("没有人声分离模型"))
                val th = minOf(4, Runtime.getRuntime().availableProcessors())
                VocalSepRun.separate(ctx, o.sep, audio, th, stage, cancelled, { mem.sample() }, npuGate) {
                    if (loaded) {
                        L.i("文件变声：要重新分离人声，先释放已加载的变声引擎（可用内存 ${availBytes().first shr 20}MB，原生堆 ${MemPeak.heapMb()}MB）")
                        close(); System.gc()
                    }
                    if (availBytes().first < VocalSepRun.MIN_AVAIL) throw IllegalStateException(tr("可用内存不够（{0} MB）", availBytes().first shr 20))
                }
            }
            r.exceptionOrNull()?.let { e ->
                if (e is Cancelled) throw e
                val why = when {
                    FileVcMem.isOom(e) -> tr("内存不足")
                    else -> e.message?.take(80) ?: e.javaClass.simpleName
                }
                L.w("FILEVC_SEP 失败，按原音频直接变声：$why（${e.javaClass.simpleName}）")
                if (e !is IllegalStateException) L.e("人声分离失败", e)
                notice = tr("人声分离没成功（{0}），这次按原音频直接变声", why)
            }
            sep = r.getOrNull()
            if (sep != null) {
                audio = sep.v16
                if (sep.reused) notice = listOfNotNull(notice, if (sep.from == VocalSepRun.FROM_MUSIC) tr("已复用分离结果（已导出到音乐/MicMask 的）") else tr("已复用分离结果（缓存）")).joinToString("；")
                sep.npuNote?.let { why -> notice = listOfNotNull(notice, tr("分离用 NPU 没开成，用 CPU：{0}", why)).joinToString("；") }
                // 分离质量：要了高质量档却用了标准档（没下载、内存不够、ExecuTorch 加载失败 / OOM / 出错自动回落）
                sep.hqNote?.let { why -> notice = listOfNotNull(notice, tr("高质量分离没用成（{0}），这次用标准档", why)).joinToString("；") }
                if (sep.vocalDb < -45) notice = listOfNotNull(notice, tr("没检测到明显的人声，结果可能和原曲差别不大")).joinToString("；")
            }
        }
        try { return runEngine(audio, srcName, o, stage, cancelled, t0, mem, sep, notice) } finally { sep?.delete() }
    }

    private fun runEngine(audio: FloatArray, srcName: String, o: Opts, stage: (String, Float) -> Unit, cancelled: () -> Boolean,
                          t0: Long, mem: MemPeak, sep: VocalSepRun.Sep?, notice0: String?): Out {
        // 阶段 B15：界面已按 GreyTip.start 置灰「开始变声」，这里保留作兜底，文案共用 fileStartText
        fun startErr(w: GreyTip.Why) = IllegalStateException(fileStartText(w))
        val svcName = if (o.engine == FileVcPick.SVC) o.svc?.takeIf { it.isNotBlank() }
            ?: throw startErr(if (runCatching { SvcModels.list(ctx) }.getOrDefault(emptyList()).isEmpty()) GreyTip.Why.SVC_NONE else GreyTip.Why.SVC_NOT_SELECTED) else null
        val svcConf = svcName?.let { n -> SvcModels.conf(ctx, n) ?: throw IllegalStateException(tr("SVC 模型 {0} 的文件不全或已损坏，请重新导入", n)) }
        val mv2 = o.engine == FileVcPick.VOICEPRINT
        val useVoice = o.engine == FileVcPick.RVC
        val voice = o.voice
        var notice: String? = notice0
        // 不再自动换引擎：没有这类音色就直接报错（以前会改用亚托莉句级）。
        // 阶段 B13：这一类一个都没有 → 原来的「先下载 / 提取」；有但没选中（当前音色不是这一类，不再兜底成第一个）→「未选择音色」
        fun none(isMv2: Boolean) = ModelStore.voices(ctx).none { ModelStore.isMv2(ctx, it) == isMv2 }
        if (useVoice && (voice == null || ModelStore.isMv2(ctx, voice)))
            throw startErr(if (none(false)) GreyTip.Why.RVC_NONE else GreyTip.Why.RVC_NOT_SELECTED)
        if (mv2 && (voice == null || !ModelStore.isMv2(ctx, voice)))
            throw startErr(if (none(true)) GreyTip.Why.MV2_NONE else GreyTip.Why.MV2_NOT_SELECTED)

        val sr = 16000
        val ov = (FileSegments.clampOverlap(o.overlapSec) * sr).toInt()
        // 声纹音色几段同时跑：先定并发数，再把段切到每个工作线程都有活（不短于 10 s）
        val cores = Runtime.getRuntime().availableProcessors()
        val mv2Want = if (mv2) Mv2File.plan(cores, o.threads, Int.MAX_VALUE).first else 1
        // 阶段 B15（真机 ph-1754 第 6 段 29.5 s 推理 31.1 s + 两端 1 s 静音 > 32 s，HuBERT 回 CPU）：骁龙 SVC 打开「NPU 加速」时（HuBERT 走整段图），
        // 段长上限收紧到整段图放得下（左右重叠 + 两端静音都算进去，默认 29.4 s）
        val hubCap = if (svcConf != null && o.svcNpu && !MtkVocoder.supported && QnnPack.deviceArch() != null)
            SvcFilePipeline.hubMaxSec(o.overlapSec, QnnHubLong.T) else null
        val maxSec = when {
            mv2 -> Mv2File.maxSec(o.maxSec, audio.size / 16000f, mv2Want)
            hubCap != null && FileSegments.clampMaxSec(o.maxSec) > hubCap -> hubCap
            else -> o.maxSec
        }
        val cuts = FileSegments.cuts(audio, sr, maxSec, o.overlapSec)
        val segs = FileSegments.plan(audio.size, cuts, ov)
        val mv2Plan = if (mv2) Mv2File.plan(cores, o.threads, segs.size) else 1 to 0
        val outSr = when { svcConf != null -> svcConf.rate; useVoice -> 48000; o.bwe != null -> 48000; else -> 16000 }   // 声纹音色：高频补全开 48 kHz，关 16 kHz（模型输出就是 16 kHz）
        val engineKey = when { svcName != null -> "svc:$svcName"; mv2 -> "voiceprint:$voice"; else -> "voice:$voice" }
        val totalOut = FileSegments.mapPos(audio.size.toLong(), sr, outSr)
        val fadeOut = FileSegments.mapPos(ov.toLong(), sr, outSr).toInt()

        // ---- 引擎 ----
        var precision: String; var engineLabel: String; var fallback: String? = null
        var mixInfo = MixInfo("无", 0f, null)
        var bweDesc = "关"
        if (svcName != null) {
            precision = "fp32"; engineLabel = tr("SVC {0}", svcName)
            // SVC 时不留着 RVC 音色 / 声纹音色引擎
            if (eng != null || mv2Eng != null) { L.i("文件变声：改用 SVC，先释放音色引擎（原生堆 ${MemPeak.heapMb()}MB）"); closeVoice(); closeMv2() }
            stage(tr("加载模型"), 0f)
            ensureSvc(svcName, svcConf!!, o, { if (cancelled()) throw Cancelled() }) { stage(it, 0f) }
            if (svcEng?.npuSynth != null) precision = "NPU fp16"
            else if (o.svcNpu) notice = listOfNotNull(notice, tr("NPU 加速没开成，用 CPU：{0}", svcEng?.synthDesc?.substringAfter("NPU 不可用：", "")?.removeSuffix("）") ?: "")).joinToString("；")
            mixInfo = ensureMixer(svcName, o, stage)
            if (mixInfo.notice != null) notice = listOfNotNull(notice, mixInfo.notice).joinToString("；")
        } else if (mv2) {
            closeSvc(); closeVoice()
            precision = "int8"; engineLabel = tr("声纹音色 {0}", ModelStore.voiceLabel(ctx, voice!!))
            stage(tr("加载模型"), 0f)
            val me = ensureMv2(voice, mv2Plan.second)
            me.states(mv2Plan.first)
            bweDesc = ensureBwe(me, o.bwe)
        } else {
            closeSvc(); closeMv2()
            val v = voice!!
            val pick = pickSynth(v, o, stage)
            precision = pick.precision; fallback = pick.fallback
            if (pick.notice != null) notice = listOfNotNull(notice, pick.notice).joinToString("；")
            engineLabel = tr("音色 {0}", ModelStore.voiceLabel(ctx, v))
            stage(tr("加载模型"), 0f)
            try { ensureVoice(v, pick.file, o, { if (cancelled()) throw Cancelled() }) { stage(it, 0f) } } catch (t: Throwable) {
                if (pick.precision.startsWith("fp32") && !pick.compat && FileVcMem.isOom(t)) {
                    val i8 = FileVcModels.int8For(ctx, v) ?: throw t
                    L.w("文件变声：fp32 合成器加载时内存不足，改用 int8（${t.message}）")
                    close(); System.gc()
                    ensureVoice(v, i8, o); precision = "int8"; fallback = tr("加载 fp32 时内存不足")
                    notice = listOfNotNull(notice, tr("内存不足，已改用 int8 合成器")).joinToString("；")
                } else throw t
            }
        }
        mem.sample()
        val e = eng
        val se = svcEng
        val me = mv2Eng
        L.i("FILEVC_START 引擎=$engineKey 精度=$precision 合成器=${when { se != null -> svcName + SvcModels.ONNX_SUFFIX; mv2 -> "MeanVC2 int8 套装 + ${ModelStore.mv2Emb(voice!!)}"; else -> synthName }} " +
            "输入=${"%.1f".format(audio.size / 16000f)}s 段数=${segs.size} 段长上限=${"%.1f".format(FileSegments.clampMaxSec(maxSec))}s${if (hubCap != null && maxSec == hubCap) "（NPU HuBERT 整段图 T=${QnnHubLong.T} 放得下的上限，用户设 ${"%.0f".format(FileSegments.clampMaxSec(o.maxSec))}s）" else ""} 重叠=${"%.1f".format(FileSegments.clampOverlap(o.overlapSec))}s " +
            "切点(s)=${cuts.joinToString(",") { "%.1f".format(it / 16000f) }} 音高=${when { mv2 -> "MeanVC2 内置"; o.f0 == "astraf0" -> "AstraF0 CPU"; se != null -> if (se.npu != null) "RMVPE NPU 可用" else "RMVPE CPU"; else -> if (e?.npu != null) "RMVPE NPU 可用" else "RMVPE CPU" }} " +
            (if (!mv2) "音高算法=${VoiceTune.f0Label(o.f0)} " else "") +
            "线程=${if (se != null) se.threadsDesc else if (o.threads > 0) o.threads else "auto"} " +
            // 阶段 B6：检索 / 保护只对 RVC 音色有意义，声纹音色、SVC 不再写
            (if (!mv2 && se == null) "检索=${"%.2f".format(o.indexRate)} 保护=${"%.2f".format(o.protect)} " else "") +
            "变调=${o.pitch} 输出=${outSr}Hz" +
            (if (mv2) " 高频补全=$bweDesc 并发=${mv2Plan.first}段 每段线程=${mv2Plan.second} 用户段长上限=${"%.0f".format(FileSegments.clampMaxSec(o.maxSec))}s 步数=${me?.base?.steps} " +
                "移调=${if (kotlin.math.abs(o.pitch) >= SolaPitchShifter.EPS) "${o.pitch}半音（${SolaPitchShifter.ALGO}）" else "旁路"}" else "") +
            (svcConf?.let { c -> " 编码器=${c.encoder.config}(${c.encoder.hubertOut}) SVC采样率=${c.rate} Hop=${c.hop} 帧率=${"%.2f".format(c.fps)} 说话人=${o.svcSpk}/${c.characters.size}(${c.characters.getOrNull(o.svcSpk) ?: "?"}) " +
                "混合sid=${c.charaMix} 音量嵌入=${c.volume} 噪声=${"%.2f".format(o.svcNoise)} 每块上限=${se?.pipe?.maxFrames}帧 " +
                "聚类检索占比=${"%.2f".format(o.svcMix.coerceIn(0f, 1f))} 方式=${mixInfo.mode}" + (se?.pipe?.mixer?.let { m -> "（${m.desc}）" } ?: "") +
                " 合成=${se?.synthDesc ?: "CPU fp32"}" } ?: "") +
            (fallback?.let { " 回退=int8（$it）" } ?: ""))

        val segSeed = System.nanoTime()
        // ---- 阶段 B10：SVC 分段之间的重叠（这一段 dec 在 NPU 上跑时，另一个线程准备下一段的 HuBERT / 音高 / 噪声） ----
        fun svcParams(i: Int) = SvcFilePipeline.Params(o.pitch, o.svcSpk, o.svcNoise, segSeed + i, mixInfo.ratio)
        val (overlap, ovWhy) = when {
            se == null -> false to ""
            segs.size < 2 -> false to "关（只有 1 段）"
            se.npuSynth == null -> false to "关（合成在 CPU，重叠只会抢核）"
            se.hubNpu != null && availBytes().first >= OVERLAP_MIN_AVAIL / 2 -> true to "开（HuBERT 在 NPU，CPU 只跑卷积前端，可用内存 ${availBytes().first shr 20}MB）"
            availBytes().first >= OVERLAP_MIN_AVAIL -> true to "开（HuBERT 在 CPU，可用内存 ${availBytes().first shr 20}MB ≥ ${OVERLAP_MIN_AVAIL shr 20}MB）"
            else -> false to "关（可用内存 ${availBytes().first shr 20}MB 不够，避免内存叠加）"
        }
        val prepPool = if (overlap) java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "filevc-prep").apply { isDaemon = true } } else null
        var pf: Prefetch? = null
        var ovTotal = 0L
        if (se != null) L.i("文件变声 SVC：分段重叠 $ovWhy；HuBERT=${se.hubDesc}；NPU 调用（dec 每块、HuBERT 每段、音高每窗）共用一把锁，同一时间只有一个在 NPU 上跑")

        // ---- 逐段推理 + 流式写盘 ----
        val tmp = File(ctx.cacheDir, "filevc_${System.nanoTime()}.f32")
        var peak = 1e-9f
        val segMs = ArrayList<Long>()
        try {
            BufferedOutputStream(tmp.outputStream(), 1 shl 18).use { os ->
                val bb = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
                var written = 0L
                /** 写盘（最多写到 totalOut 个样本） */
                val write: (FloatArray, Int, Int) -> Unit = { buf, off, n0 ->
                    val n = minOf(minOf(n0, buf.size - off).toLong(), totalOut - written).toInt()
                    var i = off
                    while (i < off + n) {
                        bb.clear(); val k = minOf(off + n - i, bb.capacity() / 4)
                        for (j in 0 until k) { val v = buf[i + j]; if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v); bb.putFloat(v) }
                        os.write(bb.array(), 0, k * 4); i += k
                    }
                    if (n > 0) written += n
                }
                // 声纹音色的「变调」：拼好的输出整体过一遍移调（与实时的音高偏移同一个算法，0 半音旁路），一条流不分段，接缝处不会错位
                val shifter = if (mv2 && kotlin.math.abs(o.pitch) >= SolaPitchShifter.EPS) SolaPitchShifter(outSr).also { it.setSemis(o.pitch) } else null
                val sink: (FloatArray, Int, Int) -> Unit = if (shifter == null) write else { buf, off, n -> write(shifter.process(buf.copyOfRange(off, off + n)), 0, Int.MAX_VALUE) }
                val st = FileSegments.Stitcher(totalOut, fadeOut, sink)
                fun push(s: FileSegments.Seg, y0: FloatArray, ms: Long, detail: String) {
                    val start = FileSegments.mapPos(s.ctxA.toLong(), sr, outSr)
                    val want = (FileSegments.mapPos(s.ctxB.toLong(), sr, outSr) - start).toInt()
                    val y = FileSegments.fit(y0, want)
                    val lc = if (s.index == 0) -1L else FileSegments.mapPos(s.a.toLong(), sr, outSr)
                    val rc = if (s.index == segs.size - 1) -1L else FileSegments.mapPos(s.b.toLong(), sr, outSr)
                    st.push(y, start, lc, rc)
                    segMs += ms
                    val sec = (s.ctxB - s.ctxA) / 16000f
                    L.i("FILEVC_SEG ${s.index + 1}/${segs.size} 长=${"%.1f".format((s.b - s.a) / 16000f)}s 推理=${"%.1f".format(sec)}s 耗时=${ms}ms RTF=${"%.3f".format(ms / 1000.0 / sec)} 精度=$precision $detail " +
                        "原生堆=${android.os.Debug.getNativeHeapAllocatedSize() shr 20}MB")
                }
                if (mv2) {
                    // 几段同时跑，结果按顺序拼接；高频补全在交付时（调用线程里）一段一段做，同一时间只有一段在补
                    val m = mv2Eng!!
                    val states = m.states(mv2Plan.first)
                    val pc = FloatArray(segs.size)
                    val label = if (segs.size > 1) tr("{0} 段", segs.size) + " · " else ""
                    fun tick(name: String) { if (cancelled()) throw Cancelled(); mem.sample(); stage(label + name, pc.sum() / segs.size) }
                    Mv2File.ordered(segs.size, mv2Plan.first, { i, k ->
                        val s = segs[i]
                        val ts = System.currentTimeMillis()
                        val x = audio.copyOfRange(s.ctxA, s.ctxB)
                        val y16 = try {
                            Mv2File.convert(x, { states[k].reset() }, { c -> states[k].process(c) },
                                { f -> pc[i] = f * (if (outSr == 48000) 0.8f else 1f); if (k == 0) tick(tr("声纹音色转换")) }, cancelled)
                        } catch (_: InterruptedException) { throw Cancelled() }
                        Triple(y16, System.currentTimeMillis() - ts, states[k].timing.let { t -> "fbank=${t[0].toLong()} ASR=${t[1].toLong()} DiT=${t[2].toLong()} 声码器=${t[3].toLong()}" })
                    }) { i, r ->
                        val s = segs[i]
                        val tb = System.currentTimeMillis()
                        // 高频补全开着就补到 48 kHz（模型加载失败时 BweSr.process 按普通重采样，输出照样 48 kHz）
                        val y = if (outSr == 48000) {
                            tick(tr("高频补全"))
                            BweSr.process(r.first, m.bwe, BweOffline.BLOCK_FILE) { f -> pc[i] = 0.8f + 0.2f * f }
                        } else r.first
                        val bms = System.currentTimeMillis() - tb
                        pc[i] = 1f; tick(tr("声纹音色转换"))
                        mem.sample()
                        push(s, y, r.second + bms, "MeanVC2=${r.second}ms(${r.third}) 高频补全=${if (outSr == 48000) "${bms}ms" else "关"} 并发=${mv2Plan.first}")
                    }
                } else for (s in segs) {
                    if (cancelled()) throw Cancelled()
                    val ts = System.currentTimeMillis()
                    val x = audio.copyOfRange(s.ctxA, s.ctxB)
                    val label = if (segs.size > 1) tr("第 {0}/{1} 段", s.index + 1, segs.size) + " · " else ""
                    val prog: (String, Float) -> Unit = { name, pc ->
                        if (cancelled()) throw Cancelled()
                        mem.sample()
                        stage(label + name, (s.index + pc) / segs.size)
                    }
                    val y: FloatArray
                    val detail: String
                    if (svcName != null) {
                        val pp = svcEng!!.pipe
                        // 阶段 B10：上一段 dec 跑 NPU 时已经提前准备了这一段（HuBERT / 音高 / 噪声），取结果；没有就现算
                        var ovNote = ""
                        val pr = try {
                            val got = if (pf != null && pf!!.index == s.index) {
                                val p0 = pf!!; pf = null
                                val w0 = System.currentTimeMillis()
                                val r = runCatching { p0.future.get() }
                                val waitMs = System.currentTimeMillis() - w0
                                val cause = r.exceptionOrNull()?.let { (it as? java.util.concurrent.ExecutionException)?.cause ?: it }
                                if (cause is Cancelled) throw cause
                                if (cause != null) L.w("文件变声 SVC：第 ${s.index + 1} 段提前准备失败，现算（${cause.javaClass.simpleName} ${cause.message}）")
                                val ov = maxOf(0L, minOf(p0.end, p0.prevEnd) - p0.start)
                                if (cause == null) { ovTotal += ov; ovNote = " 预取=${p0.end - p0.start}ms(与上一段dec重叠${ov}ms 等待${waitMs}ms)" }
                                r.getOrNull()
                            } else null
                            got ?: pp.prepare(x, svcParams(s.index)) { stg, pc -> prog(stg, pc) }
                        } catch (t: Throwable) { if (t !is Cancelled && micmask.core.FileVcMem.isOom(t)) throw IllegalStateException(tr("内存不足：把高级参数里的「分段长度上限」调短再试"), t) else throw t }
                        val next = segs.getOrNull(s.index + 1)
                        pp.onDecStart = if (overlap && next != null) { {
                            if (pf == null) {
                                val nx = audio.copyOfRange(next.ctxA, next.ctxB)
                                val job = Prefetch(next.index, System.currentTimeMillis())
                                job.future = prepPool!!.submit<SvcFilePipeline.Prep> {
                                    try { pp.prepare(nx, svcParams(next.index)) { _, _ -> if (cancelled()) throw Cancelled() } }
                                    finally { job.end = System.currentTimeMillis() }
                                }
                                pf = job
                            }
                        } } else null
                        y = try { pp.synth(pr, svcParams(s.index)) { stg, pc -> prog(stg, pc) } }
                            catch (t: Throwable) { if (t !is Cancelled && micmask.core.FileVcMem.isOom(t)) throw IllegalStateException(tr("内存不足：把高级参数里的「分段长度上限」调短再试"), t) else throw t }
                        pf?.let { it.prevEnd = System.currentTimeMillis() }
                        pp.onDecStart = null
                        val tm = pp.timings
                        detail = "HuBERT=${tm["hubert"] ?: 0}(${pp.hubertUsed}) 检索=${tm["mix"] ?: 0}(${mixInfo.mode}) 音高=${tm["f0"] ?: 0}(${pp.f0Used}) 合成=${tm["synth"] ?: 0} 帧=${pp.frames} 块=${pp.chunks}" +
                            (if (pp.split != null) "（${pp.synthUsed}${if (pp.synthUsed != "CPU") " 前半图=${tm["front"] ?: 0} 正弦源=${tm["nsf"] ?: 0}(与前半图并行 ${pp.nsfThreads}线程) dec=${tm["dec"] ?: 0}" else ""}）" else "") +
                            ovNote +
                            (pp.splitError?.let { " NPU失败回CPU=$it" } ?: "")
                        if (pp.splitError != null && notice?.contains(tr("NPU 加速出错，这一段改用 CPU")) != true)
                            notice = listOfNotNull(notice, tr("NPU 加速出错，这一段改用 CPU")).joinToString("；")
                    } else {
                        val r = runVoiceSeg(x, o, prog, voice!!, precision)
                        y = r.first; detail = r.second
                        if (r.third != null) { precision = "int8"; fallback = r.third
                            notice = listOfNotNull(notice, tr("内存不足，已改用 int8 合成器")).joinToString("；") }
                    }
                    mem.sample()
                    push(s, y, System.currentTimeMillis() - ts, detail)
                }
                st.finish()
                // 移调器有几毫秒到几十毫秒的延迟：末尾补静音把它冲出来，凑够 totalOut
                if (shifter != null) {
                    var guard = 0
                    while (written < totalOut && guard++ < 20) write(shifter.process(FloatArray(outSr / 10)), 0, Int.MAX_VALUE)
                    if (written < totalOut) write(FloatArray((totalOut - written).toInt()), 0, Int.MAX_VALUE)
                }
            }
            if (cancelled()) throw Cancelled()
            stage(tr("写入结果"), 0.99f)
            val stamp = java.text.SimpleDateFormat("MMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val base = srcName.substringBeforeLast('.').ifBlank { "audio" } + "_micmask_$stamp"
            // 阶段 B11：分离过就和伴奏混合（合并结果 _mix，另存时再写 _vocal / _inst）；混合失败只存变声人声并提示
            var extras = emptyList<File>()
            var mixDesc = ""
            val mixed = if (sep != null && o.sep != null) runCatching { VocalSepRun.mix(ctx, sep, tmp, totalOut, outSr, o.sep, base) { s, p -> stage(s, p) } }
                .onFailure { e -> if (e is Cancelled) throw e; L.e("FILEVC_MIX 失败，只保存变声后的人声", e)
                    notice = listOfNotNull(notice, tr("和伴奏合并没成功（{0}），只保存了变声后的人声", e.message?.take(60) ?: e.javaClass.simpleName)).joinToString("；") }
                .getOrNull() else null
            if (mixed != null) {
                extras = listOfNotNull(mixed.vocal, mixed.orig, mixed.inst)
                mixDesc = " 分离=开(${sep?.from}) 混合=${mixed.ms}ms 限幅=${if (mixed.lim.overs > 0) "超阈值${mixed.lim.overs}点 最大衰减${"%.1f".format(mixed.lim.maxAttenDb)}dB" else "无"}"
            } else if (o.sep != null) mixDesc = " 分离=${if (sep == null) "失败回退" else "混合失败"}"
            val saved = mixed?.mix ?: AudioIo.saveWavFromF32(ctx, tmp, totalOut, outSr, base, peak)
            val finalSr = if (mixed != null) micmask.core.VocalSep.SR else outSr
            val ms = System.currentTimeMillis() - t0
            mem.sample()
            val hwm = vmHwmMb()
            val endMb = MemPeak.heapMb()
            val srcSec = audio.size / 16000f
            L.i("FILEVC_DONE 引擎=$engineKey 精度=$precision 段数=${segs.size} 每段耗时(ms)=${segMs.joinToString(",")} " +
                "总耗时=${ms}ms 输入=${"%.1f".format(srcSec)}s RTF=${"%.3f".format(ms / 1000.0 / srcSec)} " +
                "本次开始前原生堆=${mem.beforeMb}MB 原生堆峰值=${mem.nativeMb}MB 本次原生堆增量=${mem.nativeMb - mem.beforeMb}MB 结束后原生堆=${endMb}MB Java堆峰值=${mem.javaMb}MB " +
                "进程峰值VmHWM(启动以来)=${hwm}MB " +
                "回退=${fallback?.let { "int8（$it）" } ?: "无"}" + (if (se != null) " 分段重叠=${if (overlap) "开 共重叠${ovTotal}ms" else ovWhy}" else "") + (if (mv2) " 高频补全=$bweDesc 并发=${mv2Plan.first}段" else "") + mixDesc + " 输出=${saved.file.name}")
            return Out(saved.file, saved.file.name, totalOut.toFloat() / outSr, ms, finalSr, engineLabel, precision, segs.size, fallback, notice,
                extras, mixed != null, if (mixed != null) sep?.from else null)
        } finally {
            // 提前准备的线程还在用会话时不能让引擎被关掉：等它结束
            pf?.let { runCatching { it.future.get() } }; pf = null
            se?.pipe?.onDecStart = null
            prepPool?.shutdown()
            tmp.delete()
        }
    }

    // ---------------------------------------------------------------- 音色引擎

    private class Pick(val file: File, val precision: String, val compat: Boolean, val fallback: String?, val notice: String?)

    @Volatile private var synthName = ""

    /** 选合成器文件与精度（含老音色补生成 fp32、内存预估） */
    private fun pickSynth(v: String, o: Opts, stage: (String, Float) -> Unit): Pick {
        FileVcModels.compatFor(ctx, v)?.takeIf { FileVcModels.int8For(ctx, v) == null }?.let { return Pick(it, "fp32（兼容模式）", true, null, null) }
        val i8 = FileVcModels.int8For(ctx, v) ?: throw IllegalStateException(tr("音色 {0} 缺少合成器模型", ModelStore.voiceLabel(ctx, v)))
        if (!o.fp32) return Pick(i8, "int8", false, null, null)
        var f32 = FileVcModels.fp32For(ctx, v)
        var notice: String? = null
        if (f32 == null && FileVcModels.backfillFailedBefore(ctx, v)) {
            L.i("文件变声：音色 $v 之前补生成 fp32 失败过（int8 模型 ${FileVcModels.int8For(ctx, v)?.name} 没变），这次不再尝试，用 int8")
        } else if (f32 == null) {
            val n = FileVcModels.backfill(ctx, v) { s -> stage(s, 0f) }
            if (n.ok) { f32 = FileVcModels.fp32For(ctx, v); notice = tr("已为此音色补生成 fp32 模型（{0} MB，用时 {1} 秒）", n.bytes shr 20, "%.1f".format(n.ms / 1000.0)) }
            else {
                FileVcModels.markBackfillFailed(ctx, v); notice = tr("此音色没有 fp32 模型（{0}），用 int8", n.text)
                L.i("文件变声：音色 $v 补生成 fp32 未成功（${n.text}），已记下，同一份 int8 模型下次不再尝试")
            }
        }
        val (avail, lowRam) = availBytes()
        val why = FileVcMem.decide(true, f32 != null, lowRam, f32?.length() ?: 0, avail, FileSegments.clampMaxSec(o.maxSec) + 2 * FileSegments.clampOverlap(o.overlapSec) + 2, 768, 48000)
        L.i("文件变声：fp32 判断 $why（fp32 ${(f32?.length() ?: 0) shr 20}MB，可用内存 ${avail shr 20}MB，低内存设备=$lowRam，需要约 ${FileVcMem.fp32Need(f32?.length() ?: 0, FileSegments.clampMaxSec(o.maxSec) + 4, 768, 48000) shr 20}MB）")
        return when (why) {
            FileVcMem.Why.OK -> Pick(f32!!, "fp32", false, null, notice)
            FileVcMem.Why.NO_FP32_FILE -> Pick(i8, "int8", false, null, notice ?: tr("此音色没有 fp32 模型，用 int8"))
            FileVcMem.Why.LOW_RAM_DEVICE -> Pick(i8, "int8", false, tr("低内存设备"), tr("本机是低内存设备，已用 int8 合成器"))
            FileVcMem.Why.NOT_ENOUGH_MEMORY -> Pick(i8, "int8", false, tr("可用内存不够"), tr("可用内存不够跑 fp32，已用 int8 合成器"))
            FileVcMem.Why.SWITCH_OFF -> Pick(i8, "int8", false, null, null)
        }
    }

    private fun opts(threads: Int) = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        if (threads > 0) setIntraOpNumThreads(threads)
        setInterOpNumThreads(1)
        // 关内存池 / 内存规划：中间内存每次 run 完就还，不在会话里越攒越多（见 FileVcOrt）
        FileVcOrt.applyFileMode(this)
    }

    /**
     * 阶段 B6 / S0：SVC 会话的线程设置。返回（造 SessionOptions 的函数，日志说明）。
     * 自动：不设线程数、不绑核（ORT 默认按物理核数开线程，大小核都会用上，读码）；
     * 2 / 4 / 6：线程数 = n，worker 线程绑到本进程允许的、cpuinfo_max_freq 最高的 n 个核（大小核判定同 CpuPin.bigCores，读 CPU part）。
     */
    private fun svcThreads(n0: Int): Pair<() -> OrtSession.SessionOptions, String> {
        val n = micmask.core.SvcThreads.clamp(n0)
        val layout = runCatching { CpuPin.topology() }.getOrNull()
        val allowed = layout?.allowed?.takeIf { it.isNotEmpty() }
        val freqs = (0 until 64).mapNotNull { i ->
            if (allowed != null && i !in allowed) return@mapNotNull null
            val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
            runCatching { i to f.readText().trim().toLong() }.getOrNull()
        }.toMap()
        val big = runCatching { layout?.let { CpuPin.bigCores(it) } }.getOrNull().orEmpty()
        if (n == 0) {
            val all = freqs.keys.sorted()
            return { opts(0) } to "auto（ORT 默认 ${Runtime.getRuntime().availableProcessors()} 线程，不绑核，可用核 ${all.joinToString(",")}：${micmask.core.SvcThreads.kind(all, freqs, big)}）"
        }
        val cores = micmask.core.SvcThreads.fastest(freqs, n)
        val th = if (cores.isEmpty()) n else minOf(n, cores.size)
        val aff = micmask.core.SvcThreads.affinity(cores, th)
        val mk = {
            OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(th)
                setInterOpNumThreads(1)
                if (aff != null) runCatching { addConfigEntry("session.intra_op_thread_affinities", aff) }
                FileVcOrt.applyFileMode(this)
            }
        }
        return mk to (if (cores.isEmpty()) "$th（读不到核频率，不绑核）"
            else "$th（worker 绑 cpu${cores.joinToString(",")}：${micmask.core.SvcThreads.kind(cores, freqs, big)}，最高频 ${cores.map { (freqs[it] ?: 0) / 1000 }.distinct().joinToString("/")}MHz）")
    }

    private fun ensureVoice(v: String, synthF: File, o: Opts, checkCancel: () -> Unit = {}, onStage: (String) -> Unit = {}) {
        val idx = ModelStore.locate(ctx, ModelStore.voiceFile(v, ModelStore.LIVE_INDEX))
        val astra = o.f0 == "astraf0"
        val key = listOf(v, synthF.absolutePath, synthF.length(), synthF.lastModified(), idx?.length() ?: 0, o.threads, o.npuF0 && !astra, o.f0).joinToString("|")
        if (eng?.key == key) { synthName = synthF.name; return }
        close()
        val hubF = ModelStore.locate(ctx, ModelStore.HUBERT) ?: throw IllegalStateException(tr("缺模型 {0}，请先下载基础模型", ModelStore.HUBERT))
        // AstraF0：不加载 RMVPE（约 94 MB），也不走 NPU 音高
        val rmF = if (astra) null else ModelStore.locate(ctx, ModelStore.RMVPE) ?: throw IllegalStateException(tr("缺模型 {0}，请先下载基础模型", ModelStore.RMVPE))
        val asF = if (!astra) null else ModelStore.locate(ctx, ModelStore.ASTRAF0) ?: throw IllegalStateException(tr("缺 AstraF0 音高模型，请先在音高算法里下载，或改回 RMVPE"))
        val os = ArrayList<OrtSession.SessionOptions>()
        val sessions = ArrayList<OrtSession>()
        try {
            val t0 = System.currentTimeMillis()
            fun mk(f: File): OrtSession = env.createSession(f.absolutePath, opts(o.threads).also { os += it }).also { sessions += it }
            val syn = mk(synthF)
            val hub = mk(hubF)
            val rm = mk(rmF ?: asF!!)
            val dim = RvcFilePipeline.embOf(syn)
            val index = idx?.let { f -> runCatching { FaissIvfIndex.load(f, dim) }.onFailure { L.w("文件变声：检索索引已跳过：${it.message}") }.getOrNull() }
            val pipe = if (astra) RvcFilePipeline(env, hub, null, syn, index, astra = rm) else RvcFilePipeline(env, hub, rm, syn, index)
            val npuF0 = o.npuF0 && rmF != null
            // 天玑：原路径不变（MtkRmvpe）。阶段 B13（用户 12-23 16:05）：骁龙 RVC 也能「音高用 NPU」，加载 QNN、准备 RMVPE 图、校验、失败回 CPU 与 SVC 共用
            val qdir = if (npuF0 && !MtkVocoder.supported) qnnLoad("RVC") else null
            checkCancel()
            val npu = when {
                !npuF0 || rmF == null -> null
                MtkVocoder.supported -> runCatching { openNpuF0(rmF, rm) }.onFailure { L.w("文件变声：NPU 音高不可用：${it.message}") }.getOrNull()
                else -> prepNpuF0("RVC", rmF, rm, qdir, onStage)
            }
            checkCancel()
            if (npu != null) pipe.npuF0 = npuF0Fn(npu, if (qdir != null) npuGate else null)
            if (npuF0 && npu == null) L.i("文件变声：音高用 CPU（本机没有可用的 NPU 音高）")
            if (qdir != null) onStage(tr("加载模型"))
            if (Prefs.main(ctx).getBoolean(FileVcModels.PREF_NPU_SYNTH, false)) L.i("文件变声：合成 NPU fp16 还没接入，按 CPU 跑")
            eng = VoiceEng(key, hub, rm, syn, pipe, npu, os)
            synthName = synthF.name
            L.i("文件变声：音色 $v 加载完成 ${System.currentTimeMillis() - t0}ms 合成器=${synthF.name} ${synthF.length() shr 20}MB ${if (pipe.compat) "兼容模式" else "流式图"} " +
                "特征 ${dim} 维 检索=${if (index != null) "有" else "无"} 音高=${if (astra) "AstraF0 CPU" else npu?.desc?.let { "NPU $it" } ?: "CPU"}")
        } catch (t: Throwable) {
            sessions.forEach { runCatching { it.close() } }; os.forEach { runCatching { it.close() } }
            throw t
        }
    }

    private fun npuF0Fn(npu: NpuRmvpe, gate: Any? = null): (FloatArray) -> FloatArray? = { x -> RvcFilePipeline.windowedF0(x, MtkHubert.N_IN, 12) { w ->
        val mel = Mel.logMel(w); val (flat, total) = Rmvpe.padMel(mel)
        require(total == npu.t) { "帧数不符" }
        val sal = if (gate != null) synchronized(gate) { npu.run(flat) } else npu.run(flat)
        Rmvpe.decode(sal, mel[0].size, 360)
    } }

    /**
     * 阶段 B10：SVC 的 NPU 调用（dec 每块、HuBERT 每段、音高每窗）共用一把锁，同一时间只有一个在 HTP 上跑；
     * 分段重叠时另一线程的 CPU 部分（mel、GRU 尾段、开窗拷贝、前半图之外的准备）照样和 dec 并行。
     * 不让两个 QNN 会话同时提交：实时变声里曾因 HTP 资源冲突报 6031（推断同类风险），而 dec 出错会让整段回 CPU，代价大。
     */
    internal val npuGate = Any()

    /** SVC 引擎：HuBERT（vec768l12 取 feat 768 维，vec256l9 取 feat9 256 维）+ RMVPE + SVC 合成器（CPU fp32，关内存池） */
    private fun ensureSvc(name: String, conf: SvcModel.Conf, o: Opts, checkCancel: () -> Unit = {}, onStage: (String) -> Unit = {}) {
        val synF = SvcModels.onnx(ctx, name)
        val astra = o.f0 == "astraf0"
        val key = listOf(name, synF.length(), synF.lastModified(), o.svcThreads, o.npuF0 && !astra, o.svcNpu, o.f0).joinToString("|")
        if (svcEng?.key == key) return
        closeSvc()
        val hubF = ModelStore.locate(ctx, ModelStore.HUBERT) ?: throw IllegalStateException(tr("缺模型 {0}，请先下载基础模型", ModelStore.HUBERT))
        // AstraF0：不加载 RMVPE（约 94 MB），也不走 NPU 音高
        val rmF = if (astra) null else ModelStore.locate(ctx, ModelStore.RMVPE) ?: throw IllegalStateException(tr("缺模型 {0}，请先下载基础模型", ModelStore.RMVPE))
        val asF = if (!astra) null else ModelStore.locate(ctx, ModelStore.ASTRAF0) ?: throw IllegalStateException(tr("缺 AstraF0 音高模型，请先在音高算法里下载，或改回 RMVPE"))
        val os = ArrayList<OrtSession.SessionOptions>()
        val sessions = ArrayList<OrtSession>()
        var ready: SvcNpu.Ready? = null
        var hubNpu: QnnHubLong.Opened? = null
        try {
            val t0 = System.currentTimeMillis()
            val (svcSo, thDesc) = svcThreads(o.svcThreads)
            fun mk(f: File): OrtSession = env.createSession(f.absolutePath, svcSo().also { os += it }).also { sessions += it }
            // 阶段 B8：NPU 合成器先准备（QNN 编译时不让整图、HuBERT、RMVPE 的 CPU 会话同时驻留，真机 B7 原生堆峰值 1.9 GB），
            // 整图会话只开一下取输入布局就关，准备完再正式打开
            var synthDesc = "CPU fp32"
            if (o.svcNpu) {
                val t1 = System.currentTimeMillis()
                val h1 = MemPeak.heapMb()
                runCatching {
                    val lay0 = svcSo().use { so -> env.createSession(synF.absolutePath, so).use { s -> SvcModel.checkOnnx(SvcModels.ports(s.inputInfo), SvcModels.ports(s.outputInfo), conf) } }
                    onStage(tr("准备 NPU"))
                    SvcNpu.prepare(ctx, env, name, synF, conf, lay0, onStage) { svcSo().also { os += it } }
                }
                    .onSuccess { ready = it; synthDesc = it.desc }
                    .onFailure { e -> synthDesc = "CPU fp32（NPU 不可用：${e.message?.take(120)}）"; if (e !is SvcNpu.Unavailable && e !is SvcModel.Problem) L.e("文件变声 SVC：NPU 合成器准备失败", e) }
                L.i("文件变声 SVC：NPU 合成器 ${if (ready != null) "可用" else "不可用"}，${synthDesc}，用时 ${System.currentTimeMillis() - t1}ms，原生堆 ${h1}→${MemPeak.heapMb()}MB")
                onStage(tr("加载模型"))
                checkCancel()
            }
            val syn = mk(synF)
            val lay = SvcModel.checkOnnx(SvcModels.ports(syn.inputInfo), SvcModels.ports(syn.outputInfo), conf)
            val hub = mk(hubF)
            val want = conf.encoder.hubertOut
            if (want !in hub.outputNames) throw IllegalStateException(tr("基础模型 {0} 没有 {1} 输出，请更新基础模型", ModelStore.HUBERT, want))
            val rm = mk(rmF ?: asF!!)
            val pipe = if (astra) SvcFilePipeline(env, hub, null, syn, conf, lay, astra = rm) else SvcFilePipeline(env, hub, rm, syn, conf, lay)
            val npuF0 = o.npuF0 && rmF != null
            // 阶段 B10：骁龙上 HuBERT 跟随「NPU 加速」开关走 NPU（天玑音高照旧只看 npuF0）。
            // 阶段 B13：骁龙音高改为只看「音高用 NPU」（RVC 同理），QNN 加载与 RMVPE 准备 / 校验 / 回退走和 RVC 共用的 qnnLoad / prepNpuF0
            val qdir = if ((o.svcNpu || npuF0) && !MtkVocoder.supported) qnnLoad("SVC") else null
            checkCancel()
            val npu = if (npuF0 && rmF != null) prepNpuF0("SVC", rmF, rm, qdir, onStage) else null
            checkCancel()
            if (npu != null) pipe.npuF0 = npuF0Fn(npu, if (qdir != null || ready != null) npuGate else null)
            var hubDesc = "CPU"
            if (qdir != null && o.svcNpu) {
                onStage(if (QnnHubLong.ctxReady(hubF, conf.dim)) tr("准备 NPU") else QnnHubLong.genStage(0))
                val r = runCatching { openNpuHub(hubF, hub, conf.dim, qdir, { svcSo() }, onStage, checkCancel) }
                // 阶段 B15：等编译时取消要传出去（编译本身在后台继续），不当成「NPU 出错」
                r.exceptionOrNull()?.let { if (it is Cancelled) throw it }
                r.onFailure { L.e("文件变声 SVC：NPU HuBERT 准备出错，用 CPU", it); hubDesc = "CPU（NPU 出错：${it.message?.take(80)}）" }
                r.getOrNull()?.let { (s, d) ->
                    if (s != null) {
                        hubNpu = s
                        pipe.npuHubert = { x -> s.run(x) { f -> synchronized(npuGate) { f() } } }
                    }
                    hubDesc = d
                }
                onStage(tr("加载模型"))
                checkCancel()
            }
            pipe.isCancel = { it is Cancelled }
            ready?.let { r -> val sp = r.split
                // 阶段 B11：天玑 dec（MtkSvcDec）也走这把锁：分段重叠时另一线程的天玑音高（MtkRmvpe）可能同时提交到 APU
                pipe.split = micmask.core.SvcSplit(sp.front, sp.z, sp.cond, sp.nsfW, sp.nsfB, sp.upp,
                    { z, h, c -> synchronized(npuGate) { sp.dec(z, h, c) } }, sp.win, sp.ctx, sp.xf, sp.desc) }
            svcEng = SvcEng(key, hub, rm, syn, pipe, npu, os, thDesc, ready, synthDesc, hubNpu, hubDesc)
            L.i("文件变声：SVC 模型 $name 加载完成 ${System.currentTimeMillis() - t0}ms 合成器=${synF.name} ${synF.length() shr 20}MB $synthDesc 线程=$thDesc " +
                "${conf.rate}Hz hop=${conf.hop} 编码器=${conf.encoder.config}/${conf.encoder.hubertOut} sid=${lay.sid} vol=${lay.vol} 说话人=${conf.characters.size} 音高=${if (astra) "AstraF0 CPU" else npu?.desc?.let { "NPU $it" } ?: "CPU"} HuBERT=$hubDesc")
        } catch (t: Throwable) {
            runCatching { ready?.close() }; runCatching { hubNpu?.close() }
            sessions.forEach { runCatching { it.close() } }; os.forEach { runCatching { it.close() } }
            if (t is SvcModel.Problem) throw IllegalStateException(SvcModels.msg(t), t)
            throw t
        }
    }

    /**
     * 声纹音色引擎（阶段 B5）：MeanVC2 int8 套装（文件模式会话：关内存池）+ 目标声纹。同音色、同声纹文件、同线程数时复用。
     * 套装没下载时报错，不再改用别的引擎。
     */
    private fun ensureMv2(v: String, threads: Int): Mv2Eng {
        val emb = ModelStore.locate(ctx, ModelStore.mv2Emb(v)) ?: throw IllegalStateException(tr("声纹音色 {0} 的声纹文件不见了，请重新提取", ModelStore.voiceLabel(ctx, v)))
        if (!MeanVc2Store.ready(ctx)) throw IllegalStateException(tr("声纹音色还缺 MeanVC2 实时套装：到「提取音色」页下载，或从官网资源下载页下载「MeanVC2基础模型」手动导入"))
        val key = listOf(v, emb.length(), emb.lastModified(), threads).joinToString("|")
        mv2Eng?.let { if (it.key == key) return it }
        closeMv2()
        val t0 = System.currentTimeMillis()
        val h0 = MemPeak.heapMb()
        val base = MeanVc2Stream.load({ g -> File(MeanVc2Store.dir(ctx), MeanVc2Stream.FILES.getValue(g)) }, threads, fileMode = true)
        try { base.setTarget(MeanVc2Live.readEmb(emb)) } catch (t: Throwable) { runCatching { base.close() }; throw t }
        return Mv2Eng(key, base, threads).also {
            mv2Eng = it
            L.i("文件变声：声纹音色 $v 加载完成 ${System.currentTimeMillis() - t0}ms（MeanVC2 会话 ${base.loadMs}ms，线程 $threads，步数 ${base.steps}，文件模式会话），原生堆 ${h0}→${MemPeak.heapMb()}MB")
        }
    }

    /** 高频补全模型（按当前设置的文件，开着才加载；文件没变就复用）；返回日志用的说明 */
    private fun ensureBwe(m: Mv2Eng, files: BweSr.OfflineFiles?): String {
        if (files == null) { m.closeBwe(); return "关" }
        val key = listOf(files.lava, files.nova).joinToString("|") { f -> f?.let { "${it.absolutePath}:${it.length()}:${it.lastModified()}" } ?: "-" }
        if (m.bweKey != key) {
            m.closeBwe()
            m.bwe = BweSr.open(files.lava, files.nova, fileMode = true).takeIf { it.any }
            m.bweKey = key
        }
        val b = m.bwe ?: return "开（模型加载失败，按普通重采样）"
        return "开（${b.desc}，块 LavaSR ${"%.1f".format(BweOffline.BLOCK_FILE / 48000.0)}s / NovaSR ${"%.1f".format(BweOffline.BLOCK_FILE_NOVA / 48000.0)}s）"
    }

    /** 阶段 B4：这次用的聚类 / 检索方式（日志写 无 / 聚类 / 检索 / 未附加）、生效的占比、给界面的提示 */
    private class MixInfo(val mode: String, val ratio: Float, val notice: String?)

    /**
     * 阶段 B4：按当前模型、说话人、方式准备聚类 / 检索混合器（缓存在 SVC 引擎里，换说话人 / 方式 / 文件才重建）。
     * 占比为 0 或没挂文件时不加载，混合器置空，结果与 B3 相同。
     */
    private fun ensureMixer(name: String, o: Opts, stage: (String, Float) -> Unit): MixInfo {
        val e = svcEng ?: return MixInfo("无", 0f, null)
        val ratio = o.svcMix.coerceIn(0f, 1f)
        val aux = SvcModels.aux(ctx, name)
        val kinds = aux.kinds(o.svcSpk)
        fun drop() { runCatching { e.pipe.mixer?.close() }; e.pipe.mixer = null; e.mixKey = null }
        if (ratio <= 0f) { drop(); return MixInfo(if (kinds.isEmpty()) "无" else "不用", 0f, null) }
        if (kinds.isEmpty()) { drop(); return MixInfo("未附加", 0f, null) }
        val kind = when {
            kinds.size == 1 -> kinds[0]
            o.svcMixMode == "cluster" -> micmask.core.SvcAux.Kind.CLUSTER
            else -> micmask.core.SvcAux.Kind.INDEX
        }
        val f = if (kind == micmask.core.SvcAux.Kind.CLUSTER) SvcModels.cluFile(ctx, name, o.svcSpk) else SvcModels.idxFile(ctx, name, o.svcSpk)
        val label = if (kind == micmask.core.SvcAux.Kind.CLUSTER) "聚类" else "检索"
        val key = listOf(f.absolutePath, f.length(), f.lastModified(), o.threads).joinToString("|")
        if (e.mixKey == key && e.pipe.mixer != null) return MixInfo(label, ratio, null)
        drop()
        stage(tr("加载模型"), 0f)
        val t0 = System.currentTimeMillis()
        val h0 = PthImport.heapUsedMb()
        return try {
            val th = if (o.threads > 0) o.threads else Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            e.pipe.mixer = if (kind == micmask.core.SvcAux.Kind.CLUSTER) micmask.core.SvcAux.ClusterMixer(env, f, o.threads)
                else micmask.core.SvcAux.IndexMixer(FaissIvfIndex.load(f, SvcModel.DIM), th)
            e.mixKey = key
            L.i("文件变声 SVC：$label 文件加载完成 ${System.currentTimeMillis() - t0}ms（${e.pipe.mixer?.desc}，${f.length() shr 20}MB，说话人 ${o.svcSpk}，" +
                "Java堆 ${h0}→${PthImport.heapUsedMb()}MB / 上限 ${PthImport.heapMaxMb()}MB，原生堆 ${MemPeak.heapMb()}MB）")
            MixInfo(label, ratio, null)
        } catch (t: Throwable) {
            drop()
            L.w("文件变声 SVC：$label 文件加载失败，这次不用（${t.javaClass.simpleName} ${t.message}）")
            MixInfo("加载失败", 0f, if (FileVcMem.isOom(t)) tr("内存不足，这次没用聚类 / 检索") else tr("聚类 / 检索文件读不了，这次没用（{0}）", t.message ?: t.javaClass.simpleName))
        }
    }

    /** 跑一段；fp32 推理时内存不足 → 换 int8 重做这段，返回第三项 = 回退原因 */
    private fun runVoiceSeg(x: FloatArray, o: Opts, prog: (String, Float) -> Unit, v: String, precision: String): Triple<FloatArray, String, String?> {
        val p = RvcFilePipeline.Params(o.pitch, o.indexRate, o.protect)
        fun once(): Pair<FloatArray, String> {
            val e = eng!!
            val y = e.pipe.convert(x, p) { stg, pc -> prog(stg, pc) }
            val tm = e.pipe.timings
            return y to "HuBERT=${tm["hubert"] ?: 0} 检索=${tm["index"] ?: 0} 音高=${tm["f0"] ?: 0}(${e.pipe.f0Used}) 合成=${tm["synth"] ?: 0} 窗口=${e.pipe.windows}"
        }
        return try { once().let { Triple(it.first, it.second, null) } } catch (t: Throwable) {
            if (t is Cancelled || !precision.startsWith("fp32") || !FileVcMem.isOom(t)) throw t
            val i8 = FileVcModels.int8For(ctx, v) ?: throw t
            L.w("文件变声：fp32 推理时内存不足，这段改用 int8 重做（${t.message}）")
            close(); System.gc()
            ensureVoice(v, i8, o)
            once().let { Triple(it.first, it.second, tr("推理时内存不足")) }
        }
    }

    // ---------------------------------------------------------------- NPU 音高（复用实时的天玑 NPU RMVPE 图）

    /**
     * 阶段 B13（用户 12-23 16:05）：文件变声在骁龙上加载 QNN（RVC、SVC 共用，原来只写在 SVC 路径里）。
     * NPU 组件目录 → App 进程能加载的目录（B7：no_backup/qnn-load 或沿用本进程已加载的）→ QnnVocoder.init。
     * 不是支持的骁龙、天玑机型（走 MtkRmvpe）返回 null；组件没下载或加载失败写一行日志后返回 null（音高用 CPU）。[path] = "RVC" / "SVC"，只用于日志。
     */
    private fun qnnLoad(path: String): File? {
        if (MtkVocoder.supported) return null
        val a = QnnPack.deviceArch() ?: return null
        val t0 = System.currentTimeMillis()
        return runCatching {
            val src = SvcNpu.qnnDir(ctx) ?: throw SvcNpu.Unavailable(tr("还没有下载 NPU 组件（在 AI 变声页「高级」里下载）"))
            SvcNpu.loadDir(ctx, src, a).also { if (!QnnVocoder.init(it)) throw SvcNpu.Unavailable(tr("NPU 组件加载失败")) }
        }.onSuccess { L.i("文件变声 $path：骁龙 NPU 组件已加载（${it.path}，$a，${System.currentTimeMillis() - t0}ms）") }
            .onFailure { L.w("文件变声 $path：骁龙 NPU 组件不可用，${if (path == "SVC") "HuBERT / 音高" else "音高"}用 CPU：${it.message}") }.getOrNull()
    }

    /**
     * 阶段 B13：NPU 音高的准备（RVC、SVC 共用）：首次生成骁龙 QNN 上下文时提示「正在为 NPU 准备音高（只需一次）」，否则「准备 NPU」；
     * 骁龙走 [QnnRmvpe]（复用实时 RMVPE 图，首次与 CPU 比 salience 余弦 ≥ [QnnRmvpe.CHECK_COS]，结论记在 .json，不通过以后直接用 CPU），
     * 天玑走 [MtkRmvpe]；出错或不通过返回 null（音高用 CPU）。日志标明 [path]。
     */
    private fun prepNpuF0(path: String, rmF: File, rm: OrtSession, qdir: File?, onStage: (String) -> Unit): NpuRmvpe? {
        if (!MtkVocoder.supported && qdir == null) return null
        val first = qdir != null && !rmvpeCtxReady(rmF)
        onStage(if (first) tr("正在为 NPU 准备音高（只需一次）") else tr("准备 NPU"))
        val t0 = System.currentTimeMillis(); val h0 = MemPeak.heapMb()
        val npu = runCatching { openNpuF0(rmF, rm, qdir, path) }.onFailure { L.w("文件变声 $path：NPU 音高不可用：${it.message}") }.getOrNull()
        L.i("文件变声 $path：NPU 音高${if (qdir != null) "（骁龙${if (first) "，首次生成" else ""}）" else "（天玑）"}${if (npu != null) "可用：${npu.desc}" else "不可用，用 CPU"}，" +
            "用时 ${System.currentTimeMillis() - t0}ms，原生堆 ${h0}→${MemPeak.heapMb()}MB")
        return npu
    }

    private fun openNpuF0(rmF: File, cpu: OrtSession, qnnDir: File? = null, path: String = ""): NpuRmvpe? {
        if (!MtkVocoder.supported && qnnDir == null) return null
        val samples = npuSamples()
        val mels = samples.map { Rmvpe.padMel(Mel.logMel(it)) }
        val frames = Mel.logMel(samples[0])[0].size
        val t = mels[0].second
        val ref: (FloatArray) -> FloatArray = { flat ->
            OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(flat), longArrayOf(1, 128, t.toLong())).use { tin ->
                cpu.run(mapOf(cpu.inputNames.first() to tin)).use { r -> (r.get(0) as OnnxTensor).floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } } }
            }
        }
        val tailOpts = ArrayList<OrtSession.SessionOptions>()
        val mkTail: (File) -> OrtSession = { tf -> env.createSession(tf.absolutePath, opts(0).also { tailOpts += it }) }
        val closeTail: (OrtSession) -> Unit = { s -> runCatching { s.close() }; tailOpts.forEach { runCatching { it.close() } } }
        // 阶段 B10：骁龙走 QnnRmvpe（同实时的「音高骁龙 NPU」：U-Net 在 HTP，GRU 尾段 CPU；首次和 CPU 比 salience 余弦 ≥0.97，结论记在 .json）
        val rm = if (MtkVocoder.supported) MtkRmvpe.open(rmF, t, env, mels.map { it.first }, frames, ref, mkTail, closeTail)
            else QnnRmvpe.open(env, qnnDir!!, rmF, t, mels.map { it.first }, frames, ref, mkTail, closeTail, if (path.isEmpty()) "" else "（文件变声 $path）")
        if (rm == null) tailOpts.forEach { runCatching { it.close() } }
        return rm
    }

    /** 阶段 B12：骁龙 NPU 音高的 QNN 上下文已经生成过（没有时准备阶段提示「只需一次」） */
    private fun rmvpeCtxReady(rmF: File): Boolean {
        val arch = QnnPack.deviceArch() ?: return true
        val stem = rmF.name.removeSuffix(".onnx") + ".qnnrmv"; val tail = "_${arch}_${QnnPack.VERSION}.ctx.onnx"
        return rmF.parentFile?.listFiles()?.any { it.name.startsWith(stem) && it.name.endsWith(tail) && it.length() > 0 } ?: false
    }

    private fun flat(a: Array<FloatArray>): FloatArray {
        val d = a.firstOrNull()?.size ?: 0
        return FloatArray(a.size * d).also { o -> for (i in a.indices) System.arraycopy(a[i], 0, o, i * d, d) }
    }

    /**
     * 阶段 B12：文件变声的骁龙 NPU HuBERT 改成整段图（[QnnHubLong]：CPU 卷积前端 + NPU 固定 1600 帧编码器，补帧用掩码屏蔽）。
     * B10 的 1.02 s 开窗拼接对 CPU 整段只有约 0.68（真机 0.6746，沙箱 CPU 自己开窗 0.680，是注意力看整段造成的，不是对齐问题）。
     * 校验：内置测速人声 6 s（首尾各补 0.5 s 静音，同文件模式）整段图对 CPU 整段逐帧余弦平均 ≥ [FILE_HUB_COS]，
     * 日志写平均、最低（帧位置）、5% 分位和每 1 s（50 帧）一块的平均；结论写 <hubert>.filevc_hubL<T>_<维>_<架构>_<QNN 版本>.json，
     * 不通过以后直接用 CPU（删 json 可重试）。沙箱 fp32 版对 CPU 整段 0.9917（6 s）/ 0.9875（30 s），差距就是 CPU 动态量化本身。
     * @return （整段图或 null，日志说明）
     */
    private fun openNpuHub(hubF: File, cpu: OrtSession, dim: Int, dir: File, cpuOpts: () -> OrtSession.SessionOptions,
                           onStage: (String) -> Unit, checkCancel: () -> Unit = {}): Pair<QnnHubLong.Opened?, String> {
        val want = if (dim == 256) "feat9" else "feat"
        if (want !in cpu.outputNames) return null to "CPU（CPU HuBERT 没有 $want 输出）"
        val arch = QnnPack.deviceArch() ?: return null to "CPU（不是支持的骁龙芯片）"
        // feat/qnn-shim：「HuBERT NPU 关激活融合」开着且垫片就绪 → 带 HTP 图配置编译，缓存与结论名带 _g150；带配置编译失败改用原样
        var cfg = QnnHubLong.cfgNow(dir, hubF, dim)
        if (QnnHubLong.genFailed(hubF, dim, cfg)) { L.w("文件变声 SVC：NPU HuBERT 整段图带图配置 $cfg 上次编译失败，改用原样"); cfg = null }
        fun metaOf(c: String?) = File(hubF.parentFile, hubF.name.removeSuffix(".onnx") + ".filevc_hubL${QnnHubLong.T}_${dim}_${arch}_${QnnPack.VERSION}${QnnShim.tag(c)}.json")
        var meta = metaOf(cfg)
        var mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
        if (mj?.optBoolean("ok", true) == false) return null to "CPU（这台机器上次文件模式 NPU HuBERT 校验不通过：${mj.optString("why")}；删除 ${meta.name} 可重试）"
        val t0 = System.currentTimeMillis()
        var op0 = QnnHubLong.open(env, dir, hubF, dim, cpuOpts, onStage, checkCancel, cfg)
        if (op0 == null && QnnHubLong.genFailed(hubF, dim, cfg)) {
            L.w("文件变声 SVC：NPU HuBERT 整段图带图配置 $cfg 编译失败，改用原样")
            cfg = null; meta = metaOf(null)
            mj = if (meta.isFile) runCatching { org.json.JSONObject(meta.readText()) }.getOrNull() else null
            if (mj?.optBoolean("ok", true) == false) return null to "CPU（这台机器上次文件模式 NPU HuBERT 校验不通过：${mj.optString("why")}；删除 ${meta.name} 可重试）"
            op0 = QnnHubLong.open(env, dir, hubF, dim, cpuOpts, onStage, checkCancel, null)
        }
        val op = op0 ?: return null to "CPU（NPU HuBERT 整段图不可用，见上面「骁龙 NPU HuBERT 整段图」行）"
        if (mj == null) {
            onStage(tr("校验 NPU 结果"))
            val r = runCatching {
                val sp = micmask.core.BenchmarkSpeech.read48k()
                val n16 = sp.size / 3
                val pad = SvcFilePipeline.PAD16
                val x = FloatArray(n16 + 2 * pad) { i -> val j = (i - pad) * 3; if (j in 0..sp.size - 3) (sp[j].toInt() + sp[j + 1] + sp[j + 2]) / (3f * 32768) else 0f }
                val whole = QnnHubert.run(env, cpu, x, want)
                val got = op.run(x) ?: error("内置人声超过整段图长度")
                // 阶段 B15：最差 3 帧写帧号、在校验音频里的时间、人声里的时间（减去开头 0.5 s 静音）和那一帧的响度
                micmask.core.HubCheck.of(whole, got).also { it.x = x; it.padSec = pad / 16000.0 }
            }
            val c = r.getOrElse { e -> op.close(); L.e("文件变声 SVC：NPU HuBERT 整段图校验出错", e); return null to "CPU（整段图校验出错：${e.message?.take(80)}）" }
            val ok = c.mean >= FILE_HUB_COS
            val why = "整段图（T=${QnnHubLong.T}）对 CPU 整段逐帧余弦 ${c.desc()}，门槛 $FILE_HUB_COS${c.snr?.let { "，SNR %.1f dB".format(it) } ?: ""}，关激活融合 ${if (cfg != null) "开" else "关"}"
            L.i("文件变声 SVC：NPU HuBERT 校验：$why，结论：${if (ok) "通过" else "不通过，改用 CPU"}")
            runCatching { meta.writeText(org.json.JSONObject().put("ok", ok).put("why", why).put("cos", c.mean).put("min", c.min).put("worst", c.worstDesc()).put("soc", QnnPack.deviceSoc() ?: "?").toString()) }
            if (!ok) { op.close(); return null to "CPU（NPU HuBERT 整段图校验不通过：平均余弦 ${"%.4f".format(c.mean)}）" }
        }
        return op to "NPU（${op.desc}；准备 ${System.currentTimeMillis() - t0}ms${mj?.let { "；校验 平均余弦 ${"%.4f".format(it.optDouble("cos"))}（已记）" } ?: ""}）"
    }

    /** 与实时同一组校验样本（内置测速语音里取三段 1.02 s） */
    private fun npuSamples(): List<FloatArray> {
        val s = runCatching { micmask.core.BenchmarkSpeech.read48k() }.getOrNull()
        val n48 = MtkHubert.N_IN * 3
        if (s == null || s.size < n48) return listOf(java.util.Random(7).let { r -> FloatArray(MtkHubert.N_IN) { (r.nextFloat() - 0.5f) * 0.1f } })
        return listOf(1, 2, 3).map { q ->
            val off = (s.size - n48) * q / 4
            FloatArray(MtkHubert.N_IN) { i -> val j = off + 3 * i; (s[j].toInt() + s[j + 1] + s[j + 2]) / (3f * 32768) }
        }
    }

    /** 阶段 B10：提前准备的下一段（start = 上一段 dec 开始、end = 准备完、prevEnd = 上一段合成完，毫秒时间戳，算重叠用） */
    private class Prefetch(val index: Int, val start: Long) {
        lateinit var future: java.util.concurrent.Future<SvcFilePipeline.Prep>
        @Volatile var end = Long.MAX_VALUE
        var prevEnd = Long.MAX_VALUE
    }

    companion object {
        /** 阶段 B10：HuBERT 在 CPU 时开分段重叠需要的可用内存（推断：CPU 整段 HuBERT + RMVPE 约几百 MB，留足余量） */
        const val OVERLAP_MIN_AVAIL = 2L shl 30
        /**
         * 阶段 B12：文件模式 NPU HuBERT 整段图对 CPU 整段的逐帧平均余弦门槛。沙箱 fp32 版 0.9917（内置 6 s 人声）；
         * HTP fp16 再降一点（实时单窗 fp16 对 CPU 0.986，推断同量级），留余量定 0.96（自定）
         */
        const val FILE_HUB_COS = 0.96
    }
}
