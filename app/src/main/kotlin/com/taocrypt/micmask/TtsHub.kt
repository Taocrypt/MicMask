package com.taocrypt.micmask

import android.content.Context

/**
 * 进程内唯一的 TTS 编排：后端选择与按需加载、规范化、切句、停顿、种子、短句缓存。
 * TTS 页（MainViewModel）、系统 TTS 引擎（MicMaskTtsService）和本机 HTTP 接口（TtsHttpServer）共用，同一时间只跑一个合成。
 *
 * 后端 id：gsv（端侧 GPT-SoVITS，默认）、m5（端侧 M5-TTS Lite，实验）、remote（用户自己的服务）。
 * 2026-12-30 起不再有 ming：旧配置里存的 "ming" 读出来按 gsv（[normalizeBackend]），Ming 代码留在 archive/tts-ming 分支。
 * 选项从主配置读（[Opts.fromPrefs]），与 TTS 页的设置是同一份。
 */
object TtsHub {
    const val GSV = "gsv"
    const val M5 = "m5"
    /** 已移除的后端（旧配置迁移用） */
    private const val LEGACY_MING = "ming"
    val BACKENDS = listOf(GSV, M5, REMOTE)

    /** 不认识的后端 id（含已移除的 ming）→ gsv */
    fun normalizeBackend(id: String?): String = if (id != null && id in BACKENDS) id else GSV

    /**
     * 旧配置迁移（MainViewModel 启动、系统 TTS / 本机接口读配置时都会调）：存的是 ming 时改回 gsv，并删掉 Ming 专用的键。
     * 返回 true = 改过。
     */
    fun migratePrefs(ctx: Context): Boolean {
        val p = Prefs.main(ctx)
        val b = p.getString("ttsBackend", null)
        val stale = p.contains("ttsMingVoice") || p.contains("ttsMingNpu")
        if (b == LEGACY_MING || (b != null && b !in BACKENDS) || stale) {
            p.edit().apply { if (b != null && b !in BACKENDS) putString("ttsBackend", GSV) }.remove("ttsMingVoice").remove("ttsMingNpu").apply()
            if (b == LEGACY_MING) L.i("TTS 后端 ming 已移除，改用 gsv")
            return b != null && b !in BACKENDS
        }
        return false
    }
    const val REMOTE = "remote"
    /**
     * 起播等待上限（毫秒，从开始合成算）：手机算得比播得慢时最多等到这时再开播，换后面少断（[TtsStartHold]）。
     * 上限 = 预计总音频 × [HOLD_CAP_FRAC]，夹在 [HOLD_CAP_MIN_MS] 与 [HOLD_CAP_MAX_MS] 之间（2026-12-30 起；之前固定 6 s）。
     */
    const val HOLD_CAP_MAX_MS = 10000L
    const val HOLD_CAP_MIN_MS = 6000L
    const val HOLD_CAP_FRAC = 0.35

    data class Opts(
        val backend: String = GSV,
        /** GSV：语气 key（内置音色用）；其它后端忽略 */
        val voice: String = "calm",
        /** GSV 音色：空 = 内置（按 [voice] 取语气），否则是 [GsvVoices] 的音色 id（语气不起作用） */
        val gsvVoice: String = "",
        val seedLocked: Boolean = false,
        val seed: Long = -1L,
        val temperature: Float = 1.0f,
        val topK: Int = 15,
        val topP: Float = 1.0f,
        val repetition: Float = 1.35f,
        val remote: TtsRemoteConfig = TtsRemoteConfig(),
        /** M5 音色名（[M5Voices]） */
        val m5Voice: String = M5Voices.BUILTIN,
        /** M5 的 codec 在单独线程解码、与自回归并行（多核真机应更快；输出相同） */
        val m5Parallel: Boolean = true,
        /** M5 跨段续写（pref ttsM5Continue，默认开）：第 n>0 段把第 1 段的文字和生成的码接在音色提示后面，段间音色更一致 */
        val m5Continue: Boolean = true,
        /** M5 codec 用骁龙 NPU（实验，pref ttsM5Npu，默认关；要 NPU 包 [M5NpuStore]，不可用时自动回退 CPU） */
        val m5Npu: Boolean = false,
        /** GSV SoVITS 声码器 dec 用 NPU（实验，pref ttsGsvNpu，默认关；要 GSV NPU 包 [GsvNpuStore]，不可用时自动回退 CPU） */
        val gsvNpu: Boolean = false,
        /** GSV 首段切短先出（[TtsText.leadSplit]），首块更快 */
        val leadChunk: Boolean = true,
        /** 切句方式（C2-20）与段间停顿 */
        val cut: TtsText.Cut = TtsText.Cut.DEFAULT,
        val pauseMs: Int = TtsText.PAUSE_MS,
        /** GSV 段间并行：第 n+1 段的 AR 与第 n 段的 SoVITS 同时跑（整段解码，结果与串行逐位相同） */
        val gsvPipeline: Boolean = true,
        /** GSV AR 侧线程数（BERT / encoder / prefill / decode）；0 = 自动（[GsvThreads]）。改了要重载引擎 */
        val gsvArThreads: Int = 0,
        /** GSV SoVITS 线程数；0 = 自动（[GsvThreads]，不超过 synthesize 的 threads）。基准对照用 */
        val gsvVitsThreads: Int = 0,
        /** 装了 INT8 SoVITS（vits_int8.onnx，gsv-vits-int8-model.zip）时用它，默认开；关掉用 fp32 vits.onnx */
        val gsvVitsInt8: Boolean = true,
        /** ORT 线程池自旋（默认开 = ORT 默认）；基准对照用 */
        val gsvSpin: Boolean = true,
        /** 边生成边播的起播等待上限（毫秒，[HOLD_CAP_MAX_MS]）；0 = 第一段一出来就播 */
        val holdCapMs: Long = HOLD_CAP_MAX_MS,
        /** 语速（0.5–2，合成后 WSOLA 变速不变调，所有后端都生效；2026-12-31 前这个滑块没接上）。系统 TTS 用系统给的语速 */
        val speed: Float = 1f,
    ) {

        companion object {
            fun fromPrefs(ctx: Context): Opts {
                migratePrefs(ctx)
                val p = Prefs.main(ctx)
                return Opts(
                    backend = normalizeBackend(p.getString("ttsBackend", GSV)),
                    voice = p.getString("ttsEmotion", "calm") ?: "calm",
                    gsvVoice = p.getString("ttsGsvVoice", "") ?: "",
                    seedLocked = p.getBoolean("ttsSeedLocked", false), seed = p.getLong("ttsSeed", -1L),
                    temperature = p.getFloat("ttsTemperature", 1.0f), topK = p.getInt("ttsTopK", 15),
                    topP = p.getFloat("ttsTopP", 1.0f), repetition = p.getFloat("ttsRepetition", 1.35f),
                    remote = TtsRemoteConfig.fromJson(p.getString("ttsRemote", null)),
                    m5Voice = p.getString("ttsM5Voice", M5Voices.BUILTIN) ?: M5Voices.BUILTIN,
                    m5Parallel = p.getBoolean("ttsM5Parallel", true),
                    m5Continue = p.getBoolean(M5Backend.PREF_CONTINUE, true),
                    m5Npu = p.getBoolean(M5NpuStore.PREF, false),
                    gsvNpu = p.getBoolean(GsvNpuStore.PREF, false),
                    leadChunk = p.getBoolean("ttsLeadChunk", true),
                    cut = TtsText.Cut.of(p.getString("ttsCut", null)), pauseMs = p.getInt("ttsPauseMs", TtsText.PAUSE_MS),
                    // 段内流式（ttsGsvStream）2026-12-30 起已移除：旧配置里存的开关不再读
                    gsvPipeline = p.getBoolean("ttsGsvPipeline", true), gsvArThreads = p.getInt("ttsGsvArThreads", 0),
                    gsvVitsInt8 = p.getBoolean("ttsGsvVitsInt8", true),
                    holdCapMs = if (p.getBoolean("ttsHoldStart", true)) HOLD_CAP_MAX_MS else 0,
                    speed = p.getFloat("ttsSpeed", 1f).coerceIn(0.5f, 2f),
                )
            }
        }
    }

