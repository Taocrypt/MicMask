package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-30 段间断粮修复：逗号再切（[TtsText.capSegments]）、起播等待（[TtsStartHold]）、线程分配（[GsvThreads]）、播放断粮估计、基准按提示开播的模拟 */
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

    // 起播等待第二版（2026-12-30）：按测到的每字 AR / SoVITS 耗时把后面每段推一遍；期望值与 /workspace/work/gsvq8/hold_port.py 一致
    @Test fun holdSerialSlowPhone() {
        // 串行，首段 10 字：AR 1.2 s + SoVITS 1.6 s，音频 1.9 s；后面 25 + 25 字 → 段 3 约 18.1 s 才出来，要 11.3 s 才开播；预计总音频 11.6 s → 上限 6 s
        val h = TtsStartHold(listOf(10, 25, 25), listOf(60L, 120L, 0L), pipelined = false)
        assertEquals(3000L, h.update(0, elapsedMs = 3000, audioMs = 1900, synthesized = true, arMs = 1200, vitsMs = 1600))
        assertEquals(6000L, h.lastCapMs)
        assertEquals(120.0, h.arMsPerUnit, 1e-9); assertEquals(160.0, h.vitsMsPerUnit, 1e-9); assertEquals(190.0, h.audioMsPerUnit, 1e-9)
    }

    @Test fun holdPipelinedExactTimeline() {
        // 段间并行：AR 第一段单独跑 900 ms（8 字）→ 并行时按 ×1.35 估；SoVITS 162.5 ms/字，音频 187.5 ms/字。
        // 段 2 AR 约 3524 ms 出来、SoVITS 到约 6332 ms，前面只有 1620 ms 音频 → 最早约 4712 ms 开播 → 从 2300 ms 再等 2412 ms（没到 6 s 上限）
        val h = TtsStartHold(listOf(8, 16, 16), listOf(120L, 120L, 0L), pipelined = true)
        h.arDone(0, 900)
        assertEquals(1829L, h.update(0, 2300, 1500, true, 900, 1300))
        assertEquals(118.125, h.arMsPerUnit, 1e-9)  // 2026-12-31 并行抢核系数 1.35→1.05
    }

    @Test fun holdDeviceLogCappedAtTen() {
        // f966502 真机那句（7 段）第一段送出时：已用 4969 ms，AR 段 1916 ms、SoVITS 3050 ms、音频 2240 ms。预计总音频约 29 s → 上限 10 s（旧版 6 s）
        val h = TtsStartHold(listOf(9, 18, 17, 21, 6, 19, 23), listOf(120L, 120L, 300L, 120L, 300L, 120L, 0L), pipelined = true)
        assertEquals(5031L, h.update(0, 4969, 2240, true, 1916, 3050))
        assertEquals(TtsHub.HOLD_CAP_MAX_MS, h.lastCapMs)
        // 过了上限：不再提示
        assertNull(h.update(1, 10500, 3800, true, 3700, 4900))
    }

    @Test fun holdUsesArDoneAndFastPhoneNoWait() {
        val a = TtsStartHold(listOf(10, 12, 12), listOf(120L, 120L, 0L), pipelined = true)
        a.arDone(0, 800)
        assertEquals(0L, a.update(0, 1500, 1900, true, 800, 1000))
        val withAr = a.lastRemSynthMs
        val b = TtsStartHold(listOf(10, 12, 12), listOf(120L, 120L, 0L), pipelined = true)
        b.arDone(0, 800); b.arDone(1, 1600)   // 段 2 的 AR 比估计的早出来：按真实时刻算，剩余合成更短
        assertEquals(0L, b.update(0, 1500, 1900, true, 800, 1000))
        assertTrue("${b.lastRemSynthMs} < $withAr", b.lastRemSynthMs < withAr)
    }

    @Test fun holdShortLeadThenLongSegmentWaits() {
        // 首句短块后接 30 字长段：旧版按总量线性估计说「不用等」，其实段 2 要约 8 s 才出来（首块音频只有 1.9 s）
        val h = TtsStartHold(listOf(10, 30), listOf(120L, 0L), pipelined = true)
        assertEquals(3941L, h.update(0, 1500, 1900, true, 800, 1000))
        // 下一段命中缓存就不用等
        assertEquals(0L, TtsStartHold(listOf(10, 30), listOf(120L, 0L), pipelined = true, cached = listOf(false, true)).update(0, 1500, 1900, true, 800, 1000))
    }

    @Test fun holdNoEstimateFromCacheOnly() {
        val h = TtsStartHold(listOf(10, 20), listOf(0L, 0L), pipelined = false)
        assertNull(h.update(0, 10, 1900, false, 0, 0))
    }

    @Test fun gsvThreadSplit() {
        // 8 核（SM8650 1+5+2）：段间并行 AR 2 + SoVITS 4（留出 2 个小核），串行两边都用 threads
        assertEquals(2 to 4, GsvThreads.split(8, 4, pipelined = true))
        assertEquals(2 to 4, GsvThreads.split(8, 6, pipelined = true))
        assertEquals(4 to 4, GsvThreads.split(8, 4, pipelined = false))
        assertEquals(2 to 4, GsvThreads.split(6, 4, pipelined = true))
        assertEquals(1 to 3, GsvThreads.split(4, 4, pipelined = true))
        // INT8 声码器：瓶颈在 AR，预算 ≥6 时 AR 3 + SoVITS 3
        assertEquals(3 to 3, GsvThreads.split(8, 6, pipelined = true, vitsInt8 = true))
        assertEquals(3 to 3, GsvThreads.split(6, 4, pipelined = true, vitsInt8 = true))
        assertEquals(1 to 3, GsvThreads.split(4, 4, pipelined = true, vitsInt8 = true))
        assertEquals(1 to 1, GsvThreads.split(2, 4, pipelined = true))
        // 用户 / 基准指定优先
        assertEquals(4 to 4, GsvThreads.split(8, 4, pipelined = true, userAr = 4, userVits = 4))
        assertEquals(3 to 3, GsvThreads.split(8, 4, pipelined = true, userAr = 3))
    }

    @Test fun m5ChunkHoldSlowStream() {
        // 按 f966502 基准 M5 zh-long：159 字，第一块 1381 ms，之后每 ≈363 ms 出 320 ms 音频（RTF ≈1.13）→ 卡在上限：开始出声后 15% × 31.8 s = 4.77 s
        val h = TtsChunkHold(159)
        assertEquals(2198L, h.chunk(1381, 320))          // 还估不出速度：按 RTF 1 × 余量 1.08 先估（第 3 块起改用实测）
        h.chunk(1744, 320)
        val ms = h.chunk(2107, 320)!!                    // 第 3 块：RTF (2107−1381)/640 ≈1.13，剩约 30.8 s → 要等约 6 s，被上限截到 1381+4770−2107
        assertEquals(4044L, ms)
        assertEquals(1.134, h.rtf, 1e-3)
        assertNull(h.chunk(6200, 320))                    // 过了上限
    }

    @Test fun m5ChunkHoldFastStreamOnlyMinBuffer() {
        // 出块比播放快（RTF 0.6）：只攒 0.6 s 吸收抖动
        val h = TtsChunkHold(40)
        h.chunk(1000, 320); h.chunk(1192, 320)
        assertEquals(0L, h.chunk(1384, 320))              // 已有 960 ms ≥ 600 ms，且出得比播得快
        // 段间静音不算出块速度
        val g = TtsChunkHold(40); g.chunk(1000, 320); g.chunk(1010, 300, isPause = true)
        assertEquals(1.0, g.rtf, 1e-9)
    }

    @Test fun streamPlayerUnderrunEstimate() {
        // 开始等下一块时音轨里还剩 300 ms，等了 1000 ms → 断粮约 700 ms；来得及就是 0
        assertEquals(700L, TtsStreamPlayer.underrunMs(300, 1000))
        assertEquals(0L, TtsStreamPlayer.underrunMs(300, 200))
        assertEquals(500L, TtsStreamPlayer.underrunMs(-5, 500))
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

    /** ff71b59 真机日志（INT8，7 段长文）：旧估法第一段后等 6.4 s（实际 RTF≈0.9，最多只需约 1 s）。知道 AR 循环耗时后按「每段固定开销 + 每字」估 */
    @org.junit.Test fun startHoldUsesArLoop() {
        val u = listOf(9, 18, 17, 21, 6, 18, 23); val p = List(7) { 300L }
        val old = TtsStartHold(u, p, pipelined = true).also { it.arDone(0, 2318) }.update(0, 3554, 2680, true, 2314, 1234)!!
        val h = TtsStartHold(u, p, pipelined = true).also { it.arDone(0, 2318) }
        val now = h.update(0, 3554, 2680, true, 2314, 1234, arLoopMs = 1648)!!
        org.junit.Assert.assertTrue("old=$old now=$now", now < old && now <= 3000)
        org.junit.Assert.assertEquals(666.0, h.arFixedMs, 0.5)
    }
}
