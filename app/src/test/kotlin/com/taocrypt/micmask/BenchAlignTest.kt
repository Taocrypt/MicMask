package com.taocrypt.micmask

import micmask.core.CpuPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 性能测试 / 自动配置与「默认绑大核」恢复、ai_pin 语义、echo-opt 改动对齐 */
class BenchAlignTest {
    private val pinned = RvcDefaultPin.Plan(listOf(4, 5, 6, 7), "绑大核")
    private val none = RvcDefaultPin.Plan(emptyList(), "天玑机型交系统调度")

    @Test fun baselineOnlyWhenDefaultPinIsExpressible() {
        // 4 大核、默认 3/4：alpha.27 规则串行 4/4
        assertEquals(RvcDefaultPin.Threads(4, 4, true), RvcDefaultPin.calBaseline(pinned, listOf(7, 6, 5, 4), 3, 4, 3, 4))
        // 6 大核、默认 3/4：合计 7 ≤ 6+1，并行照用
        val six = RvcDefaultPin.Plan(listOf(2, 3, 4, 5, 6, 7), "绑大核")
        assertEquals(RvcDefaultPin.Threads(3, 4, false), RvcDefaultPin.calBaseline(six, (2..7).toList(), 3, 4, 3, 4))
        // 手动 4/4 在 4 大核上按比例降到 5 线程并行
        assertEquals(RvcDefaultPin.Threads(3, 2, false), RvcDefaultPin.calBaseline(pinned, listOf(4, 5, 6, 7), 4, 4, 3, 4))
        // 天玑 / 不绑核：没有基线（系统调度本来就在候选里）；大核与 FAST 核心组不同：无法精确复现
        assertNull(RvcDefaultPin.calBaseline(none, listOf(4, 5, 6, 7), 3, 4, 3, 4))
        assertNull(RvcDefaultPin.calBaseline(pinned, listOf(6, 7), 3, 4, 3, 4))
    }

    @Test fun oldBenchComparesSerialBaselineFairly() {
        // 串行基线（特征 120 + 合成 150 = 270 ms/块）不能按并行的 150 ms 算
        assertEquals(270, RvcDefaultPin.benchCost(120, 150, serial = true))
        assertEquals(150, RvcDefaultPin.benchCost(120, 150, serial = false))
        // 并行 2/2：特征 140、合成 180 → 180 ms/块，比串行基线 270 快，应当胜出；以前按 max 比较 150 < 180 会留在基线
        assertTrue(RvcDefaultPin.benchBetter(180, 320, 270, 270))
        assertFalse(RvcDefaultPin.benchBetter(180, 320, 150, 270))
        // 相差 5 ms 内看合计
        assertTrue(RvcDefaultPin.benchBetter(152, 250, 150, 270))
        assertFalse(RvcDefaultPin.benchBetter(152, 268, 150, 270))
    }

    @Test fun calibrationIncludesDefaultPinBaseline() {
        val model = "micmask_stream_qdq.onnx"
        val anchors = RvcTuning.anchors(listOf(model), false, 8)
        val t = RvcDefaultPin.Threads(4, 4, true)
        val log = mutableListOf<String>()
        val quickSeen = mutableListOf<RvcProfile>()
        fun good(p: RvcProfile, lag: Long) = RvcReplay(24, 24, 24L * p.blockMs, lag / 2, lag, 40, 0, 0, "simulated",
            23L * p.blockMs, pendingAtMixerP95Ms = p.blockMs + lag + 40)
        val isBase = { p: RvcProfile -> p.placement == CpuPolicy.FAST && p.serial && p.featThreads == 4 && p.synThreads == 4 }
        val m = RvcTuning.run(anchors, 8, 4, null,
            quickTrial = { p -> quickSeen += p; if (isBase(p)) RvcQuick(100, 120) else RvcQuick(140, 200) },
            replayTrial = { p -> good(p, if (isBase(p)) 60 else 200) },
            cancelled = { false }, log = { log += it }, defaultPin = t)
        assertTrue(quickSeen.any(isBase))
        assertTrue(m.replay.keys.any(isBase))
        assertTrue(RvcTuning.winner(m.replay)!!.let(isBase))
        assertTrue(log.any { it.startsWith("RVC-CAL baseline") })
        // 不传基线（天玑 / 不绑核）时行为不变：不出现 FAST 4/4 串行的基线日志
        val log2 = mutableListOf<String>()
        RvcTuning.run(anchors, 8, 0, null, quickTrial = { RvcQuick(140, 200) }, replayTrial = { p -> good(p, 100) },
            cancelled = { false }, log = { log2 += it })
        assertFalse(log2.any { it.startsWith("RVC-CAL baseline") })
        // 基线初筛就超时（负载 > 1）不强塞进回放
        val slow = RvcTuning.baseline(anchors.associateWith { RvcQuick(140, 200) }, t)!!
        val q = anchors.associateWith { RvcQuick(140, 200) } + (slow to RvcQuick(300, 300))
        assertEquals(RvcTuning.finalists(q, 8), RvcTuning.finalists(q, 8, slow))
    }

    @Test fun calibrationIdentity() {
        val base = RvcCalSettings.of(0, 3, 4, true, 0.3f, 0)
        // 检索比例、音高算法（FCPE 位）不作废配置；检索开关、线程、绑核、声码器会
        assertEquals(base, RvcCalSettings.of(0, 3, 4, true, 0.75f, LiveRvc.FCPE_FLAG))
        assertEquals(base, RvcCalSettings.of(0, 3, 4, true, 0.75f, LiveRvc.ASTRA_FLAG))
        assertNotEquals(base, RvcCalSettings.of(0, 3, 4, true, 0f, 0))
        assertNotEquals(base, RvcCalSettings.of(0, 3, 3, true, 0.3f, 0))
        assertNotEquals(base, RvcCalSettings.of(0, 3, 4, false, 0.3f, 0))
        assertNotEquals(base, RvcCalSettings.of(0, 3, 4, true, 0.3f, 2))
        // 不含 App 安装时间等每次升级都变的东西：同样的设置得到同样的身份
        assertEquals(base, RvcCalSettings.of(0, 3, 4, true, 0.3f, 0))
        // 平时绑大核的机型换测速口径，天玑 / 不绑核保持原口径
        assertEquals(RvcTuner.CAL_LOGIC, RvcTuner.calLogic(false))
        assertNotEquals(RvcTuner.CAL_LOGIC, RvcTuner.calLogic(true))
    }
}
