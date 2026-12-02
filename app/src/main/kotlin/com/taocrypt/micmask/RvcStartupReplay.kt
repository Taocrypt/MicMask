package com.taocrypt.micmask

import com.taocrypt.micmask.inject.RvcPlayout
import com.taocrypt.micmask.inject.ShortRing

/** Compare two startup policies on identical observed writes. One FIFO unit is one 10 ms mixer read. */
internal object RvcStartupReplay {
    data class Playback(val startMs: Int, val underruns: Long, val lowWaterTicks: Int, val overwritten: Long)
    data class Comparison(
        val holdMs: Int, val validationBlocks: Int, val legacy: Playback, val trial: Playback,
        val passed: Boolean,
    ) {
        fun report() = "按本次实测写入节拍模拟起播。后半段 ${validationBlocks} 块，常规首读距首块 ${legacy.startMs} ms，读空 ${legacy.underruns} 次。" +
            "候选首块观察 ${holdMs} ms，首读距首块 ${trial.startMs} ms，读空 ${trial.underruns} 次。" +
            if (passed) "后半段及全段通过连续性与余量检查。" else "保留常规预缓冲。"
    }

    /** Train on the first copy of the speech. Validate on the second copy and across their boundary. */
    fun compare(writes: List<Long>, stepTicks: Int): Comparison? {
        if (stepTicks !in setOf(25, 30, 50) || writes.size < 16 || writes.size % 2 != 0) return null
        if (writes.zipWithNext().any { (a, b) -> b < a }) return null
        val span = writes.last() - writes.first()
        if (writes.first() < 0 || span !in 1L..(writes.size * stepTicks * 2L)) return null
        val mid = writes.size / 2
        var earliest = 0
        var jitter = 0
        for (i in 1 until mid) {
            val slip = (writes[i] - writes[0]).toInt() - i * stepTicks
            jitter = maxOf(jitter, slip - earliest)
            earliest = minOf(earliest, slip)
        }
        // Include one consumer tick for the phase of arrival and one tick of remaining audio.
        val hold = jitter + 2
        val heldOut = writes.subList(mid, writes.size)
        val legacy = simulate(heldOut, stepTicks, null)
        val trial = simulate(heldOut, stepTicks, hold)
        fun better(a: Playback, b: Playback) = a.startMs > b.startMs && b.startMs >= 0 &&
            a.underruns == 0L && b.underruns == 0L && a.overwritten == 0L && b.overwritten == 0L && b.lowWaterTicks >= 1
        return Comparison(hold * 10, heldOut.size, legacy, trial,
            hold < stepTicks && better(legacy, trial) && better(simulate(writes, stepTicks, null), simulate(writes, stepTicks, hold)))
    }

    private fun simulate(writes: List<Long>, block: Int, holdTicks: Int?): Playback {
        val ring = ShortRing(300)
        val playout = RvcPlayout()
        val chunk = ShortArray(block)
        val hop = ShortArray(1)
        var tick = 0
        var firstRead = -1
        var low = Int.MAX_VALUE
        for (write in writes) {
            val due = (write - writes.first()).toInt()
            while (tick < due) {
                tick++
                val n = playout.read(ring, hop, block + 8, block, 0, (holdTicks ?: 0) * 10, tick * 10_000_000L)
                if (n != 0 && firstRead < 0) firstRead = tick
            }
            if (playout.primed) low = minOf(low, ring.size())
            ring.write(chunk, 0, chunk.size)
        }
        return Playback(if (firstRead >= 0) firstRead * 10 else -1, playout.underruns,
            if (low == Int.MAX_VALUE) 0 else low, ring.overwrittenSamples)
    }
}
