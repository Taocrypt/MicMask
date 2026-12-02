package com.taocrypt.micmask

private fun checkStartupComparison() {
    val steady = (0L until 40L).map { 30L * it }
    val normal = checkNotNull(RvcStartupReplay.compare(steady, 30))
    check(normal.passed && normal.validationBlocks == 20 && normal.holdMs == 20)
    // The first consumer observation is one tick after the first write; the full hold starts there.
    check(normal.legacy.startMs == 310 && normal.trial.startMs == 30 && normal.trial.lowWaterTicks == 2)
    val late = steady.mapIndexed { i, t -> if (i == 25) t + 12 else t }
    val unsafe = checkNotNull(RvcStartupReplay.compare(late, 30))
    check(!unsafe.passed && unsafe.legacy.underruns == 0L && unsafe.trial.underruns == 1L)
    val boundary = steady.mapIndexed { i, t -> if (i >= 20) t + 16 else t }
    val cross = checkNotNull(RvcStartupReplay.compare(boundary, 30))
    check(!cross.passed && cross.trial.underruns == 0L) // Both halves alone look clean.
    check(RvcStartupReplay.compare(steady.take(6), 30) == null)
    check(RvcStartupReplay.compare(steady.reversed(), 30) == null)
    check(RvcStartupReplay.compare(List(24) { 0L }, 30) == null)
    println("Preroll comparison: paced writes, held-out glitch, boundary glitch and invalid traces passed")
}

private fun checkMeasuredReplayPlayout(blockMs: Int) {
    val step = blockMs * 48
    val speech = ShortArray(step * 8) { (1 + it % 25_000).toShort() }
    val writes = (1L..16L).map { it * blockMs / 10 }
    val comparison = checkNotNull(RvcStartupReplay.compare(writes, blockMs / 10))
    check(comparison.passed)
    for ((hold, expectedStart) in listOf(0 to comparison.legacy.startMs, comparison.holdMs to comparison.trial.startMs)) {
        var now = 0L
        var reads = 0
        var first = -1
        var samples = 0
        val clock = RvcReplayClock(speech, step, repetitions = 2, startupHoldMs = hold, listen = { frame ->
            reads++
            if (frame.first() == 0.toShort()) check(first < 0 && frame.all { it == 0.toShort() }) else {
                if (first < 0) first = reads
                for (s in frame) check(s == speech[samples++ % speech.size])
            }
        }) { now }
        for (i in 1..clock.blocks) {
            now = clock.readyNs(i.toLong())
            clock.push(clock.pull(step))
        }
        check(clock.finishListening() == 0 && samples == speech.size * 2 && clock.underruns == 0)
        check(first * 10 - blockMs == expectedStart && clock.clippedFrames == 0L)
        check(clock.compareStartup() == comparison)
    }
    for ((source, repetitions) in listOf(speech + speech to 1, speech.copyOf(speech.size + 1) to 2)) {
        var now = 0L
        val misaligned = RvcReplayClock(source, step, repetitions = repetitions) { now }
        for (i in 1..misaligned.blocks) {
            now = misaligned.readyNs(i.toLong())
            misaligned.push(misaligned.pull(step))
        }
        check(misaligned.compareStartup() == null)
    }
}

private fun checkListening() {
    val hop = 480
    val input = ShortArray(24 * hop) { (it / hop + 1).toShort() }
    var now = 0L
    val heard = mutableListOf<ShortArray>()
    val clock = RvcReplayClock(input, hop, repetitions = 1, listen = { heard.add(it.copyOf()) }) { now }
    check(clock.blocks == 24)
    for (i in 1..clock.blocks) {
        now = clock.readyNs(i.toLong())
        clock.push(clock.pull(hop))
    }
    check(clock.pull(hop).isEmpty())
    check(heard.size == 24 && clock.startupPadSamples == 9L * hop)
    check(clock.finishListening() == 0 && clock.readSamples == input.size.toLong())
    check(heard.size == 33 && heard.take(9).all { frame -> frame.all { it == 0.toShort() } })
    for (i in 0 until 24) check(heard[i + 9].contentEquals(input.copyOfRange(i * hop, (i + 1) * hop)))
    check(clock.finishListening() == 0 && heard.size == 33 && clock.underruns == 0)

    now = 0L
    val gaps = mutableListOf<ShortArray>()
    val late = RvcReplayClock(input, hop, repetitions = 1, listen = { gaps.add(it.copyOf()) }) { now }
    for (i in 1..10) {
        now = late.readyNs(i.toLong())
        late.push(ShortArray(hop) { i.toShort() })
    }
    now = late.readyNs(25)
    late.push(ShortArray(hop) { 11 })
    check(late.underruns == 1 && gaps.size == 25)
    check(late.pendingAtMixerP95Ms() == 130L) // Refill silence consumed time while ten source hops reached the mixer.
    check(gaps.subList(9, 19).map { it.first().toInt() } == (1..10).toList())
    check(gaps.takeLast(6).all { frame -> frame.all { it == 0.toShort() } })
    check(late.finishListening() == hop && gaps.size == 25 && late.readSamples == 10L * hop)
    // The first new PCM after an underrun can raise the effective threshold during a read.
    repeat(8) { late.push(ShortArray(hop) { 12 }) }
    check(late.finishListening() == 9 * hop && gaps.size == 25)

    val beforeFirstTick = RvcReplayClock(input, hop, repetitions = 1,
        listen = { error("Unprimed finite tail must not manufacture a silent tick") }) { 0L }
    beforeFirstTick.push(ShortArray(hop) { 1 })
    check(beforeFirstTick.finishListening() == hop)
}

