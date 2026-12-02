package com.taocrypt.micmask

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager

/** Only the synthesis executor owns the session. Model switches prepare worker IDs on the control thread. */
class PerfHint(private val ctx: () -> Context?) {
    private var stages: List<Int>? = null
    private var helpers: List<Int>? = null
    private var current: AutoCloseable? = null
    private var disabled = true
    private var targetNs = 0L
    private var reports = 0L

    fun update(stageIds: List<Int>, helperIds: List<Int>, target: Long) {
        if (disabled || Build.VERSION.SDK_INT < 31 || target <= 0) return
        if (stages == stageIds && helpers == helperIds) return
        closeGroup()
        stages = stageIds
        helpers = helperIds
        if (stageIds.isEmpty()) return
        // A ROM may reject an entire group if one worker disappeared. The two executor threads can still report.
        if (helperIds.isNotEmpty()) current = open((stageIds + helperIds).distinct(), target)
        if (current == null) current = open(stageIds, target)
    }

    private fun closeGroup() {
        runCatching { current?.close() }
        current = null
        stages = null
        helpers = null
    }

    /** [mode] 只写日志：当前目标的取法（rt-overload：默认「块长×60%」，高级开关关掉为「整块」） */
    fun start(stages: List<Int>, helpers: List<Int>, target: Long, mode: String = "") {
        closeGroup()
        reports = 0
        disabled = Build.VERSION.SDK_INT < 31
        if (disabled) L.i("ADPF：系统 API ${Build.VERSION.SDK_INT} < 31，跳过 PerformanceHint")
        else {
            L.i("ADPF：本次目标 ${target / 1_000_000}ms（$mode）")
            update(stages, helpers, target)
        }
    }

    fun report(actualNs: Long, target: Long, stages: List<Int>, helpers: List<Int>) {
        if (disabled || Build.VERSION.SDK_INT < 31 || actualNs <= 0 || target <= 0) return
        try {
            update(stages, helpers, target)
            val session = current as? PerformanceHintManager.Session ?: return
            if (target != targetNs) {
                session.updateTargetWorkDuration(target)
                if (targetNs != 0L) L.i("ADPF：目标 ${targetNs / 1_000_000}ms → ${target / 1_000_000}ms")
                targetNs = target
            }
            session.reportActualWorkDuration(actualNs)
            if (++reports == 1L) L.i("ADPF：首次上报 实际 ${actualNs / 1_000_000}ms / 目标 ${target / 1_000_000}ms")
        } catch (t: Throwable) {
            L.w("ADPF：上报失败，本次运行停用：${t.javaClass.simpleName}: ${t.message}")
            close()
        }
    }

    private fun open(tids: List<Int>, target: Long): AutoCloseable? {
        if (disabled || Build.VERSION.SDK_INT < 31) return null
        try {
            val pm = ctx()?.getSystemService(PerformanceHintManager::class.java)
            if (pm == null) {
                disabled = true
                L.i("ADPF：无法取得 PerformanceHintManager，本次运行跳过")
                return null
            }
            val session = pm.createHintSession(tids.toIntArray(), target)
            if (session == null) L.i("ADPF：系统未接受线程组 tids=$tids")
            else {
                targetNs = target
                L.i("ADPF：已建 PerformanceHint 会话，目标 ${target / 1_000_000}ms，线程 ${tids.size} 个 tids=$tids")
            }
            return session
        } catch (t: Throwable) {
            L.i("ADPF：线程组不可用 tids=$tids（${t.javaClass.simpleName}: ${t.message}）")
            return null
        }
    }

    fun close() {
        disabled = true
        closeGroup()
    }
}
