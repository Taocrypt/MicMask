package com.taocrypt.micmask

import micmask.core.BenchmarkSpeech
import micmask.core.FcpeMel
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DimensityFcpeMelTest {
    @Test fun speechMatchesStatelessAcrossTiersAndSkippedBlocks() {
        val pcm = BenchmarkSpeech.read48k()
        val fir = LiveDecimator()
        val sliding = FcpeMel.Sliding()
        var position = 0
        for (stepMs in listOf(300, 300, 500, 250, 600, 300, 250, 500)) {
            position += stepMs * 48
            val window = FloatArray(16_320 * 3) { pcm[position + it].toFloat() / 32768f }
            val input = fir.process(window, stepMs * 48)
            assertTrue(FcpeMel.logMel(input).contentEquals(sliding.logMel(input, stepMs * 16)))
        }
    }

    @Test fun changedReusedBufferAndShortWindowsCannotReturnStaleFrames() {
        val sliding = FcpeMel.Sliding()
        val otherEngine = FcpeMel.Sliding()
        val random = Random(22)
        val input = FloatArray(16_320) { random.nextFloat() }
        sliding.logMel(input, 4_800)
        val quiet = FloatArray(input.size)
        otherEngine.logMel(quiet, 4_800)
        input.copyInto(input, 0, 4_800)
        input.fill(0f, input.size - 4_800)
        input[1360] = -1f
        assertTrue(FcpeMel.logMel(input).contentEquals(sliding.logMel(input, 4_800)))
        quiet[quiet.lastIndex] = 1f
        assertTrue(FcpeMel.logMel(quiet).contentEquals(otherEngine.logMel(quiet, 4_800)))
        for (n in listOf(2, 159, 161, 800, 1025, 16_321)) {
            val x = FloatArray(n)
            x[n - 1] = 1f
            for (advance in listOf(0, 160, 481, n+1)) {
                assertTrue(FcpeMel.logMel(x).contentEquals(sliding.logMel(x, advance)))
            }
        }
    }
}
