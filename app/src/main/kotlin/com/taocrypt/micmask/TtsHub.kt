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
     * GSV 段内流式的首块 token 数（15 × 40 ms = 0.6 s 音频）。沙盒拼接质量：15 / 25 token 块的接缝在种子间自然差异以内，
     * 8 token 首块明显更差；PLC110 估算首块约 1.1 s（8 token 约 0.85 s、25 token 约 1.5 s）。未真机。
     */
    const val GSV_STREAM_FIRST = 15
    /** 起播等待上限（毫秒，从开始合成算）：手机算得比播得慢时最多等到这时再开播，换后面少断（[TtsStartHold]） */
    const val HOLD_CAP_MS = 6000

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
        /** GSV 首段切短先出（[TtsText.leadSplit]），首块更快 */
        val leadChunk: Boolean = true,
        /** 切句方式（C2-20）与段间停顿 */
        val cut: TtsText.Cut = TtsText.Cut.DEFAULT,
        val pauseMs: Int = TtsText.PAUSE_MS,
        /**
         * GSV 语义 token 流式（实验，默认关）：有流式 VITS（vits_stream.onnx）时段内边生成边出声，首块不再随句长变长。
         * 2026-12-30 真机（vivo V2329A）+ 用户试听：句中明显卡顿，不采用；只在 debug / bench 包里能打开（[fromPrefs]）。
         */
        val gsvStream: Boolean = false,
        /** 流式时 AR 与 SoVITS 两个线程并行（false = 同一线程交替） */
        val gsvStreamParallel: Boolean = true,
        /** 流式首块 / 最小块 token 数（25 Hz，1 个 = 40 ms；上游默认 8，这里默认 [GSV_STREAM_FIRST]） */
        val gsvStreamFirst: Int = GSV_STREAM_FIRST,
        /** GSV 段间并行：第 n+1 段的 AR 与第 n 段的 SoVITS 同时跑（整段解码，结果与串行逐位相同） */
        val gsvPipeline: Boolean = true,
        /** GSV AR 侧线程数（BERT / encoder / prefill / decode）；0 = 与合成线程数相同。改了要重载引擎 */
        val gsvArThreads: Int = 0,
        /** 边生成边播的起播等待上限（毫秒，[HOLD_CAP_MS]）；0 = 第一段一出来就播 */
        val holdCapMs: Int = HOLD_CAP_MS,
    ) {
        /** 本次 GSV 流式配置；关闭时 null */
        fun gsvStreamConfig(): micmask.core.GsvStreamConfig? =
            if (gsvStream) micmask.core.GsvStreamConfig(block = gsvStreamFirst.coerceIn(8, 128), parallel = gsvStreamParallel) else null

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
                    leadChunk = p.getBoolean("ttsLeadChunk", true),
                    cut = TtsText.Cut.of(p.getString("ttsCut", null)), pauseMs = p.getInt("ttsPauseMs", TtsText.PAUSE_MS),
                    gsvStream = BuildConfig.DEBUG && p.getBoolean("ttsGsvStream", false), gsvStreamParallel = p.getBoolean("ttsGsvStreamPar", true),
                    gsvStreamFirst = p.getInt("ttsGsvStreamFirst", GSV_STREAM_FIRST),
                    gsvPipeline = p.getBoolean("ttsGsvPipeline", true), gsvArThreads = p.getInt("ttsGsvArThreads", 0),
                    holdCapMs = if (p.getBoolean("ttsHoldStart", true)) HOLD_CAP_MS else 0,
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

    private fun keyOf(o: Opts) = when (o.backend) {
        REMOTE -> REMOTE + o.remote.toJson(); M5 -> M5 + (if (o.m5Parallel) ":par" else "")
        GSV -> GSV + ":ar" + o.gsvArThreads; else -> o.backend
    }

    private fun create(ctx: Context, o: Opts): TtsBackend = when (o.backend) {
        M5 -> M5Backend(ctx, o.m5Parallel)
        REMOTE -> RemoteBackend(o.remote)
        else -> {
            // 系统 TTS / 本机接口可能在 TTS 页打开前就用到：先补齐随 APK 的中文文本前端资源
            runCatching { TtsAssetStore.unpackTextAssets(ctx) }   // 英文前端是可选包（gsv-en-frontend），不在 APK 里
            GsvBackend(TtsAssetStore.dir(ctx), o.gsvArThreads) { v -> gsvRef(ctx, v) }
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

    /** 按 key 读参考特征与参考文本：自定义音色读 voices/，内置读 ref/ref_<语气>.refbin */
    fun gsvRef(ctx: Context, key: String): Pair<TtsEngine.RefFeatures, String>? =
        if (GsvVoices.isKey(key)) GsvVoices.load(ctx, GsvVoices.idOf(key))
        else RefFeatureStore.load(ctx, key)?.let { it.feat to (RefFeatureStore.REF_TEXTS[key] ?: "") }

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
        val key = keyOf(o)
        var be = backend
        var loadMs = 0L
        if (be == null || !be.loaded || backendKey != key) {
            val tl = System.currentTimeMillis()
            runCatching { be?.close() }; backend = null
            progress?.on(tr("加载引擎…"), 0.02f, 0)
            val nb = create(ctx, o)
            val info = nb.load(threads)
            sb.append(tr("引擎加载：")).append(info).append('\n')
            L.i("TtsBackend ${nb.id} $info")
            if (!nb.loaded) { nb.close(); error(tr("TTS 引擎加载失败：{0}", info)) }
            backend = nb; backendKey = key; be = nb
            loadMs = System.currentTimeMillis() - tl
        }
        val gKey = if (o.backend == GSV) gsvKey(ctx, o) else ""
        (be as? GsvBackend)?.stream = o.gsvStreamConfig()
        // 段内 token 流式只在有人收块（onAudio）时生效
        val tokenStream = onAudio != null && be.tokenStreaming
        if (tokenStream) sb.append(tr("GSV 流式解码：{0}\n", o.gsvStreamConfig()?.describe() ?: ""))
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
        // GSV 整段合成、不能段内流式：首段切出一个短块先合成先播（C2-19），首块时间约正比于首段长度
        // 段内已能流式时不必再切首段短块（短块会多一次停顿、打断首句韵律）
        val lead = o.backend == GSV && o.leadChunk && o.cut != TtsText.Cut.NONE && !tokenStream
        val leadSegs = if (lead)
            TtsText.leadSplit(cutSegs, pauseMs = minOf(TtsText.LEAD_PAUSE_MS, o.pauseMs.coerceAtLeast(0)),
                fallbackPauseMs = minOf(TtsText.LEAD_FALLBACK_PAUSE_MS, o.pauseMs.coerceAtLeast(0)),
                wordEnds = { be.wordEnds(it) }) else cutSegs
        // 段间并行（GSV 两段式）：下一段的 AR 与这一段的 SoVITS 同时跑
        val two = if (o.backend == GSV && o.gsvPipeline && !tokenStream) be as? TtsTwoStage else null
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
        val pieces = ArrayList<FloatArray>(n * 2)
        val stageMs = LinkedHashMap<String, Long>()
        var steps = 0; var hits = 0; var firstSegMs = 0L; var firstAudioMs = 0L
        val segTimings = ArrayList<SegTiming>(n)
        val tAr = System.currentTimeMillis()
        fun out(pcm: FloatArray) {
            if (onAudio == null || pcm.isEmpty()) return
            if (firstAudioMs == 0L) firstAudioMs = (System.currentTimeMillis() - tAr).coerceAtLeast(1)
            onAudio.on(pcm, sr)
        }
        // 起播等待（边生成边播）：估计「现在开播会不会在后面断粮」，会就提示播放器晚点开播，最多到 holdCapMs
        val segUnits = segs.map { TtsText.units(it.text).coerceAtLeast(1) }
        val hold = if (onAudio != null && o.holdCapMs > 0 && n > 1) TtsStartHold(o.holdCapMs.toLong(), pipelined = two != null) else null
        var holdLogged = false
        fun maybeHold(k: Int, seg: TtsText.Segment, audioSamples: Int, r: TtsSegmentResult?, arMs: Long, vitsMs: Long) {
            val h = hold ?: return
            val now = System.currentTimeMillis()
            val elapsed = now - tAr
            val remUnits = segUnits.subList(k + 1, n).sum()
            val remPause = if (k + 1 <= n - 1) segs.subList(k + 1, n - 1).sumOf { it.pauseAfterMs.toLong() } else 0L
            val ms = h.update(elapsed, segUnits[k], audioSamples * 1000L / sr, if (k < n - 1) seg.pauseAfterMs.toLong() else 0L,
                r != null, arMs, vitsMs, remUnits, remPause)
            if (ms == null) return
            onAudio!!.holdUntil(now + ms)
            if (ms > 0 || !holdLogged) { holdLogged = true; L.i("tts> 起播等待 $ms ms（段 ${k + 1}/$n，已用 $elapsed ms，估计 ${h.describe()}）") }
            if (ms > 0 && firstAudioMs == 0L) sb.append(tr("起播等待约 {0} ms（估计后面会断粮）\n", ms))
        }
        fun stepFn(k: Int, p0: Float, span: Float, segTag: String): (Int) -> Unit = { step ->
            val p = p0 + span * (0.9f * (1f - kotlin.math.exp(-step / 60f)))
            if (step % 10 == 0) L.i("tts> 段 %d/%d 第 %d 步，已用 %.1f 秒".format(k + 1, n, step, (System.currentTimeMillis() - tAr) / 1000f))
            progress?.on(tr("推理中（{0}第 %d 步，%.0f 秒）…", segTag).format(step, (System.currentTimeMillis() - tAr) / 1000f), p, steps + step)
        }
        fun reqOf(k: Int, seg: TtsText.Segment) = TtsRequest(seg.text, when (o.backend) { GSV -> gKey; M5 -> o.m5Voice; else -> "-" }, TtsSeed.forSegment(baseSeed, k),
            o.temperature, o.topK, o.topP, o.repetition, opening = k == 0)
        fun keyOfReq(req: TtsRequest) = req.cacheKey(if (tokenStream) be.id + ":stream" else be.id)
        fun done(k: Int, seg: TtsText.Segment, r: TtsSegmentResult, ck: String) {
            cache.put(ck, r.audio); pieces.add(r.audio)
            segTimings += SegTiming(k, seg.text, false, r.steps, r.totalMs, r.audio.size.toDouble() / sr, seg.pauseAfterMs, LinkedHashMap(r.stageMs))
            if (k == 0) firstSegMs = System.currentTimeMillis() - tAr
            for ((name, ms) in r.stageMs) stageMs[name] = (stageMs[name] ?: 0L) + ms
            steps += r.steps
            if (n > 1) sb.append(tr("段 {0}：{1} 步，{2} ms\n", k + 1, r.steps, r.totalMs))
        }
        fun hit(k: Int, seg: TtsText.Segment, cached: FloatArray) {
            hits++; maybeHold(k, seg, cached.size, null, 0, 0); pieces.add(cached); out(cached)
            segTimings += SegTiming(k, seg.text, true, 0, 0, cached.size.toDouble() / sr, seg.pauseAfterMs, emptyMap())
            if (n > 1) sb.append(tr("段 {0}：复用缓存\n", k + 1))
        }
        fun pause(k: Int, seg: TtsText.Segment) {
            if (seg.pauseAfterMs > 0 && k < n - 1) FloatArray(sr * seg.pauseAfterMs / 1000).let { pieces.add(it); out(it) }
        }
        if (two != null && n > 1) {
            // 段间并行：AR 在后台线程按顺序一段段跑（可以领先），本线程按顺序等每段的语义 token → SoVITS → 送出。
            // 送音频始终在调用线程（系统 TTS 的回调要求在合成线程上）。结果与串行逐位相同（种子按段、噪声按段）。
            val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "tts-ar").apply { isDaemon = true } }
            var waitMs = 0L
            try {
                val reqs = segs.mapIndexed { k, seg -> reqOf(k, seg) }
                val cachedAll = reqs.map { cache.get(keyOfReq(it)) }
                val futs = segs.mapIndexed { k, _ ->
                    if (cachedAll[k] != null) null else {
                        val segTag = tr("第 {0}/{1} 段，", k + 1, n)
                        val p0 = 0.3f + 0.65f * k / n; val span = 0.65f / n
                        exec.submit(java.util.concurrent.Callable {
                            progress?.on(tr("推理中（{0}…）", segTag.trimEnd('，')), p0, steps)
                            two.semantic(reqs[k], stepFn(k, p0, span, segTag))
                        })
                    }
                }
                for ((k, seg) in segs.withIndex()) {
                    val c = cachedAll[k]
                    if (c != null) { hit(k, seg, c); pause(k, seg); continue }
                    val tw = System.currentTimeMillis()
                    val sem = try { futs[k]!!.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                    waitMs += System.currentTimeMillis() - tw
                    val r = two.vocode(sem)
                    done(k, seg, r, keyOfReq(reqs[k]))
                    maybeHold(k, seg, r.audio.size, r, r.stageMs["AR"] ?: sem.arMs, r.stageMs["vits"] ?: 0L)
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
            val req = reqOf(k, seg)
            // 流式与整段的噪声排布不同，结果不逐位相同：缓存分开
            val ck = keyOfReq(req)
            val cached = cache.get(ck)
            if (cached != null) hit(k, seg, cached)
            else {
                progress?.on(tr("推理中（{0}…）", segTag.trimEnd('，')), p0, steps)
                val onStep = stepFn(k, p0, span, segTag)
                // 起播等待要在送出第一块之前算好：整段出的后端先合成再送；真流式（M5、GSV 段内流式）边合成边送，不做等待
                val r = if (onAudio != null && be.chunkStreaming) be.synthesizeStream(req, onStep) { out(it) } else be.synthesize(req, onStep)
                done(k, seg, r, ck)
                if (onAudio != null && !be.chunkStreaming) {
                    maybeHold(k, seg, r.audio.size, r, r.stageMs["AR"] ?: 0L, r.stageMs["vits"] ?: 0L)
                    out(r.audio)
                }
            }
            pause(k, seg)
        }
        val audio = FloatArray(pieces.sumOf { it.size })
        run { var off = 0; for (p in pieces) { System.arraycopy(p, 0, audio, off, p.size); off += p.size } }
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
 * 边生成边播的起播等待（2026-12-30，vivo V2329A 真机：GSV 整段合成 RTF 约 1.3–1.5，第一段一出来就播，后面段间断粮 6–16 s）。
 *
 * 每送出一段前估计：现在开播的话，剩下的合成要多久（剩余字数 × 每字合成耗时 × [MARGIN]），能不能被「已出来的音频 + 剩下的音频」盖住；
 * 盖不住的差额就是要多等的时间（线性近似：只保证结尾前不断，段长不均时中间仍可能短断）。最多等到开始合成后 [capMs]；差额小于 [MIN_HOLD_MS] 不等。
 *
 * 每字合成耗时：第一段合成完时按它的 AR / SoVITS 耗时估（段间并行取两者大者 × [PIPE_CONTENTION]，串行取两者之和），
 * 之后按实际吞吐（从第一段送出到现在的时间 ÷ 之后送出的字数）。每字音频时长按已出的段算。纯函数，可单测。
 */
class TtsStartHold(private val capMs: Long, private val pipelined: Boolean) {
    companion object {
        const val MARGIN = 1.1
        const val MIN_HOLD_MS = 300L
        /** 两个线程同时跑时 SoVITS 变慢的倍数（真机 gsv_stream 并行 vs 串行：SoVITS ×1.17、AR ×1.3） */
        const val PIPE_CONTENTION = 1.2
    }

    private var producedMs = 0L
    private var speechMs = 0L
    private var speechUnits = 0
    private var firstAt = -1L
    private var unitsAfterFirst = 0
    var synthMsPerUnit = 0.0; private set
    val audioMsPerUnit: Double get() = if (speechUnits > 0) speechMs.toDouble() / speechUnits else 0.0

    /**
     * 第 k 段的音频即将送出时调用。[elapsedMs] 距开始合成；[units]/[audioMs]/[pauseAfterMs] 本段字数、音频、段后停顿；
     * [synthesized] = 刚合成（false = 命中缓存）；[arMs]/[vitsMs] 本段两步耗时；[remUnits]/[remPauseMs] 之后各段的字数与停顿（不含本段的段后停顿）。
     * 返回从现在起还要等多少毫秒（0 = 现在就播）；已过上限或还估不出来时返回 null（不提示）。
     */
    fun update(elapsedMs: Long, units: Int, audioMs: Long, pauseAfterMs: Long, synthesized: Boolean, arMs: Long, vitsMs: Long,
               remUnits: Int, remPauseMs: Long): Long? {
        val avail = producedMs + audioMs + pauseAfterMs
        producedMs = avail
        speechMs += audioMs; speechUnits += units.coerceAtLeast(1)
        if (synthesized) {
            if (firstAt < 0) {
                firstAt = elapsedMs
                val per = if (pipelined) maxOf(arMs, vitsMs) * PIPE_CONTENTION else (arMs + vitsMs).toDouble()
                synthMsPerUnit = per / units.coerceAtLeast(1)
            } else {
                unitsAfterFirst += units.coerceAtLeast(1)
                synthMsPerUnit = (elapsedMs - firstAt).toDouble() / unitsAfterFirst
            }
        }
        if (elapsedMs >= capMs || synthMsPerUnit <= 0.0) return null
        if (remUnits <= 0) return 0
        val remSynth = remUnits * synthMsPerUnit * MARGIN
        val remAudio = remUnits * audioMsPerUnit + remPauseMs
        val deficit = (remSynth - avail - remAudio).toLong()
        if (deficit < MIN_HOLD_MS) return 0
        return minOf(deficit, capMs - elapsedMs).coerceAtLeast(0)
    }

    fun describe(): String = "%.0f ms/字合成，%.0f ms/字音频%s".format(synthMsPerUnit, audioMsPerUnit, if (pipelined) "，段间并行" else "")
}

