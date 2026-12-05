package com.taocrypt.micmask.inject

/** Conservative low-water mark over a full observation window and the current partial window. */
internal class RvcQueueValley {
    private val windowNs = 1_000_000_000L
    private var windowStart = -1L
    private var lastObservation = -1L
    private var previous = -1
    private var current = Int.MAX_VALUE

    fun reset() {
        windowStart = -1L
        lastObservation = -1L
        previous = -1
        current = Int.MAX_VALUE
    }

    fun observe(now: Long, queued: Int, playing: Boolean): Int {
        if (!playing) { reset(); return -1 }
        if (lastObservation >= 0 && now - lastObservation >= windowNs) reset()
        if (windowStart < 0) windowStart = now
        lastObservation = now
        current = minOf(current, queued)
        if (now - windowStart >= windowNs) {
            previous = current
            current = queued
            windowStart = now
        }
        return if (previous < 0) -1 else minOf(previous, current)
    }

    /** Removing known head silence lowers the old observations by at most the number of samples removed. */
    fun trimmed(samples: Int) {
        if (previous >= 0) previous = (previous - samples).coerceAtLeast(0)
        if (current != Int.MAX_VALUE) current = (current - samples).coerceAtLeast(0)
    }
}

/** Alpha.6's steady output floor and maximum recovery per observation interval. */
internal fun slowRvcTrimBudget(valleySamples: Int, sampleRate: Int): Int {
    if (valleySamples <= sampleRate * 180 / 1000) return 0
    return minOf(valleySamples - sampleRate * 150 / 1000, sampleRate * 80 / 1000)
}

/** One consumer, one live session. All lengths are mono PCM samples at the consumer's sample rate. */
internal class RvcPlayout {
    var primed = false; private set
    @Volatile var underruns = 0L; private set
    @Volatile var targetSamples = 0; private set
    var startupPadSamples = 0L; private set
    var rebufferPadSamples = 0L; private set
    var recoveredPadSamples = 0L; private set
    var recoveredExcessSamples = 0L; private set
    @Volatile var readSamples = 0L; private set
    var usedMeasuredStartup = false; private set
    private var startupHold = 0
    private var lastStartupTickNs = Long.MIN_VALUE
    private var observedHoldNs = 0L
    private var sawStartupAudio = false
    private var measuredStartInvalid = false
    private var base = -1
    private var limit = 0
    private var generation = -1
    private var extra = 0
    private var late = 0
    private var stable = 0L
    private var lastUnderrunRead = -1L
    private var lastPrimeDepth = 0
    private var rebufferAtGenerationStart = 0L

    /** Reclaim time from verified silence, including backlog that never caused an underrun. */
    fun recoverSilence(ring: ShortRing, valleySamples: Int, frameSamples: Int, minimumPauseSamples: Int): Int {
        if (!primed) return 0
        val debt = rebufferPadSamples - rebufferAtGenerationStart - recoveredPadSamples
        // Without confirmed rebuffer debt, leave one block above the current playout target.
        val spendPad = debt >= frameSamples
        val keep = maxOf(targetSamples + if (spendPad) frameSamples else limit, minimumPauseSamples)
        if (valleySamples - keep < frameSamples) return 0
        val recovered = ring.trimSilentPrefix(keep, frameSamples, minDrop = frameSamples, retainZeros = minimumPauseSamples)
        if (spendPad) recoveredPadSamples += recovered else recoveredExcessSamples += recovered
        return recovered
    }

    private fun measuredStartReady(available: Int, frameSamples: Int, mixerNs: Long): Boolean {
        val blockTicks = limit / frameSamples
        if (readSamples > 0 || measuredStartInvalid || available < limit || mixerNs == Long.MIN_VALUE ||
            startupHold < 20 || startupHold % 10 != 0 || startupHold / 10 >= blockTicks) {
            lastStartupTickNs = Long.MIN_VALUE
            observedHoldNs = 0
            return false
        }
        val previous = lastStartupTickNs
        lastStartupTickNs = mixerNs
        if (previous == Long.MIN_VALUE || mixerNs < previous) {
            observedHoldNs = 0
            return false
        }
        val gap = mixerNs - previous
        if (gap >= blockTicks * 10_000_000L) {
            // A whole block period with neither another write nor a read invalidates the measured cadence.
            measuredStartInvalid = true
            return false
        }
        // Count actual elapsed time, up to one 10 ms deadline per mixer read. A burst cannot spend time twice.
        observedHoldNs += minOf(gap, 10_000_000L)
        return observedHoldNs >= startupHold * 1_000_000L
    }

    /** Timed startup uses 10 ms frames and each read's monotonic timestamp. A zero adaptive block uses normal preroll. */
    fun read(ring: ShortRing, frame: ShortArray, baseSamples: Int, adaptiveBlockSamples: Int, voiceGeneration: Int,
             measuredHoldMs: Int = 0, mixerNs: Long = Long.MIN_VALUE): Int {
        require(frame.size in 1..ring.capacity)
        val floor = baseSamples.coerceIn(frame.size, ring.capacity)
        val bound = adaptiveBlockSamples.coerceIn(0, ring.capacity - floor)
        val configChanged = floor != base || bound != limit || generation != voiceGeneration
        if (configChanged || startupHold != measuredHoldMs) {
            // A pending first block may belong to the previous voice or policy. Keep it and use normal preroll.
            if (sawStartupAudio) measuredStartInvalid = true
            startupHold = measuredHoldMs
            lastStartupTickNs = Long.MIN_VALUE
            observedHoldNs = 0
        }
        if (configChanged) {
            if (generation != voiceGeneration) {
                rebufferAtGenerationStart = rebufferPadSamples
                recoveredPadSamples = 0
            }
            base = floor
            limit = bound
            generation = voiceGeneration
            extra = 0
            late = 0
            stable = 0
            lastUnderrunRead = -1L
            lastPrimeDepth = 0
        }
        if (!primed) {
            val available = ring.size()
            // Only measure missing PCM until the first new samples arrive. Deliberate refilling is separate.
            if (available > 0 && late > 0) {
                extra += minOf(late, limit - extra)
                late = 0
            }
            targetSamples = base + extra
            if (available < targetSamples) {
                if (readSamples == 0L && available > 0) sawStartupAudio = true
                if (limit != adaptiveBlockSamples || !measuredStartReady(available, frame.size, mixerNs)) {
                    if (readSamples == 0L) startupPadSamples += frame.size else rebufferPadSamples += frame.size
                    if (late > 0) late += minOf(frame.size, limit - late)
                    return 0
                }
                usedMeasuredStartup = true
            }
            primed = true
            lastPrimeDepth = available
        }
        val count = ring.read(frame, 0, frame.size)
        readSamples += count
        if (count < frame.size) {
            primed = false
            underruns++
            // Whole-block writes can cross two different targets at exactly the same FIFO depth.
            // After two nearby underruns, ask for a genuinely deeper refill, within the same one-block cap.
            if (limit > 0 && lastUnderrunRead >= 0 && readSamples - lastUnderrunRead < 32L * limit) {
                val deeper = (lastPrimeDepth.toLong() + frame.size - base).coerceIn(0L, limit.toLong())
                extra = maxOf(extra, deeper.toInt())
            }
            lastUnderrunRead = readSamples
            val missing = frame.size - count
            rebufferPadSamples += missing
            late = minOf(missing, limit)
            stable = 0
        } else if (extra > 0) {
            stable += count
            if (stable >= 32L * limit) {
                extra = if (extra <= frame.size) 0 else extra / 2
                stable = 0
            }
        }
        targetSamples = base + extra
        return count
    }
}
