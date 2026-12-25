package com.taocrypt.micmask

import org.junit.Assert.*
import org.junit.Test

class RvcPolyphasePolicyTest {
    @Test fun rawBitsGateDoesNotTreatSignedZeroOrDifferentLengthsAsEqual() {
        assertTrue(RvcPolyphaseSession.rawEqual(floatArrayOf(1f, -0.0f), floatArrayOf(1f, -0.0f)))
        assertFalse(RvcPolyphaseSession.rawEqual(floatArrayOf(0.0f), floatArrayOf(-0.0f)))
        assertFalse(RvcPolyphaseSession.rawEqual(floatArrayOf(1f), floatArrayOf(1f, 0f)))
        assertFalse(RvcPolyphaseSession.rawEqual(floatArrayOf(1f), floatArrayOf(Float.fromBits(1f.toRawBits() + 1))))
    }
    @Test fun unknownRequestsAndOlderWireStayOff() {
        listOf(null, true, 1, "true", "unknown", "original").forEach { assertFalse(RvcPolyphasePolicy.requested(it)) }
        assertTrue(RvcPolyphasePolicy.requested("optimized"))
        assertFalse(RvcPolyphasePolicy.decode(null, null, null))
        assertFalse(RvcPolyphasePolicy.decode(RvcPolyphasePolicy.MAGIC, 0, 1))
        assertFalse(RvcPolyphasePolicy.decode(RvcPolyphasePolicy.MAGIC, 1, 7))
        assertTrue(RvcPolyphasePolicy.decode(RvcPolyphasePolicy.MAGIC, 1, 1))
    }
    @Test fun startCannotInheritPreviousOnAndCapabilityMustMatchTransaction() {
        val endpoint = Any(); val replaced = Any()
        assertTrue(RvcPolyphasePolicy.startRequest(true) { it(true) })
        assertFalse(RvcPolyphasePolicy.startRequest(false) { error("missing tune must not decode") })
        assertFalse(RvcPolyphasePolicy.startRequest(true) { it(false) })
        assertTrue(RvcPolyphasePolicy.endpointRequest(true, endpoint, endpoint))
        assertFalse(RvcPolyphasePolicy.endpointRequest(true, endpoint, replaced))
        assertFalse(RvcPolyphasePolicy.endpointRequest(true, null, endpoint))
        assertFalse(RvcPolyphasePolicy.endpointRequest(false, endpoint, endpoint))
    }
    @Test fun overlappingTuneAndStartDecodesCannotOverwriteThisStartRequest() {
        var otherStart = true
        val own = RvcPolyphasePolicy.startRequest(true) { ownDecoded ->
            ownDecoded(RvcPolyphasePolicy.decode(RvcPolyphasePolicy.MAGIC, 1, 1))
            // Deterministic overlap after this Parcel's decode, before START snapshots it.
            otherStart = RvcPolyphasePolicy.startRequest(true) { otherDecoded ->
                otherDecoded(RvcPolyphasePolicy.decode(RvcPolyphasePolicy.MAGIC, 1, 0))
            }
            RvcPolyphasePolicy.decode(RvcPolyphasePolicy.MAGIC, 0, 1) // unrelated TUNE: ignored
        }
        assertTrue(own); assertFalse(otherStart)
        val off = RvcPolyphasePolicy.startRequest(true) { ownDecoded ->
            ownDecoded(false)
            assertTrue(RvcPolyphasePolicy.startRequest(true) { it(true) })
        }
        assertFalse(off)
    }
    @Test fun strictOutputBeforeFlatten() {
        RvcPolyphasePolicy.audio(longArrayOf(1, 1, 26400), true, 26400) { true }
        for (shape in listOf(longArrayOf(26400), longArrayOf(2, 1, 26400), longArrayOf(1, 2, 13200), longArrayOf(1, 1, -1))) {
            assertThrows(IllegalArgumentException::class.java) { RvcPolyphasePolicy.audio(shape, true, 26400) { true } }
        }
        assertThrows(IllegalArgumentException::class.java) { RvcPolyphasePolicy.audio(longArrayOf(1, 1, 26400), false, 26400) { true } }
        assertThrows(IllegalArgumentException::class.java) { RvcPolyphasePolicy.audio(longArrayOf(1, 1, 26400), true, 26399) { true } }
        assertThrows(IllegalArgumentException::class.java) { RvcPolyphasePolicy.audio(longArrayOf(1, 1, 26400), true, 26400) { false } }
    }
    @Test fun slowerTailRejectsEvenWhenMedianWins() {
        assertTrue(RvcPolyphasePolicy.benefit(LongArray(9) { 100 }, LongArray(9) { 96 }))
        assertFalse(RvcPolyphasePolicy.benefit(LongArray(9) { 100 }, LongArray(9) { 99 }))
        assertFalse(RvcPolyphasePolicy.benefit(LongArray(9) { 100 }, LongArray(9) { if (it == 8) 101 else 80 }))
    }
    @Test fun onlyBoundedFullOrtIsEligible() {
        fun reason(ort: Boolean = true, frames: Int = 55, block: Int = 24000, phase: Boolean = false,
                   compat: Boolean = false, split: Boolean = false, offline: Boolean = false) =
            RvcPolyphasePolicy.refusal(true, ort, frames, block, phase, compat, split, offline)
        assertNull(reason())
        assertNotNull(reason(ort = false)); assertNotNull(reason(frames = 35)); assertNotNull(reason(block = 12000))
        assertNotNull(reason(phase = true)); assertNotNull(reason(compat = true)); assertNotNull(reason(split = true)); assertNotNull(reason(offline = true))
    }
}
