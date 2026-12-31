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
        // 阶段 B13（真机 ph-1610：CNB / 魔搭报 EOFException「connection closed」，包了一层 IOException 后类名丢了，被当成非网络）
        "connection closed", "unexpected end of stream",
        "提前结束", "下载中断", "http 5", "http 429", "http 408")

    /**
     * 阶段 B14（真机 ph-1706：人声分离魔搭 UnknownHost → SSLHandshakeException，弹窗走的是网络那套，但日志写「下载失败 IOException（tag 类别 11）」，
     * 看起来像没认出网络问题）：日志里写真正的网络异常类名（顺着 cause 找第一个像网络问题的），不是外面包的那层 IOException。
     * 不是网络问题返回 null。
     */
    fun netCauseName(t: Throwable?): String? {
        var e = t; var depth = 0
        while (e != null && depth < 6) {
            if (e is InterruptedException) return null
            val n = e.javaClass.simpleName
            if (NET_TYPES.any { n == it }) return n
            e = e.cause; depth++
        }
        return if (isNetwork(t)) (t?.cause ?: t)?.javaClass?.simpleName else null
    }

    /**
     * 阶段 B14：下载入口（DownloadNetHint.TOPIC_*，只决定弹窗打开资源下载页的哪个锚点）在日志里的名字。
     * 以前日志写「tag 类别 11」，容易被读成「错误类别」；11 其实是「人声分离」这个入口。
     */
    fun topicName(t: Int): String = when (t) {
        0 -> "通用"; 1 -> "声纹音色 MeanVC2"; 2 -> "音效包"; 3 -> "模型"; 5 -> "文字转语音"; 6 -> "RVC 基础模型"; 7 -> "RVC 音色"
        8 -> "文字转语音基础模型"; 9 -> "文字转语音音色"; 10 -> "FCPE"; 11 -> "人声分离"; 12 -> "AstraF0"; 13 -> "高质量人声分离"; else -> "未知"
    }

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

/**
 * 阶段 B13：多个仓库依次试都失败时合成一个异常。只要有一个仓库是网络问题（断线、超时、SSL…），整体就算网络问题
 * （cause 指向第一个网络错误，[DownloadNetRules.isNetwork] 顺着 cause 能认出来，弹「下载慢或中断？」）；
 * 全是「仓库里没有 / 校验不一致」这类才算非网络（cause 指向第一个错误，弹「模型下载失败」）。
 */
