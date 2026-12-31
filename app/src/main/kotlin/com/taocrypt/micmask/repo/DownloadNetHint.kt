package com.taocrypt.micmask.repo

/**
 * 下载慢 / 中断时弹一次网络说明（dl-net-hint）。模型、音色、TTS、FCPE、AstraF0、声纹、NPU 组件下载入口调 [begin]，
 * 读数据时调 [bytes]，分片重试调 [retry]，失败时调 [failed]；同一次下载（两次 begin 之间）最多弹一次。
 * 全部 runCatching：JVM 单测里调到也不会因 Android 存根崩。
 */
object DownloadNetHint {
    /** 弹窗开关（V2App 根部渲染）；反馈分流选「下载慢 / 中断」也用它 */
    val show = androidx.compose.runtime.mutableStateOf(false)

    private class Session { val det = SlowDownloadDetector(); @Volatile var shown = false; @Volatile var item = "" }
    @Volatile private var cur: Session? = null
    private fun session(): Session = cur ?: Session().also { cur = it }

    /** 新的一次下载开始；[t] = 本次下载的入口（决定弹窗打开资源下载页的哪个锚点，见 ResourcePage.anchors），见 TOPIC_*；正在下的文件由 [item] 记录 */
    fun begin(t: Int = TOPIC_GENERIC) { cur = Session(); pendTopic = t }

    /**
     * round8：弹窗按下载入口打开官网资源下载页对应锚点（ResourcePage.anchors），不再去腾讯频道搜 tag；下面是 round6 / 7 的分类（锚点沿用同一分类）。
     * 原：弹窗按下载入口给去腾讯频道「素材分享」的搜索 tag（round6 定入口；round7 按用户 12-15 新 tag 体系分基础 / 音色）：
     * #音效包；#RVC基础模型（hubert_dyn8.onnx、rmvpe_q8.onnx、FCPE fcpe_q8.onnx）/ #RVC音色模型（AI 变声、文件变声共用）；
     * #MeanVC2基础模型（实时套装、说话人编码器）/ #MeanVC2音色模型（提取好的声纹音色）；#GPT-SoVITS基础模型 / #GPT-SoVITS音色模型。
     * [TOPIC_MODEL] / [TOPIC_TTS] 是「入口」，还不知道缺的是基础还是音色时两个 tag 都列；下载过程中由 [item] 记下正在下的文件，
     * 弹窗时用 [refine] 换成具体的基础 / 音色 tag。区分不了入口（反馈分流、声纹模型、NPU 组件等）→ [TOPIC_GENERIC] 列出全部对应关系。
     */
    const val TOPIC_GENERIC = 0
    const val TOPIC_MV2 = 1
    const val TOPIC_SFX = 2
    const val TOPIC_MODEL = 3
    // 4 原是文件变声「亚托莉句级」模型下载入口（TOPIC_FILE），句级已移除（阶段 B5），编号不复用
    const val TOPIC_TTS = 5
    const val TOPIC_RVC_BASE = 6
    const val TOPIC_RVC_VOICE = 7
    const val TOPIC_TTS_BASE = 8
    const val TOPIC_TTS_VOICE = 9
    const val TOPIC_FCPE = 10
    /** 阶段 B12：文件变声的人声分离模型 nvs-m-v1（阶段 B13 起打开资源页 #vocal-sep 卡片） */
    const val TOPIC_VOCALSEP = 11
    /** AstraF0 音高模型 astraf0_fp32.onnx（实时 / 文件变声「音高算法」选 AstraF0 时下载；打开资源页 RVC 基础模型卡片） */
    const val TOPIC_ASTRAF0 = 12
    /** test6（用户 12-28）：高质量档人声分离模型 nvs-p-v5（同样打开资源页 #vocal-sep：标准 / 高质量两个压缩包在同一个网盘链接里），弹窗说明写高质量档 */
    const val TOPIC_VOCALSEP_HQ = 13
    /** 2026-12-31：M5-TTS Lite 离线模型 / 建音色模型下载（打开资源页 #m5lite-base） */
    const val TOPIC_M5 = 14

    /** round7：按正在下载的文件把入口细化成基础 / 音色 tag，规则见 [DownloadTopic.refine]（纯逻辑，单测 DownloadTopicTest） */
    fun refine(entry: Int, item: String): Int = DownloadTopic.refine(entry, item)

    /** round7：下载进度回调时记下正在下的文件（DownloadService.progress 调），弹窗按它细化 tag */
    fun item(name: String) { if (name.isNotBlank()) runCatching { session().item = name } }
    val topic = androidx.compose.runtime.mutableStateOf(TOPIC_GENERIC)
    @Volatile private var pendTopic = TOPIC_GENERIC

    fun bytes(n: Long) = runCatching {
        val s = session()
        if (s.det.add(System.currentTimeMillis(), n)) fire(s, "连续 ${DownloadNetRules.SLOW_WINDOW_MS / 1000} 秒平均 < ${DownloadNetRules.SLOW_MIN_BPS / 1024} KB/s")
    }

