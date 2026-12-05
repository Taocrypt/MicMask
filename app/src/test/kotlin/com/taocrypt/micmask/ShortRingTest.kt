package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ShortRing
import com.taocrypt.micmask.inject.RvcPlayout
import com.taocrypt.micmask.inject.RvcQueueValley
import java.util.ArrayDeque
import kotlin.random.Random

private fun checkPlayout() {
    val ring = ShortRing(32)
    val playout = RvcPlayout()
    val frame = ShortArray(4)
    fun push(count: Int) = ring.write(ShortArray(count) { 1 }, 0, count)
    fun read(base: Int = 12, block: Int = 8, generation: Int = 1) =
        playout.read(ring, frame, base, block, generation)
    check(read() == 0)
    push(8)
    check(read() == 0 && playout.startupPadSamples == 8L && playout.underruns == 0L)
    push(6)
    repeat(3) { check(read() == frame.size) }
    check(read() == 2 && playout.underruns == 1L && !playout.primed)
    repeat(2) { check(read() == 0) }
    push(4)
    check(read() == 0 && playout.targetSamples == 20 && playout.rebufferPadSamples == 14L)
    // Further intentional refilling is not added to the starvation estimate.
    repeat(5) { check(read() == 0 && playout.targetSamples == 20 && playout.underruns == 1L) }
    push(16)
    repeat(64) {
        if (ring.size() < frame.size) push(frame.size)
        check(read() == frame.size)
    }
    check(playout.targetSamples == 16)
    repeat(64) { push(frame.size); check(read() == frame.size) }
    check(playout.targetSamples == 12 && playout.underruns == 1L)
    check(read() == 0)
    push(12)
    check(read(generation = 2) == frame.size && playout.targetSamples == 12)
    // Changing tier while playing preserves the buffered audio even if the new floor is higher.
    check(read(base = 30, block = 30, generation = 2) == frame.size)
    check(read(base = 30, block = 30, generation = 2) == frame.size)
    check(read(base = 30, block = 30, generation = 2) == 0)
    push(31)
    check(read(base = 30, block = 30, generation = 2) == 0 && playout.targetSamples == ring.capacity)
    push(1)
    check(read(base = 30, block = 30, generation = 2) == frame.size)
    while (ring.size() > 0) check(read(base = 12, block = 0) == frame.size)
    check(read(base = 12, block = 0) == 0)
    repeat(8) { check(read(base = 12, block = 0) == 0) }
    push(12)
    check(read(base = 12, block = 0) == frame.size && playout.targetSamples == 12)
    val totals = ring.stats()
    check(totals.written == playout.readSamples + totals.queued + totals.trimmed + totals.overwritten)
    check(RvcPlayout().underruns == 0L)
    ring.clear()
    push(20)
    val observed = ring.size()
    push(8)
    check(ring.trimTo(14, observed - 14) == 6 && ring.size() == 22)
    check(ring.stats() == ShortRing.Stats(22, 28L, 0L, 6L))
    check(runCatching { ring.read(ShortArray(1), 0, 2) }.isFailure)
    check(runCatching { ring.trimTo(2, -1) }.isFailure)
    println("Preroll, underrun and padding counts, stable decay, voice/tier change, capacity, fixed policy and trim race passed")
}

private fun checkBufferedSpeech() {
    val ring = ShortRing(8)
    val frame = ShortArray(8)
    ring.write(frame, 0, 6)
    ring.read(frame, 0, 6)
    val phrase = shortArrayOf(0, 0, 0, 1, -1, 0, 0)
    ring.write(phrase, 0, phrase.size)
    check(ring.trimSilentPrefix(6, 8) == 1)
    check(ring.trimSilentPrefix(2, 1) == 1)
    check(ring.trimSilentPrefix(0, 8) == 1)
    check(ring.trimSilentPrefix(0, 8) == 0)
    check(ring.read(frame, 0, 8) == 4 && frame.take(4) == phrase.drop(3))
    check(ring.trimmedSamples == 3L)
}

