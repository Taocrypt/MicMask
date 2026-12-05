package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ShortRing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** rt-overload（2026-12-03）：输入排队上限、NPU 灰区退路、ADPF 目标、汇总标签 */
class RtOverloadTest {
    private val sr = 48_000
    private val block = 14_400   // 300 ms

    @Test fun inputCapDecision() {
        val limit = RvcInputCap.limitSamples(block)
        assertEquals(21_600, limit)                                         // 1.5 块 = 450 ms
        assertEquals(0, RvcInputCap.drop(limit, block, sr, 5_000))           // 正好在上限：不丢
        assertEquals(block, RvcInputCap.drop(limit + 1, block, sr, 5_000))   // 超一点：丢 1 块，剩 0.5 块
        assertEquals(0, RvcInputCap.drop(block * 3, block, sr, 1_999))       // 开局 2 s 宽限
        assertEquals(2 * block, RvcInputCap.drop(block * 3 + block / 5, block, sr, 5_000))   // 3.2 块：丢 2 块，剩 1.2 块
        assertEquals(0, RvcInputCap.drop(block * 10, 0, sr, 5_000))
        // 500 ms 块：上限 750 ms
        assertEquals(24_000 * 3 / 2, RvcInputCap.limitSamples(24_000))
        // 剩下的样本总要够接缝两边各 10 ms 淡入淡出
        for (q in limit + 1..limit + 3 * block step 997) {
            val d = RvcInputCap.drop(q, block, sr, 5_000)
            assertTrue(d > 0 && d % block == 0 && q - d >= 2 * sr * RvcInputCap.FADE_MS / 1000 && q - d <= limit)
        }
    }

    @Test fun spliceOutKeepsHeadAndFades() {
        val ring = ShortRing(64)
        // 先写再读一部分，让读指针不在 0，覆盖环绕
        ring.write(ShortArray(40) { 1 }, 0, 40); ring.read(ShortArray(40), 0, 40)
        val src = ShortArray(40) { (1000 + it).toShort() }
        ring.write(src, 0, 40)
        assertEquals(20, ring.spliceOut(keepHead = 4, drop = 20, fade = 4))
        assertEquals(20, ring.size()); assertEquals(20L, ring.trimmedSamples); assertEquals(0L, ring.overwrittenSamples)
        val out = ShortArray(20); ring.read(out, 0, 20)
        // 头 4 个是原来的 0..3，按 4/5、3/5、2/5、1/5 淡出
        for (i in 0 until 4) assertEquals(((1000 + i) * (4 - i) / 5).toShort(), out[i])
        // 接缝后是原来的 24..27，按 1/5..4/5 淡入，之后原样
        for (i in 0 until 4) assertEquals(((1024 + i) * (i + 1) / 5).toShort(), out[4 + i])
        for (i in 8 until 20) assertEquals((1020 + i).toShort(), out[i])
        // 样本不够时不动
        val small = ShortRing(16); small.write(ShortArray(10), 0, 10)
        assertEquals(0, small.spliceOut(4, 8, 4)); assertEquals(10, small.size())
    }

    /** 过载模拟：采集实时到达、推理每块 400 ms（块长 300 ms）。没有上限时积压线性增长直到 3 s 录音环被覆盖；有上限时积压被压在上限以内 */
    @Test fun capBoundsBacklogUnderOverload() {
        fun run(cap: Boolean): Pair<Int, Long> {
            val ring = ShortRing(sr * 3)
            val hop = 480            // 录音每 10 ms 写一次
            var procFreeAt = 0L      // 推理空闲时刻（ms）
            var maxQueued = 0
            var t = 0L
            var pending = 0          // 拉到手、还没凑够一块的样本
            while (t < 60_000) {
                ring.write(ShortArray(hop) { 100 }, 0, hop)
                t += 10
                if (t >= procFreeAt) {
                    // 推理空了才拉下一块（背压）
                    val need = block - pending
                    pending += ring.read(ShortArray(need), 0, need)
                    if (pending == block) {
                        pending = 0
                        if (cap) {
                            val d = RvcInputCap.drop(ring.size(), block, sr, t)
                            if (d > 0) ring.spliceOut(sr / 100, d, sr / 100)
                        }
                        procFreeAt = t + 400
                    }
                }
                if (t > 2_000) maxQueued = maxOf(maxQueued, ring.size())
            }
            return maxQueued to ring.overwrittenSamples
        }
        val (rawMax, rawLost) = run(false)
        val (capMax, capLost) = run(true)
        assertTrue("无上限应当被覆盖：$rawLost", rawLost > 0 && rawMax >= sr * 3 - 480)
        assertEquals(0L, capLost)
        // 上限 450 ms + 一次推理期间（400 ms）新到的录音
        assertTrue("有上限时最大积压 ${capMax * 1000 / sr}ms", capMax <= RvcInputCap.limitSamples(block) + sr * 400 / 1000 + 480)
    }

