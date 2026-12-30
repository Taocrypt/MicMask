package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ph-0433（vivo V2329A 外放）：写端卡顿后「已写 − 播放头」多出一段不会回落的偏差，轨道实际在欠载。
 * 模拟：混音每 10 ms 取 480 帧（不够就算欠载），播放头 = 实际取走 − 偏差。
 */
class MonQueueBiasTest {
    private class Sim(val q: MonQueue, val fix: Boolean) {
        var real = 0L; var consumed = 0L; var written = 0L; var bias = 0L
        var under = 0; var lastUnder = 0
        val cap = 4800L
        fun tick() {
            // 混音器
            if (real >= 480) { real -= 480; consumed += 480 } else { consumed += real; real = 0; under++ }
            // 写端（tap）
            val head = consumed - bias
            val queued = (written - head).coerceAtLeast(0L)
            val underran = under > lastUnder; lastUnder = under
            q.plan(queued, underran, 480, written = if (fix) written else -1L)
            val w = minOf(q.prefill.toLong() + 480 - q.skip, cap - real)
            real += w; written += w
        }
        fun run(sec: Int) = repeat(sec * 100) { tick() }
    }

    private fun scenario(fix: Boolean): Triple<Long, Int, MonQueue> {
        val q = MonQueue(48000, 40, adaptive = true, minMs = 25, maxMs = 60)
        val s = Sim(q, fix)
        s.run(10)
        s.bias = 48L * 150   // 卡顿后播放头少算 150 ms
        s.run(20)
        val c0 = s.consumed; val u0 = s.under
        s.run(30)
        return Triple((s.consumed - c0) / 30, s.under - u0, q)
    }

    /** 不做偏差修正（written = -1）时只剩「欠载过的那一秒不削」这道闸：损失被限制住，但仍会时不时欠载。
     *  （去掉这道闸的旧逻辑在同一模拟里约 4.37 万帧/秒、36 次欠载/秒，见 work/earback-quve-notes.md） */
    @Test fun guardAloneLimitsLoss() {
        val (perSec, _, q) = scenario(fix = false)
        assertTrue("perSec=$perSec", perSec >= 47000)
        assertEquals(0, q.biasFixes)
    }

    @Test fun biasCorrectionRestoresFullRate() {
        val (perSec, under, q) = scenario(fix = true)
        assertTrue("perSec=$perSec", perSec >= 47900)
        assertTrue("under=$under", under <= 2)
        assertTrue(q.biasFixes >= 1)
        // 只往小里估：扣掉的偏差不超过真实偏差
        assertTrue("bias=${q.headBias}", q.headBias in 48L * 100..48L * 150)
    }

    @Test fun noBiasWithoutFakeOffset() {
        val q = MonQueue(48000, 40, adaptive = true, minMs = 25, maxMs = 60)
        val s = Sim(q, fix = true)
        s.run(30)
        assertEquals(0L, q.headBias)
        assertEquals(0, q.biasFixes)
    }

    @Test fun underrunWindowIsNeverTrimmed() {
        val q = MonQueue(48000, 40)
        repeat(100) { q.plan(48L * 40, false, 480) }            // 开始 + 统计跳过
        repeat(100) { h -> q.plan(48L * 120, underran = h == 50, n = 480) }  // 这一秒「排队」偏高但欠载过
        repeat(50) { q.plan(48L * 120, false, 480) }
        assertEquals(0L, q.trimmedTotal)
    }

    @Test fun resetClearsBias() {
        val q = MonQueue(48000, 40)
        q.plan(0, false, 480, written = 0)
        q.plan(48L * 200, true, 480, written = 480)
        assertTrue(q.headBias > 0)
        q.reset()
        assertEquals(0L, q.headBias); assertEquals(0, q.biasFixes)
    }
}
