package com.taocrypt.micmask.inject

import com.taocrypt.micmask.inject.BtMicPolicy.Kind
import com.taocrypt.micmask.inject.BtMicPolicy.SilAct
import com.taocrypt.micmask.inject.BtMicPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtMicPolicyTest {
    @Test fun appliesOnlyForBtChannelBtDeviceSdk31() {
        assertTrue(BtMicPolicy.applies(3, 7, 31, false))
        assertTrue(BtMicPolicy.applies(3, 26, 36, false))
        assertTrue(BtMicPolicy.applies(3, 33, 37, false))
        assertFalse(BtMicPolicy.applies(3, 7, 30, false))     // SDK < 31 维持旧路径
        assertFalse(BtMicPolicy.applies(0, 7, 34, false))     // 「自动」不受影响
        assertFalse(BtMicPolicy.applies(3, 15, 34, false))    // 机身麦
        assertFalse(BtMicPolicy.applies(3, 7, 34, true))      // 本次已回退
        assertTrue(BtMicPolicy.sourceLocked(3, 34, false, true))
        assertFalse(BtMicPolicy.sourceLocked(3, 34, false, false))
        assertFalse(BtMicPolicy.sourceLocked(3, 30, false, true))
    }

    /** r303b：开关「蓝牙麦用通话录音（源 7）」关 → applies / sourceLocked 恒 false（走 r303 之前的旧逻辑），类型回到基线 {7, 26} */
    @Test fun bt7SwitchOffMeansBaseline() {
        assertFalse(BtMicPolicy.applies(3, 7, 34, false, bt7 = false))
        assertFalse(BtMicPolicy.applies(3, 26, 37, false, bt7 = false))
        assertFalse(BtMicPolicy.sourceLocked(3, 34, false, true, bt7 = false))
        assertTrue(BtMicPolicy.applies(3, 7, 34, false, bt7 = true))
        assertTrue(BtMicPolicy.sourceLocked(3, 34, false, true, bt7 = true))
        assertEquals(setOf(7, 26), BtMicPolicy.inTypes(false))
        assertEquals(setOf(7, 26, 33), BtMicPolicy.inTypes(true))
        // 关时状态机一直是 OFF：首帧 / 读不到数据的阈值、全 0 提示、A1 都照旧
        val p = BtMicPolicy()
        assertEquals(1500L, p.firstFrameTimeoutMs(1500L)); assertEquals(600L, p.noDataMs(600L))
        assertFalse(p.quietZero); assertTrue(p.fastSilenceAllowed()); assertEquals(SilAct.NORMAL, p.onSilenced())
    }

    /** 就绪等待：每 50 ms 轮询，就绪后再 500 ms；3 s 没就绪也开录 */
    @Test fun readyWait() {
        assertEquals(50L, BtMicPolicy.readyNext(0, -1))
        assertEquals(50L, BtMicPolicy.readyNext(2900, -1))
        assertEquals(20L, BtMicPolicy.readyNext(2980, -1))
        assertTrue(BtMicPolicy.readyNext(3000, -1) <= 0)
        assertEquals(500L, BtMicPolicy.readyNext(300, 300))
        assertEquals(100L, BtMicPolicy.readyNext(700, 300))
        assertTrue(BtMicPolicy.readyNext(800, 300) <= 0)
        // 模拟循环：第 7 次轮询（350 ms）就绪 → 共等 850 ms
        var el = 0L; var at = -1L; var n = 0
        while (true) { if (at < 0 && el >= 330) at = el; val s = BtMicPolicy.readyNext(el, at); if (s <= 0) break; el += s; n++ }
        assertEquals(850L, el)
    }

    @Test fun lazySwitchWaitsReadyPlus500Max3s() {
        assertFalse(BtMicPolicy.lazySwitchNow(400, 100))
        assertTrue(BtMicPolicy.lazySwitchNow(600, 100))
        assertFalse(BtMicPolicy.lazySwitchNow(2999, -1))
        assertTrue(BtMicPolicy.lazySwitchNow(3000, -1))
    }

    @Test fun pickCommPrefersMediaAddressThenLeThenSco() {
        val car = BtMicPolicy.Dev(1, 7, "AA:AA")
        val buds = BtMicPolicy.Dev(2, 7, "BB:BB")
        val le = BtMicPolicy.Dev(3, 26, "CC:CC")
        val hear = BtMicPolicy.Dev(4, 33, "DD:DD")
        val spk = BtMicPolicy.Dev(5, 2, "")
        assertEquals(buds, BtMicPolicy.pickComm(listOf(spk, car, buds, le), listOf("bb:bb")))
        assertEquals(le, BtMicPolicy.pickComm(listOf(spk, car, buds, le), emptyList()))
        assertEquals(hear, BtMicPolicy.pickComm(listOf(car, hear), listOf("")))
        assertEquals(car, BtMicPolicy.pickComm(listOf(spk, car, buds), listOf("ZZ")))
        assertNull(BtMicPolicy.pickComm(listOf(spk), emptyList()))
        // 输入设备跟通信设备同一副
        assertEquals(buds, BtMicPolicy.pickInput(listOf(car, buds), buds))
        assertEquals(le, BtMicPolicy.pickInput(listOf(car, le), BtMicPolicy.Dev(9, 26, "")))
        assertTrue(BtMicPolicy.needsPrimer(26) && BtMicPolicy.needsPrimer(33) && !BtMicPolicy.needsPrimer(7))
    }

    /** WAIT → 第一块非零 → LIVE，事件带耗时与首帧时刻 */
    @Test fun waitToLive() {
        val p = BtMicPolicy()
        assertEquals(State.OFF, p.state)
        assertFalse(p.quietZero)
        p.onOpen(1000)
        assertEquals(State.WAIT, p.state); assertTrue(p.quietZero)
        assertEquals(BtMicPolicy.TEXT_WAIT, p.statusText())
        assertEquals(Kind.NONE, p.onPoll(1500).kind)                 // 空帧
        assertEquals(Kind.NONE, p.onFrames(2700, false).kind)        // 全 0
        val e = p.onFrames(3500, true)
        assertEquals(Kind.LIVE, e.kind); assertEquals(2500L, e.ms); assertEquals(1700L, e.firstFrameMs); assertEquals(1, e.zeroBlocks)
        assertEquals(State.LIVE, p.state); assertTrue(p.quietZero); assertNull(p.statusText())
        // LIVE 段全 0 不出事件
        assertEquals(Kind.NONE, p.onFrames(20_000, false).kind)
    }

    /** 首次 WAIT 超 8 s：一帧都没有 → 回退（之后 FAIL 不再进 WAIT）；有帧全 0 → 只提示 */
    @Test fun firstWaitTimeoutFallsBack() {
        val p = BtMicPolicy()
        p.onOpen(0)
        assertEquals(Kind.NONE, p.onPoll(7999).kind)
        val e = p.onPoll(8000)
        assertEquals(Kind.FALLBACK, e.kind)
        assertTrue(e.what.startsWith("空帧"))
        assertEquals(State.FAIL, p.state)
        p.onOpen(9000); assertEquals(State.FAIL, p.state)
        val q = BtMicPolicy(); q.onOpen(0); q.onFrames(2000, false)
        val e2 = q.onFrames(8100, false)
        // 用户 12-29：有帧全 0 不回退，只提示一次，继续 WAIT；读到非零转 LIVE
        assertEquals(Kind.ZERO_HINT, e2.kind); assertTrue(e2.what.startsWith("全 0"))
        assertEquals(State.WAIT, q.state)
        assertEquals(Kind.NONE, q.onFrames(20000, false).kind)
        assertEquals(Kind.LIVE, q.onFrames(21000, true).kind)
        q.reset(); assertEquals(State.OFF, q.state)
    }

    /** LIVE 过以后的重建超时：不回退，按 LIVE 继续 */
    @Test fun rebuildAfterLiveTimeoutKeeps() {
        val p = BtMicPolicy()
        p.onOpen(0); p.onFrames(3000, true)
        p.onOpen(10_000)
        assertEquals(State.WAIT, p.state)
        assertEquals(Kind.TIMEOUT_KEEP, p.onPoll(18_000).kind)
        assertEquals(State.LIVE, p.state)
    }

    /** 按需占用切到蓝牙：2 s 全 0 只记一次日志，8 s 不回退 */
    @Test fun lazySwitchLogsAt2sNoFallback() {
        val p = BtMicPolicy()
        p.onLazySwitch(0)
        assertTrue(p.lazyWait)
        assertEquals(Kind.NONE, p.onFrames(1000, false).kind)
        assertEquals(Kind.LAZY_ZERO, p.onFrames(2000, false).kind)
        assertEquals(Kind.NONE, p.onFrames(2100, false).kind)
        assertEquals(Kind.TIMEOUT_KEEP, p.onFrames(8000, false).kind)
        assertEquals(State.LIVE, p.state)
        p.off(); assertEquals(State.OFF, p.state)
    }

    /** 被静音：WAIT 只记日志；LIVE 每次目标开麦一次原源 7 重建、一次无障碍（源保持 7），再往后只提示 */
    @Test fun silencedRules() {
        val p = BtMicPolicy()
        assertEquals(SilAct.NORMAL, p.onSilenced())
        assertTrue(p.fastSilenceAllowed())
        p.onOpen(0)
        assertEquals(SilAct.LOG_ONLY, p.onSilenced())
        assertFalse(p.fastSilenceAllowed())
        p.onFrames(100, true)
        assertEquals(SilAct.REBUILD7, p.onSilenced())
        assertEquals(SilAct.A11Y_KEEP7, p.onSilenced())
        assertEquals(SilAct.HINT_ONLY, p.onSilenced())
        p.onTargetOpen()
        assertEquals(SilAct.REBUILD7, p.onSilenced())
        assertTrue(p.fastSilenceAllowed())   // LIVE 段 A1 可提前，仍只做一次原源 7 重建
    }

    @Test fun watchdogThresholds() {
        val p = BtMicPolicy()
        assertEquals(1500L, p.firstFrameTimeoutMs(1500)); assertEquals(600L, p.noDataMs(600))
        p.onOpen(0)
        assertEquals(8000L, p.firstFrameTimeoutMs(1500)); assertEquals(8000L, p.noDataMs(600))
        p.onFrames(10, true)
        assertEquals(1500L, p.firstFrameTimeoutMs(1500)); assertEquals(1000L, p.noDataMs(600))
    }
}