private fun checkRepeatedUnderrun() {
    val ring = ShortRing(32)
    val player = RvcPlayout()
    val hop = ShortArray(2)
    fun push(n: Int) = ring.write(ShortArray(n) { 7 }, 0, n)
    fun read() = player.read(ring, hop, 10, 8, 1)
    repeat(2) {
        push(16)
        repeat(8) { check(read() == 2 && hop.all { it == 7.toShort() }) }
        check(read() == 0)
    }
    check(player.underruns == 2L && player.targetSamples == 18)
    push(16)
    check(read() == 0 && ring.size() == 16)
    push(8)
    repeat(12) { check(read() == 2) }
    check(player.targetSamples == 18 && player.readSamples == 56L)
}

private fun checkMeasuredStartup() {
    val ring = ShortRing(300)
    val player = RvcPlayout()
    val frame = ShortArray(1)
    fun push(samples: Int) = ring.write(ShortArray(samples) { 7 }, 0, samples)
    fun read(ms: Long) = player.read(ring, frame, 38, 30, 1, 20, ms * 1_000_000)
    push(29)
    repeat(9) { check(read(it * 10L) == 0) }
    push(1)
    repeat(12) { check(read(90) == 0) } // Rapid catch-up reads cannot use wall time twice.
    check(read(100) == 0 && read(110) == 1 && player.usedMeasuredStartup)
    repeat(29) { check(read(120 + it * 10L) == 1 && frame[0] == 7.toShort()) }
    check(read(410) == 0 && player.underruns == 1L)
    push(30)
    repeat(30) { check(read(420 + it * 10L) == 0) } // The next full block alone cannot restart after an underrun.
    push(30)
    check(read(720) == 1 && player.targetSamples >= 38 && ring.size() == 59)
    check(ring.trimmedSamples == 0L && ring.overwrittenSamples == 0L)

    for (change in listOf("voice", "tier", "policy")) {
        val q = ShortRing(300)
        val p = RvcPlayout()
        q.write(ShortArray(30) { 9 }, 0, 30)
        check(p.read(q, frame, 38, 30, 1, 20, 0L) == 0)
        val base = if (change == "tier") 33 else 38
        val block = if (change == "tier") 25 else 30
        val generation = if (change == "voice") 2 else 1
        val hold = if (change == "policy") 30 else 20
        repeat(15) { check(p.read(q, frame, base, block, generation, hold, (it + 1L) * 10_000_000) == 0) }
        q.write(ShortArray(30), 0, 30)
        check(p.read(q, frame, base, block, generation, hold, 200_000_000L) == 1)
        check(frame[0] == 9.toShort() && !p.usedMeasuredStartup)
    }
    // One late read cannot stand in for a paced hold.
    val slow = RvcPlayout()
    check(slow.read(ring, frame, 68, 60, 0, 20, 0L) == 0)
    push(1)
    check(slow.read(ring, frame, 68, 60, 0, 20, 100_000_000L) == 0)
    check(slow.read(ring, frame, 68, 60, 0, 20, 500_000_000L) == 0)
    repeat(5) { check(slow.read(ring, frame, 68, 60, 0, 20, 500_000_000L) == 0) }
    check(slow.read(ring, frame, 68, 60, 0, 20, 1_100_000_000L) == 0)
    repeat(10) { check(slow.read(ring, frame, 68, 60, 0, 20, 1_110_000_000L + it * 10_000_000L) == 0) }
    push(8)
    check(slow.read(ring, frame, 68, 60, 0, 20, 1_220_000_000L) == 1 && !slow.usedMeasuredStartup)
    println("Measured first-block start: full PCM, clock bursts, underrun refill and changed voice/tier/policy passed")
}

