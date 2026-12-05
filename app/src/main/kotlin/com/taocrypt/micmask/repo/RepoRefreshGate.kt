package com.taocrypt.micmask.repo

/**
 * 模型仓库刷新防抖：进行中不重复发起；手动刷新完成后冷却 [cooldownMs] 内再点只提示不请求；
 * 添加 / 编辑 / 开关 / 排序仓库后的刷新（FORCE）不受冷却限制，进行中则合并为结束后再刷一次；
 * 页面自动补拉（AUTO）只防并发，不受冷却限制（保持原行为）。纯 Kotlin，时间由调用方传入。
 */
class RepoRefreshGate(private val cooldownMs: Long = COOLDOWN_MS) {
    enum class Kind { MANUAL, AUTO, FORCE }
    sealed class Decision {
        object Start : Decision()
        object Busy : Decision()
        /** 已排队：本次结束后再刷一次 */
        object Queued : Decision()
        data class Cooldown(val secondsLeft: Int) : Decision()
    }

    var running = false; private set
    private var lastDone = Long.MIN_VALUE
    private var pending = false

    fun request(now: Long, kind: Kind): Decision {
        if (running) {
            if (kind == Kind.FORCE) { pending = true; return Decision.Queued }
            return Decision.Busy
        }
        if (kind == Kind.MANUAL && lastDone != Long.MIN_VALUE) {
            val left = cooldownMs - (now - lastDone)
            if (left > 0 && now >= lastDone) return Decision.Cooldown(((left + 999) / 1000).toInt())
        }
        running = true
        return Decision.Start
    }

    /** 本次刷新结束；返回 true 表示有排队的刷新，调用方应立即再发起一次（FORCE） */
    fun finish(now: Long): Boolean {
        running = false; lastDone = now
        val p = pending; pending = false
        return p
    }

    companion object { const val COOLDOWN_MS = 10_000L }
}
