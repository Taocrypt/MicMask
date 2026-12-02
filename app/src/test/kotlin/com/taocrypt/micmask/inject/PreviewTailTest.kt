package com.taocrypt.micmask.inject

class PreviewTailTest {
    @org.junit.Test fun verifiesPreviewTail() {
        val origin = PreviewOrigin(1, 7, ShortRing.Stats(15, 200, 12, 5), 349)
        val end = origin.target(ShortRing.Stats(40, 300, 15, 6), 5)
        check(end == 465L) // Includes the queued input at start and the crossfade that belongs to the released phrase.
        val output = ShortRing.Stats(20, 410, 2, 2)
        check(origin.pendingAtMixer(ShortRing.Stats(40, 300, 15, 6), output) == 70L)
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
