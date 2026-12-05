package com.taocrypt.micmask.repo

/**
 * 下载慢 / 中断时弹一次网络说明（dl-net-hint）。模型、音色、TTS、FCPE、声纹、NPU 组件下载入口调 [begin]，
 * 读数据时调 [bytes]，分片重试调 [retry]，失败时调 [failed]；同一次下载（两次 begin 之间）最多弹一次。
 * 全部 runCatching：JVM 单测里调到也不会因 Android 存根崩。
 */
object DownloadNetHint {
    /** 弹窗开关（V2App 根部渲染）；反馈分流选「下载慢 / 中断」也用它 */
    val show = androidx.compose.runtime.mutableStateOf(false)

    private class Session { val det = SlowDownloadDetector(); @Volatile var shown = false }
    @Volatile private var cur: Session? = null
    private fun session(): Session = cur ?: Session().also { cur = it }

    /** 新的一次下载开始 */
    fun begin() { cur = Session() }

    fun bytes(n: Long) = runCatching {
        val s = session()
        if (s.det.add(System.currentTimeMillis(), n)) fire(s, "连续 ${DownloadNetRules.SLOW_WINDOW_MS / 1000} 秒平均 < ${DownloadNetRules.SLOW_MIN_BPS / 1024} KB/s")
    }

    fun retry(e: Throwable) = runCatching { if (DownloadNetRules.isNetwork(e)) fire(session(), "网络中断重试 ${e.javaClass.simpleName}") }

    /** 下载失败：是网络问题就弹（本次下载还没弹过的话）并返回 true，调用方在错误文案后加一句 */
    fun failed(e: Throwable?): Boolean = runCatching {
        if (!DownloadNetRules.isNetwork(e)) false else { fire(session(), "下载失败 ${e?.javaClass?.simpleName}"); true }
    }.getOrDefault(false)

    /** 直接打开说明（反馈分流） */
    fun open() { show.value = true }

    private fun fire(s: Session, why: String) {
        if (s.shown) return
        s.shown = true
        runCatching { com.taocrypt.micmask.L.i("下载网络提示：$why") }
        runCatching { android.os.Handler(android.os.Looper.getMainLooper()).post { show.value = true } }
    }
}
