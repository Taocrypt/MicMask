package com.taocrypt.micmask

internal fun rvcCanUseNeon(vocoder: Int) = vocoder == 0 || vocoder == 2

/** Both layouts use the same decoder weights. The caller serializes access to the native handle. */
internal class RvcVocoderLayout(requested: Boolean) {
    @Volatile var fused = requested; private set
    @Volatile private var verified = false
    val canCompare get() = fused && verified
    @Volatile var separateTrial = false
        set(value) { field = value && canCompare }

    fun run(infer: (Boolean) -> FloatArray, log: (String) -> Unit): FloatArray {
        if (!fused) return infer(false)
        if (separateTrial) {
            try {
                val wave = infer(false)
                check(wave.all(Float::isFinite)) { "invalid-output" }
                return wave
            } catch (e: IllegalStateException) {
                separateTrial = false
                log("FUSED separate-trial-error=${e.message}")
            }
        }
        // Loading already runs this decoder on the synthesis worker before handing it to live capture.
        val reference = if (verified) null else infer(false)
        val candidate = try { infer(true) } catch (e: IllegalStateException) {
            fused = false
            log("SEPARATE native-error=${e.message}")
            return reference ?: infer(false)
        }
        if ((reference != null && !candidate.contentEquals(reference)) || candidate.any { !it.isFinite() }) {
            fused = false
            log("SEPARATE invalid-output")
            return reference ?: infer(false)
        }
        if (reference != null) {
            verified = true
            log("FUSED matchedSamples=${candidate.size}")
        }
        return candidate
    }
}

/** Only the independent inference pump waits here. Capture and playout keep their own audio clocks. */
internal class RvcBlockOrder {
    class Block(val samples: Int, val waitNs: Long)
    private val capacity = 3
    private val slots = java.util.concurrent.Semaphore(capacity)
    val pending get() = capacity - slots.availablePermits()

    fun acquire(samples: Int): Block {
        require(samples > 0)
        if (slots.tryAcquire()) return Block(samples, 0L)
        val start = System.nanoTime()
        slots.acquire()
        return Block(samples, System.nanoTime() - start)
    }

    fun finish() {
        check(pending > 0)
        slots.release()
    }
}

internal enum class RvcTierStep { NONE, UNCROP, LARGER_MODEL }

/** Applying a live tier can stop inference while its graph reloads. Keep edits local until applied. */
internal data class RvcTierEdit(val selected: Int, val applied: Int = selected) {
    fun choose(tier: Int, defer: Boolean, apply: (Int) -> Unit): RvcTierEdit {
        val next = copy(selected = tier)
        return if (defer) next else next.commit(apply)
    }
    fun commit(apply: (Int) -> Unit): RvcTierEdit {
        if (selected == applied) return this
        apply(selected)
        return copy(applied = selected)
    }
}

/** Access under the engine's recovery lock. */
internal class RvcPressureWindow {
    private val events = ArrayDeque<Long>()
    fun clear() = events.clear()
    fun repeated(now: Long): Boolean {
        events.addLast(now)
        while (now - events.first() > 10_000_000_000L) events.removeFirst()
        if (events.size < 3) return false
        clear()
        return true
    }
}

/** The pump samples the capture FIFO after each admission. A full but draining cold-start FIFO is healthy. */
internal class RvcInputPace(private val rate: Int) {
    init { require(rate > 0) }
    private var block = 0
    private var beginNs = 0L
    private var previousNs = 0L
    private var startDepth = 0
    private var startLost = 0L
    private var intervals = 0
    private var late = 0
    var elapsedMs = 0L; private set
    var growthSamples = 0L; private set

    fun slowing(step: Int, depth: Int, lost: Long, nowNs: Long): Boolean {
        if (depth < step) { block = 0; return false }
        var pressured = false
        if (step == block) {
            val hopNs = step * 1_000_000_000L / rate
            if (nowNs - previousNs > hopNs) late++
            intervals++
            if (intervals == 3) {
                val elapsed = nowNs - beginNs
                elapsedMs = elapsed / 1_000_000L
                growthSamples = (depth - startDepth).toLong() + (lost - startLost)
                // Allow one capture tick of jitter. A single scheduling stall followed by recovery is not sustained.
                pressured = late >= 2 && elapsed > 3 * hopNs + 10_000_000L && growthSamples >= rate / 100
            }
        }
        if (step != block || intervals == 3) {
            block = step
            beginNs = nowNs
            startDepth = depth
            startLost = lost
            intervals = 0
            late = 0
        }
        previousNs = nowNs
        return pressured
    }
}

internal fun nextRvcTier(tier: Int, cropped: Boolean, blockMs: Int, protectStandard: Boolean = false): RvcTierStep = when {
    tier != 0 && tier != 3 && !(tier == 1 && protectStandard) -> RvcTierStep.NONE
    cropped -> RvcTierStep.UNCROP
    blockMs < 500 -> RvcTierStep.LARGER_MODEL
    else -> RvcTierStep.NONE
}

