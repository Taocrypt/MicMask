package com.taocrypt.micmask

import kotlin.math.log10

internal fun vocoderSamples(frames: Int, perFrame: Int): Int {
    require(frames > 0 && perFrame > 0)
    return Math.multiplyExact(frames, perFrame)
}

internal fun validateVocoderWave(wave: FloatArray, expected: Int) {
    require(expected > 0 && wave.size == expected) { "Wave length ${wave.size} != $expected" }
    require(wave.all { it.isFinite() }) { "Non-finite vocoder output" }
}

/** Full-wave energy for initialization checks, before applying the backend's SNR threshold. */
internal class VocoderWaveEnergy {
    private var signal = 0.0
    private var error = 0.0

    fun add(reference: FloatArray, candidate: FloatArray, expected: Int): Double {
        validateVocoderWave(reference, expected)
        validateVocoderWave(candidate, expected)
        var referenceEnergy = 0.0
        var errorEnergy = 0.0
        for (i in reference.indices) {
            referenceEnergy += reference[i].toDouble() * reference[i]
            val delta = (reference[i] - candidate[i]).toDouble()
            errorEnergy += delta * delta
        }
        val sampleSnr = ratio(referenceEnergy, errorEnergy)
        signal += referenceEnergy
        error += errorEnergy
        return sampleSnr
    }

    fun snr(): Double = ratio(signal, error)

    private fun ratio(signal: Double, error: Double): Double {
        require(signal.isFinite() && signal > 0.0 && error.isFinite()) { "Invalid vocoder energy" }
        return 10 * log10(signal / maxOf(error, 1e-30))
    }
}
