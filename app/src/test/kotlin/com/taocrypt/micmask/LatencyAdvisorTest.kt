package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatencyAdvisorTest {
    private fun live(rtf: Float, soc: String? = "SM8650", tier: Int = 1, blk: Int = 300, drops: Long = 0, lat: Long = 668) =
        LatencySnapshot(socModel = soc, live = true, rtf = rtf, latencyMs = lat, tierSetting = tier, blockMs = blk, recentDrops = drops,
            powerSave = false, batteryPct = 80, charging = false, ignoringBatteryOpt = true, availMemMb = 6000, totalMemMb = 12000,
            thermalStatus = 0, batteryTempC = 33f, freqCapRatio = 1f, output = LatOutput.WIRED, sysCpuPct = null, procCpuPct = 3f)

    @Test fun chipTiers() {
        assertEquals(ChipTier.SD8G3_PLUS, ChipRule.classify("QTI", "SM8650", "qcom", "pineapple"))
        assertEquals(ChipTier.SD8G3_PLUS, ChipRule.classify(null, "SM8750", null, null))
        assertEquals(ChipTier.SD8G3_PLUS, ChipRule.classify(null, "SM8850", null, null))
        assertEquals(ChipTier.SD8G3_PLUS, ChipRule.classify(null, "SM8735", null, null))
        assertEquals(ChipTier.SD8G3_PLUS, ChipRule.classify(null, null, "qcom", "sun"))     // API<31 只有代号
        assertEquals(ChipTier.SNAPDRAGON_LOWER, ChipRule.classify(null, "SM8550", null, null)) // 8 Gen 2
        assertEquals(ChipTier.SNAPDRAGON_LOWER, ChipRule.classify(null, "SM8635", null, null)) // 8s Gen 3
        assertEquals(ChipTier.SNAPDRAGON_LOWER, ChipRule.classify(null, "SM7675", null, null))
        assertEquals(ChipTier.SNAPDRAGON_LOWER, ChipRule.classify(null, null, "qcom", "kalama"))
        assertEquals(ChipTier.MEDIATEK, ChipRule.classify("Mediatek", "MT6989", "mt6989", "k6989v1_64"))
        assertEquals(ChipTier.MEDIATEK, ChipRule.classify(null, null, "mt6895", null))
        assertEquals(ChipTier.OTHER, ChipRule.classify("Samsung", "s5e9945", "s5e9945", null))
        assertEquals(ChipTier.UNKNOWN, ChipRule.classify(null, null, "qcom", "foo"))
    }

    @Test fun unknownChipJudgedByRtf() {
        assertFalse(ChipRule.limited(ChipTier.UNKNOWN, 0.5f))
        assertTrue(ChipRule.limited(ChipTier.UNKNOWN, 0.9f))
        assertFalse(ChipRule.limited(ChipTier.UNKNOWN, null))
        assertTrue(ChipRule.limited(ChipTier.MEDIATEK, 0.3f))
        assertFalse(ChipRule.limited(ChipTier.SD8G3_PLUS, 1.2f))
    }

    @Test fun lowRtfHighLatencyMeansBufferBound() {
        val r = LatencyAdvisor.evaluate(live(0.49f))
        assertEquals(LatVerdict.BUFFER_BOUND, r.verdict)
        assertEquals(LatTip.FASTER_TIER, r.tips.first())
        assertEquals(3, r.fasterTier)                       // 标准 → 高级 0.25s
        assertFalse(LatTip.CHIP_UPGRADE in r.tips)          // 8 Gen 3 不建议换手机
        assertFalse(LatTip.USE_LINK in r.tips)
    }

    @Test fun highRtfMeansComputeBoundAndNoFasterTier() {
        val r = LatencyAdvisor.evaluate(live(0.95f, soc = "SM8550"))
        assertEquals(LatVerdict.COMPUTE_BOUND, r.verdict)
        assertEquals(LatTip.CHIP_UPGRADE, r.tips.first())   // 实时率接近 1：换手机置顶
        assertFalse(LatTip.FASTER_TIER in r.tips)
        assertTrue(LatTip.USE_LINK in r.tips)
        assertTrue(LatTip.LIGHT_VOICE in r.tips)
        assertTrue(LatTip.CLEAR_BG in r.tips)
        assertEquals(-1, r.fasterTier)
    }

    @Test fun dropsMeanComputeBound() {
        assertEquals(LatVerdict.COMPUTE_BOUND, LatencyAdvisor.evaluate(live(0.5f, drops = 2)).verdict)
    }

    @Test fun mediatekLowRtfChipTipAfterFasterTier() {
        val r = LatencyAdvisor.evaluate(live(0.5f, soc = "MT6989"))
        assertEquals(listOf(LatTip.FASTER_TIER, LatTip.CHIP_UPGRADE, LatTip.USE_LINK), r.tips.take(3))
    }

    @Test fun tipsAreUnique() {
        val s = live(0.95f, soc = "MT6877").copy(powerSave = true, ignoringBatteryOpt = false, availMemMb = 500, thermalStatus = 3,
            output = LatOutput.BT_A2DP, fg = PhaseStats(50, 600, 0.6f, 0, 0), bg = PhaseStats(50, 900, 0.95f, 3, 2))
        val r = LatencyAdvisor.evaluate(s)
        assertEquals(r.tips.size, r.tips.toSet().size)
        assertTrue(r.bgWorse)
        assertTrue(LatTip.BATTERY_OPT in r.tips)
        assertTrue(LatTip.WIRED in r.tips)
        assertTrue(LatTip.POWER_SAVE_OFF in r.tips)
        assertTrue(LatTip.COOL_DOWN in r.tips)
        assertEquals(LatLevel.BAD, r.findings.first { it.item == LatItem.MEMORY }.level)
        assertEquals(LatLevel.BAD, r.findings.first { it.item == LatItem.POWER }.level)
    }

    @Test fun fasterTierMapping() {
        assertEquals(1, LatencyAdvisor.fasterTier(2, 500))
        assertEquals(3, LatencyAdvisor.fasterTier(1, 300))
        assertEquals(-1, LatencyAdvisor.fasterTier(3, 250))
        assertEquals(1, LatencyAdvisor.fasterTier(0, 500))
        assertEquals(3, LatencyAdvisor.fasterTier(0, 300))
        assertEquals(-1, LatencyAdvisor.fasterTier(0, 250))
    }

    @Test fun noDataWhenNotLive() {
        val r = LatencyAdvisor.evaluate(LatencySnapshot(socModel = "SM8650"))
        assertEquals(LatVerdict.NO_DATA, r.verdict)
        assertEquals(LatLevel.NA, r.findings.first { it.item == LatItem.BACKGROUND }.level)
    }

    @Test fun bgWorseNeedsEnoughSamples() {
        assertFalse(LatencyAdvisor.bgWorse(PhaseStats(5, 600, 0.5f, 0, 0), PhaseStats(50, 1200, 0.9f, 0, 0)))
        assertTrue(LatencyAdvisor.bgWorse(PhaseStats(50, 600, 0.5f, 0, 0), PhaseStats(50, 800, 0.5f, 0, 0)))
        assertFalse(LatencyAdvisor.bgWorse(PhaseStats(50, 600, 0.5f, 0, 0), PhaseStats(50, 650, 0.55f, 0, 0)))
        assertTrue(LatencyAdvisor.bgWorse(PhaseStats(50, 600, 0.6f, 0, 0), PhaseStats(50, 620, 0.8f, 0, 0)))
    }

    @Test fun fluentThreshold() {
        assertTrue(LatencyAdvisor.fluent(0.5f, 0))
        assertFalse(LatencyAdvisor.fluent(0.9f, 0))
        assertFalse(LatencyAdvisor.fluent(0.5f, 1))
    }

    @Test fun statsSplitForegroundBackground() {
        val st = LatencyStats()
        assertNull(st.phase(true))
        st.add(0, true, 600, 0.5f, 0, 0)
        st.add(300, true, 700, 0.5f, 0, 0)
        st.add(600, false, 1000, 0.9f, 2, 1)
        st.add(900, false, 1000, -1f, 3, 1)        // 等待说话：只记增量
        val fg = st.phase(true)!!; val bg = st.phase(false)!!
        assertEquals(2, fg.samples); assertEquals(650, fg.latencyMs)
        assertEquals(1, bg.samples); assertEquals(3, bg.drops); assertEquals(1, bg.under)
        assertEquals(3, st.recentDrops(1000))
        assertEquals(0, st.recentDrops(1000 + LatencyRules.RECENT_WINDOW_MS + 1000))
        st.add(40_000, false, 1000, 0.9f, 1, 1)   // 计数器回绕
        assertEquals(4, st.phase(false)!!.drops)
        st.reset(); assertNull(st.phase(false))
    }

    @Test fun logLineHasKeyFields() {
        val s = live(0.49f); val r = LatencyAdvisor.evaluate(s)
        val l = LatencyAdvisor.logLine(s, r)
        assertTrue(l.contains("SM8650")); assertTrue(l.contains("BUFFER_BOUND")); assertTrue(l.contains("建议=FASTER_TIER"))
    }
}
