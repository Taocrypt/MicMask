package com.taocrypt.micmask

import micmask.core.AffinityScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** fb-0612-timbre（vivo V2207A 天玑，cpu7 常被系统暂停）：绑大核与性能测试线程上限不受核暂停影响 */
class CpuPauseTest {
    /** 模拟内核：sched_setaffinity 存写入值，sched_getaffinity 读回 写入值 ∩ 活动核 */
    private class Kernel(var mask: Set<Int>, var active: Set<Int>) {
        val writes = mutableListOf<Set<Int>>()
        fun read(): Set<Int> = mask intersect active
        fun write(m: Set<Int>): Boolean { writes += m; if ((m intersect active).isEmpty()) return false; mask = m; return true }
    }

    private fun <T> run(k: Kernel, target: Set<Int>, errors: MutableList<String>, observed: MutableList<Set<Int>?>, work: () -> T): T =
        AffinityScope.run(target, { k.read() }, { k.write(it) }, { observed += it }, { errors += it }, work)

    @Test fun effectiveTargetUsesIntersection() {
        assertEquals(setOf(4, 5, 6), AffinityScope.effectiveTarget(setOf(4, 5, 6, 7), (0..6).toSet()))
        assertEquals(setOf(4, 5, 6, 7), AffinityScope.effectiveTarget(setOf(4, 5, 6, 7), (0..7).toSet()))
        assertNull(AffinityScope.effectiveTarget(setOf(4, 5, 6, 7), (0..4).toSet()))   // 交集只有 1 核
        assertNull(AffinityScope.effectiveTarget(setOf(4, 5), null))
    }

    /** 核掩码 [0–6]（cpu7 被暂停）、目标 [4–7] → 绑 [4,5,6]，不记失败，恢复回 [0–6] */
    @Test fun pausedCoreStillBindsRest() {
        val k = Kernel((0..7).toSet(), (0..6).toSet())
        val errors = mutableListOf<String>(); val observed = mutableListOf<Set<Int>?>()
        val inside = run(k, setOf(4, 5, 6, 7), errors, observed) { k.read() }
        assertEquals(setOf(4, 5, 6), inside)
        assertEquals(setOf(4, 5, 6), observed.single())
        assertTrue(errors.toString(), errors.isEmpty())
        assertEquals((0..6).toSet(), k.read())
    }

    /** 绑上 [4–7] 后 cpu7 被暂停：恢复读回 原掩码 ∩ 活动核 = [0–6] 也算成功 */
    @Test fun restoreToleratesCorePausedMidway() {
        val k = Kernel((0..7).toSet(), (0..7).toSet())
        val errors = mutableListOf<String>(); val observed = mutableListOf<Set<Int>?>()
        run(k, setOf(4, 5, 6, 7), errors, observed) { k.active = (0..6).toSet() }
        assertEquals(setOf(4, 5, 6, 7), observed.single())
        assertTrue(errors.toString(), errors.isEmpty())
        assertEquals((0..6).toSet(), k.read())
        assertEquals((0..7).toSet(), k.mask)
    }

    /** 正常机型（没有核被暂停）行为不变：绑目标、恢复原掩码、无失败 */
    @Test fun normalUnchanged() {
        val k = Kernel((0..7).toSet(), (0..7).toSet())
        val errors = mutableListOf<String>(); val observed = mutableListOf<Set<Int>?>()
        run(k, setOf(4, 5, 6, 7), errors, observed) { assertEquals(setOf(4, 5, 6, 7), k.read()) }
        assertEquals(listOf(setOf(4, 5, 6, 7), (0..7).toSet()), k.writes)
        assertTrue(errors.isEmpty())
    }

    @Test fun acceptedNeedsWriteAndSubset() {
        assertTrue(AffinityScope.accepted(setOf(4, 5, 6, 7), true, setOf(4, 5, 6), 2))
        assertFalse(AffinityScope.accepted(setOf(4, 5, 6, 7), false, setOf(4, 5, 6), 2))
        assertFalse(AffinityScope.accepted(setOf(4, 5, 6, 7), true, setOf(4), 2))
        assertFalse(AffinityScope.accepted(setOf(4, 5, 6, 7), true, setOf(3, 4, 5), 2))
        assertTrue(AffinityScope.accepted(setOf(4, 5), false, setOf(4, 5), 2))
    }

    /** cpu7 离线时 /proc/cpuinfo 没有它的 CPU part：从同一频率策略借，大核仍是 4 个 */
    @Test fun offlineCoreBorrowsPartFromPolicy() {
        val khz = (0..3).associateWith { 2_000_000L } + (4..7).associateWith { 2_850_000L }
        val parts = (0..3).associateWith { 0xd05 } + (4..6).associateWith { 0xd41 }
        val group = (0..3).associateWith { "policy0" } + (4..7).associateWith { "policy4" }
        val little = setOf(0xd03, 0xd04, 0xd05, 0xd46, 0xd80, 0xd01, 0x801, 0x803, 0x805)
        // 不借：微架构读不全 → 退回频率规则，A55 也 ≥ 1.8 GHz → 分不出大小核
        assertTrue(RvcDefaultPin.legacyBig(khz, parts, little).isEmpty())
        val filled = RvcDefaultPin.fillParts(khz.keys, parts, group)
        assertEquals(0xd41, filled[7])
        assertEquals(listOf(4, 5, 6, 7), RvcDefaultPin.legacyBig(khz, filled, little).sorted())
        // 借不到（没有分组）就保持缺失
        assertFalse(7 in RvcDefaultPin.fillParts(khz.keys, parts, emptyMap()))
    }

    /** 手动 8/8 超限：基线按引擎实际会跑的线程（4 大核 → 3/2），不再是 99999 */
    @Test fun overLimitBaselineIsEngineThreads() {
        val t = RvcDefaultPin.benchBaseThreads(8, 8, LiveRvc.FEAT_THREADS, LiveRvc.SYN_THREADS, 4, 8)
        assertEquals(RvcDefaultPin.threads(8, 8, LiveRvc.FEAT_THREADS, LiveRvc.SYN_THREADS, 4), t)
        assertEquals(5, t.feat + t.syn)
        assertFalse(t.serial)
        // 不绑大核：按核心数截断
        val u = RvcDefaultPin.benchBaseThreads(8, 8, LiveRvc.FEAT_THREADS, LiveRvc.SYN_THREADS, 0, 8)
        assertEquals(8, u.feat + u.syn)
        assertEquals(RvcDefaultPin.Threads(2, 2, false), RvcDefaultPin.benchBaseThreads(2, 2, LiveRvc.FEAT_THREADS, LiveRvc.SYN_THREADS, 0, 8))
    }
}
