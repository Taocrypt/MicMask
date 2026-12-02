package com.taocrypt.micmask

import com.taocrypt.micmask.RvcSpeechGate.Decision
import micmask.core.BenchmarkSpeech
import kotlin.math.log10
import kotlin.math.sqrt

private const val MS = 48

private fun oldPeakDb(window: FloatArray, samples: Int): Double {
    var peak = 0.0
    for (start in window.size - samples until window.size step 20 * MS) {
        val end = minOf(window.size, start + 20 * MS)
        var sum = 0.0
        for (i in start until end) sum += window[i] * window[i]
        peak = maxOf(peak, sum / (end - start))
    }
    return 10 * log10(peak + 1e-12)
}

class SpeechGateTest {
    @org.junit.Test fun verifiesSpeechGate() {
        val gate = RvcSpeechGate(5 * MS, 2)
        val pcm = BenchmarkSpeech.read48k()
        // Place a real 10 ms fragment just above threshold at several block/frame boundaries.
        val weak = FloatArray(10 * MS) { pcm[48_000 + it] / 32768f }
        val rms = sqrt(weak.sumOf { (it * it).toDouble() } / weak.size)
        check(rms > 0)
        for (i in weak.indices) weak[i] = (0.0012 * weak[i] / rms).toFloat()
        val threshold = -60f
        var onsets = 0
        var legacyPasses = 0
        for (hopMs in listOf(250, 300, 500)) {
            val n = hopMs * MS
            val prefix = 50 * MS
            val silentTail = FloatArray(prefix * 2 + n)
            silentTail[prefix - 1] = 1f
            check(hasZeroTail(silentTail, n, prefix)) // Only old model history is nonzero.
            for (i in listOf(prefix, prefix * 2 - 1, prefix * 2, silentTail.lastIndex)) {
                silentTail[i] = -1f / 32768f
                check(!hasZeroTail(silentTail, n, prefix)) { "Dropped 1-PCM-step signal at $i in $hopMs ms" }
                silentTail[i] = 0f
            }
            val window = FloatArray(prefix + n)
            for (onsetMs in listOf(-5, 0, 10, 15, 20, hopMs / 2 - 5, hopMs - 20)) {
                window.fill(0f)
                weak.copyInto(window, prefix + onsetMs * MS)
                gate.reset()
                val decision = gate.inspect(window, n, threshold)
                check(decision == Decision.SHORT || decision == Decision.ACTIVE) { "Lost onset at $onsetMs ms in $hopMs ms: $decision" }
                if (oldPeakDb(window, n) < threshold) {
                    check(decision == Decision.SHORT)
                    onsets++
                }
            }
            // A single sustained burst arms exactly two tail blocks, then steady digital silence is skipped.
            window.fill(0.01f)
            check(gate.inspect(window, n, threshold) == Decision.ACTIVE)
            window.fill(0.0001f)
            repeat(2) { check(gate.inspect(window, n, threshold) == Decision.TAIL) }
            check(gate.inspect(window, n, threshold) == Decision.QUIET)
            window.fill(0f)
            repeat(3) { check(gate.inspect(window, n, threshold) == Decision.QUIET) }
            // Full human-speech fixture including quieter versions and user threshold extremes.
            for (gain in listOf(1f, 0.01f)) for (setting in listOf(-75f, threshold, -40f)) {
                gate.reset()
                for (end in n..pcm.size step n) {
                    for (i in window.indices) {
                        val j = end - window.size + i
                        window[i] = if (j < 0) 0f else pcm[j] * (gain / 32768f)
                    }
                    val decision = gate.inspect(window, n, setting)
                    if (oldPeakDb(window, n) >= setting) {
                        check(decision == Decision.ACTIVE)
                        legacyPasses++
                    }
                }
            }
        }
        check(onsets >= 18 && legacyPasses > 0)
        gate.reset()
        check(gate.inspect(FloatArray(250 * MS), 250 * MS, threshold) == Decision.QUIET)
        val source = floatArrayOf(1f, 1f, 1f, .25f, -.25f, .25f, 1f)
        val emitted = shortArrayOf(-32768, 8192, -8192, 8192)
        check(tailPcmLevels(source, emitted, 1) ==
            "tailFreshSamples=3 tailInRmsDbfs=-12 tailOutRmsDbfs=-12 tailOutPeakDbfs=-12 tailOverlapPeakDbfs=0")
        check(tailPcmLevels(FloatArray(7), ShortArray(4), 1) ==
            "tailFreshSamples=3 tailInRmsDbfs=-120 tailOutRmsDbfs=-120 tailOutPeakDbfs=-120 tailOverlapPeakDbfs=-120")
        println("Speech gate: $onsets previously missed 10 ms onsets retained; $legacyPasses legacy active blocks retained; exact-zero tails, 1-LSB consonants, aligned input/emitted levels and overlap checked")
    }
}
