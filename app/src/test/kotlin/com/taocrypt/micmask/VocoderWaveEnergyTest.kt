package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VocoderWaveEnergyTest {
    @Test fun rejectsMalformedOrSilentWaves() {
        val reference = floatArrayOf(1f, .5f)
        for (candidate in listOf(floatArrayOf(1f), floatArrayOf(1f, .5f, 0f),
            floatArrayOf(1f, Float.NaN), floatArrayOf(1f, Float.POSITIVE_INFINITY))) {
            assertThrows(IllegalArgumentException::class.java) { VocoderWaveEnergy().add(reference, candidate, 2) }
        }
        assertThrows(IllegalArgumentException::class.java) { VocoderWaveEnergy().add(FloatArray(2), reference, 2) }
    }

    @Test fun usesTheEnergyOfAllSamples() {
        val energy = VocoderWaveEnergy()
        val reference = floatArrayOf(1f, 1f)
        assertEquals(10 * kotlin.math.log10(4.0), energy.add(reference, floatArrayOf(.5f, .5f), 2), 1e-8)
        energy.add(reference, floatArrayOf(0f, 0f), 2)
        assertEquals(10 * kotlin.math.log10(4.0 / 2.5), energy.snr(), 1e-8)
    }
}
