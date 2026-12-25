package com.taocrypt.micmask

/**
 * 3.0.x：GTCRN 跑在没绑核的线程上（RVC 的 live-pump、MeanVC2 的 mv2-live），常被调度到小核，
 * 8 Gen 3 实测每 16 ms 音频要算约 4.8 ms、峰值超 50% 预算被自动旁路（fb-2214）。
 * 只在这条线程正用 GTCRN 时绑到中核，不用了恢复原来的核心集合。只在拥有它的线程上调用。
 */
class GtPin(private val name: String) {
    private var saved: Set<Int>? = null
    private var pinned = false
    /** 最近一次统计时线程所在核心，给 5 s 统计行 */
    val cpu get() = CpuPin.currentCpu()

    fun update(useGt: Boolean) {
        if (useGt == pinned) return
        if (useGt) {
            val mid = CpuPin.midCores()
            if (mid.isEmpty()) return
            saved = CpuPin.currentMask()
            pinned = CpuPin.pinCurrent(mid)
            L.i("$name：GTCRN 启用，绑中核 cpu${mid.joinToString(",")} ${if (pinned) "成功" else "失败（保持系统调度）"}，原核心=${saved?.sorted()?.joinToString(",")}")
            if (!pinned) pinnedFailed = true
        } else {
            val back = saved?.takeIf { it.isNotEmpty() }
            val ok = back != null && CpuPin.pinCurrent(back)
            L.i("$name：GTCRN 停用，恢复核心 ${back?.sorted()?.joinToString(",")} ${if (ok) "成功" else "失败"}")
            pinned = false
        }
    }
    /** 绑核失败过就不再每块重试 */
    private var pinnedFailed = false
    fun want(useGt: Boolean) { if (!(useGt && pinnedFailed)) update(useGt) }
    fun release() { if (pinned) update(false) }
}