internal fun atLastRvcTier(tier: Int, blockMs: Int, noLargerModel: Boolean) =
    tier == 2 || blockMs >= 500 || noLargerModel

/** Compare completed speech at different hops. A discontinuity breaks the timing window. */
internal class RvcTierTrial(private val sampleRate: Int) {
    data class Rate(val audioMsPerSecond: Long, val lostMsPerSecond: Long, val endNs: Long)
    data class Decision(val keep: Boolean, val before: Rate, val after: Rate?, val reason: String)
    private data class Completion(val id: Long, val ns: Long, val lost: Long)
    private val window = ArrayDeque<Completion>(4)
    @Volatile private var standard: Rate? = null
    private var baseline: Rate? = null
    private var candidateStart = 0L
    private var windows = 0
    val testing get() = baseline != null

    fun reference(nowNs: Long) = standard?.takeIf { nowNs - it.endNs in 0..1_800_000_000L && it.audioMsPerSecond < 1000 }

    fun reset() {
        standard = null
        baseline = null
        candidateStart = 0L
        windows = 0
        window.clear()
    }

    fun begin(before: Rate) { reset(); baseline = before }

    fun observe(id: Long, nowNs: Long, hopMs: Int, lost: Long): Decision? {
        val before = baseline
        if ((before == null) != (hopMs == 300)) return null
        val previous = window.lastOrNull()
        if (previous != null && (id != previous.id + 1 || nowNs <= previous.ns || lost < previous.lost)) {
            window.clear()
            standard = null
        }
        if (window.size == 4) window.removeFirst()
        window.addLast(Completion(id, nowNs, lost))
        if (before != null && candidateStart == 0L) candidateStart = nowNs
        if (window.size < 4) {
            if (before != null && nowNs - candidateStart > 14_000_000L * hopMs) {
                reset()
                return Decision(false, before, null, "insufficient-contiguous-speech")
            }
            return null
        }
        val first = window.first()
        val elapsed = nowNs - first.ns
        val measured = Rate(3L * hopMs * 1_000_000_000L / elapsed,
            ((lost - first.lost).toDouble() * 1e12 / sampleRate / elapsed).toLong(), nowNs)
        if (before == null) { standard = measured; return null }
        val slowerIntervals = window.zipWithNext().count { (a, b) ->
            hopMs * 1_000_000_000L / (b.ns - a.ns) < before.audioMsPerSecond * 95 / 100
        }
        val slower = slowerIntervals >= 2 && measured.audioMsPerSecond < before.audioMsPerSecond * 95 / 100
        val faster = measured.audioMsPerSecond > before.audioMsPerSecond * 105 / 100
        val lossIncreased = measured.lostMsPerSecond > before.lostMsPerSecond
        windows++
        if (!slower && !(faster && !lossIncreased) && windows < 2) {
            window.clear(); window.addLast(Completion(id, nowNs, lost))
            return null
        }
        val keep = faster && !lossIncreased
        val reason = when { keep -> "faster"; slower -> "slower"; lossIncreased -> "capture-loss-increased"; else -> "no-clear-gain" }
        reset()
        return Decision(keep, before, measured, reason)
    }
}

/** A model/tier may change while this capture block is in flight. Both windows end at the same sample. */
internal fun fitRvcOutput(wave: FloatArray, needed: Int): FloatArray = when {
    wave.size == needed -> wave
    wave.size > needed -> wave.copyOfRange(wave.size - needed, wave.size)
    else -> FloatArray(needed).also { wave.copyInto(it, needed - wave.size) }
}

/**
 * 输入排队上限（rt-overload，2026-12-03）：PR #3 把「在途满就丢块补静音」换成了 [RvcBlockOrder] 背压 + 录音 FIFO 排队，
 * 热限频时排队一路涨到 1.5–3 s，最后录音环（3 s）被覆盖、随机吞掉约 300 ms 原声（RVC_CAPTURE_OVERRUN）。
 * 这里在每块凑齐、拿到在途名额之后看还没取走的录音积压：超过 [MAX_QUEUE_PERMILLE]‰ 块长就从积压最前面（最旧）
 * 整块丢掉，接缝两边各 [FADE_MS] ms 淡出 / 淡入，绝不等到录音环被覆盖。
 *
 * 上限取 1.5 块（300 ms 块 = 450 ms，500 ms 块 = 750 ms）的理由：
 *  - 流水线正常时拉取几乎不等，块凑齐时积压只有一次录音回调（10–20 ms）；在途 3 块的背压偶尔让拉取多等一块，积压 ≤ 1 块属正常；
 *  - 1 块就丢会把单次尖峰（GC、抢核，日志里合成偶发 466 ms）也变成断句；2 块以上用户已能明显听出「慢半拍」；
 *  - 1.5 块 + 在途最多约 2 块 ≈ 1.1–1.4 s 的最坏延迟，低于 alpha.28/29 实测 p95 1.5–1.8 s，且远离 3 s 录音环。
 * 开始后 [GRACE_MS] ms 内不丢（冷启动首块常慢，与 alpha.26 的「开始 2 s 内多容 1 块」一致）。
 * 每次丢整块：一次把延迟拉回上限以内，又不会一点点地反复切小段（每次都是一处接缝）。
 */