    class Result(
        val audio: FloatArray, val sampleRate: Int, val backend: String, val baseSeed: Long,
        val segments: Int, val cacheHits: Int, val steps: Int,
        val stageMs: LinkedHashMap<String, Long>, val synthMs: Long, val log: String,
        /** 本次加载引擎用的时间（已加载为 0） */
        val loadMs: Long = 0,
        /** 从开始合成到第一段音频出来（可以开始播放）的时间；第一段命中缓存时为 0 */
        val firstSegMs: Long = 0,
        /** 从开始合成到第一次 onAudio（真实首块）的时间；没传 onAudio 时等于 [firstSegMs] */
        val firstAudioMs: Long = 0,
        /** 分段计时（timing.json） */
        val segTimings: List<SegTiming> = emptyList(),
        /** 合成成功但要提示用户的事（GSV 没装英文前端包、英文被略过）；没有为 null */
        val notice: String? = null,
    ) {
        /**
         * 分段计时 JSON（思路同 tuxKOH/GPT-SoViTs-android 的 timing.json，字段自定）：每段文本、是否命中缓存、AR 步数、
         * 各阶段耗时（GSV：g2p / bert / encoder / AR / vits…），以及加载、首块、合计、RTF。
         */
        fun timingJson(): String {
            val sec = audio.size.toDouble() / sampleRate
            val j = org.json.JSONObject()
                .put("time", System.currentTimeMillis()).put("backend", backend).put("seed", baseSeed)
                .put("segments", segments).put("cache_hits", cacheHits).put("steps", steps)
                .put("load_ms", loadMs).put("first_segment_ms", firstSegMs).put("first_chunk_ms", firstAudioMs)
                .put("synth_ms", synthMs).put("audio_sec", sec).put("rtf", if (sec > 0) synthMs / 1000.0 / sec else 0.0)
            j.put("stage_ms", org.json.JSONObject().apply { for ((k, v) in stageMs) put(k, v) })
            j.put("segment_timings", org.json.JSONArray().apply {
                for (t in segTimings) put(org.json.JSONObject().put("index", t.index).put("text", t.text).put("cached", t.cached)
                    .put("steps", t.steps).put("total_ms", t.totalMs).put("audio_sec", t.audioSec)
                    .put("pause_after_ms", t.pauseAfterMs)
                    .put("stage_ms", org.json.JSONObject().apply { for ((k, v) in t.stageMs) put(k, v) }))
            })
            return j.toString(1)
        }
    }

    class SegTiming(val index: Int, val text: String, val cached: Boolean, val steps: Int, val totalMs: Long,
                    val audioSec: Double, val pauseAfterMs: Int, val stageMs: Map<String, Long>)

    /** 流式输出：按顺序送出的 PCM 块（含段间停顿与命中缓存的段），[sampleRate] 为该次结果的采样率 */
    fun interface AudioSink {
        fun on(pcm: FloatArray, sampleRate: Int)
        /**
         * 起播等待提示（[System.currentTimeMillis] 时刻）：播放器最好等到这时再开播（合成结束就不必等）。可能被调用多次（重新估计，可提前也可推后），
         * 已开播后忽略。在第一块之前就会调用。默认不理（系统 TTS 等）。
         */
        fun holdUntil(epochMs: Long) {}
    }

    /** [stage] 给人看的阶段；[progress] 0..1；[steps] 累计 AR 步 / 帧 */
    fun interface Progress { fun on(stage: String, progress: Float, steps: Int) }

    private val lock = Any()
    private var backend: TtsBackend? = null
    private var backendKey = ""
    val cache = TtsPcmCache()

    @Volatile var busy = false; private set

    /** GSV 本次的 (AR, SoVITS) 线程 */
    fun gsvThreads(o: Opts, threads: Int): Pair<Int, Int> =
        GsvThreads.split(Runtime.getRuntime().availableProcessors(), threads, o.gsvPipeline, o.gsvArThreads, o.gsvVitsThreads, o.gsvVitsInt8)

