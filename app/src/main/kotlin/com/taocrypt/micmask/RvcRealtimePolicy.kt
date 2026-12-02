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
