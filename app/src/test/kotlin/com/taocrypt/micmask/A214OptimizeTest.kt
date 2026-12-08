package com.taocrypt.micmask

import com.taocrypt.micmask.inject.RvcPlayout
import com.taocrypt.micmask.inject.ShortRing
import com.taocrypt.micmask.inject.firstSpeechTrimKeep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.1.4-alpha.1：播放目标回落、持续过载才换长块、SoC 名归一化、温控提示（纯规则，不调 tr()） */
class A214OptimizeTest {
    private val sr = 48_000
    private val hop = sr / 100

    /** 生产口径：10 ms 帧、300 ms 块、预缓冲 380 ms。两次相邻断流把目标加深到「基线 + 一块」，之后稳定播放应在约 25 s 内回到基线 */
    @Test fun preservingQuietValleyBridgesFirstSpeechDelivery() {
        val block = 30 * hop
        val frame = ShortArray(hop)
        val speech = ShortArray(block) { 1234 }
        // Rounded mixer ticks from the four first-speech gaps in the SM8750 log.
        for (lateTicks in listOf(5, 4, 7, 2)) {
            fun replay(reserve: Int): Pair<Long, Int> {
                val ring = ShortRing(sr * 3)
                val player = RvcPlayout()
                fun read() = player.read(ring, frame, 38 * hop, block, 1)
                ring.write(ShortArray(60 * hop), 0, 60 * hop)
                repeat(20) { assertEquals(hop, read()) }
                // 280 ms is the observed valley, while this mixer tick has 400 ms queued.
                val keep = firstSpeechTrimKeep(ring.size(), 28 * hop, 27 * hop, reserve)
                ring.trimSilentPrefix(keep, ring.size() - keep, hop)
                repeat(27 + lateTicks) { read() }
                ring.write(speech, 0, block)
                var heard = 0
                while (read() == hop) {
                    if (frame.all { it == 1234.toShort() }) heard += hop
                    if (heard == block) break
                }
                return player.underruns to heard
            }
            assertTrue(replay(0).first > 0)
            assertEquals(0L to block, replay(24 * hop))
        }
        assertEquals(20 * hop, firstSpeechTrimKeep(20 * hop, -1, 8 * hop, 24 * hop))
        assertEquals(8 * hop, firstSpeechTrimKeep(20 * hop, 10 * hop, 8 * hop, 0))
    }

    @Test fun firstSpeechPacingRespectsRemainingOutput() {
        assertEquals(600L, rvcSilenceWaitMs(600L, null, sr))
        assertEquals(20L, rvcSilenceWaitMs(20L, 8 * hop, sr))
        assertEquals(70L, rvcSilenceWaitMs(300L, 8 * hop, sr))
        assertEquals(0L, rvcSilenceWaitMs(300L, hop, sr))
    }

    @Test fun playoutTargetRelaxesAfterStableRun() {
        val ring = ShortRing(sr * 3)
        val p = RvcPlayout()
        val frame = ShortArray(hop)
        val base = sr * 380 / 1000
        val block = sr * 300 / 1000
        fun read() = p.read(ring, frame, base, block, 1)
        fun push(n: Int) = ring.write(ShortArray(n) { 100 }, 0, n)
        // 造两次相邻断流：每次塞够当前目标，读到读空
        repeat(2) {
            push(p.targetSamples.coerceAtLeast(base))
            var guard = 0
            while (read() == hop && guard++ < 10_000) {}
            repeat(3) { read() }   // 断流后的空读（补垫）
        }
        assertTrue("断流后目标应高于基线", p.targetSamples > base)
        assertTrue(p.targetReason == "rebuffer" || p.targetReason == "deeper")
        val raised = p.extraSamples
        assertTrue(raised <= block)
        // 重新攒满后稳定播放：每读一帧补一帧
        push(p.targetSamples)
        var reads = 0
        var firstDrop = -1
        val seen = ArrayList<Int>()
        while (p.extraSamples > 0 && reads < 10_000) {
            push(hop)
            assertEquals(hop, read())
            reads++
            if (seen.isEmpty() || seen.last() != p.extraSamples) seen += p.extraSamples
            if (firstDrop < 0 && p.extraSamples < raised) firstDrop = reads
        }
        assertEquals(0, p.extraSamples)
        assertEquals(base, p.targetSamples)
        assertEquals("stable", p.targetReason)
        // 300 ms 档：稳定 5 s（500 帧）才回落一级，不会更快
        assertEquals(500, firstDrop)
        // 一级一级降（单调），总时长 ≤ 6 级 × 5 s
        assertTrue(seen.zipWithNext().all { (a, b) -> b < a })
        assertTrue("reads=$reads", reads <= 6 * 500)
    }

    /** 稳定期间又断流：重新计数，不会在不稳时继续往下收 */
    @Test fun playoutRelaxRestartsOnUnderrun() {
        val ring = ShortRing(sr * 3)
        val p = RvcPlayout()
        val frame = ShortArray(hop)
        val base = sr * 380 / 1000
        val block = sr * 300 / 1000
        fun read() = p.read(ring, frame, base, block, 1)
        fun push(n: Int) = ring.write(ShortArray(n) { 100 }, 0, n)
        push(base); while (read() == hop) {}; repeat(5) { read() }
        push(p.targetSamples); read()
        val raised = p.extraSamples
        assertTrue(raised > 0)
        repeat(499) { push(hop); read() }
        assertEquals(raised, p.extraSamples)   // 不到 5 s 不动
        // 断流一次：清空后读
        ring.clear(); read(); repeat(2) { read() }
        push(p.targetSamples); read()
        val after = p.extraSamples
        repeat(498) { push(hop); read() }
        assertEquals(after, p.extraSamples)   // 计数从头开始
    }