    private fun keyOf(o: Opts, threads: Int) = when (o.backend) {
        REMOTE -> REMOTE + o.remote.toJson(); M5 -> M5 + (if (o.m5Parallel) ":par" else "") + (if (o.m5Npu) ":npu" else "")
        GSV -> gsvThreads(o, threads).let { (a, v) -> "$GSV:ar$a:v$v:${if (o.gsvVitsInt8) "q8" else "f32"}:${if (o.gsvSpin) "spin" else "nospin"}" + (if (o.gsvNpu) ":npu" else "") }
        else -> o.backend
    }

    private fun create(ctx: Context, o: Opts, arThreads: Int): TtsBackend = when (o.backend) {
        M5 -> M5Backend(ctx, o.m5Parallel, o.m5Npu)
        REMOTE -> RemoteBackend(o.remote)
        else -> {
            // 系统 TTS / 本机接口可能在 TTS 页打开前就用到：先补齐随 APK 的中文文本前端资源
            runCatching { TtsAssetStore.unpackTextAssets(ctx) }   // 英文前端是可选包（gsv-en-frontend），不在 APK 里
            GsvBackend(TtsAssetStore.dir(ctx), arThreads, o.gsvVitsInt8, o.gsvSpin, if (o.gsvNpu) ctx else null) { v -> gsvRef(ctx, v) }
        }
    }

    /** 与合成互斥地做一件事（本机接口建临时音色时先放掉引擎再跑建音色模型） */
    fun <T> exclusive(block: () -> T): T = synchronized(lock) {
        busy = true
        try { block() } finally { busy = false }
    }

    /** GSV 本次用的参考 key：选了自定义音色且还在 → "u:<id>"，否则内置语气 key */
    fun gsvKey(ctx: Context, o: Opts): String =
        if (o.gsvVoice.isNotEmpty() && GsvVoices.get(ctx, o.gsvVoice) != null) GsvVoices.PREFIX + o.gsvVoice else o.voice

    /** 按 key 读参考特征与参考文本：自定义音色读 voices/，内置读 ref/ref_zh_<语气>.refbin（中文，默认）或 ref/ref_<语气>.refbin（日语） */
    fun gsvRef(ctx: Context, key: String): Pair<TtsEngine.RefFeatures, String>? =
        if (GsvVoices.isKey(key)) GsvVoices.load(ctx, GsvVoices.idOf(key))
        else RefFeatureStore.load(ctx, key)?.let { it.feat to it.text }

    /** 后端能不能用（不加载），不能用时返回给人看的原因 */
    fun unavailable(ctx: Context, o: Opts): String? = when (o.backend) {
        M5 -> if (M5AssetStore.ready(ctx)) null else tr("M5 离线模型还没下载")
        REMOTE -> if (o.remote.usable) null else tr("远程合成还没填服务地址")
        else -> when {
            !TtsAssetStore.status(ctx).ready -> tr("合成模型未就绪")
            TtsAssetStore.refsReady(ctx).isEmpty() && !GsvVoices.isKey(gsvKey(ctx, o)) -> tr("还没有参考特征")
            else -> null
        }
    }

    /** 释放模型（切后端、删模型、内存紧张时） */
    fun release() = synchronized(lock) { runCatching { backend?.close() }; backend = null; backendKey = "" }

    fun synthesize(ctx: Context, text: String, o: Opts, progress: Progress? = null, threads: Int = 4, onAudio: AudioSink? = null): Result = synchronized(lock) {
        busy = true
        try { run(ctx, text, o, progress, threads, onAudio) } finally { busy = false }
    }

