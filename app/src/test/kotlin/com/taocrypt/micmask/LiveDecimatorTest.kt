package com.taocrypt.micmask

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class LiveDecimatorTest {
    @Test fun overlappingWindowsMatchIndependentFilteringWithoutNativeLibrary() {
        val logging = L.enabled
        L.enabled = false
        try {
            val input = FloatArray(49_000 + 38_400) { ((it * 37 % 59) - 29) / 32f }
            val streaming = LiveDecimator()
            for ((start, advance) in listOf(0 to 14_400, 14_400 to 14_400, 38_400 to 24_000)) {
                val window = input.copyOfRange(start, start + 48_960)
                val expected = LiveDecimator().process(window)
                assertArrayEquals(
                    expected.map(Float::toRawBits).toIntArray(),
                    streaming.process(window, advance).map(Float::toRawBits).toIntArray(),
                )
            }
        } finally {
            L.enabled = logging
        }
    }
}
