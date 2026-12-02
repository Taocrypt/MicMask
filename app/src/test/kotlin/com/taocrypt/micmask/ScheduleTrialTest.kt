package com.taocrypt.micmask

import com.taocrypt.micmask.RvcScheduleTrial.Action

private class Speech {
    val policy = RvcScheduleTrial()
    var id = 0L
    var now = 0L
    var captureLost = 0L
    fun emit(interval: Int, serial: Boolean = false, pressure: Boolean = true): Action? {
        now += interval
        return policy.observe(++id, now, 500, serial, captureLost, pressure)?.action
    }

    fun startTrial() {
        repeat(4) { check(emit(650) == null) }
        check(emit(650) == Action.TRY)
        // Two blocks can already have entered the feature queue when the synth worker changes mode.
        repeat(2) { check(emit(400) == null) }
        check(emit(400, serial = true) == null)
    }
}

class ScheduleTrialTest {
    @org.junit.Test fun verifiesScheduleTrial() {
        val healthy = Speech()
        repeat(24) { check(healthy.emit(505) == null) }
        repeat(24) { check(healthy.emit(900, pressure = false) == null) }
        val stalled = Speech()
        repeat(8) { check(stalled.emit(1200) == null); repeat(3) { check(stalled.emit(500) == null) } }
        val intermittent = Speech()
        repeat(20) { intermittent.id++; check(intermittent.emit(700) == null) }

        val faster = Speech().apply { startTrial() }
        repeat(3) { check(faster.emit(500, serial = true, pressure = false) == null) }
        check(faster.emit(500, serial = true, pressure = false) == Action.KEEP)
        repeat(3) { check(faster.emit(690, serial = true) == null) }
        check(faster.emit(690, serial = true) == Action.RESTORE)
        repeat(20) { check(faster.emit(850) == null) }

        val slower = Speech().apply { startTrial() }
        check(slower.emit(850, serial = true) == null)
        check(slower.emit(850, serial = true) == Action.RESTORE)
        val unclear = Speech().apply { startTrial() }
        repeat(3) { check(unclear.emit(615, serial = true) == null) }
        check(unclear.emit(615, serial = true) == Action.RESTORE)
        val lost = Speech().apply { startTrial(); captureLost += 480 }
        repeat(3) { check(lost.emit(490, serial = true) == null) }
        check(lost.emit(490, serial = true) == Action.RESTORE)
        val laterLoss = Speech().apply { startTrial() }
        repeat(3) { check(laterLoss.emit(480, serial = true) == null) }
        check(laterLoss.emit(480, serial = true) == Action.KEEP)
        laterLoss.captureLost += 480
        repeat(3) { check(laterLoss.emit(480, serial = true) == null) }
        check(laterLoss.emit(480, serial = true) == Action.RESTORE)
        val paused = Speech().apply { startTrial() }
        paused.id += 20
        check(paused.emit(8000, serial = true) == Action.RESTORE)
        println("Schedule checks passed: overload gate, consecutive speech, transition tagging, cadence, capture loss, time limit, rollback.")
    }
}
