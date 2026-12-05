package com.taocrypt.micmask.inject

class PreviewTailTest {
    @org.junit.Test fun firstReadySessionOwnsTheCaptureClock() {
        val mic = ShortRing(48_000 * 3)
        val silence = ShortArray(480)
        val speech = ShortArray(480) { (it + 1).toShort() }
        var origin: PreviewOrigin? = null
        fun capture(session: Int, pcm: ShortArray) {
            if (!rvcInputPreparing(mediaTek = true, localRvc = true, session, origin)) mic.write(pcm, 0, pcm.size)
        }

        repeat(400) { capture(1, silence) }
        val first = mic.beginRvcInput(mediaTek = true, session = 1, generation = 1, previous = origin, outputWritten = 0)
        check(mic.size() == 0 && mic.overwrittenSamples == 0L)
        origin = first
        capture(1, speech)
        check(first.target(mic.stats(), 0) == speech.size.toLong())
        val out = ShortArray(speech.size)
        check(mic.read(out, 0, out.size) == out.size && out.contentEquals(speech))

        // A rebuild within the current session stays open. An old worker cannot open a new session.
        capture(1, speech)
        check(mic.size() == speech.size)
        val reloaded = mic.beginRvcInput(mediaTek = true, session = 1, generation = 2, previous = origin, outputWritten = 480)
        check(reloaded.target(mic.stats(), 0) == first.target(mic.stats(), 0))
        capture(2, speech)
        check(mic.size() == speech.size)
        check(!rvcInputPreparing(mediaTek = false, localRvc = true, 2, origin))
        check(!rvcInputPreparing(mediaTek = true, localRvc = false, 2, origin))
    }

    @org.junit.Test fun firstReadDropsAudioCollectedThroughWorkerSetupAndKeepsThePreviewClock() {
        val mic = ShortRing(144_000)
        val block = 14_400
        val pcm = ShortArray(144_000) { 1 }
        mic.write(pcm, 0, pcm.size - block)
        // Another block arrives after model load but before the pump's first read.
        mic.write(pcm, 0, block)
        var origin: PreviewOrigin? = null
        val initial = mic.pullForSession(block) {
            origin = mic.beginRvcInput(mediaTek = false, session = 1, generation = 1, previous = origin, outputWritten = 0)
            true
        }
        val clock = checkNotNull(origin)
        val playout = ShortRing(block * 2)
        check(initial.isEmpty())
        check(clock.pendingAtMixer(mic.stats(), playout.stats()) == 0L)
        val fresh = ShortArray(block) { 9 }
        mic.write(fresh, 0, fresh.size)
        val firstInput = mic.pullForSession(block) { true }
        check(firstInput.contentEquals(fresh))
        playout.write(firstInput, 0, firstInput.size)
        check(clock.pendingAtMixer(mic.stats(), playout.stats()) == block.toLong())
        playout.read(firstInput, 0, firstInput.size)
        check(clock.pendingAtMixer(mic.stats(), playout.stats()) == 0L)
    }

    @org.junit.Test fun sameSessionReloadDropsOnlyPreBoundarySamplesAndRebasesPreview() {
        val mic = ShortRing(144_000)
        val playout = ShortRing(28_800)
        val previous = mic.beginRvcInput(mediaTek = false, session = 1, generation = 1, previous = null, outputWritten = 0)
        val old = ShortArray(14_400) { 1 }
        mic.write(old, 0, old.size)
        check(mic.pullForSession(old.size) { true }.contentEquals(old))
        mic.write(old, 0, old.size)
        check(mic.pullForSession(old.size) { true }.contentEquals(old))
        playout.write(old, 0, old.size)

        repeat(11) { mic.write(old, 0, old.size) }
        var origin = previous
        val initial = mic.pullForSession(old.size) {
            origin = mic.beginRvcInput(mediaTek = false, session = 1, generation = 2, previous = previous, outputWritten = playout.writtenSamples)
            true
        }
        org.junit.Assert.assertArrayEquals("Reload passed stale audio to the new engine", ShortArray(0), initial)
        check(mic.stats() == ShortRing.Stats(0, 187_200, 14_400, 144_000))
        check(origin.session == previous.session && origin.generation == 2)
        check(origin.pendingAtMixer(mic.stats(), playout.stats()) == old.size.toLong())

        val fresh = ShortArray(480) { 9 }
        mic.write(fresh, 0, fresh.size)
        check(mic.pullForSession(old.size) { true }.contentEquals(fresh))
        check(origin.target(mic.stats(), 0) == playout.writtenSamples + fresh.size)
    }