    private fun run(ctx: Context, text: String, o: Opts, progress: Progress?, threads: Int, onAudio: AudioSink?): Result {
        val sb = StringBuilder()
        unavailable(ctx, o)?.let { error(it) }
        val key = keyOf(o, threads)
        var be = backend
        var loadMs = 0L
        if (be == null || !be.loaded || backendKey != key) {
            val tl = System.currentTimeMillis()
            runCatching { be?.close() }; backend = null
            progress?.on(tr("加载引擎…"), 0.02f, 0)
            val (arT, vitsT) = if (o.backend == GSV) gsvThreads(o, threads) else 0 to threads
            val nb = create(ctx, o, arT)
            val info = nb.load(vitsT)
            sb.append(tr("引擎加载：")).append(info).append('\n')
            L.i("TtsBackend ${nb.id} $info")
            if (!nb.loaded) { nb.close(); error(tr("TTS 引擎加载失败：{0}", info)) }
            backend = nb; backendKey = key; be = nb
            loadMs = System.currentTimeMillis() - tl
        }
        val gKey = if (o.backend == GSV) gsvKey(ctx, o) else ""
        if (o.backend == GSV) {
            progress?.on(tr("读取参考特征…"), 0.1f, 0)
            gsvRef(ctx, gKey) ?: error(if (GsvVoices.isKey(gKey)) tr("读取音色失败：{0}", GsvVoices.idOf(gKey)) else tr("读取参考特征失败：ref_{0}.refbin", gKey))
        }
        // 含汉字就做数字规范化（只改数字、单位、日期，英文原样）：端侧模型直接读阿拉伯数字容易念错
        val norm = when {
            be.mixedNormalize -> TtsText.normalizeMixed(text)
            be.latinOk && text.none { it in '\u4e00'..'\u9fff' } -> text
            else -> TtsText.normalize(text)
        }
        // 默认按标点切、每段不超过后端建议长度；用户选了别的切句方式时上限放宽到引擎能接受的长度
        val maxUnits = if (o.cut == TtsText.Cut.PUNCT) be.maxSegmentUnits else be.hardMaxUnits
        val cutSegs = TtsText.cut(norm, o.cut, maxUnits = maxUnits, pauseMs = o.pauseMs)
            .filter { seg -> if (be.latinOk) seg.text.any { it.isLetterOrDigit() } else seg.text.any { it in '\u4e00'..'\u9fff' } }
        // GSV 整段合成：首段切出一个短块先合成先播（C2-19），首块时间约正比于首段长度
        val lead = o.backend == GSV && o.leadChunk && o.cut != TtsText.Cut.NONE
        val leadSegs = if (lead)
            TtsText.leadSplit(cutSegs, pauseMs = minOf(TtsText.LEAD_PAUSE_MS, o.pauseMs.coerceAtLeast(0)),
                fallbackPauseMs = minOf(TtsText.LEAD_FALLBACK_PAUSE_MS, o.pauseMs.coerceAtLeast(0)),
                wordEnds = { be.wordEnds(it) }) else cutSegs
        // 段间并行（GSV 两段式）：下一段的 AR 与这一段的 SoVITS 同时跑
        val two = if (o.backend == GSV && o.gsvPipeline) be as? TtsTwoStage else null
        // 边生成边播 + 段间并行：首句短块之后的长段在逗号处再切到不超过 PIPE_SEG_UNITS 字，后面的段早点出来（2026-12-30 真机段间断粮）
        val segs = if (lead && two != null && onAudio != null)
            TtsText.capSegments(leadSegs, pauseMs = minOf(TtsText.LEAD_PAUSE_MS, o.pauseMs.coerceAtLeast(0))) else leadSegs
        if (segs.isEmpty()) {
            error(if (be.latinOk) tr("文本里没有可读的内容")
                  else tr("文本里没有可读的汉字。端侧 G2P 只支持中文，英文和 emoji 会被丢掉 —— 请改成中文再合成。") +
                      (if (be.id == GSV) tr("（未装英文前端包：在「模型管理 → 导入模型」导入 {0} 后可读英文）", TtsAssetStore.EN_PACK) else ""))
        }
        // GSV 没装英文前端包：英文单词被略过、只读中文（与加英文前端之前相同），提示一次去导入
        val notice = if (be.id == GSV && !be.latinOk && micmask.core.LangSplit.hasLatin(text))
            tr("没装英文前端包，文本里的英文已略过、只读了中文。在「模型管理 → 导入模型」导入 {0} 后可读英文和中英混合", TtsAssetStore.EN_PACK)
                .also { sb.append(it).append('\n'); L.i("tts> GSV 无英文前端包，英文略过") } else null
        val n = segs.size
        val baseSeed = TtsSeed.base(o.seedLocked, o.seed)
        sb.append(tr("后端 {0}，分 {1} 段，种子 {2}\n", be.id.substringBefore(':', be.id), n, baseSeed))
        sb.append(tr("切句 {0}，段间停顿 {1} ms\n", o.cut.id, o.pauseMs))
        if (two != null && n > 1) sb.append(tr("段间并行：下一段的 AR 与本段的 SoVITS 同时算\n"))
        L.i("tts> ${be.id} 分 $n 段，种子 $baseSeed：" + segs.joinToString(" | ") { it.text })

        val sr = be.sampleRate
        // 语速：送出的每块流式变速；存下的整段在最后一次变速（同样算法，结果逐样本相同）。估起播等待时音频时长按变速后算
        val spd = o.speed.toDouble().coerceIn(0.5, 2.0).let { if (kotlin.math.abs(it - 1.0) < micmask.core.Wsola.EPS) 1.0 else it }
        val wsola = if (onAudio != null && spd != 1.0) micmask.core.Wsola(sr, spd) else null
        if (spd != 1.0) sb.append(tr("语速 %.2fx（变速不变调）\n").format(spd))
        val pieces = ArrayList<FloatArray>(n * 2)
        val stageMs = LinkedHashMap<String, Long>()
        var steps = 0; var hits = 0; var firstSegMs = 0L; var firstAudioMs = 0L
        val segTimings = ArrayList<SegTiming>(n)
        fun reqOf(k: Int, seg: TtsText.Segment, prev: String = "") = TtsRequest(seg.text, when (o.backend) { GSV -> gKey; M5 -> o.m5Voice; else -> "-" }, TtsSeed.forSegment(baseSeed, k),
            o.temperature, o.topK, o.topP, o.repetition, opening = k == 0, prev = prev)
        fun keyOfReq(req: TtsRequest) = req.cacheKey(be.cacheTag)
        val tAr = System.currentTimeMillis()
        // 真流式后端（M5）的自适应预缓冲：按测到的出块速度估计会不会断粮，晚一点开播（上限开始出声后 0.8–5 s）
        val chunkHold = if (onAudio != null && o.holdCapMs > 0 && be.chunkStreaming)
            TtsChunkHold(segs.sumOf { TtsText.units(it.text).coerceAtLeast(1) }) else null
        var chunkHoldLogged = 0L
        fun out(pcm: FloatArray, isPause: Boolean = false) {
            if (onAudio == null || pcm.isEmpty()) return
            chunkHold?.let { h ->
                val now = System.currentTimeMillis()
                val ms = h.chunk(now - tAr, (pcm.size * 1000L / sr / spd).toLong(), isPause)
                if (ms != null) {
                    onAudio.holdUntil(now + ms)
                    if (ms > 0 && (chunkHoldLogged == 0L || now - chunkHoldLogged > 1000)) {
                        chunkHoldLogged = now; L.i("tts> 预缓冲等待 $ms ms（${h.describe()}）")
                    }
                }
            }
            if (firstAudioMs == 0L) {
                firstAudioMs = (System.currentTimeMillis() - tAr).coerceAtLeast(1)
                L.i("tts> ${be.id} 首块 $firstAudioMs ms（${pcm.size * 1000L / sr} ms 音频）")
            }
            val y = wsola?.process(pcm) ?: pcm
            if (y.isNotEmpty()) onAudio.on(y, sr)
        }
        // 起播等待（边生成边播）：按测到的速度把后面各段推一遍，估计「现在开播会不会在后面断粮」，会就提示播放器晚点开播，最多到上限
        val segUnits = segs.map { TtsText.units(it.text).coerceAtLeast(1) }
        // 跨段续写（M5）：第 n>0 段都接第 1 段（请求里带第 1 段的 chainId，缓存 key 因此含第 1 段）。
        // 不接「上一段」：沙盒实测逐段接会累积漂移（音高一段比一段低、与参考越来越远），接固定的第 1 段不累积（2026-12-31，/workspace/work/m5cont）。
        // chainId 用后端 id 算（不用 cacheTag）：NPU 只管 codec，生成的码与 codec 无关，中途 NPU 回退 CPU 也接得上
        (be as? M5Backend)?.continueSegments = o.m5Continue
        val chain = be.continuation
        val reqsAll = ArrayList<TtsRequest>(n).also { l ->
            for ((k, seg) in segs.withIndex()) l += reqOf(k, seg, if (chain && k > 0) l[0].chainId(be.id) else "")
        }
        if (chain && n > 1) sb.append(tr("跨段续写：第 2 段起都接着第 1 段的声音合成\n"))
        val cachedAll = reqsAll.map { cache.get(keyOfReq(it)) }
        val hold = if (onAudio != null && o.holdCapMs > 0 && n > 1)
            TtsStartHold(segUnits, segs.map { it.pauseAfterMs.toLong() }, pipelined = two != null, capMaxMs = o.holdCapMs, cached = cachedAll.map { it != null })
        else null
        var holdLogged = false
        fun maybeHold(k: Int, audioSamples: Int, r: TtsSegmentResult?, arMs: Long, vitsMs: Long, arLoopMs: Long = -1) {
            val h = hold ?: return
            val now = System.currentTimeMillis()
            val elapsed = now - tAr
            val ms = h.update(k, elapsed, (audioSamples * 1000L / sr / spd).toLong(), r != null, arMs, vitsMs, arLoopMs)
            if (ms == null) return
            onAudio!!.holdUntil(now + ms)
            if (ms > 0 || !holdLogged) { holdLogged = true; L.i("tts> 起播等待 $ms ms（段 ${k + 1}/$n，已用 $elapsed ms，${h.describe()}）") }
            if (ms > 0 && firstAudioMs == 0L) sb.append(tr("起播等待约 {0} ms（估计后面会断粮）\n", ms))
        }
        fun stepFn(k: Int, p0: Float, span: Float, segTag: String): (Int) -> Unit = { step ->
            val p = p0 + span * (0.9f * (1f - kotlin.math.exp(-step / 60f)))
            if (step % 10 == 0) L.i("tts> 段 %d/%d 第 %d 步，已用 %.1f 秒".format(k + 1, n, step, (System.currentTimeMillis() - tAr) / 1000f))
            progress?.on(tr("推理中（{0}第 %d 步，%.0f 秒）…", segTag).format(step, (System.currentTimeMillis() - tAr) / 1000f), p, steps + step)
        }
        fun done(k: Int, seg: TtsText.Segment, r: TtsSegmentResult, ck: String) {
            cache.put(ck, r.audio); pieces.add(r.audio)
            chunkHold?.segDone(segUnits[k], (r.audio.size * 1000L / sr / spd).toLong())
            segTimings += SegTiming(k, seg.text, false, r.steps, r.totalMs, r.audio.size.toDouble() / sr, seg.pauseAfterMs, LinkedHashMap(r.stageMs))
            if (k == 0) firstSegMs = System.currentTimeMillis() - tAr
            for ((name, ms) in r.stageMs) stageMs[name] = (stageMs[name] ?: 0L) + ms
            steps += r.steps
            if (n > 1) sb.append(tr("段 {0}：{1} 步，{2} ms\n", k + 1, r.steps, r.totalMs))
        }
        fun hit(k: Int, seg: TtsText.Segment, cached: FloatArray) {
            hits++; maybeHold(k, cached.size, null, 0, 0); pieces.add(cached); out(cached)
            chunkHold?.segDone(segUnits[k], (cached.size * 1000L / sr / spd).toLong())
            segTimings += SegTiming(k, seg.text, true, 0, 0, cached.size.toDouble() / sr, seg.pauseAfterMs, emptyMap())
            if (n > 1) sb.append(tr("段 {0}：复用缓存\n", k + 1))
        }
        /** 每段计时（2026-12-30：下一份真机日志直接看出段间并行时 AR / SoVITS 各自多慢、谁拖后腿） */
        fun segLog(k: Int, frames: Int, arAllMs: Long, arLoopMs: Long, vitsMs: Long, waitArMs: Long, samples: Int) {
            val f = frames.coerceAtLeast(1)
            L.i("tts> 段 %d/%d：%d 帧 / 音频 %d ms；AR 段 %d ms（循环 %.1f ms/帧）、SoVITS %d ms（%.1f ms/帧）%s；已用 %d ms".format(
                k + 1, n, frames, samples * 1000L / sr, arAllMs, arLoopMs.toDouble() / f, vitsMs, vitsMs.toDouble() / f,
                if (two != null) "，SoVITS 等 AR $waitArMs ms" else "", System.currentTimeMillis() - tAr))
        }
        fun pause(k: Int, seg: TtsText.Segment) {
            if (seg.pauseAfterMs > 0 && k < n - 1) FloatArray(sr * seg.pauseAfterMs / 1000).let { pieces.add(it); out(it, isPause = true) }
        }
        if (two != null && n > 1) {
            // 段间并行：AR 在后台线程按顺序一段段跑（可以领先），本线程按顺序等每段的语义 token → SoVITS → 送出。
            // 送音频始终在调用线程（系统 TTS 的回调要求在合成线程上）。结果与串行逐位相同（种子按段、噪声按段）。
            val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "tts-ar").apply { isDaemon = true } }
            var waitMs = 0L
            try {
                val reqs = reqsAll
                val futs = segs.mapIndexed { k, _ ->
                    if (cachedAll[k] != null) null else {
                        val segTag = tr("第 {0}/{1} 段，", k + 1, n)
                        val p0 = 0.3f + 0.65f * k / n; val span = 0.65f / n
                        exec.submit(java.util.concurrent.Callable {
                            progress?.on(tr("推理中（{0}…）", segTag.trimEnd('，')), p0, steps)
                            two.semantic(reqs[k], stepFn(k, p0, span, segTag)).also { hold?.arDone(k, System.currentTimeMillis() - tAr) }
                        })
                    }
                }
                for ((k, seg) in segs.withIndex()) {
                    val c = cachedAll[k]
                    if (c != null) { hit(k, seg, c); pause(k, seg); continue }
                    val tw = System.currentTimeMillis()
                    val sem = try { futs[k]!!.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                    val w = System.currentTimeMillis() - tw
                    waitMs += w
                    val r = two.vocode(sem)
                    done(k, seg, r, keyOfReq(reqs[k]))
                    val vMs = r.stageMs["vits"] ?: 0L
                    segLog(k, sem.steps, sem.arMs, r.stageMs["AR"] ?: 0L, vMs, w, r.audio.size)
                    maybeHold(k, r.audio.size, r, sem.arMs, vMs, r.stageMs["AR"] ?: -1L)
                    out(r.audio)
                    pause(k, seg)
                }
            } finally {
                // 出错时等后台 AR 收手再放锁，免得下一次合成 / 释放模型时它还在用会话
                exec.shutdownNow()
                runCatching { exec.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS) }
            }
            stageMs["vits_wait"] = waitMs
        } else for ((k, seg) in segs.withIndex()) {
            val segTag = if (n > 1) tr("第 {0}/{1} 段，", k + 1, n) else ""
            val p0 = 0.3f + 0.65f * k / n; val span = 0.65f / n
            val req = reqsAll[k]
            val ck = keyOfReq(req)
            val cached = cache.get(ck)
            if (cached != null) hit(k, seg, cached)
            else {
                progress?.on(tr("推理中（{0}…）", segTag.trimEnd('，')), p0, steps)
                val onStep = stepFn(k, p0, span, segTag)
                // 起播等待要在送出第一块之前算好：整段出的后端先合成再送；真流式（M5）边合成边送，不做等待
                val r = if (onAudio != null && be.chunkStreaming) be.synthesizeStream(req, onStep) { out(it) } else be.synthesize(req, onStep)
                done(k, seg, r, ck)
                val vMs = r.stageMs["vits"] ?: 0L
                if (be.id == GSV) segLog(k, r.steps, r.totalMs - vMs, r.stageMs["AR"] ?: 0L, vMs, 0, r.audio.size)
                if (onAudio != null && !be.chunkStreaming) {
                    maybeHold(k, r.audio.size, r, r.totalMs - vMs, vMs, r.stageMs["AR"] ?: -1L)
                    out(r.audio)
                }
            }
            pause(k, seg)
        }
        val raw = FloatArray(pieces.sumOf { it.size })
        run { var off = 0; for (p in pieces) { System.arraycopy(p, 0, raw, off, p.size); off += p.size } }
        wsola?.flush()?.let { if (it.isNotEmpty()) onAudio?.on(it, sr) }
        val audio = if (spd != 1.0) micmask.core.Wsola.stretch(raw, sr, spd) else raw
        val synthMs = System.currentTimeMillis() - tAr
        val arMs = stageMs["AR"] ?: 0L
        for ((name, ms) in stageMs) {
            if (name == "AR" && steps > 0) sb.append(tr("AR %d 步 %.1f ms/帧 共 %d ms\n").format(steps, arMs.toDouble() / steps, ms))
            else sb.append("%s %d ms\n".format(name, ms))
        }
        if (hits > 0) sb.append(tr("复用缓存 {0} 段\n", hits))
        val sec = audio.size.toDouble() / sr
        sb.append(tr("合计 %d ms，音频 %.2f 秒，RTF %.2f\n").format(synthMs, sec, if (sec > 0) synthMs / 1000.0 / sec else 0.0))
        return Result(audio, sr, be.id, baseSeed, n, hits, steps, stageMs, synthMs, sb.toString(), loadMs, firstSegMs,
            if (onAudio != null && firstAudioMs > 0) firstAudioMs else firstSegMs, segTimings, notice)
    }
}

