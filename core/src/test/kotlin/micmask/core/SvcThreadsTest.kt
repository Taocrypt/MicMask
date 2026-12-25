package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 阶段 B6 / S0：SVC 引擎 CPU 线程（自动 / 2 / 4 / 6）的挑核与 ORT 绑核串 */
class SvcThreadsTest {
    // 骁龙 8 Gen 3（SM8650）：cpu0-1 小核 2.27 GHz，cpu2-4 中核 2.96，cpu5-6 3.15，cpu7 超大核 3.3
    private val sm8650 = mapOf(0 to 2265600L, 1 to 2265600L, 2 to 2956800L, 3 to 2956800L, 4 to 2956800L,
        5 to 3148800L, 6 to 3148800L, 7 to 3302400L)

    @Test fun clampOnlyKnownChoices() {
        assertEquals(0, SvcThreads.clamp(0)); assertEquals(4, SvcThreads.clamp(4)); assertEquals(6, SvcThreads.clamp(6))
        assertEquals(0, SvcThreads.clamp(3)); assertEquals(0, SvcThreads.clamp(8)); assertEquals(0, SvcThreads.clamp(-1))
    }

    @Test fun fastestPicksHighestFrequency() {
        assertEquals(listOf(6, 7), SvcThreads.fastest(sm8650, 2))
        assertEquals(listOf(4, 5, 6, 7), SvcThreads.fastest(sm8650, 4))   // 同频按编号大的优先
        assertEquals(listOf(2, 3, 4, 5, 6, 7), SvcThreads.fastest(sm8650, 6))
        assertEquals(listOf(0, 1), SvcThreads.fastest(mapOf(0 to 1L, 1 to 1L), 6))   // 核不够：有几个给几个
        assertEquals(emptyList<Int>(), SvcThreads.fastest(emptyMap(), 4))
    }

    @Test fun affinityStringIsOneBasedPerWorker() {
        // n 个线程 = 调用线程 + n−1 个 worker；每个 worker 都允许在这几个核上跑，编号从 1 起
        assertEquals("7,8;7,8;7,8", SvcThreads.affinity(listOf(6, 7), 4))
        assertEquals("1", SvcThreads.affinity(listOf(0), 2))
        assertNull(SvcThreads.affinity(listOf(6, 7), 1))
        assertNull(SvcThreads.affinity(emptyList(), 4))
    }

    @Test fun kindLabels() {
        assertEquals("大核2", SvcThreads.kind(listOf(6, 7), sm8650, listOf(5, 6, 7)))
        assertEquals("大核3+中核1", SvcThreads.kind(listOf(4, 5, 6, 7), sm8650, listOf(5, 6, 7)))
        assertEquals("大核1+中核3+小核2", SvcThreads.kind((2..7).toList() - listOf(5, 6) + listOf(0, 1), sm8650, listOf(7)))
        // 没有大核判定时按频率
        assertEquals("大核1+中核1", SvcThreads.kind(listOf(6, 7), sm8650, emptyList()))
        assertEquals("未知", SvcThreads.kind(emptyList(), sm8650, emptyList()))
    }
}
