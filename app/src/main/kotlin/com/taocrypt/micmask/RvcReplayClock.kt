package com.taocrypt.micmask

import com.taocrypt.micmask.inject.RvcPlayout
import com.taocrypt.micmask.inject.ShortRing
import kotlin.math.ceil

/** A 48 kHz capture clock and a bounded, virtual 48 kHz output sink. No Android audio device is involved. */
internal class RvcReplayClock(
    private val speech: ShortArray,
    private val step: Int,
    private val flushFrames: Int = 0,
    private val repetitions: Int = 2,
    private val listen: ((ShortArray) -> Unit)? = null,
    private val startupHoldMs: Int = 0,
    private val now: () -> Long = System::nanoTime
) {
    private val rate = 48_000
    init { require(step > 0 && speech.isNotEmpty() && flushFrames >= 0 && repetitions > 0) }
    val blocks = Math.multiplyExact(speech.size, repetitions) / step
    private val frames = blocks * step
    private val start = now()
    private val prime = step + rate * 80 / 1000
    private val ring = ShortRing(rate * 3)
    private val playout = RvcPlayout()
    private val hop = ShortArray(rate / 100)
    private var pulled = 0
    @Volatile var inputLostSamples = 0L
        private set
    private var firstWrite = 0L
    private var lastWrite = 0L
    private var reads = 0L
    private val depthsMs = ArrayList<Long>()
    private val pendingMs = ArrayList<Long>()
    private val writeTicks = ArrayList<Long>(blocks)
    @Volatile var writes = 0
        private set
    val underruns get() = playout.underruns.toInt()
    val clippedFrames get() = ring.overwrittenSamples
    val startupPadSamples get() = playout.startupPadSamples
    val rebufferPadSamples get() = playout.rebufferPadSamples
    val readSamples get() = playout.readSamples
    @Synchronized fun silencePaceCredit(block: Int): Int {
        val pendingTicks = ((now() - start) / 10_000_000L - reads).coerceIn(0, (ring.capacity / hop.size).toLong())
        return ring.silencePaceCredit(queuedInputSamples(), block, pendingTicks.toInt() * hop.size)
    }
    var signal = false
        private set

    init { require(blocks >= 2) }

    fun readyNs(id: Long) = start + id * step * 1_000_000_000L / rate

    /** The independent capture producer has the same finite runway as the Android mic ring. */
    @Synchronized fun queuedInputSamples(): Int {
        val available = ((now() - start).coerceAtLeast(0L) * rate / 1_000_000_000L).coerceAtMost(frames.toLong() + flushFrames).toInt()
        val lost = (available - pulled - rate * 3).coerceAtLeast(0)
        pulled += lost
        inputLostSamples += lost
        return available - pulled
    }

    @Synchronized fun pull(max: Int): ShortArray {
        val count = minOf(queuedInputSamples(), max)
        if (count == 0) return EMPTY
        val pcm = ShortArray(count) { i ->
            val j = pulled + i
            if (j < frames) speech[j % speech.size] else 0
        }
        pulled += count
        return pcm
    }

    @Synchronized fun push(pcm: ShortArray) {
        check(pcm.size == step) { "重放中输出块长改变" }
        val t = now()
        // In the interval between writes, production's 10 ms consumer sees precisely this FIFO.
        val due = (t - start) / 10_000_000L
        if (writeTicks.size < blocks) writeTicks.add(due)
        while (reads < due) {
            consume()
            reads++
            val captured = reads * hop.size
            if (captured <= frames) {
                // Pair the two sample counters at the same virtual mixer tick while speech is being captured.
                pendingMs += (captured - playout.readSamples).coerceAtLeast(0) * 1000L / rate
            }
        }
        if (playout.primed) depthsMs += minOf(ring.size(), ring.capacity - pcm.size) * 1000L / rate
        ring.write(pcm, 0, pcm.size)
        if (writes == 0) firstWrite = t
        lastWrite = t
        writes++
        if (!signal) signal = pcm.any { it > 1 || it < -1 }
    }

    private fun consume(draining: Boolean = false): Int {
        val n = playout.read(ring, hop, prime, step, 0, startupHoldMs, start + (reads + 1) * 10_000_000L)
        if (!draining || n > 0) listen?.let { sink ->
            hop.fill(0, n, hop.size)
            sink(hop)
        }
        return n
    }

    /** End of a finite listening test. Keep any unplayable residual distinct from delivered audio. */
    @Synchronized fun finishListening(): Int {
        if (listen != null) {
            while (ring.size() >= hop.size && (playout.primed || ring.size() >= maxOf(prime, playout.targetSamples))) {
                if (consume(draining = true) == 0) break
            }
        }
        return ring.size()
    }

    @Synchronized fun elapsedMs(): Long = (maxOf(lastWrite, readyNs(blocks.toLong())) - readyNs(1)) / 1_000_000L
    @Synchronized fun outputSpanMs(): Long = if (writes < 2) 0 else (lastWrite - firstWrite) / 1_000_000L
    @Synchronized fun queueP95Ms(): Long = percentile(depthsMs, .95)
    @Synchronized fun pendingAtMixerP95Ms(): Long? =
        if (pendingMs.isEmpty() || inputLostSamples != 0L || clippedFrames != 0L) null else percentile(pendingMs, .95)
    @Synchronized fun compareStartup() = if (repetitions == 2 && speech.size % step == 0 && writes == blocks &&
        step % hop.size == 0 && inputLostSamples == 0L && clippedFrames == 0L)
        RvcStartupReplay.compare(writeTicks, step / hop.size) else null

    companion object {
        private val EMPTY = ShortArray(0)

        // Nearest rank keeps the worst sample visible in short finalist replays.
        fun percentile(values: List<Long>, p: Double): Long =
            if (values.isEmpty()) 0 else values.sorted()[(ceil(p * values.size).toInt() - 1).coerceIn(values.indices)]

        fun validWave(y: FloatArray, expectedSamples: Int? = null): Boolean =
            y.size in 6 * 480..100 * 480 && y.size % 480 == 0 &&
                (expectedSamples == null || y.size == expectedSamples) && y.all { it.isFinite() }
    }
}

/** A single invalidation per activation. Transient overload is common after a cold start. */
internal class RvcProfileHealth {
    private var consecutive = 0
    private var failed = false

    @Synchronized fun reset() { consecutive = 0; failed = false }

    @Synchronized fun overBudget(over: Boolean, required: Int = 5): Boolean {
        consecutive = if (over) consecutive + 1 else 0
        return consecutive >= required
    }

    @Synchronized fun firstFailure(): Boolean {
        if (failed) return false
        failed = true
        return true
    }
}