    @Test fun npuGreyFallback() {
        assertEquals(RvcNpuGrey.Choice.NOT_GREY, RvcNpuGrey.choose(null, 100, 150, 300, false))
        assertEquals(RvcNpuGrey.Choice.NOT_GREY, RvcNpuGrey.choose(14.9, 100, 150, 300, false))   // < 15 维持原逻辑
        assertEquals(RvcNpuGrey.Choice.NOT_GREY, RvcNpuGrey.choose(20.0, 100, 150, 300, false))   // ≥ 20 本来就通过
        assertEquals(RvcNpuGrey.Choice.NEON, RvcNpuGrey.choose(17.2, 225, 150, 300, false))       // 75% 以内
        assertEquals(RvcNpuGrey.Choice.ORT, RvcNpuGrey.choose(17.2, 226, 150, 300, false))
        assertEquals(RvcNpuGrey.Choice.ORT, RvcNpuGrey.choose(17.2, null, 150, 300, false))       // NEON 没准备成
        assertEquals(RvcNpuGrey.Choice.NEON, RvcNpuGrey.choose(15.0, 120, 150, 300, true))        // 串行 270 ≤ 90%
        assertEquals(RvcNpuGrey.Choice.ORT, RvcNpuGrey.choose(15.0, 121, 150, 300, true))
        assertEquals(RvcNpuGrey.Choice.ORT, RvcNpuGrey.choose(17.0, 0, 150, 300, false))           // 没测出耗时
        assertEquals(RvcNpuGrey.Choice.NOT_GREY, RvcNpuGrey.choose(Double.NaN, 100, 150, 300, false))
    }

    @Test fun adpfTargetAndLabels() {
        assertEquals(150_000_000L, RvcAdpf.targetNs(250, true))
        assertEquals(180_000_000L, RvcAdpf.targetNs(300, true))
        assertEquals(300_000_000L, RvcAdpf.targetNs(300, false))
        assertEquals(300_000_000L, RvcAdpf.targetNs(500, true))
        assertEquals("块长×60%", RvcAdpf.label(true))
        assertEquals(0L, RvcAdpf.targetNs(0, true))
        assertEquals("NPU", rvcBackendLabel("NPU", false, "atri48_stream_qdq.onnx"))
        assertEquals("NEON fp16", rvcBackendLabel("NEON", false, "atri48_stream_qdq.onnx"))
        assertEquals("ORT int8 整图", rvcBackendLabel("NEON", true, "atri48_stream_b50_qdq.onnx"))   // 天玑试跑常驻 ORT
        assertEquals("ORT int8 整图", rvcBackendLabel(null, false, "atri48_stream_qdq.onnx"))
        assertEquals("ORT 整图", rvcBackendLabel(null, false, "atri48_stream_fp32.onnx"))
        assertEquals("cpu3-5 1612/1612 cpu6 1708/2400 cpu7 ?/?",
            CpuFreq.group(listOf(3 to "1612/1612", 4 to "1612/1612", 5 to "1612/1612", 6 to "1708/2400", 7 to "?/?")))
        assertEquals("?", CpuFreq.group(emptyList()))
    }
}