class RvcReplayTest {
    @org.junit.Test fun verifiesRvcReplay() {
        checkStartupComparison()
        for (blockMs in listOf(250, 300, 500)) checkMeasuredReplayPlayout(blockMs)
        checkListening()
        val frame = 480
        val voice = ShortArray(20 * frame) { ((it % 101) - 50).toShort() }
        var time = 0L
        val replay = RvcReplayClock(voice, frame) { time }
        check(replay.blocks == 40 && replay.pull(frame).isEmpty())
        val arrivals = mutableListOf<Short>()
        for (block in 1..replay.blocks) {
            time = replay.readyNs(block.toLong()) - 1
            val early = replay.pull(frame)
            check(early.size == frame - 1)
            arrivals.addAll(early.toList())
            time++
            arrivals.addAll(replay.pull(frame).toList())
            replay.push(voice.copyOfRange(0, frame))
        }
        check(arrivals.toShortArray().contentEquals(voice + voice))
        check(replay.pull(frame).isEmpty() && replay.writes == 40 && replay.signal)
        check(replay.elapsedMs() == 390L && replay.outputSpanMs() == 390L && replay.underruns == 0 && replay.clippedFrames == 0L)
        check(replay.queueP95Ms() == 80L)
        check(replay.pendingAtMixerP95Ms() == 90L)

        // A 500 ms producer writing on schedule takes two writes to fill the ordinary 580 ms preroll.
        for (workMs in listOf(490L, 500L, 510L)) {
            val step = 24_000
            time = 0
            val pcm = ShortArray(step) { 1 }
            val paced = RvcReplayClock(pcm, step, repetitions = 24) { time }
            check(paced.pendingAtMixerP95Ms() == null)
            for (i in 1..paced.blocks) {
                time = paced.readyNs(i.toLong()) + workMs * 1_000_000
                check(paced.pull(step).size == step)
                paced.push(pcm)
            }
            check(paced.pendingAtMixerP95Ms() == 1000 + workMs && paced.underruns == 0)
        }

        time = 0
        val delayed = RvcReplayClock(voice, frame, frame) { time }
        time = delayed.readyNs(41)
        check(delayed.blocks == 40)
        check(delayed.pull(41 * frame).contentEquals(voice + voice + ShortArray(frame)))
        check(delayed.pull(frame).isEmpty())

        time = 0L
        val truncated = RvcReplayClock(ShortArray(48_000), frame, repetitions = 5) { time }
        time = truncated.readyNs(400)
        check(truncated.queuedInputSamples() == 3 * 48_000 && truncated.inputLostSamples == 48_000L)
        truncated.push(ShortArray(frame))
        check(truncated.pendingAtMixerP95Ms() == null)

        time = 0
        val burst = RvcReplayClock(voice, frame) { time }
        repeat(305) { burst.push(ShortArray(frame)) }
        check(!burst.signal && burst.clippedFrames == 5L * frame && burst.underruns == 0)
        time += 4_000_000_000L; burst.push(ShortArray(frame))
        check(burst.underruns == 1 && burst.pendingAtMixerP95Ms() == null)
        time += 1_000_000_000L; burst.push(ShortArray(frame))
        check(burst.underruns == 1) // Starvation is one interruption until primed again.
        check(runCatching { burst.push(ShortArray(1)) }.isFailure)
        check(runCatching { RvcReplayClock(voice, 0) }.isFailure)
        check(runCatching { RvcReplayClock(ShortArray(0), frame) }.isFailure)

        check(RvcReplayClock.percentile((1L..20).toList(), .95) == 19L)
        check(RvcReplayClock.percentile(listOf(1L, 99L), .95) == 99L)
        val wave = FloatArray(35 * frame) { .1f }
        check(RvcReplayClock.validWave(wave, wave.size))
        check(!RvcReplayClock.validWave(wave, 55 * frame))
        check(!RvcReplayClock.validWave(FloatArray(5 * frame)))
        check(!RvcReplayClock.validWave(FloatArray(35 * frame - 1)))
        wave[wave.lastIndex] = Float.NaN
        check(!RvcReplayClock.validWave(wave))
        wave[wave.lastIndex] = Float.NEGATIVE_INFINITY
        check(!RvcReplayClock.validWave(wave))

        val health = RvcProfileHealth()
        repeat(4) { check(!health.overBudget(true)) }
        check(!health.overBudget(false))
        repeat(4) { check(!health.overBudget(true)) }
        check(health.overBudget(true) && health.firstFailure())
        check(!health.firstFailure())
        health.reset()
        check(!health.overBudget(false) && health.firstFailure())
        println("RVC replay clock, bounded playout, waveform validation and fallback transitions passed")
    }
}
