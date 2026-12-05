package com.taocrypt.micmask.repo

/**
 * 下载慢 / 中断的网络提示（dl-net-hint）：纯 Kotlin 判断部分，便于 JVM 单测；弹窗状态见 [DownloadNetHint]。
 */
object DownloadNetRules {
    /** 连续这么长时间的平均速度低于 [SLOW_MIN_BPS] 算「下载慢」 */
    const val SLOW_WINDOW_MS = 15_000L
    const val SLOW_MIN_BPS = 100L * 1024
    /** 采样间隔（每次读到数据都喂，但最多这么久记一个点） */
    const val SAMPLE_MS = 500L

    private val NET_TYPES = listOf("SocketException", "SocketTimeoutException", "UnknownHostException", "ConnectException",
        "EOFException", "SSLException", "SSLHandshakeException", "SSLProtocolException", "NoRouteToHostException", "InterruptedIOException",
        "PortUnreachableException", "HttpRetryException")
    private val NET_WORDS = listOf("timeout", "timed out", "unable to resolve host", "connection reset", "connection refused", "connection abort",
        "failed to connect", "end of stream", "network is unreachable", "broken pipe", "socketexception", "eofexception", "ssl",
        "提前结束", "下载中断", "http 5", "http 429", "http 408")

    /** 是否像网络问题（断线、超时、DNS、连接被重置、5xx…）；校验失败、LFS 指针、清单错误等不算 */
    fun isNetwork(t: Throwable?): Boolean {
        var e = t; var depth = 0
        while (e != null && depth < 6) {
            if (e is InterruptedException) return false
            val n = e.javaClass.simpleName
            if (NET_TYPES.any { n == it }) return true
            val m = e.message.orEmpty().lowercase()
            if (NET_WORDS.any { m.contains(it) }) return true
            e = e.cause; depth++
        }
        return false
    }
}

/** 同一次下载里「连续 [DownloadNetRules.SLOW_WINDOW_MS] 平均 < [DownloadNetRules.SLOW_MIN_BPS]」只报一次 */
class SlowDownloadDetector(private val windowMs: Long = DownloadNetRules.SLOW_WINDOW_MS, private val minBps: Long = DownloadNetRules.SLOW_MIN_BPS) {
    private val pts = ArrayDeque<LongArray>()   // [t, 累计字节]
    private var cum = 0L
    var fired = false; private set

    /** 读到 [bytes] 字节（可为 0，用来推进时间）；第一次判定为慢时返回 true，之后永远 false */
    @Synchronized fun add(tMs: Long, bytes: Long): Boolean {
        if (pts.isEmpty()) pts.addLast(longArrayOf(tMs, 0L))
        cum += bytes
        if (tMs - pts.last()[0] >= DownloadNetRules.SAMPLE_MS) pts.addLast(longArrayOf(tMs, cum))
        // 保留窗口起点：最后一个 t <= tMs - window 的点作基准
        while (pts.size >= 2 && pts[1][0] <= tMs - windowMs) pts.removeFirst()
        if (fired) return false
        val base = pts.first()
        val span = tMs - base[0]
        if (span < windowMs) return false
        val bps = (cum - base[1]) * 1000 / span
        if (bps < minBps) { fired = true; return true }
        return false
    }
}