/**
 * 边生成边播的起播等待（2026-12-30 第二版，vivo V2329A f966502 日志：GSV 段间并行 RTF≈1.35，起播只等了约 1 s（旧版上限是开始合成后 6 s），
 * 之后在 5 个段间各断 0.6–2.6 s，共约 8 s）。
 *
 * 每送出一段前，按**已测到的**每字 AR / SoVITS 耗时、每字音频时长和**剩下每一段的字数**，把后面的时间线推一遍：
 * - 段间并行：AR 线程一段接一段跑（已经跑完的段用真实完成时刻 [arDone]），SoVITS 等本段 AR 出来、上一段 SoVITS 做完才开始；
 * - 串行：后面每段 = AR + SoVITS 依次。
 * 第 j 段预计 v_j 时刻出来，开播时刻 S 要满足 S + （j 之前排着的音频）≥ v_j，取所有段的最大值，就是「从这时开播到结尾都不断」的最早时刻。
 * 比旧版的「总量线性近似」多看了段长不均（短首块后接长段）。
 *
 * 等待上限（从开始合成算）：预计总音频的 [capFrac]（默认 35%），夹在 [capMinMs]（6 s）与 [capMaxMs]（默认 10 s）之间——
 * 长文本 RTF>1 时完全不断要等很久，宁可后面少断几次也不让开头等太久。差额小于 [MIN_HOLD_MS] 不等。
 *
 * 每字耗时：SoVITS 取已合成段的平均；AR 在段间并行时只取与 SoVITS 重叠跑的段（第一段的 AR 是单独跑的，乘 [AR_PIPE_CONTENTION] 估）。
 * 估计都乘 [MARGIN] 留余量。纯函数（除了 [arDone] 由 AR 线程写，方法都加锁），可单测。
 */
