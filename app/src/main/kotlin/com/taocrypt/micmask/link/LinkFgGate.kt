package com.taocrypt.micmask.link

/**
 * 传音前台服务的启停闸门（alpha.31，修 ForegroundServiceDidNotStartInTimeException）。纯逻辑，只在主线程用。
 *
 * 崩溃原因（读码 + 用户日志 crash-1104）：打开 App 时自动连接 → serviceSync(on) → startForegroundService；
 * 对方没开接收，连接 7 ms 就失败 → serviceSync(off) → stopService。stopService 落在服务还没 startForeground 之前，
 * 系统按「startForegroundService 之后没调 startForeground」让进程崩溃；每次打开 App 都重复（40 秒 6 次）。
 *
 * 规则：
 * - 已在前台：只发普通 intent 刷新通知（[Action.REFRESH]），不再 startForegroundService。
 * - 已请求、还没到前台：什么都不发（服务起来后按 [want] 决定留下还是自己 stopSelf）。
 * - 请求停止时服务还没到前台：不调 stopService，等它 startForeground 之后自己 stopSelf（[onForegroundUp] 返回 [Action.STOP_SELF]）。
 * - 刚到前台不到 [STOP_GRACE_MS] 就要停：推迟到满 [STOP_GRACE_MS] 再停（期间又要开就取消），吸收「连上即断」的抖动。
 * - 连续短命（到前台不满 [SHORT_LIVED_MS] 就停 / 启动失败）≥2 次：再次启动按 1 s、2 s、4 s … 最多 30 s 退避。
 */
class LinkFgGate {
    enum class Action { NONE, START_FG, REFRESH, STOP, STOP_SELF, SCHEDULE }

    companion object {
        const val STOP_GRACE_MS = 1500L
        const val SHORT_LIVED_MS = 3000L
        const val MAX_BACKOFF_MS = 30_000L
        /** 请求发出后这么久服务还没起来（系统丢了请求）：允许重新请求 */
        const val REQUEST_STALE_MS = 15_000L
    }

    /** 想要的状态：true = 收发进行中，服务应在前台 */
    var want = false; private set
    /** 已 startForegroundService、服务还没 startForeground */
    var requested = false; private set
    /** 服务已在前台 */
    var up = false; private set
    private var upAt = 0L
    private var requestedAt = 0L
    private var lastDownAt = Long.MIN_VALUE / 2
    var shortLived = 0; private set
    /** 下一次要处理的定时动作的时刻（[Action.SCHEDULE] 时有效）：到点调 [onTimer] */
    var timerAt = -1L; private set

    fun backoffMs(): Long = if (shortLived < 2) 0L else minOf(MAX_BACKOFF_MS, 1000L shl minOf(shortLived - 2, 5))

    fun onStartRequest(now: Long): Action {
        want = true
        if (up) { timerAt = -1; return Action.REFRESH }
        if (requested && now - requestedAt < REQUEST_STALE_MS) return Action.NONE
        val at = lastDownAt + backoffMs()
        if (now < at) { timerAt = at; return Action.SCHEDULE }
        timerAt = -1
        requested = true; requestedAt = now
        return Action.START_FG
    }

    fun onStopRequest(now: Long): Action {
        want = false
        if (requested && !up) { timerAt = -1; return Action.NONE }
        if (!up) { timerAt = -1; return Action.NONE }
        val at = upAt + STOP_GRACE_MS
        if (now < at) { timerAt = at; return Action.SCHEDULE }
        timerAt = -1
        return Action.STOP
    }

    /** 定时到点：按当时的 [want] 重新决定 */
    fun onTimer(now: Long): Action {
        if (timerAt < 0 || now < timerAt) return Action.NONE
        timerAt = -1
        return if (want) onStartRequest(now) else onStopRequest(now)
    }

    /** 服务 startForeground 成功（onCreate / onStartCommand 里第一件事） */
    fun onForegroundUp(now: Long): Action {
        val first = !up
        requested = false; up = true
        if (first) upAt = now
        return if (want) Action.NONE else Action.STOP_SELF
    }

    /** startForeground 所有类型都失败：服务会 stopSelf；记为一次短命，下次启动退避 */
    fun onForegroundFailed(now: Long) {
        requested = false; up = false
        shortLived++
        lastDownAt = now
    }

    /** 服务 onDestroy。返回 [Action.SCHEDULE] 表示仍想要前台（被系统停掉）：到 [timerAt] 再启动 */
    fun onDestroyed(now: Long): Action {
        if (up) shortLived = if (now - upAt < SHORT_LIVED_MS) shortLived + 1 else 0
        up = false; requested = false
        lastDownAt = now
        if (!want) { timerAt = -1; return Action.NONE }
        timerAt = now + backoffMs()
        return Action.SCHEDULE
    }
}
