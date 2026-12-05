package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ShortRing
import micmask.core.BenchmarkSpeech
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private fun CountDownLatch.waitFor() = check(await(5, TimeUnit.SECONDS)) { "timed out" }

/** Keep the arrival/release order deterministic, independent of desktop clock speed. */
private fun stalledSpeech(legacy: Boolean) {
    val step = 14_400
    val speech = BenchmarkSpeech.read48k()
    val source = List(8) { speech.copyOfRange(it * step, (it + 1) * step) }
    val ring = ShortRing(48_000 * 3)
    val available = Semaphore(0)
    val admitted = List(8) { CountDownLatch(1) }
    val emitted = List(8) { CountDownLatch(1) }
    val sixth = CountDownLatch(1)
    val release = CountDownLatch(1)
    val output = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, ShortArray>>())
    val legacyPending = AtomicInteger()
    val order = RvcBlockOrder()
    val synth = Executors.newSingleThreadExecutor()
    val failure = AtomicReference<Throwable>()
    val pump = Thread {
        try {
            for (i in source.indices) {
                available.acquire()
                val pcm = ShortArray(step)
                check(ring.read(pcm, 0, step) == step)
                if (i == 5) sixth.countDown()
                if (legacy && legacyPending.get() == 2) {
                    output += 0 to ShortArray(step)
                    admitted[i].countDown()
                    emitted[i].countDown()
                    continue
                }
                if (legacy) legacyPending.incrementAndGet()
                else {
                    val slot = order.acquire(step)
                    check(order.pending <= 3 && (i != 5 || slot.waitNs > 0))
                }
                synth.execute {
                    try {
                        if (i == 2) release.waitFor()
                        output += (i + 1) to pcm
                    } finally {
                        if (legacy) legacyPending.decrementAndGet() else order.finish()
                        emitted[i].countDown()
                    }
                }
                admitted[i].countDown()
            }
        } catch (t: Throwable) { failure.set(t) }
    }
    fun deliver(i: Int) {
        ring.write(source[i], 0, step)
        available.release()
    }
    pump.start()
    try {
        for (i in 0..1) { deliver(i); emitted[i].waitFor() }
        // The synthesis worker pauses on block 3, then the same six input chunks reach both policies.
        for (i in 2..4) { deliver(i); admitted[i].waitFor() }
        deliver(5)
        sixth.waitFor()
        if (legacy) admitted[5].waitFor()
        else {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (pump.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
            check(pump.state == Thread.State.WAITING && order.pending == 3)
        }
        release.countDown()
        for (i in 2..5) emitted[i].waitFor()
        for (i in 6..7) { deliver(i); emitted[i].waitFor() }
        pump.join(5000)
        check(!pump.isAlive && failure.get() == null) { "${failure.get()}" }
        check(ring.overwrittenSamples == 0L && ring.size() == 0)
        val ids = output.map { it.first }
        check(ids == if (legacy) listOf(1, 2, 0, 0, 3, 4, 7, 8) else (1..8).toList())
        for ((id, pcm) in output) {
            if (id != 0) check(pcm.contentEquals(source[id - 1])) else check(pcm.all { it == 0.toShort() })
        }
        println("${if (legacy) "legacy warm two-slot rule" else "bounded input backpressure"}: output=$ids missing=${ids.count { it == 0 }} inputOverwritten=${ring.overwrittenSamples}")
    } finally {
        release.countDown(); pump.interrupt()
        synth.shutdownNow(); synth.awaitTermination(5, TimeUnit.SECONDS)
    }
}

private fun compareTiers() {
    val trial = RvcTierTrial(48_000)
    var now = 1_000_000L
    var id = 0L
    var lost = 0L
    fun complete(hop: Int, intervalMs: Int, extraLoss: Int = 0): RvcTierTrial.Decision? {
        now += intervalMs * 1_000_000L; lost += extraLoss
        return trial.observe(++id, now, hop, lost)
    }
    repeat(4) { complete(300, 400) }
    val before = checkNotNull(trial.reference(now))
    check(before.audioMsPerSecond == 750L && before.lostMsPerSecond == 0L)
    check(trial.reference(now + 2_000_000_000L) == null)
    id++  // A gated or lost block breaks the speech comparison, even inside the freshness deadline.
    complete(300, 320)
    check(trial.reference(now) == null)
    trial.begin(before)
    repeat(3) { check(complete(500, 800) == null) }
    val slower = checkNotNull(complete(500, 800))
    check(!slower.keep && slower.after?.audioMsPerSecond == 625L)
    trial.begin(before)
    repeat(3) { check(complete(500, 550) == null) }
    check(checkNotNull(complete(500, 550)).keep)
    trial.begin(before)
    repeat(6) { check(complete(500, 550, 4800) == null) }
    check(checkNotNull(complete(500, 550, 4800)).reason == "capture-loss-increased")
    trial.begin(before)
    check(complete(500, 550) == null)
    id += 4
    check(checkNotNull(complete(500, 8000)).reason == "insufficient-contiguous-speech")
    println("Manual tier comparison normalizes 300/500 ms output, detects worsened capture loss and expires sparse speech.")
}

class RealtimePolicyTest {
    @org.junit.Test fun abortLargerTierEarlyOnlyWhenBothThroughputAndCaptureWorsen() {
        val trial = RvcTierTrial(48_000)
        val before = RvcTierTrial.Rate(601, 0, 0)
        fun observe(id: Long, lost: Long) = trial.observe(id, id * 1_000_000_000L, 500, lost, rejectSlowLossEarly = true)
        trial.begin(before)
        check(observe(1, 0) == null)
        check(observe(2, 0) == null)
        check(observe(3, 14_400)?.let { !it.keep && it.reason == "slower" } == true)
        trial.begin(before)
        repeat(3) { check(observe(it + 1L, 0) == null) }
        check(observe(4, 0)?.keep == false)
    }