    @Test fun largerBlockNeedsSustainedOverload() {
        val o = RvcTierOverload()
        var t = 10_000_000L
        // 只有零星几块超预算 + 3 次断流（一阵前台抢占）：不够持续过载
        repeat(12) { i -> t += 300; o.block(t, 300, if (i < 2) 420L else 200L) }
        repeat(3) { t += 500; o.trouble(t) }
        assertFalse(o.canTryLarger(t, 300, captureGrowing = false))
        // 采集积压持续增长：直接放行
        assertTrue(o.canTryLarger(t, 300, captureGrowing = true))
        // 断流 ≥ 3 且超预算占比 ≥ 25%：放行
        repeat(4) { t += 300; o.block(t, 300, 360L) }
        assertTrue(o.snapshot(t, 300).overloaded)
        assertTrue(o.canTryLarger(t, 300, captureGrowing = false))
        // 样本不足 8 块：不放行
        val few = RvcTierOverload()
        repeat(5) { few.block(1_000L + it * 300, 300, 400L) }
        assertFalse(few.canTryLarger(3_000L, 300, false))
        // 半数以上超预算（关键路径中位数超块长）：放行
        val busy = RvcTierOverload()
        repeat(10) { busy.block(1_000L + it * 300, 300, if (it % 2 == 0) 330L else 290L) }
        assertTrue(busy.canTryLarger(5_000L, 300, false))
        // 别的块长的记录不算
        assertFalse(busy.canTryLarger(5_000L, 500, false))
    }

    @Test fun socModelSuffixNormalized() {
        assertEquals("SM8650", QnnPack.socKey("SM8650-AB"))
        assertEquals("SM8650", QnnPack.socKey(" sm8650-ac "))
        assertEquals("SM8635", QnnPack.socKey("SM8635P"))
        assertEquals("V75", QnnPack.archOf("SM8650-AB"))
        assertEquals("V79", QnnPack.archOf("SM8750-3-AB"))
        assertEquals("V73", QnnPack.archOf(" SM8550 "))
        assertEquals("V75", QnnPack.archOf("SM8650"))
        assertNull(QnnPack.archOf("MT6989"))
        assertNull(QnnPack.archOf(""))
        assertNull(QnnPack.archOf(null))
        assertNull(QnnPack.socKey("  "))
    }

    private fun snap(thermal: Int = 0, headroom: Float? = null, cpu: Float? = null) =
        LatencySnapshot(socModel = "SM8650", live = true, rtf = 0.5f, latencyMs = 700, tierSetting = 1, blockMs = 300,
            powerSave = false, batteryPct = 80, charging = false, ignoringBatteryOpt = true, availMemMb = 6000, totalMemMb = 12000,
            thermalStatus = thermal, thermalHeadroom = headroom, cpuTempC = cpu, batteryTempC = 33f, freqCapRatio = 1f,
            output = LatOutput.WIRED, procCpuPct = 3f)

    @Test fun thermalThrottleTipFirst() {
        val cool = LatencyAdvisor.evaluate(snap())
        assertFalse(LatTip.THROTTLED in cool.tips)
        assertEquals(LatLevel.OK, cool.findings.first { it.item == LatItem.THERMAL }.level)
        // 温控 1（轻微）：只提示降温，不说降频
        val light = LatencyAdvisor.evaluate(snap(thermal = 1))
        assertFalse(LatTip.THROTTLED in light.tips)
        assertTrue(LatTip.COOL_DOWN in light.tips)
        for (s in listOf(snap(thermal = 2), snap(thermal = 4), snap(headroom = 0.95f), snap(headroom = 1.1f), snap(cpu = 101f))) {
            val r = LatencyAdvisor.evaluate(s)
            assertEquals(LatTip.THROTTLED, r.tips.first())
            assertTrue(LatTip.COOL_DOWN in r.tips)
            assertTrue(r.findings.first { it.item == LatItem.THERMAL }.level != LatLevel.OK)
            assertEquals(r.tips.size, r.tips.toSet().size)
        }
        assertEquals(LatLevel.BAD, LatencyAdvisor.evaluate(snap(headroom = 1.2f)).findings.first { it.item == LatItem.THERMAL }.level)
        // CPU 89 °C（骁龙 8 Gen 3 常态）、余量 0.5：不提示
        assertFalse(LatTip.THROTTLED in LatencyAdvisor.evaluate(snap(headroom = 0.5f, cpu = 89f)).tips)
        assertFalse(LatTip.THROTTLED in LatencyAdvisor.evaluate(snap(headroom = Float.NaN)).tips)
        val line = LatencyAdvisor.logLine(snap(headroom = 0.95f, cpu = 101f), LatencyAdvisor.evaluate(snap(headroom = 0.95f, cpu = 101f)))
        assertTrue(line, "温控余量=0.95" in line && "CPU温度=101" in line && "THROTTLED" in line)
    }
}
