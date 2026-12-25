package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Test

class MonQueueAdaptTest {
    private fun run(q: MonQueue, seconds: Int, underrunAt: Set<Int> = emptySet()) {
        for (s in 0 until seconds) for (h in 0 until 100) {
            val queued = 48L * q.targetMs
            q.plan(queued, underran = h == 0 && s in underrunAt, n = 480)
        }
    }

    @Test fun lowersWhenCalmAndRaisesOnUnderrun() {
        val q = MonQueue(48000, 40, adaptive = true, minMs = 20, maxMs = 60)
        run(q, 1)                 // 开始 + 统计跳过
        run(q, 30)
        assertEquals(20, q.targetMs)
        run(q, 1, setOf(0))       // 欠载：升 10，下限抬到 25
        assertEquals(30, q.targetMs)
        run(q, 30)
        assertEquals(25, q.targetMs)
    }

    @Test fun offWhenAecOn() {
        val q = MonQueue(48000, 40, adaptive = true, minMs = 25, maxMs = 60)
        run(q, 20)
        q.adaptOn = false
        assertEquals(40, q.targetMs)
        run(q, 30, setOf(3))
        assertEquals(40, q.targetMs)
    }

    @Test fun fixedWhenNotAdaptive() {
        val q = MonQueue(48000, 40)
        run(q, 30, setOf(5))
        assertEquals(40, q.targetMs)
    }
}