object RepoFailures {
    fun combine(errs: List<Pair<String, Throwable>>): java.io.IOException {
        val msg = errs.joinToString("；") { (repo, e) -> repo + "：" + (e.message ?: e.javaClass.simpleName) }
        val net = errs.firstOrNull { DownloadNetRules.isNetwork(it.second) }?.second
        return java.io.IOException(msg, net ?: errs.firstOrNull()?.second)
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

/**
 * round7：下载入口细化（round8 起用于选官网资源下载页锚点，原为腾讯频道搜索 tag）（纯逻辑，不碰 Android / Compose）。[entry] = 入口 DownloadNetHint.TOPIC_*，[item] = 正在下的文件名 / TTS 路径（空 = 还没开始下文件）。
 * AI 变声 / 文件变声：hubert / rmvpe / fcpe / astraf0 → #RVC基础模型（TOPIC_RVC_BASE），其余（音色合成器、索引）→ #RVC音色模型（TOPIC_RVC_VOICE）；
 * 文字转语音：ref/ 下的参考音色 → TOPIC_TTS_VOICE，其余 → TOPIC_TTS_BASE；其它入口不变。（2026-12-31 起官网「GPT-SoVITS 音色模型」卡片改为「M5 Lite 基础模型」，参考音色已在 GPT-SoVITS 基础包 ref/ 里，两者都打开 #gptsovits-base。）
 */
object DownloadTopic {
    fun isRvcBase(name: String): Boolean = name.substringAfterLast('/').lowercase().let {
        it.startsWith("hubert") || it.startsWith("rmvpe") || it.startsWith("fcpe") || it.startsWith("astraf0")
    }

    fun refine(entry: Int, item: String): Int = when {
        item.isBlank() -> entry
        entry == DownloadNetHint.TOPIC_MODEL ->
            if (isRvcBase(item)) DownloadNetHint.TOPIC_RVC_BASE else DownloadNetHint.TOPIC_RVC_VOICE
        entry == DownloadNetHint.TOPIC_TTS -> if (item.startsWith("ref/")) DownloadNetHint.TOPIC_TTS_VOICE else DownloadNetHint.TOPIC_TTS_BASE
        else -> entry
    }
}

/**
 * round8：官网「资源下载」引导页（site/resources/index.html，每类资源一张卡片，锚点 id 固定）。App 内只拼这一个地址 + 锚点，
 * 不写任何模型仓库 / 网盘地址；页面带 ?r=<id> 或 #<id> 打开时自动滚到对应卡片并高亮（两者都带，兼容会丢掉 # 的浏览器 / 唤起方式）。
 * 纯逻辑，单测 ResourcePageTest（不调 tr()）。
 */
object ResourcePage {
    /** 官网域名（关于页 AboutLinks.SITE 复用它） */
    const val SITE = "https://micmask.taocrypt.com/"
    const val URL = "${SITE}resources/"

    const val RVC_BASE = "rvc-base"
    const val RVC_VOICE = "rvc-voice"
    const val MV2_BASE = "meanvc2-base"
    const val MV2_VOICE = "meanvc2-voice"
    const val TTS_BASE = "gptsovits-base"
    /** 2026-12-31：官网原「GPT-SoVITS 音色模型」卡片（#gptsovits-voice）改为「M5 Lite 基础模型」，链接不变；M5 离线模型 / 建音色模型下载打开这里 */
    const val M5_BASE = "m5lite-base"
    const val SOUNDPACK = "soundpack"
    const val SHIZUKU = "shizuku"
    /** test13：虚拟声卡（kX 机架 / 皮肤 / 场景预设），导入时没选文件的提示跳这里 */
    const val VSC = "vsc"
    /** 阶段 B13：文件变声的人声分离模型 nvs-m-v1、SVC 音色模型（官网资源页 12-23 加的两张卡片，#vocal-sep / #svc-voice） */
    const val VOCAL_SEP = "vocal-sep"
    const val SVC_VOICE = "svc-voice"
    val ALL = listOf(RVC_BASE, RVC_VOICE, MV2_BASE, MV2_VOICE, TTS_BASE, M5_BASE, SOUNDPACK, SHIZUKU, VOCAL_SEP, SVC_VOICE)

    /** 带锚点的资源页地址；[anchor] 为空 = 页面顶部 */
    fun url(anchor: String? = null): String = if (anchor.isNullOrEmpty()) URL else "$URL?r=$anchor#$anchor"

    /**
     * 下载入口（DownloadNetHint.TOPIC_*，已经过 [DownloadTopic.refine] 细化）→ 资源页锚点，第一个是主按钮；空 = 区分不了入口，打开页面顶部。
     * AI 变声 / 文件变声入口还不知道缺哪一类时：本机已有 RVC 基础模型（[rvcBaseReady] = true）→ 只给 RVC 音色；
     * 没有（false）→ 先基础后音色两个按钮；不知道（null）→ 先音色后基础。文字转语音（GPT-SoVITS）入口 → GPT-SoVITS 基础模型（含参考音色 ref/）；M5 → M5 Lite 基础模型。
     */
    fun anchors(topic: Int, rvcBaseReady: Boolean? = null): List<String> = when (topic) {
        DownloadNetHint.TOPIC_MV2 -> listOf(MV2_BASE)
        DownloadNetHint.TOPIC_SFX -> listOf(SOUNDPACK)
        DownloadNetHint.TOPIC_RVC_BASE, DownloadNetHint.TOPIC_FCPE, DownloadNetHint.TOPIC_ASTRAF0 -> listOf(RVC_BASE)
        DownloadNetHint.TOPIC_RVC_VOICE -> listOf(RVC_VOICE)
        DownloadNetHint.TOPIC_TTS_BASE -> listOf(TTS_BASE)
        DownloadNetHint.TOPIC_TTS_VOICE -> listOf(TTS_BASE)
        DownloadNetHint.TOPIC_M5 -> listOf(M5_BASE)
        DownloadNetHint.TOPIC_VOCALSEP, DownloadNetHint.TOPIC_VOCALSEP_HQ -> listOf(VOCAL_SEP)
        DownloadNetHint.TOPIC_MODEL -> when (rvcBaseReady) {
            true -> listOf(RVC_VOICE)
            false -> listOf(RVC_BASE, RVC_VOICE)
            null -> listOf(RVC_VOICE, RVC_BASE)
        }
        DownloadNetHint.TOPIC_TTS -> listOf(TTS_BASE)
        else -> emptyList()
    }
}
