package com.taocrypt.micmask

import org.junit.Assert.*
import org.junit.Test

class RvcPolyphasePolicyTest {
    @Test fun savedOnDoesNotOwnAutoNeonOrNpuHotPreparation() {
        for (backend in 0..3) {
            assertFalse(RvcPolyphasePolicy.hotOwner(false, backend))
            assertEquals(backend == 1, RvcPolyphasePolicy.hotOwner(true, backend))
        }
        assertFalse(RvcPolyphasePolicy.hotOwner(true, -1))
        assertFalse(RvcPolyphasePolicy.hotOwner(true, 4))
        val nativePreparation = Any()
        for (backend in listOf(0, 2, 3)) {
            var experimentDisposals = 0
            val owner = if (RvcPolyphasePolicy.hotOwner(true, backend))
                RvcPolyphaseInstall { experimentDisposals++ } else null
            assertNull(owner); assertNotNull(nativePreparation)
            assertEquals(0, experimentDisposals)
        }
    }
    @Test fun frameContractDoesNotOpenQualcomm35OrAcceptWrongTensor() {
        assertTrue(RvcPolyphasePolicy.supportedTier(true, 55, 24000))
        assertFalse(RvcPolyphasePolicy.supportedTier(true, 35, 14400))
        assertFalse(RvcPolyphasePolicy.supportedTier(true, 35, 12000))
        assertTrue(RvcPolyphasePolicy.supportedTier(false, 35, 14400, mediaTek = true))
        assertTrue(RvcPolyphasePolicy.supportedTier(false, 35, 12000, mediaTek = true))
        assertFalse(RvcPolyphasePolicy.supportedTier(false, 35, 24000))
        assertFalse(RvcPolyphasePolicy.supportedTier(false, 45, 19200))
        for (qualcomm in listOf(false, true)) for (mediaTek in listOf(false, true)) {
            assertTrue(RvcPolyphasePolicy.supportedTier(qualcomm, 55, 24000, mediaTek))
            for (step in listOf(12000, 14400)) {
                assertEquals(mediaTek && !qualcomm,
                    RvcPolyphasePolicy.supportedTier(qualcomm, 35, step, mediaTek))
            }
        }
        assertFalse(RvcPolyphasePolicy.supportedTier(false, 35, 12000)) // Other, not MTK
        assertFalse(RvcPolyphasePolicy.supportedTier(false, 35, 14400))
        assertEquals("loop2-noskip-1", RvcPolyphasePolicy.optimizerPolicy(true, 55))
        assertEquals("main-all-opt", RvcPolyphasePolicy.optimizerPolicy(false, 55))
        assertEquals("main-all-opt", RvcPolyphasePolicy.optimizerPolicy(false, 35))
        RvcPolyphasePolicy.audio(longArrayOf(1, 1, 16800), true, 16800, 16800) { true }
        assertThrows(IllegalArgumentException::class.java) {
            RvcPolyphasePolicy.audio(longArrayOf(1, 1, 26400), true, 26400, 16800) { true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RvcPolyphasePolicy.audio(longArrayOf(1, 1, 16800), true, 16800, 16800) { false }
        }
    }
    @Test fun knownTailAcceptsBoundedExtensionWithoutScanningForMagic() {
        fun read(vararg values: Int): Boolean {
            var cursor = 0
            val result = RvcPolyphasePolicy.readTail(values.size * 4) { values[cursor++] }
            assertEquals(if (values.size * 4 in 12..256) 3 else 0, cursor)
            return result
        }
        assertTrue(read(RvcPolyphasePolicy.MAGIC, 1, 1))
        assertTrue(read(RvcPolyphasePolicy.MAGIC, 1, 1, 987, 456))
        assertFalse(read(123, RvcPolyphasePolicy.MAGIC, 1, 1))
        assertFalse(read(RvcPolyphasePolicy.MAGIC, 2, 1, 42))
        assertFalse(read(RvcPolyphasePolicy.MAGIC, 1, 0, 42))
        assertFalse(read(RvcPolyphasePolicy.MAGIC, 1))
        assertFalse(RvcPolyphasePolicy.readTail(257) { error("oversized tail read") })
    }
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
        assertNotNull(reason(phase = true)); assertNotNull(reason(compat = true)); assertNotNull(reason(split = true)); assertNull(reason(offline = true))
    }
}
