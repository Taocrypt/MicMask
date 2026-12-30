package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-30 段间断粮修复：逗号再切（[TtsText.capSegments]）、起播等待（[TtsStartHold]）、基准按提示开播的模拟 */
class TtsPipelineTest {
    private fun seg(t: String, p: Int) = TtsText.Segment(t, p)

    @Test fun capSegmentsUserCase() {
        // 真机 10:00:36 那句：首句短块 + 36 字长段 + 13 字
        val segs = listOf(seg("正如你所说的输出拉高", 60), seg("会有杂音并且会炸，所以声音不能调大，相应的解决方法如果人声小建议换麦克风，", 300),
            seg("伴奏小建议单独调整伴奏响度", 0))
        val out = TtsText.capSegments(segs, cap = 20, pauseMs = 120)
        assertEquals(listOf("正如你所说的输出拉高", "会有杂音并且会炸，所以声音不能调大，", "相应的解决方法如果人声小建议换麦克风，", "伴奏小建议单独调整伴奏响度"), out.map { it.text })
        assertEquals(listOf(60, 120, 300, 0), out.map { it.pauseAfterMs })
        // 文字一个不丢
        assertEquals(segs.joinToString("") { it.text }, out.joinToString("") { it.text })
        out.drop(1).forEach { assertTrue(it.text, TtsText.units(it.text) <= 20) }
    }

    @Test fun capSegmentsKeepsFirstShortAndNoCommaSegments() {
        val first = seg("清晨的校园里，鸟鸣声从树梢间传来，学生们拎着书包", 300)   // 第一段不动
        val noComma = seg("整个校园在新的一天里显得安静而充满希望又有一点点期待的感觉。", 0)  // 没有逗号不硬切
        val short = seg("操场上，跑道被朝阳染成浅浅的金色。", 300)
        val out = TtsText.capSegments(listOf(first, short, noComma), cap = 20)
        assertEquals(listOf(first, short, noComma), out)
    }

    @Test fun capSegmentsMinAndDigits() {
        // 尾巴太短（<6 字）并到前一块；1,000 的逗号不切
        val out = TtsText.capSegments(listOf(seg("短", 0), seg("这里一共有1,000个学生正在操场上排队等候，然后一起走进大礼堂，好吧。", 0)), cap = 12)
        assertTrue(out.none { it.text.endsWith("1,") })
        assertEquals("这里一共有1,000个学生正在操场上排队等候，然后一起走进大礼堂，好吧。", out.drop(1).joinToString("") { it.text })
        out.drop(1).forEach { assertTrue(it.text, TtsText.units(it.text) >= 6) }
    }

    @Test fun holdSerialSlowPhone() {
        // 串行，首段 10 字：AR 1.2 s + SoVITS 1.6 s，音频 1.9 s；后面还有 50 字、两处 120 ms 停顿 → 后面要约 15 s 合成、只有约 9.7 s 音频
        val h = TtsStartHold(6000, pipelined = false)
        val ms = h.update(elapsedMs = 3000, units = 10, audioMs = 1900, pauseAfterMs = 60, synthesized = true, arMs = 1200, vitsMs = 1600,
            remUnits = 50, remPauseMs = 240)!!
        assertEquals(3000L, ms)   // 差额远大于上限：等到开始后 6 s
        assertEquals(280.0, h.synthMsPerUnit, 1e-9)
    }

    @Test fun holdFastPhoneNoWait() {
        val h = TtsStartHold(6000, pipelined = true)
        // 并行、每字 0.12 s 合成、0.19 s 音频：现在播不会断
        assertEquals(0L, h.update(1500, 10, 1900, 120, true, 800, 1000, 40, 360))
    }

    @Test fun holdPartialAndExpiry() {
        val h = TtsStartHold(6000, pipelined = true)
        // 每字 max(1200,1600)·1.2/10 = 192 ms；剩 30 字 → 30·192·1.1 = 6336；可用 1900+60 + 30·190 + 120 = 7780 → 不等
        assertEquals(0L, h.update(3000, 10, 1900, 60, true, 1200, 1600, 30, 120))
        // 第二段送出：实际吞吐（5000−3000）/8 = 250 ms/字；剩 22 字 → 22·250·1.1 = 6050；可用 1960+1500+120 + 22·(3400/18) ≈ 7735 → 仍不等
        assertEquals(0L, h.update(5000, 8, 1500, 120, true, 900, 1700, 22, 0))
        // 过了上限：不再提示
        assertNull(h.update(6500, 10, 1800, 0, true, 1000, 2000, 12, 0))
    }

    @Test fun holdNoEstimateFromCacheOnly() {
        val h = TtsStartHold(6000, pipelined = false)
        assertNull(h.update(10, 10, 1900, 120, false, 0, 0, 20, 0))
    }

    @Test fun benchPlaybackHoldSimulation() {
        val sr = 1000   // 1 样本 = 1 ms，方便算
        // 块：2 s 时到 2 s 音频，10 s 时到 4 s 音频
        val arr = listOf(2000L to 2000, 10000L to 4000)
        val noHold = TtsBench.Playback(arr, sr)
        assertEquals(6000.0, noHold.stallMs, 1e-9); assertEquals(1, noHold.stalls)
        assertEquals(2000.0, noHold.holdStartMs, 1e-9)
        // 提示等到 6 s：开播 6 s，播到 8 s，10 s 下一块到 → 断 2 s
        val held = TtsBench.Playback(arr, sr, holds = listOf(1990L to 6000L))
        assertEquals(6000.0, held.holdStartMs, 1e-9); assertEquals(2000.0, held.holdStallMs, 1e-9); assertEquals(1, held.holdStalls)
        // 合成在 4 s 就结束（endMs）：立刻开播
        assertEquals(4000.0, TtsBench.Playback(arr, sr, holds = listOf(1990L to 6000L), endMs = 4000).holdStartMs, 1e-9)
        // 开播前被新提示提前
        assertEquals(3000.0, TtsBench.Playback(arr, sr, holds = listOf(1990L to 6000L, 3000L to 3000L)).holdStartMs, 1e-9)
    }
}
