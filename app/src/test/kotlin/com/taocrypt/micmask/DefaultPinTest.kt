package com.taocrypt.micmask

import micmask.core.readCpuTopology
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 无测速配置时的「推理绑大核」决策（恢复 alpha.27 行为） */
class DefaultPinTest {
    private val little = setOf(0xd03, 0xd04, 0xd05, 0xd46, 0xd80, 0xd01, 0x801, 0x803, 0x805)
    private val big = listOf(7, 4, 5, 6)

    private fun plan(mediaTek: Boolean = false, measured: Boolean = false, pinBig: Boolean = true,
                     shell: Boolean = true, jni: Boolean = true, cores: List<Int> = big) =
        RvcDefaultPin.plan(mediaTek, measured, pinBig, shell, jni) { cores }

    @Test fun snapdragonDefaultPinsBigCores() {
        val p = plan()
        assertTrue(p.pinned)
        assertEquals(listOf(4, 5, 6, 7), p.cores)
    }

    @Test fun otherPathsKeepSystemScheduling() {
        assertFalse(plan(pinBig = false).pinned)
        assertFalse(plan(mediaTek = true).pinned)
        assertFalse(plan(measured = true).pinned)
        assertFalse(plan(mediaTek = true, measured = true).pinned)
        assertFalse(plan(shell = false).pinned)
        assertFalse(plan(jni = false).pinned)
        assertFalse(plan(cores = listOf(7)).pinned)
        assertFalse(plan(cores = emptyList()).pinned)
    }

    @Test fun cpuListIsNotReadWhenNotNeeded() {
        var read = false
        RvcDefaultPin.plan(true, false, true, true, true) { read = true; big }
        RvcDefaultPin.plan(false, true, true, true, true) { read = true; big }
        RvcDefaultPin.plan(false, false, false, true, true) { read = true; big }
        assertFalse(read)
    }

    @Test fun legacyBigCoresMatchAlpha27() {
        // 骁龙 8 Gen 2：1×X3 + 2×A715 + 2×A710 + 3×A510
        val khz = mapOf(0 to 2_016_000L, 1 to 2_016_000L, 2 to 2_016_000L, 3 to 2_803_000L, 4 to 2_803_000L,
            5 to 2_803_000L, 6 to 2_803_000L, 7 to 3_187_000L)
        val parts = mapOf(0 to 0xd46, 1 to 0xd46, 2 to 0xd46, 3 to 0xd4d, 4 to 0xd4d, 5 to 0xd47, 6 to 0xd47, 7 to 0xd4e)
        assertEquals(listOf(3, 4, 5, 6, 7), RvcDefaultPin.legacyBig(khz, parts, little).sorted())
        // 全是性能核（如骁龙 8 Elite）：不绑
        val elite = (0..7).associateWith { if (it < 6) 3_532_000L else 4_320_000L }
        assertTrue(RvcDefaultPin.legacyBig(elite, (0..7).associateWith { 0x001 }, little).isEmpty())
        // 读不到 CPU part：按频率，低于 1.8 GHz 且低于最高频 70% 的算小核
        assertEquals(listOf(3, 4, 5, 6, 7), RvcDefaultPin.legacyBig(khz.mapValues { if (it.key < 3) 1_800_000L - 1 else it.value }, emptyMap(), little).sorted())
        assertTrue(RvcDefaultPin.legacyBig((0..7).associateWith { 2_000_000L }, emptyMap(), little).isEmpty())
    }

    @Test fun aggressiveUsesOnlineAllowedCoresWhenEveryCoreIsPerformance() {
        val freqs = (0..7).associateWith { if (it < 6) 3_500_000L else 4_300_000L }
        val legacy = RvcDefaultPin.legacyBig(freqs, freqs.keys.associateWith { 0x001 }, little)
        assertTrue(legacy.isEmpty())
        val full = readCpuTopology(freqs.keys, emptyList(), { if (it == "online") "0-7" else null }) { null }
        assertEquals(4 to 4, RvcSched.aggressiveThreads(full, legacy))
        val restricted = readCpuTopology(setOf(1, 2, 4, 6, 7), emptyList(), { if (it == "online") "0-5,7" else null }) { null }
        assertEquals(2 to 2, RvcSched.aggressiveThreads(restricted, legacy))
        val active = readCpuTopology(null, emptyList(), { null }) { setOf(3, 4, 5) }
        assertEquals(2 to 1, RvcSched.aggressiveThreads(active, legacy))
    }

    @Test fun aggressiveKeepsTheMixedCoreBudgetAndConservativeUnknownFallback() {
        val all = (0..7).toSet()
        val mixed = readCpuTopology(all, emptyList(), { if (it == "online") "0-7" else null }) { null }
        assertEquals(2 to 2, RvcSched.aggressiveThreads(mixed, big))
        val unknownOnline = readCpuTopology(all, emptyList(), { null }) { null }
        val unknownAllowed = readCpuTopology(null, emptyList(), { if (it == "online") "0-7" else null }) { null }
        assertEquals(1 to 1, RvcSched.aggressiveThreads(unknownOnline, emptyList()))
        assertEquals(1 to 1, RvcSched.aggressiveThreads(unknownAllowed, emptyList()))
    }

    @Test fun threadsFollowAlpha27() {
        // 默认 3/4，5 个大核：合计 7 > 6 → 串行 5/5
        assertEquals(RvcDefaultPin.Threads(5, 5, true), RvcDefaultPin.threads(3, 4, 3, 4, 5))
        // 默认 3/4，6 个大核：合计 7 ≤ 7 → 照用并行
        assertEquals(RvcDefaultPin.Threads(3, 4, false), RvcDefaultPin.threads(3, 4, 3, 4, 6))
        // 手动 4/4，4 个大核：降到合计 5 仍并行
        assertEquals(RvcDefaultPin.Threads(3, 2, false), RvcDefaultPin.threads(4, 4, 3, 4, 4))
        // 手动 2/2：照用
        assertEquals(RvcDefaultPin.Threads(2, 2, false), RvcDefaultPin.threads(2, 2, 3, 4, 4))
    }
}