    @org.junit.Test fun verifiesPreviewTail() {
        val origin = PreviewOrigin(1, 7, ShortRing.Stats(15, 200, 12, 5), 349)
        val end = origin.target(ShortRing.Stats(40, 300, 15, 6), 5)
        check(end == 465L) // Includes the queued input at start and the crossfade that belongs to the released phrase.
        val output = ShortRing.Stats(20, 410, 2, 2)
        check(origin.pendingAtMixer(ShortRing.Stats(40, 300, 15, 6), output) == 70L)
        val swapped = origin.afterHotSwap(8)
        check(origin.generation == 7 && swapped.generation == 8 && swapped.session == origin.session)
        check(swapped.target(ShortRing.Stats(40, 300, 15, 6), 5) == end)
        check(swapped.pendingAtMixer(ShortRing.Stats(40, 300, 15, 6), output) == 70L)
        check(origin.pendingAtMixer(ShortRing.Stats(40, 300, 15, 6), output.copy(queued = 0)) == 50L)
        fun capture() = PreviewCapture(200, 400, 15, 2)
        fun PreviewCapture.tick(position: Long, gen: Int = 7, micLost: Long = 15, outputLost: Long = 2, sample: Short = 1) =
            append(shortArrayOf(sample), 1, gen, position, micLost, outputLost)
        val phrase = capture()
        repeat(100) { check(!phrase.tick(300)) }
        phrase.release(origin, end, 50)
        phrase.release(origin, end - 150, 1)
        // At 10 ms per tick, 1.8 s of startup/refill silence passes before the last output frame arrives.
        repeat(180) { check(!phrase.tick(300, sample = 0)) }
        check(!phrase.tick(end - 1))
        check(phrase.tick(end, sample = 99))
        check(phrase.end == "outputPosition" && phrase.pcm[phrase.length - 1] == 99.toShort() && phrase.length == 282)
        check(!phrase.tick(end) && phrase.finished.count == 0L)

        val discontinuous = capture()
        discontinuous.release(origin, end, 1)
        check(discontinuous.tick(end, micLost = 16) && discontinuous.end == "outputPositionWithLoss")
        val queueLost = capture()
        queueLost.release(origin, end, 1)
        check(queueLost.tick(end, outputLost = 3) && queueLost.end == "outputPositionWithLoss")
        val changed = capture()
        changed.release(origin, end, 1)
        check(changed.tick(100, gen = 8) && changed.end == "generationChanged")
        val stalled = capture()
        stalled.release(origin, end, 1)
        repeat(399) { check(!stalled.tick(1)) }
        check(stalled.tick(1) && stalled.end == "sampleLimit")
        val fallback = capture()
        fallback.release(null, 0, 3)
        repeat(2) { check(!fallback.tick(0)) }
        check(fallback.tick(0) && fallback.end == "estimated")
        val clipped = PreviewCapture(1, 2, 0, 0)
        clipped.release(null, 0, 3)
        check(!clipped.tick(0) && clipped.tick(0) && clipped.end == "sampleLimit")
        for (cause in listOf("cancelled", "clockTimeout")) {
            val abandoned = capture()
            check(abandoned.finish(cause) && !abandoned.finish("outputPosition") && abandoned.finished.count == 0L)
            check(!abandoned.tick(1000) && abandoned.end == cause)
        }
        println("Preview tail: delayed final speech sample, reloaded engine, lost input/output, bounded refill, legacy estimate and cancellation passed")
    }
}