internal object RvcInputCap {
    const val MAX_QUEUE_PERMILLE = 1500
    const val FADE_MS = 10
    const val GRACE_MS = 2000L

    fun limitSamples(block: Int) = (block.toLong() * MAX_QUEUE_PERMILLE / 1000).toInt()

    /** 返回要丢的样本数（整块的倍数），0 = 不丢。[queued] = 录音 FIFO 里还没取走的样本 */
    fun drop(queued: Int, block: Int, rate: Int, sinceStartMs: Long): Int {
        if (block <= 0 || rate <= 0 || sinceStartMs < GRACE_MS) return 0
        val limit = limitSamples(block)
        if (queued <= limit) return 0
        val fade = rate * FADE_MS / 1000
        var k = ((queued - limit + block - 1) / block).coerceAtLeast(1)
        // 接缝前要留 fade 个样本做淡出、之后至少 fade 个做淡入
        while (k > 0 && queued - k.toLong() * block < 2L * fade) k--
        return k * block
    }
}

/**
 * NPU 声码器校验灰区（rt-overload）：QnnVocoder 的 SNR 落在 [LOW_DB, HIGH_DB) 且判为不可用时，
 * 不再直接退到 ORT int8 整图（主机实测 QDQ dec 与 fp32 只有 0.2–13.5 dB），先试 NEON fp16（与 fp32 约 51–55 dB）：
 * 加载时测得的 NEON 合成耗时在预算内才用，否则仍是 ORT。低于 [LOW_DB] 维持原逻辑（自动按测速、指定 NPU 落 ORT）。
 */
internal object RvcNpuGrey {
    const val LOW_DB = 15.0
    const val HIGH_DB = 20.0
    /** 并行：合成 ≤ 块长 × 75%；串行：特征 + 合成 ≤ 块长 × 90%。加载时测速偏乐观（冷机、独占），所以留 25% 余量 */
    const val NEON_PARALLEL_PERMILLE = 750
    const val NEON_SERIAL_PERMILLE = 900

    enum class Choice { NOT_GREY, NEON, ORT }

    fun grey(snr: Double?) = snr != null && !snr.isNaN() && snr >= LOW_DB && snr < HIGH_DB

    fun keepsUp(neonMs: Long?, featMs: Long, blockMs: Int, serial: Boolean): Boolean {
        if (neonMs == null || neonMs <= 0 || blockMs <= 0) return false
        return if (serial) (featMs + neonMs) * 1000 <= blockMs.toLong() * NEON_SERIAL_PERMILLE
               else neonMs * 1000 <= blockMs.toLong() * NEON_PARALLEL_PERMILLE
    }

    fun choose(snr: Double?, neonMs: Long?, featMs: Long, blockMs: Int, serial: Boolean): Choice = when {
        !grey(snr) -> Choice.NOT_GREY
        keepsUp(neonMs, featMs, blockMs, serial) -> Choice.NEON
        else -> Choice.ORT
    }
}

/**
 * ADPF（PerformanceHint）目标（rt-overload）：alpha.27/PR #3 把目标设成整块（300 ms），而实际关键路径只有约 190 ms，
 * 系统看到「还有 1/3 余量」可能主动降频，热限频时余量先被吃掉。默认改成块长 × [TIGHT_PERMILLE]‰：
 * 实测特征耗时 p95/p50 ≈ 1.7（170/294 ms），p50 落在 60% 块长时 p95 才刚好在块长内，所以用 60%（审查报告建议的 0.6）。
 * 没有真机 A/B，做成可回退：高级里的开关关掉 = 旧行为（目标 = 整块）。
 */
internal object RvcAdpf {
    const val TIGHT_PERMILLE = 600
    fun targetNs(blockMs: Int, tight: Boolean): Long =
        if (blockMs <= 0) 0L else blockMs * 1_000_000L * (if (tight) TIGHT_PERMILLE else 1000) / 1000
    fun label(tight: Boolean) = if (tight) "块长×${TIGHT_PERMILLE / 10}%" else "整块"
}

/** 每 20 块汇总里的「声码器实际后端」（rt-overload）：NPU / NEON fp16 / ORT int8 整图（qdq）/ ORT 整图（fp32、d8、兼容） */
internal fun rvcBackendLabel(vocKind: String?, residentOrt: Boolean, graph: String?): String = when {
    vocKind == "NPU" && !residentOrt -> "NPU"
    vocKind == "NEON" && !residentOrt -> "NEON fp16"
    graph != null && graph.endsWith("_qdq.onnx") -> "ORT int8 整图"
    else -> "ORT 整图"
}