class TtsStartHold(
    private val units: List<Int>,
    /** 每段之后的停顿（毫秒），最后一段的忽略 */
    private val pauses: List<Long>,
    private val pipelined: Boolean,
    private val capMaxMs: Long = TtsHub.HOLD_CAP_MAX_MS,
    /** 哪些段命中缓存（不用合成） */
    private val cached: List<Boolean> = List(units.size) { false },
    private val capMinMs: Long = TtsHub.HOLD_CAP_MIN_MS,
    private val capFrac: Double = TtsHub.HOLD_CAP_FRAC,
) {
    companion object {
        const val MARGIN = 1.08
        const val MIN_HOLD_MS = 300L
        /** 段间并行时 AR 比单独跑慢的倍数（第一段还没测到重叠时用）。f966502 真机 4+4 线程 25→36–44 ms/帧 ≈1.5；
         *  ff71b59 真机（AR 2 + SoVITS 4，INT8）单独 24.6、重叠 22.8–26.8 ms/帧 → 基本不抢，1.35→1.05（旧值在 7 段长文多等约 3 s） */
        const val AR_PIPE_CONTENTION = 1.05
    }

    private val n = units.size
    private val u = IntArray(n) { units[it].coerceAtLeast(1) }
    private val audio = LongArray(n) { -1 }
    private val ar = LongArray(n)
    private val vits = LongArray(n)
    /** 每段 AR 自回归循环耗时（-1 = 不知道）；AR 段 − 循环 = 每段固定开销（G2P / BERT / encoder / prefill，真机约 0.7 s） */
    private val arLoop = LongArray(n) { -1 }
    private val synth = BooleanArray(n)
    private val arEnd = LongArray(n) { -1 }
    private var firstSynth = -1

    var arMsPerUnit = 0.0; private set
    /** AR 每段固定开销（知道循环耗时时才有，否则 0、全算进每字） */
    var arFixedMs = 0.0; private set
    var vitsMsPerUnit = 0.0; private set
    var audioMsPerUnit = 0.0; private set
    /** 最近一次估的：剩下的合成还要多久、剩下的音频多长、上限 */
    var lastRemSynthMs = 0L; private set
    var lastRemAudioMs = 0L; private set
    var lastCapMs = 0L; private set

    private fun pauseAfter(i: Int): Long = if (i < n - 1) pauses.getOrElse(i) { 0L }.coerceAtLeast(0) else 0L

    /** AR 线程：第 [k] 段的语义 token 出来了（[elapsedMs] 距开始合成） */
    @Synchronized fun arDone(k: Int, elapsedMs: Long) { if (k in 0 until n) arEnd[k] = elapsedMs }

    /**
     * 第 [k] 段的音频即将送出时调用。[audioMs] 本段音频；[synthesized] = 刚合成（false = 命中缓存）；[arMs]/[vitsMs] 本段两步耗时
     * （段间并行时 arMs = 本段 G2P…AR 全部）。返回从现在起还要等多少毫秒（0 = 现在就播）；已过上限或还估不出来时返回 null（不提示）。
     */
    @Synchronized fun update(k: Int, elapsedMs: Long, audioMs: Long, synthesized: Boolean, arMs: Long, vitsMs: Long, arLoopMs: Long = -1): Long? {
        if (k !in 0 until n) return null
        audio[k] = audioMs.coerceAtLeast(0); synth[k] = synthesized
        if (synthesized) {
            ar[k] = arMs.coerceAtLeast(0); vits[k] = vitsMs.coerceAtLeast(0); if (firstSynth < 0) firstSynth = k
            arLoop[k] = if (arLoopMs in 1..arMs) arLoopMs else -1
        }
        // 每字音频
        var au = 0L; var auU = 0
        for (i in 0..k) if (audio[i] >= 0) { au += audio[i]; auU += u[i] }
        audioMsPerUnit = if (auU > 0) au.toDouble() / auU else 0.0
        // 每字合成
        // 知道循环耗时时 AR = 每段固定开销 + 每字循环（短首段不会把固定开销摊成很大的每字耗时）
        var vs = 0L; var vsU = 0; var a = 0L; var aU = 0; var fx = 0L; var fxN = 0
        for (i in 0..k) if (synth[i]) {
            vs += vits[i]; vsU += u[i]
            val loop = arLoop[i]
            if (loop >= 0) { fx += ar[i] - loop; fxN++ }
            if (!pipelined || i != firstSynth) { a += if (loop >= 0) loop else ar[i]; aU += u[i] }
        }
        if (vsU == 0) return null
        vitsMsPerUnit = vs.toDouble() / vsU
        arFixedMs = if (fxN > 0) fx.toDouble() / fxN else 0.0
        val first = arLoop[firstSynth].let { if (it >= 0) it else ar[firstSynth] }
        arMsPerUnit = if (aU > 0) a.toDouble() / aU else first.toDouble() / u[firstSynth] * AR_PIPE_CONTENTION
        // 排在 j 之前的音频（从第 0 段起算；开播前全部还在手里）
        var queued = 0L
        for (i in 0..k) queued += audio[i].coerceAtLeast(0) + pauseAfter(i)
        var remAudio = 0.0
        var need = elapsedMs.toDouble()   // 最早开播时刻
        var prevAr = if (arEnd[k] >= 0) arEnd[k].toDouble() else elapsedMs.toDouble()
        var prevV = elapsedMs.toDouble()
        var ahead = queued.toDouble()
        for (j in k + 1 until n) {
            val c = cached.getOrElse(j) { false }
            val v: Double
            if (pipelined) {
                val aEnd = when {
                    c -> prevAr
                    arEnd[j] >= 0 -> arEnd[j].toDouble()
                    else -> maxOf(prevAr + (arFixedMs + u[j] * arMsPerUnit) * MARGIN, elapsedMs.toDouble())
                }
                prevAr = aEnd
                v = if (c) prevV else maxOf(aEnd, prevV) + u[j] * vitsMsPerUnit * MARGIN
            } else {
                v = if (c) prevV else prevV + (arFixedMs + u[j] * (arMsPerUnit + vitsMsPerUnit)) * MARGIN
            }
            prevV = v
            need = maxOf(need, v - ahead)
            val segAudio = u[j] * audioMsPerUnit + pauseAfter(j)
            ahead += segAudio; remAudio += segAudio
        }
        lastRemSynthMs = (prevV - elapsedMs).toLong().coerceAtLeast(0)
        lastRemAudioMs = remAudio.toLong()
        val cap = minOf(capMaxMs, maxOf(capMinMs, (capFrac * (queued + remAudio)).toLong()))
        lastCapMs = cap
        if (elapsedMs >= cap) return null
        val hold = (need - elapsedMs).toLong()
        if (hold < MIN_HOLD_MS) return 0
        return minOf(hold, cap - elapsedMs).coerceAtLeast(0)
    }

    fun describe(): String = "AR %.0f（每段另加 %.0f）/ SoVITS %.0f ms/字合成，%.0f ms/字音频，剩余合成约 %d ms、音频约 %d ms，上限 %d ms%s".format(
        arMsPerUnit, arFixedMs, vitsMsPerUnit, audioMsPerUnit, lastRemSynthMs, lastRemAudioMs, lastCapMs, if (pipelined) "，段间并行" else "")
}