    @org.junit.Test fun verifiesRealtimePolicy() {
        val changes = mutableListOf<Int>()
        val applyTier: (Int) -> Unit = { changes += it }
        var edit = RvcTierEdit(0)
        for (tier in listOf(1, 3, 0)) edit = edit.choose(tier, true, applyTier)
        edit = edit.commit(applyTier)
        check(changes.isEmpty() && edit.applied == 0)
        edit = edit.choose(1, true, applyTier).choose(3, true, applyTier).commit(applyTier).commit(applyTier)
        check(changes == listOf(3) && edit.applied == 3)
        edit.choose(2, false, applyTier)
        check(changes == listOf(3, 2))
        val wave = floatArrayOf(0.25f, -0.5f)
        val calls = ArrayList<Boolean>()
        val off = RvcVocoderLayout(false)
        check((0..3).filter(::rvcCanUseNeon) == listOf(0, 2))
        off.run({ calls += it; wave }, { error(it) })
        check(calls == listOf(false))
        calls.clear()
        val enabled = RvcVocoderLayout(true)
        repeat(2) { enabled.run({ calls += it; wave.copyOf() }, {}) }
        check(enabled.fused && calls == listOf(false, true, true))
        check(enabled.run({ if (it) error("native run failed") else wave }, {}) === wave && !enabled.fused)
        for (invalid in listOf(floatArrayOf(Float.NaN), floatArrayOf(0f), floatArrayOf(0.25f, 0.5f))) {
            val trial = RvcVocoderLayout(true)
            check(trial.run({ if (it) invalid else wave }, {}) === wave && !trial.fused)
            trial.run({ check(!it); wave }, { error(it) })
        }
        val loadFailure = RvcVocoderLayout(true)
        check(loadFailure.run({ if (it) error("first run failed") else wave }, {}) === wave && !loadFailure.fused)
        val measuredLayout = RvcVocoderLayout(true)
        measuredLayout.separateTrial = true
        check(!measuredLayout.separateTrial)
        measuredLayout.run({ wave }, {})
        measuredLayout.separateTrial = true
        check(measuredLayout.run({ check(!it); wave }, {}) === wave)
        measuredLayout.separateTrial = false
        measuredLayout.run({ check(it); wave }, {})
        measuredLayout.separateTrial = true
        check(measuredLayout.run({ if (it) wave else floatArrayOf(Float.NaN) }, {}) === wave && !measuredLayout.separateTrial)
        val lateInvalid = RvcVocoderLayout(true)
        lateInvalid.run({ wave }, {})
        check(lateInvalid.run({ if (it) floatArrayOf(Float.NaN) else wave }, {}) === wave && !lateInvalid.fused)
        println("Vocoder layout: opt-in, single warm-up comparison, mismatched and failed blocks kept on the reference path.")
        stalledSpeech(true)
        stalledSpeech(false)
        compareTiers()

        val order = RvcBlockOrder()
        repeat(3) { order.acquire(500) }
        val attempting = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val waiter = Thread {
            attempting.countDown()
            try { order.acquire(500) } catch (_: InterruptedException) { interrupted.countDown() }
        }
        waiter.start()
        attempting.waitFor(); waiter.interrupt(); interrupted.waitFor(); waiter.join(5000)
        check(order.pending == 3)
        repeat(3) { order.finish() }
        check(order.pending == 0)

        var ns = 0L
        val source = ShortArray(48_000 * 4) { (it % 30000).toShort() }
        val capture = RvcReplayClock(source, 14_400) { ns }
        ns = 4_000_000_000L
        check(capture.queuedInputSamples() == 3 * 48_000 && capture.inputLostSamples == 48_000L)
        check(capture.pull(48_000).contentEquals(source.copyOfRange(48_000, 96_000)))
        check(capture.queuedInputSamples() == 2 * 48_000 && capture.inputLostSamples == 48_000L)

        val pressure = RvcPressureWindow()
        check(!pressure.repeated(0) && !pressure.repeated(11_000_000_000))
        check(!pressure.repeated(12_000_000_000) && pressure.repeated(13_000_000_000))
        check(nextRvcTier(3, true, 250) == RvcTierStep.UNCROP)
        check(!pressure.repeated(20_000_000_000) && !pressure.repeated(21_000_000_000))
        check(pressure.repeated(22_000_000_000) && nextRvcTier(3, false, 300) == RvcTierStep.LARGER_MODEL)
        check(nextRvcTier(0, false, 300) == RvcTierStep.LARGER_MODEL)
        check(nextRvcTier(0, false, 500) == RvcTierStep.NONE)
        check(nextRvcTier(1, false, 300) == RvcTierStep.NONE)
        check(nextRvcTier(2, false, 500) == RvcTierStep.NONE)

        val waveform = floatArrayOf(1f, 2f, 3f, 4f)
        check(fitRvcOutput(waveform, 4) === waveform)
        check(fitRvcOutput(waveform, 2).contentEquals(floatArrayOf(3f, 4f)))
        check(fitRvcOutput(waveform, 6).contentEquals(floatArrayOf(0f, 0f, 1f, 2f, 3f, 4f)))
        println("RVC input bounds, stop while waiting, captured duration and repeated-pressure recovery passed")
    }
}