    fun retry(e: Throwable) = runCatching { if (DownloadNetRules.isNetwork(e)) fire(session(), "网络中断重试 ${e.javaClass.simpleName}") }

    /** 下载失败：是网络问题就弹（本次下载还没弹过的话）并返回 true，调用方在错误文案后加一句 */
    fun failed(e: Throwable?): Boolean = runCatching {
        if (!DownloadNetRules.isNetwork(e)) false else { fire(session(), "网络问题，下载失败（${DownloadNetRules.netCauseName(e) ?: e?.javaClass?.simpleName}）"); true }
    }.getOrDefault(false)

    /** round6（第 9 项）：TTS 等模型下载失败但不是网络问题（如仓库里没有、校验失败）：弹「模型下载失败」并按入口 [t] 给官网资源下载页的说明（round8） */
    val failMsg = androidx.compose.runtime.mutableStateOf("")
    fun modelFail(msg: String, t0: Int = TOPIC_GENERIC) = runCatching {
        val t = refine(t0, cur?.item ?: "")
        runCatching { com.taocrypt.micmask.L.i("下载网络提示：非网络问题 → 弹「模型下载失败」（入口=${DownloadNetRules.topicName(t)}，topic $t），提示去官网资源下载页：$msg") }
        cur?.shown = true
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            importKind.value = 0; noRepo.value = false; noOfficial.value = false; proceed = null; topic.value = t
            failMsg.value = msg; show.value = true
        }
    }

    /** 直接打开说明（反馈分流） */
    fun open() { show.value = true; importKind.value = 0; noRepo.value = false; noOfficial.value = false; topic.value = TOPIC_GENERIC; proceed = null; failMsg.value = "" }

    /** round5：MeanVC2 下载失败时弹窗里加「手动导入」：0 = 不显示，[IMPORT_MV2] 实时套装，[IMPORT_MV2_SPEAKER] 说话人编码器 */
    const val IMPORT_MV2 = 1
    const val IMPORT_MV2_SPEAKER = 2
    val importKind = androidx.compose.runtime.mutableStateOf(0)

    /** round5：「还没有启用模型仓库」模式（下载入口在没有启用仓库时拦下，不启动下载） */
    val noRepo = androidx.compose.runtime.mutableStateOf(false)

    /** 没有启用仓库：弹「还没有启用模型仓库」（[kind] 非 0 时带「手动导入」；搜索提示 kind 非 0 时 #MeanVC2基础模型，否则按入口 [t]） */
    fun noRepo(kind: Int, t: Int = TOPIC_GENERIC) = runCatching {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            importKind.value = kind; noOfficial.value = false; proceed = null
            topic.value = if (kind != 0) TOPIC_MV2 else t; failMsg.value = ""; noRepo.value = true; show.value = true
        }
    }

    /** round6：「已启用的仓库里没有官方仓库」模式（同样不下载，[proceed] = 用户点「仍然下载」后继续本次下载） */
    val noOfficial = androidx.compose.runtime.mutableStateOf(false)
    @Volatile var proceed: (() -> Unit)? = null

    /** 已启用的仓库都不是官方仓库：弹提示（[kind] 非 0 时带「手动导入」），[onProceed] = 「仍然下载」 */
    fun noOfficial(kind: Int, t: Int = TOPIC_GENERIC, onProceed: () -> Unit) = runCatching {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            importKind.value = kind; noRepo.value = false; proceed = onProceed
            topic.value = if (kind != 0) TOPIC_MV2 else t; failMsg.value = ""; noOfficial.value = true; show.value = true
        }
    }

    /** MeanVC2 实时套装 / 说话人编码器在线下载失败（超时、连不上、所有仓库都失败…）：不管这次弹没弹过都弹，并带「手动导入」入口 */
    fun failedWithImport(kind: Int) = runCatching {
        runCatching { com.taocrypt.micmask.L.i("下载网络提示：MeanVC2 下载失败，提示手动导入（$kind）") }
        cur?.shown = true
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            importKind.value = kind; noRepo.value = false; noOfficial.value = false; proceed = null; topic.value = TOPIC_MV2; failMsg.value = ""; show.value = true
        }
    }

    private fun fire(s: Session, why: String) {
        if (s.shown) return
        s.shown = true
        val t = refine(pendTopic, s.item)
        runCatching { com.taocrypt.micmask.L.i("下载网络提示：$why → 弹「下载慢或中断？」（入口=${DownloadNetRules.topicName(t)}，topic $t）") }
        runCatching { android.os.Handler(android.os.Looper.getMainLooper()).post {
            importKind.value = 0; noRepo.value = false; noOfficial.value = false; proceed = null; topic.value = t; failMsg.value = ""; show.value = true
        } }
    }
}
