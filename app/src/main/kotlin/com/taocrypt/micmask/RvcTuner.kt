package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import android.os.Build
import micmask.core.CpuPolicy
import micmask.core.CpuTopology
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException

object RvcTuner {
    data class Result(val winner: RvcProfile?, val report: String)

    /**
     * 测速 / 推理代码的口径版本：只有改了会让旧测速结果不再适用的代码（调度、声码器、块处理、测速方法）时才加 1。
     * 以前键里带 versionName / versionCode，每次升级 App 都要整套重测（sidefx 修正，2.1.1-alpha.28 之后）。
     */
    const val CAL_LOGIC = "cal-logic-1"
    /**
     * 「默认绑大核」恢复后（无测速配置的非天玑机型平时绑大核）：这些机型以前的测速配置没和这个默认基线比较过，
     * 测速候选也新增了基线（[RvcDefaultPin.calBaseline]），所以口径加 1、旧配置作废重测。天玑与平时不绑核的情况口径不变，原配置照用。
     */
    const val CAL_LOGIC_PINNED = "cal-logic-2"

    /** [defaultPinned] = 无测速配置时这台机器平时会绑大核（[RvcDefaultPin.plan] 的结果） */
    fun calLogic(defaultPinned: Boolean) = if (defaultPinned) CAL_LOGIC_PINNED else CAL_LOGIC

    fun cacheKey(models: Map<String, File>, topology: CpuTopology, settings: String, logic: String = CAL_LOGIC): String {
        val parts = mutableListOf(Build.FINGERPRINT, Build.HARDWARE, Build.MODEL, Build.SUPPORTED_ABIS.joinToString(),
            BuildConfig.APPLICATION_ID, logic,
            OrtEnvironment.getEnvironment().version, "fp16=${NeonVocoder.fp16Supported()}",
            topology.key,
            Runtime.getRuntime().availableProcessors().toString())
        if (Build.VERSION.SDK_INT >= 31) parts += listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL)
        return RvcProfileCache.key(parts, models, settings)
    }

    fun readCache(dir: File, key: String) = RvcProfileCache.read(dir, key)
    fun writeCache(dir: File, key: String, profile: RvcProfile) = RvcProfileCache.write(dir, key, profile)
    fun forget(dir: File, key: String) = RvcProfileCache.forget(dir, key)

    @JvmOverloads fun benchmark(
        models: Map<String, File>, topology: CpuTopology, allowPin: Boolean, newEngine: () -> LiveRvc,
        cancelled: () -> Boolean, log: (String) -> Unit, progress: RvcTrialProgress? = null,
        defaultPin: RvcDefaultPin.Threads? = null,
    ): Result {
        fun <T> measure(profile: RvcProfile, run: (LiveRvc) -> T): T {
            val engine = newEngine()
            return try {
                engine.configureTrial(profile)
                engine.load({ })
                if (cancelled()) throw CancellationException("测速被新的操作终止")
                run(engine)
            } finally {
                try {
                    engine.release()
                } catch (e: Exception) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    val reason = "测速引擎释放核验失败：${e.message}"
                    log("RVC-CAL abort ${profile.label()} $reason")
                    throw CancellationException(reason).also { it.initCause(e) }
                }
            }
        }

        val cores = topology.allowed.size.takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
        val fast = if (allowPin && topology.supports(CpuPolicy.FAST)) topology.fast.size else 0
        val staged = if (allowPin && topology.supports(CpuPolicy.STAGED))
            topology.pools(CpuPolicy.STAGED).let { it.first.size to it.second.size } else null
        val names = ModelStore.LIVE_NETG_ALL.filter { models[it]?.isFile == true }
        fun stats(p: RvcProfile, r: RvcReplay) =
            "outputBlocks=${r.outputBlocks}/${r.blocks} elapsedMs=${r.elapsedMs} outputSpanMs=${r.outputSpanMs} throughput=${"%.3f".format(Locale.ROOT, r.throughput(p.blockMs))}x " +
                "lagP50Ms=${r.lagP50Ms} lagP95Ms=${r.lagP95Ms} queueP95Ms=${r.queueP95Ms} drops=${r.drops} underruns=${r.underruns} " +
                "pendingAtMixerP95Ms=${r.pendingAtMixerP95Ms ?: "unmeasured"}"
        val (quickCount, replay) = RvcTuning.run(RvcTuning.anchors(names, NeonVocoder.fp16Supported(), cores),
            cores, fast, staged,
            quickTrial = { p -> measure(p) { it.quickTrial() }.also { r ->
                log("RVC-CAL quick ${p.label()} featMs=${r.featMs} synMs=${r.synMs} load=${"%.3f".format(Locale.ROOT, r.load(p))}")
            } },
            replayTrial = { p -> measure(p) { it.replayTrial(cancelled) }.also { r ->
                log("RVC-CAL replay ${p.label()} ${stats(p, r)} ${r.detail}")
            } }, cancelled = cancelled, log = log, progress = progress, capacityBudget = topology.capacityBudget,
            defaultPin = defaultPin.takeIf { fast > 0 },
            standardOrtThreads = if (CpuPin.mediaTek) RvcTuning.systemThreads(cores, CpuPin.bigCores(topology).size) else null)
        val winner = RvcTuning.winner(replay)
        if (winner == null) {
            log("RVC-CAL winner none quick=$quickCount replay=${replay.size}")
            return Result(null, "本次没有配置同时通过连续出声和积压测量，保留原配置。有效初筛 ${quickCount} 组，完成人声回放 ${replay.size} 组。")
        }
        val r = replay.getValue(winner)
        val target = if (r.meetsMixerTarget()) "达到目标" else "本轮连续配置中积压最低，仍未达标"
        log("RVC-CAL winner ${winner.label()} ${stats(winner, r)} mixerTargetMs=${RvcTuning.MIXER_TARGET_MS} mixerTargetMet=${r.meetsMixerTarget()}")
        val selected = winner.copy(startupHoldMs = r.acceptedStartupHoldMs)
        log("RVC-CAL startup ${winner.label()} measuredHoldMs=${selected.startupHoldMs ?: "normal"}")
        return Result(selected, "本音色测速结果\n${winner.label()}\n" +
            "块就绪到推送 p50/p95 ${r.lagP50Ms}/${r.lagP95Ms} ms，输出排队 p95 ${r.queueP95Ms} ms\n" +
            "本轮人声回放（常规起播）待混音积压 p95 ${r.pendingAtMixerP95Ms} ms（目标 < ${RvcTuning.MIXER_TARGET_MS} ms，$target）\n" +
            "回放吞吐 ${"%.3f".format(Locale.ROOT, r.throughput(winner.blockMs))}×，丢块 ${r.drops}，模拟播放断流 ${r.underruns}\n" +
            "有效初筛 ${quickCount} 组，完成人声回放 ${replay.size} 组。端到端延迟待外部录音测量。" +
            if (r.startupExperiment.isEmpty()) "" else "\n${r.startupExperiment}" +
                (selected.startupHoldMs?.let { " 该配置启用实测起播，首次断流恢复常规预缓冲。" } ?: ""))
    }
}
