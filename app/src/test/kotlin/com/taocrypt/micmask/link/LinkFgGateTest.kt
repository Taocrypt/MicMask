package com.taocrypt.micmask.link

import com.taocrypt.micmask.link.LinkFgGate.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** alpha.31：传音前台服务启停闸门（修 ForegroundServiceDidNotStartInTimeException） */
class LinkFgGateTest {
    /** 用户日志 crash-1104 的时序：start → 7 ms 后连接失败 stop → 服务这时才 onCreate。不能发 stopService，服务到前台后自己停 */
    @Test fun stopBeforeForegroundNeverCallsStopService() {
        val g = LinkFgGate()
        assertEquals(Action.START_FG, g.onStartRequest(1000))
        assertEquals(Action.NONE, g.onStopRequest(1007))          // 旧代码这里 stopService → 系统判超时崩溃
        assertEquals(Action.STOP_SELF, g.onForegroundUp(1040))    // 已 startForeground，再停
        assertEquals(Action.NONE, g.onDestroyed(1100))
    }

    @Test fun repeatedStartWhilePendingOrUp() {
        val g = LinkFgGate()
        assertEquals(Action.START_FG, g.onStartRequest(0))
        assertEquals(Action.NONE, g.onStartRequest(10))           // 还没起来：不重复 startForegroundService
        assertEquals(Action.NONE, g.onForegroundUp(30))
        assertEquals(Action.REFRESH, g.onStartRequest(40))        // 已在前台：只刷新
        // 请求丢了（15 s 没起来）才允许重发
        val h = LinkFgGate()
        assertEquals(Action.START_FG, h.onStartRequest(0))
        assertEquals(Action.NONE, h.onStartRequest(14_000))
        assertEquals(Action.START_FG, h.onStartRequest(15_000))
    }

    @Test fun stopGraceAbsorbsFlap() {
        val g = LinkFgGate()
        g.onStartRequest(0); g.onForegroundUp(50)
        assertEquals(Action.SCHEDULE, g.onStopRequest(100))       // 刚到前台：推迟到 50 + 1500
        assertEquals(1550L, g.timerAt)
        assertEquals(Action.NONE, g.onTimer(1000))                // 没到点
        assertEquals(Action.REFRESH, g.onStartRequest(1200))      // 又要开：取消停止
        assertEquals(Action.NONE, g.onTimer(1600))
        assertEquals(Action.STOP, g.onStopRequest(5000))          // 已满 1.5 s：直接停
        // 推迟期间没人再要：到点停
        val h = LinkFgGate()
        h.onStartRequest(0); h.onForegroundUp(10)
        assertEquals(Action.SCHEDULE, h.onStopRequest(20))
        assertEquals(Action.STOP, h.onTimer(1510))
    }

    @Test fun shortLivedBackoff() {
        val g = LinkFgGate()
        var t = 0L
        // 连续两次到前台不满 3 s 就停
        repeat(2) {
            assertEquals(Action.START_FG, g.onStartRequest(t)); g.onForegroundUp(t + 10)
            g.onStopRequest(t + 2000); g.onDestroyed(t + 2010); t += 2100
        }
        assertEquals(2, g.shortLived)
        assertEquals(1000L, g.backoffMs())
        assertEquals(Action.SCHEDULE, g.onStartRequest(t))        // 退避 1 s
        assertTrue(g.timerAt > t)
        assertEquals(Action.START_FG, g.onTimer(g.timerAt))
        g.onForegroundUp(g.timerAt + 5)
        // 跑满 3 s 以上再停：计数清零
        g.onStopRequest(g.timerAt + 10_000); g.onDestroyed(g.timerAt + 10_001)
        assertEquals(0, g.shortLived)
        // 退避有上限
        val h = LinkFgGate(); repeat(20) { h.onForegroundFailed(it.toLong()) }
        assertEquals(LinkFgGate.MAX_BACKOFF_MS, h.backoffMs())
    }

    @Test fun foregroundFailureAndSystemKill() {
        val g = LinkFgGate()
        g.onStartRequest(0)
        g.onForegroundFailed(20)                                  // 所有类型都被拒：服务 stopSelf，不崩
        assertEquals(Action.SCHEDULE, g.onDestroyed(30))          // 仍想要：退避后再启动（第一次失败不退避，立即）
        assertEquals(Action.START_FG, g.onTimer(g.timerAt))
        g.onForegroundUp(100)
        assertEquals(Action.SCHEDULE, g.onDestroyed(10_000))      // 被系统停掉但收发还在：再拉起
        assertEquals(Action.START_FG, g.onTimer(g.timerAt))
    }
}
