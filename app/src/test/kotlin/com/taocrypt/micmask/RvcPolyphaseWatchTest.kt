package com.taocrypt.micmask

import org.junit.Assert.*
import org.junit.Test

class RvcPolyphaseWatchTest {
    @Test fun alarmOnlyAtCompleteSixteenCallWindowsWithUpperMedian() {
        val watch = RvcPolyphaseWatch(100)
        repeat(15) { assertFalse(watch.observe(121)) }
        assertTrue(watch.observe(121))
        repeat(15) { assertFalse(watch.observe(120)) }
        assertFalse(watch.observe(120))
    }
    @Test fun oneSlowCallIsNotASustainedMedianAlarm() {
        val watch = RvcPolyphaseWatch(100)
        repeat(15) { assertFalse(watch.observe(90)) }
        assertFalse(watch.observe(1000))
    }
}