// Run with the production ShortRing.kt and RvcPlayout.kt on Kotlin/JVM. Timing covers PCM copying only.
class ShortRingTest {
    @org.junit.Test fun rebufferRecoveryOnlySpendsRealPaddingOnLongDigitalPauses() {
        val ring = ShortRing(128)
        val player = RvcPlayout()
        val frame = ShortArray(2)
        fun read(generation: Int = 1) = player.read(ring, frame, 8, 6, generation)
        fun recover(valley: Int = minOf(ring.size(), 28)) = player.recoverSilence(ring, valley, frame.size, 24)

        repeat(7) { check(read() == 0) }
        ring.write(ShortArray(60), 0, 60)
        check(read() == 2 && recover(25) == 0) // No recovery without enough observed queue depth.
        repeat(29) { check(read() == 2) }
        repeat(7) { check(read() == 0) }
        check(player.rebufferPadSamples == 14L)
        val source = ShortArray(66) { i -> if (i == 2) (-1).toShort() else if (i >= 52) (1000 + i).toShort() else 0 }
        ring.write(source, 0, source.size)
        check(read() == 2)
        check(recover() == 0 && ring.trimmedSamples == 0L) // Even a single PCM step must stay.
        check(read() == 2 && frame[0] == (-1).toShort())
        check(recover(-1) == 0 && recover(25) == 0)
        repeat(7) { check(recover() == 2) }
        check(recover(25) == 0 && player.recoveredPadSamples == 14L)
        val remaining = ShortArray(ring.size())
        check(ring.read(remaining, 0, remaining.size) == remaining.size)
        check(remaining.contentEquals(source.copyOfRange(18, source.size)))
        check(ring.trimmedSamples == 14L && ring.overwrittenSamples == 0L)

        repeat(6) { check(read() == 0) }
        ring.write(ShortArray(52) { if (it < 26) 0 else 11 }, 0, 52)
        check(read() == 2 && recover() == 0) // No removal from a short quiet prefix.
        check(read(generation = 2) == 2 && recover() == 0) // New voice cannot inherit old recovery credit.
    }

    @org.junit.Test fun sustainedOutputExcessRecoversWithoutDroppingSpeech() {
        val speech = ShortArray(36 * 480) { (it % 31 + 1).toShort() }

        fun play(recover: Boolean): Int {
            val ring = ShortRing(144_000)
            val player = RvcPlayout()
            val valley = RvcQueueValley()
            val frame = ShortArray(480)
            val silence = ShortArray(frame.size)
            val block = 30 * frame.size
            val prime = 38 * frame.size
            val played = ArrayList<Short>()
            var firstSpeech = -1
            ring.write(ShortArray(125 * frame.size), 0, 125 * frame.size)
            repeat(280) { tick ->
                if (tick in 110 until 146) ring.write(speech, (tick - 110) * frame.size, frame.size)
                else ring.write(silence, 0, silence.size)
                check(player.read(ring, frame, prime, block, 1) == frame.size)
                if (frame[0] != 0.toShort()) {
                    if (firstSpeech < 0) firstSpeech = tick
                    frame.forEach { played.add(it) }
                }
                val low = valley.observe(tick * 10_000_000L, ring.size(), player.primed)
                if (recover) valley.trimmed(player.recoverSilence(ring, low, frame.size, 12 * frame.size))
            }
            check(player.underruns == 0L && player.recoveredPadSamples == 0L)
            check(ring.overwrittenSamples == 0L && played.toShortArray().contentEquals(speech))
            if (recover) check(ring.size() == prime + block && player.recoveredExcessSamples == (57 * frame.size).toLong())
            return firstSpeech
        }

        check((play(false) - play(true)) * 10 == 570)
    }

    @org.junit.Test fun gradualRecoveryStaysAboveUpstreamFloor() {
        fun budget(ms: Int) = com.taocrypt.micmask.inject.slowRvcTrimBudget(ms * 48, 48_000)
        check(budget(180) == 0 && budget(190) == 40 * 48 && budget(380) == 80 * 48)
        val ring = ShortRing(48_000)
        val speech = shortArrayOf(1, -1, 2000)
        ring.write(ShortArray(190 * 48) + speech, 0, 190 * 48 + speech.size)
        val keptPause = 120 * 48
        check(ring.trimSilentPrefix(150 * 48, budget(190), 480, keptPause) == 40 * 48)
        val out = ShortArray(ring.size())
        check(ring.read(out, 0, out.size) == out.size && out.takeLast(3) == speech.toList())
        check(budget(150) == 0)
    }