/**
 * GSV 两个会话的线程分配（2026-12-30）。f966502 真机（SM8650，8 核 = 1+5 大核 + 2 小核）段间并行用 AR 4 + SoVITS 4 线程：
 * 8 个线程把小核也占上、互相抢，AR 每帧 25→36–44 ms，SoVITS 约 35→52 ms，并行等于白做。
 * 默认：段间并行时 AR 2 线程、SoVITS 用剩下的大核（8 核及以上留出 2 个小核），不超过调用方给的 [threads]；串行时两边都用 [threads]。
 */
object GsvThreads {
    /** 返回 (AR 线程, SoVITS 线程)。[userAr]/[userVits] > 0 时按用户 / 基准指定 */
    fun split(cores: Int, threads: Int, pipelined: Boolean, userAr: Int = 0, userVits: Int = 0, vitsInt8: Boolean = false): Pair<Int, Int> {
        val t = threads.coerceAtLeast(1)
        if (!pipelined) return (if (userAr > 0) userAr else t) to (if (userVits > 0) userVits else t)
        val budget = if (cores >= 8) cores - 2 else cores.coerceAtLeast(2)
        // INT8 声码器（2026-12-31 起默认）快约一倍，瓶颈换成 AR（ff71b59 真机：AR 约 0.8 ms / 音频 ms，SoVITS 约 0.46）：
        // 预算 ≥6 时 AR 3 + SoVITS 3，第一段（AR 单独跑、决定首块）也快些。fp32 仍是 AR 2（bec8a30 基准 ar2 最好）。未真机验证。
        val a = if (userAr > 0) userAr else if (vitsInt8 && budget >= 6) 3 else if (budget >= 5) 2 else 1
        val v = if (userVits > 0) userVits else minOf(t, maxOf(1, budget - a))
        return a to v
    }
}

