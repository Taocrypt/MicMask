package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HubertHybridTest {
    @Test fun layoutAndInvalidFeatures() {
        val front = FloatArray(HubertNpu.FRAMES * HubertNpu.WIDTH) { it.toFloat() }
        val tail = HubertHybridPolicy.timeMajor(front)
        for (t in 0 until HubertNpu.FRAMES) for (c in 0 until HubertNpu.WIDTH) {
            assertEquals(front[c * HubertNpu.FRAMES + t], tail[t * HubertNpu.WIDTH + c])
        }
        assertTrue(HubertHybridPolicy.similarity(floatArrayOf(1f, 2f), floatArrayOf(Float.NaN, 2f), 2).isNaN())
        assertTrue(HubertHybridPolicy.similarity(floatArrayOf(1f, 2f), floatArrayOf(1f), 2).isNaN())
        assertEquals(1.0, HubertHybridPolicy.similarity(floatArrayOf(0f, 0f), floatArrayOf(0f, 0f), 2), 1e-12)
        assertEquals("feat9", HubertHybridPolicy.nameFor(256))
        assertEquals("feat", HubertHybridPolicy.nameFor(768))
    }

    @Test fun admissionRequiresRealHeadroom() {
        assertTrue(HubertHybridPolicy.faster(100, 90))
        assertFalse(HubertHybridPolicy.faster(100, 91))
        assertFalse(HubertHybridPolicy.faster(0, 0))
    }
}
