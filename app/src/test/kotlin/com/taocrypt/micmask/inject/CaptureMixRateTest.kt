package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureMixRateTest {
    private val mic16 = CaptureMixRate.Format(1, 16000, 1)

    @Test fun onlyMono16kMicUsesCompatibleMix() {
        assertEquals(32000, CaptureMixRate.choose(listOf(mic16), true))
        assertEquals(48000, CaptureMixRate.choose(listOf(mic16, mic16), true))
    }

    @Test fun otherRatesChannelsAndSourcesKeep48k() {
        for (format in listOf(mic16.copy(rate = 48000), mic16.copy(rate = 24000),
            mic16.copy(channels = 2), mic16.copy(source = 7), mic16.copy(rate = 0))) {
            assertEquals(48000, CaptureMixRate.choose(listOf(format), true))
            assertEquals(48000, CaptureMixRate.choose(listOf(mic16, format), true))
        }
    }

    @Test fun idleAndCallsKeep48k() {
        assertEquals(48000, CaptureMixRate.choose(emptyList(), true))
        assertEquals(48000, CaptureMixRate.choose(listOf(mic16), false))
    }
}
