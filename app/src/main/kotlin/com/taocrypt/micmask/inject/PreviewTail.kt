package com.taocrypt.micmask.inject

import java.util.concurrent.CountDownLatch

internal const val PREVIEW_INPUT_PREPARING = -2

/** All transitions and capture admission share the microphone ring lock. */
internal class RvcInputGate(private val ring: ShortRing) {
    private enum class Phase { IDLE, PREPARING, READY, FAILED }
    private var phase = Phase.IDLE
    private var session = 0
    private var attempt: Long? = null
    private var heldSamples = 0L

    data class Flush(val queued: Int, val dropped: Int, val held: Long)

    fun arm(session: Int) = synchronized(ring) {
        this.session = session
        attempt = null
        heldSamples = 0L
        phase = Phase.PREPARING
    }

    fun begin(session: Int, attempt: Long) = synchronized(ring) {
        if (this.session != session || phase == Phase.IDLE) return@synchronized
        if (phase != Phase.PREPARING) heldSamples = 0L
        this.attempt = attempt
        phase = Phase.PREPARING
    }

    fun preparing(session: Int) = synchronized(ring) { this.session == session && phase == Phase.PREPARING }

    fun offer(session: Int, pcm: ShortArray, size: Int) = synchronized(ring) {
        if (this.session != session) return@synchronized
        when (phase) {
            Phase.PREPARING -> heldSamples += size
            Phase.READY -> ring.write(pcm, 0, size)
            Phase.FAILED, Phase.IDLE -> Unit
        }
    }

    fun finish(session: Int, attempt: Long, ready: Boolean): Flush? = synchronized(ring) {
        if (this.session != session || this.attempt != attempt || phase != Phase.PREPARING) return@synchronized null
        val before = ring.size()
        val dropped = ring.trimTo(0)
        phase = if (ready) Phase.READY else Phase.FAILED
        Flush(before, dropped, heldSamples)
    }

    fun reset() = synchronized(ring) { phase = Phase.IDLE }
}

/** Called inside the first pull, with the microphone ring locked against capture. */
internal fun ShortRing.beginRvcInput(session: Int, generation: Int, outputWritten: Long): PreviewOrigin {
    trimTo(0)
    return PreviewOrigin(session, generation, stats(), outputWritten)
}

/** At engine start, older queued output and already-consumed microphone samples need separate origins. */
internal class PreviewOrigin private constructor(
    val session: Int, val generation: Int, private val previousInput: Long, private val outputBase: Long,
) {
    constructor(session: Int, generation: Int, mic: ShortRing.Stats, outputBase: Long) :
        this(session, generation, mic.written - mic.queued - mic.overwritten - mic.trimmed, outputBase)

    fun afterHotSwap(generation: Int) = PreviewOrigin(session, generation, previousInput, outputBase)
    fun target(mic: ShortRing.Stats, crossfadeSamples: Int): Long =
        outputBase + mic.written - mic.overwritten - mic.trimmed - previousInput + crossfadeSamples

    /** Both clocks count mono PCM. Output removed by an overrun or a trim no longer waits for the mixer. */
    fun pendingAtMixer(mic: ShortRing.Stats, output: ShortRing.Stats): Long =
        (target(mic, 0) - (output.written - output.queued)).coerceAtLeast(0L)
}

/** The caller serializes mutations. CountDownLatch releases the export/UI worker even if capture stops. */
internal class PreviewCapture(heldLimit: Int, val maxTail: Int, val inputLossAtPress: Long, val outputLossAtPress: Long) {
    val pcm = ShortArray(heldLimit + maxTail)
    val finished = CountDownLatch(1)
    var length = 0
        private set
    var releaseAt = -1
        private set
    var end: String? = null
        private set
    private var origin: PreviewOrigin? = null
    private var target = 0L
    private var stopAt = pcm.size
    private var fallbackLimited = false

    fun release(clock: PreviewOrigin?, targetSample: Long, estimate: Int) {
        if (releaseAt >= 0) return
        releaseAt = length
        origin = clock
        target = targetSample
        val requested = if (clock == null) estimate.coerceAtLeast(0) else maxTail
        stopAt = length + minOf(requested, maxTail, pcm.size - length)
        fallbackLimited = clock == null && stopAt - length < requested
    }

    fun append(mono: ShortArray, n: Int, generation: Int, position: Long, inputLoss: Long, outputLoss: Long): Boolean {
        if (end != null) return false
        val take = minOf(n, stopAt - length)
        mono.copyInto(pcm, length, 0, take)
        length += take
        val clock = origin
        val reason = when {
            clock != null && clock.generation != generation -> "generationChanged"
            clock != null && position >= target -> if (inputLoss == inputLossAtPress && outputLoss == outputLossAtPress)
                "outputPosition" else "outputPositionWithLoss"
            length < stopAt -> return false
            releaseAt >= 0 && clock == null && !fallbackLimited -> "estimated"
            else -> "sampleLimit"
        }
        return finish(reason)
    }

    fun finish(reason: String): Boolean {
        if (end != null) return false
        end = reason
        finished.countDown()
        return true
    }
}
