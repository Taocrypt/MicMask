package com.taocrypt.micmask

import kotlin.math.log10
import kotlin.math.roundToInt

/** Runs on the feature worker. The gate examines fresh, pre-denoise PCM at the user's dBFS threshold. */
internal class RvcSpeechGate(private val fiveMs: Int, private val tailBlocks: Int) {
    init { require(fiveMs > 0 && tailBlocks >= 0) }
    enum class Decision { ACTIVE, SHORT, TAIL, QUIET }
    var peakDb = -120f
        private set
    private var remaining = 0

    fun reset() { remaining = 0 }

    fun inspect(pcm: FloatArray, samples: Int, thresholdDb: Float): Decision {
        require(samples in 1..pcm.size)
        val start = pcm.size - samples
        var pos = start
        // The model's history also contains the 5 ms before this block. A short sound can straddle the boundary.
        var previousSize = minOf(fiveMs, start)
        var previous = 0.0
        for (i in start - previousSize until start) previous += pcm[i] * pcm[i]
        var group = 0.0
        var groupSize = 0
        var peak20 = 0.0
        var peak10 = 0.0
        while (pos < pcm.size) {
            val n = minOf(fiveMs, pcm.size - pos)
            var energy = 0.0
            for (i in pos until pos + n) energy += pcm[i] * pcm[i]
            // Slide 10 ms by 5 ms so an onset split across a 20 ms boundary still registers.
            if (previousSize > 0) peak10 = maxOf(peak10, (previous + energy) / (previousSize + n))
            previous = energy
            previousSize = n
            group += energy
            groupSize += n
            pos += n
            if (groupSize == 4 * fiveMs || pos == pcm.size) {
                peak20 = maxOf(peak20, group / groupSize)
                group = 0.0
                groupSize = 0
            }
        }
        peakDb = (10 * log10(maxOf(peak10, peak20) + 1e-12)).toFloat()
        if (peakDb >= thresholdDb) {
            remaining = tailBlocks
            val standardDb = (10 * log10(peak20 + 1e-12)).toFloat()
            return if (standardDb >= thresholdDb) Decision.ACTIVE else Decision.SHORT
        }
        if (remaining == 0) return Decision.QUIET
        remaining--
        return Decision.TAIL
    }
}

/** The decoder's output covers the preceding overlap and this block. Even one PCM step can be a quiet consonant. */
internal fun hasZeroTail(input: FloatArray, samples: Int, overlap: Int): Boolean {
    val start = input.size - samples - overlap
    require(samples > 0 && overlap >= 0 && start >= 0)
    for (i in start until input.size) if (input[i] != 0f) return false
    return true
}

/** Compare aligned PCM before synthesis and after the crossfade. The last overlap is emitted in the next block. */
internal fun tailPcmLevels(input: FloatArray, emitted: ShortArray, overlap: Int): String {
    require(overlap in 0 until emitted.size && input.size >= emitted.size + overlap)
    val sourceStart = input.size - emitted.size - overlap
    var overlapPeak = 0
    for (i in 0 until overlap) overlapPeak = maxOf(overlapPeak, kotlin.math.abs(emitted[i].toInt()))
    var outputPeak = 0
    var outputEnergy = 0L
    var inputEnergy = 0.0
    for (i in overlap until emitted.size) {
        val sample = emitted[i].toInt()
        outputPeak = maxOf(outputPeak, kotlin.math.abs(sample))
        outputEnergy += sample.toLong() * sample
        val raw = input[sourceStart + i].toDouble()
        inputEnergy += raw * raw
    }
    val count = emitted.size - overlap
    fun db(power: Double) = (10 * log10(maxOf(1e-12, power))).roundToInt()
    fun peakDb(v: Int) = db(v.toDouble() * v / (32768.0 * 32768.0))
    return "tailFreshSamples=$count tailInRmsDbfs=${db(inputEnergy / count)} " +
        "tailOutRmsDbfs=${db(outputEnergy / (count * 32768.0 * 32768.0))} " +
        "tailOutPeakDbfs=${peakDb(outputPeak)} tailOverlapPeakDbfs=${peakDb(overlapPeak)}"
}
