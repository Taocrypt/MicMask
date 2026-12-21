package com.taocrypt.micmask.kx

import kotlin.math.abs

/**
 * 注入线程上的「kX 机架」一级（声卡链里 FxChain 之后、JamesDSP 之前；逐样本处理，不增加延迟）。
 * Binder 线程：[load] 在自己线程上建好原生对象放进 pending，[push] 把参数命令放进原生无锁队列；
 * 音频线程：[process] 开头换上 pending，旧对象交回 Binder 线程释放 —— 音频线程不分配、不加锁、不释放。
 */
class KxStage {
    @Volatile private var pending: Long = 0L
    @Volatile private var retired: Long = 0L
    @Volatile private var cur: Long = 0L
    @Volatile var on = false; private set
    /** Binder 侧最新建的那个（命令发给它） */
    private var latest: Long = 0L
    @Volatile var lastNs = 0L; private set
    @Volatile var lastInstr = 0L; private set
    @Volatile var nanGuard = 0; private set
    /** 悬浮调音台电平表：本级最近一块的输入 / 输出峰值（绝对值） */
    @Volatile var peakIn = 0f; private set
    @Volatile var peakOut = 0f; private set
    private val lock = Any()

    fun load(img: IntArray?): Boolean = synchronized(lock) {
        freeRetired()
        if (img == null || img.isEmpty()) { on = false; pending = -1L; latest = 0L; return true }
        if (!KxNative.available) return false
        val h = runCatching { KxNative.nCreate(img) }.getOrDefault(0L)
        if (h == 0L) return false
        val old = pending
        if (old > 0L) KxNative.nFree(old)   // 还没被音频线程取走的旧 pending
        pending = h; latest = h; on = true
        true
    }
    fun push(cmds: IntArray): Int = synchronized(lock) { if (latest != 0L && cmds.isNotEmpty()) KxNative.nPush(latest, cmds) else 0 }
    fun setOn(v: Boolean) { on = v && (latest != 0L) }
    private fun freeRetired() { val r = retired; if (r != 0L) { retired = 0L; KxNative.nFree(r) } }

    fun process(x: FloatArray, n: Int) {
        val p = pending
        if (p != 0L) {
            pending = 0L
            val old = cur
            cur = if (p > 0L) p else 0L
            if (old != 0L) { if (retired == 0L) retired = old }   // 极少见：上一个还没回收 → 泄漏一个也比在音频线程 free 好
        }
        val h = cur
        if (h == 0L || !on) return
        val t0 = System.nanoTime()
        var pi = 0f; for (i in 0 until n) { val a = abs(x[i]); if (a > pi) pi = a }
        KxNative.nProcess(h, x, n)
        var bad = false
        for (i in 0 until n) { val v = x[i]; if (v.isNaN() || v.isInfinite()) { x[i] = 0f; bad = true } else if (v > 1f) x[i] = 1f else if (v < -1f) x[i] = -1f }
        if (bad) nanGuard++
        var po = 0f; for (i in 0 until n) { val a = abs(x[i]); if (a > po) po = a }
        peakIn = pi; peakOut = po
        lastNs = System.nanoTime() - t0
        lastInstr = KxNative.nInstr(h)
    }
    fun release() = synchronized(lock) { freeRetired(); val c = cur; cur = 0L; if (c != 0L) KxNative.nFree(c); val p = pending; pending = 0L; if (p > 0L && p != c) KxNative.nFree(p); latest = 0L; on = false }
}