    @org.junit.Test fun verifiesShortRing() {
        val protected = ShortRing(32)
        protected.write(ShortArray(24) { if (it == 19) 1 else 0 }, 0, 24)
        check(protected.silencePaceCredit(3, 4) == 0 && protected.silencePaceCredit(4, 4) == 4)
        check(protected.silencePaceCredit(4, 4, 20) == 0 && protected.silencePaceCredit(10, 9) == 0)
        check(protected.trimSilentPrefix(12, 8, 8, 12) == 0)
        check(protected.trimSilentPrefix(12, 7, 7, 12) == 7)
        val remaining = ShortArray(17)
        check(protected.read(remaining, 0, 17) == 17 && remaining[12] == 1.toShort())
        check(protected.stats().trimmed == 7L && protected.stats().overwritten == 0L)
        run {
            val q = ShortRing(64)
            q.write(ShortArray(20) { if (it % 2 == 0) 100 else -100 }, 0, 20)
            q.write(ShortArray(10) { 5000 }, 0, 10)
            check(q.trimQuietPrefix(0, 64, 4, 330) == 20)       // 整帧裁 20 个底噪，停在人声前
            check(q.trimQuietPrefix(0, 64, 4, 330) == 0)        // 开头是人声，不裁
            val q2 = ShortRing(64); q2.write(ShortArray(30) { 50 }, 0, 30)
            check(q2.trimQuietPrefix(18, 64, 4, 330) == 12)     // 至少留 keep，只裁整帧
            check(q2.trimQuietPrefix(0, 5, 4, 330) == 4)        // 上限 maxDrop
            check(q2.size() == 14)
        }
        checkBufferedSpeech()
        checkMeasuredStartup()
        checkRepeatedUnderrun()
        checkPlayout()
        val random = Random(9400)
        for (capacity in listOf(1, 5, 32, 97)) {
            val ring = ShortRing(capacity)
            val expected = ArrayDeque<Short>()
            var reads = 0L
            repeat(4000) {
                when (random.nextInt(5)) {
                    0 -> {
                        val keep = random.nextInt(capacity + 2)
                        ring.trimTo(keep)
                        while (expected.size > keep) expected.removeFirst()
                    }
                    1, 2 -> {
                        val count = random.nextInt(capacity * 2 + 2)
                        val dst = ShortArray(count + 3) { -7 }
                        val read = ring.read(dst, 1, count)
                        reads += read
                        check(read == minOf(count, expected.size))
                        repeat(read) { check(dst[it + 1] == expected.removeFirst()) }
                        check(dst[0] == (-7).toShort() && dst[read + 1] == (-7).toShort())
                    }
                    else -> {
                        val data = ShortArray(random.nextInt(capacity * 3) + 2) { random.nextInt().toShort() }
                        ring.write(data, 1, data.size - 2)
                        for (i in 1 until data.lastIndex) {
                            if (expected.size == capacity) expected.removeFirst()
                            expected.addLast(data[i])
                        }
                    }
                }
                check(expected.size == ring.size())
                val s = ring.stats()
                check(s.written == reads + s.queued + s.overwritten + s.trimmed)
            }
            ring.clear()
            check(ring.stats() == ShortRing.Stats(0, 0L, 0L, 0L))
        }
        val ring = ShortRing(3 * 48000)
        val block = ShortArray(14400) { it.toShort() }
        val frame = ShortArray(480)
        val samples = LongArray(2000)
        for (i in -500 until samples.size) {
            block[block.lastIndex] = i.toShort()
            val start = System.nanoTime()
            ring.write(block, 0, block.size)
            repeat(block.size / frame.size) { check(ring.read(frame, 0, frame.size) == frame.size) }
            val elapsed = System.nanoTime() - start
            check(frame.last() == i.toShort())
            if (i >= 0) samples[i] = elapsed
        }
        samples.sort()
        println("FIFO checks passed. 48 kHz mono, write 300 ms + read 30 x 10 ms, n=${samples.size}, p50=${samples[999]} ns, p95=${samples[1899]} ns")
    }
}
