package com.taocrypt.micmask

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchOwnershipTest {
    @Test fun selectionInvalidatesResultsButStillLetsTheOwnerClearBusy() {
        val owner = BenchOwnership()
        val old = owner.begin()
        owner.selectionChanged()
        owner.selectionChanged()
        assertFalse(owner.current(old))
        assertTrue(owner.finish(old))
        assertFalse(owner.latest(old))
    }

    @Test fun pendingMustStillOwnTheLatestSelectionAndSession() {
        val owner = BenchOwnership()
        val first = owner.begin()
        assertTrue(owner.finish(first))
        assertTrue(owner.latest(first))
        owner.sessionChanged()
        assertFalse(owner.latest(first))
        val second = owner.begin()
        assertFalse(owner.finish(first))
        assertTrue(owner.current(second))
    }
}
