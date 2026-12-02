package com.taocrypt.micmask

/** One reversible, in-place comparison per voice/tier. Only the synthesis worker samples completed inference. */
internal class RvcScheduleTrial {
    enum class Action { TRY, KEEP, RESTORE }
    data class Result(val action: Action, val baselineMs: Long, val observedMs: Long, val reason: String)

    private enum class State { BASELINE, TESTING, CANDIDATE, FINISHED }
    private var state = State.BASELINE
    val testing get() = state == State.TESTING
    private var previousId = -1L
    private var previousTime = 0L
    private var previousLoss = 0L
    private var previousCandidate = false
    private var count = 0
    private var slowCount = 0
    private var elapsed = 0L
    private var lost = 0L
    private var baseline = 0L
    private var baselineLossRate = 0.0
    private var trialStart = 0L

    private fun clearWindow() { count = 0; slowCount = 0; elapsed = 0; lost = 0 }

    fun expire(nowMs: Long, hopMs: Int): Result? {
        if (!testing || nowMs - trialStart <= 14L * hopMs) return null
        state = State.FINISHED
        return Result(Action.RESTORE, baseline, if (count > 0) elapsed / count else 0L, "insufficient-contiguous-blocks")
    }

    fun observe(id: Long, nowMs: Long, hopMs: Int, candidateBlock: Boolean, captureLost: Long, inputPressure: Boolean): Result? {
        if (state == State.FINISHED) return null
        fun restore(measured: Long, reason: String): Result {
            state = State.FINISHED
            return Result(Action.RESTORE, baseline, measured, reason)
        }
        // A pause or several gated blocks can leave too little comparable speech. Never retain an unfinished trial.
        expire(nowMs, hopMs)?.let { return it }

        val delta = nowMs - previousTime
        val lostDelta = captureLost - previousLoss
        val contiguous = id == previousId + 1 && delta > 0 && lostDelta >= 0 &&
            candidateBlock == previousCandidate && candidateBlock == (state != State.BASELINE)
        previousId = id; previousTime = nowMs; previousLoss = captureLost; previousCandidate = candidateBlock
        if (!contiguous) { clearWindow(); return null }

        count++; elapsed += delta; lost += lostDelta
        if (delta > hopMs) slowCount++
        val average = elapsed / count
        // Two much slower completions are enough to stop a harmful trial.
        if (state == State.TESTING && count >= 2 && average > baseline * 5 / 4)
            return restore(average, "slower")
        if (count < 4) return null
        val lossRate = lost.toDouble() / elapsed
        val mostlyLate = slowCount >= 3
        clearWindow()
        return when (state) {
            State.BASELINE -> {
                if (!inputPressure || !mostlyLate || average < hopMs * 11L / 10) return null
                baseline = average; baselineLossRate = lossRate; trialStart = nowMs; state = State.TESTING
                Result(Action.TRY, baseline, 0, "sustained-input-backlog")
            }
            State.TESTING -> {
                if (lossRate > baselineLossRate) return restore(average, "capture-loss-increased")
                if (average * 10 > baseline * 9) return restore(average, "no-clear-gain")
                state = State.CANDIDATE
                Result(Action.KEEP, baseline, average, "faster-without-extra-capture-loss")
            }
            State.CANDIDATE -> when {
                lossRate > baselineLossRate -> restore(average, "capture-loss-increased")
                inputPressure && mostlyLate && average >= baseline -> restore(average, "gain-lost")
                else -> null
            }
            State.FINISHED -> null
        }
    }
}