/**
 * 真流式后端（M5，一段之内每 4 帧出一块）的自适应预缓冲（2026-12-30，vivo V2329A f966502 基准：M5 codec 并行 zh-long RTF 1.13，
 * 第一块 1.38 s 一到就播，后面 48 次各约 60 ms 的小断，共 2.9 s；想一次不断要 4.39 s 才开播）。
 *
 * 每送出一块前估计：剩下的音频 R（总字数 × 每字音频，第一段完成前按 [priorMsPerUnit] 估）按测到的出块速度（第 3 块起：
 * 从第一块到现在的时间 ÷ 之后出的音频）× [MARGIN] 要多久，开播时刻 S 要满足 S + 已出音频 + R ≥ 出完时刻；另外至少攒 [minBufferMs] 音频吸收抖动。
 * 上限：开始出声后再等 预计总音频 × [capFrac]，夹在 [capMinMs]–[capMaxMs]。返回从现在起还要等多少毫秒；过了上限返回 null。纯函数，可单测。
 * 估算（gsvq8/m5_hold_sim.py，线性出块）：zh-long 约 4.4 s 开播、基本不断；zh-short 多等约 0.3 s；en-short 多等约 0.4 s、可能还剩约 0.3 s 断。
 * 2026-12-31 bec8a30 真机（发热档 3）：zh-long 卡在旧上限（10%、≤3 s）4.4 s 开播，仍有 20 次小断共 0.9 s → 上限放到 15%、0.8–5 s（31 s 音频约 4.8 s）。
 */
class TtsChunkHold(
    private val totalUnits: Int,
    private val capMaxMs: Long = 5000,
    private val capMinMs: Long = 800,
    private val capFrac: Double = 0.15,
    private val priorMsPerUnit: Double = 200.0,
    private val minBufferMs: Long = 600,
) {
    companion object { const val MARGIN = 1.08 }

    private var firstAt = -1L
    private var firstProduced = 0L
    private var produced = 0L
    private var chunks = 0
    private var unitsDone = 0
    private var audioDone = 0L
    var rtf = 0.0; private set
    var lastRemAudioMs = 0L; private set

    /** 一段合成完（或命中缓存）：用来算每字音频 */
    fun segDone(units: Int, audioMs: Long) { unitsDone += units.coerceAtLeast(1); audioDone += audioMs.coerceAtLeast(0) }

    /** 一块即将送出：[elapsedMs] 距开始合成，[ms] 这块的时长，[isPause] = 段间静音（不算出块速度） */
    fun chunk(elapsedMs: Long, ms: Long, isPause: Boolean = false): Long? {
        produced += ms.coerceAtLeast(0)
        if (!isPause) chunks++
        if (firstAt < 0) { firstAt = elapsedMs; firstProduced = produced }
        val apu = if (unitsDone > 0) audioDone.toDouble() / unitsDone else priorMsPerUnit
        val total = maxOf(produced.toDouble(), totalUnits * apu)
        val rem = (total - produced).coerceAtLeast(0.0)
        lastRemAudioMs = rem.toLong()
        val deadline = firstAt + minOf(capMaxMs, maxOf(capMinMs, (capFrac * total).toLong()))
        if (elapsedMs >= deadline) return null
        rtf = if (chunks >= 3 && produced > firstProduced) (elapsedMs - firstAt).toDouble() / (produced - firstProduced) else 1.0
        val need = maxOf(rem * rtf * MARGIN - rem - produced, (minBufferMs - produced) * rtf)
        return minOf(need.coerceAtLeast(0.0).toLong(), deadline - elapsedMs)
    }

    fun describe(): String = "出块速度 RTF %.2f，已出 %d ms，剩余音频约 %d ms".format(rtf, produced, lastRemAudioMs)
}
