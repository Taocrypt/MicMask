package com.taocrypt.micmask

import android.content.Context

/**
 * 进程内唯一的 TTS 编排：后端选择与按需加载、规范化、切句、停顿、种子、短句缓存。
 * TTS 页（MainViewModel）、系统 TTS 引擎（MicMaskTtsService）和本机 HTTP 接口（TtsHttpServer）共用，同一时间只跑一个合成。
 *
 * 后端 id：gsv（端侧 GPT-SoVITS）、ming（端侧 Ming-3.0-tts，实验）、remote（用户自己的服务）。
 * 选项从主配置读（[Opts.fromPrefs]），与 TTS 页的设置是同一份。
 */
object TtsHub {
    const val GSV = "gsv"
    const val MING = "ming"
    const val REMOTE = "remote"
    /**
     * GSV 段内流式的首块 token 数（15 × 40 ms = 0.6 s 音频）。沙盒拼接质量：15 / 25 token 块的接缝在种子间自然差异以内，
     * 8 token 首块明显更差；PLC110 估算首块约 1.1 s（8 token 约 0.85 s、25 token 约 1.5 s）。未真机。
     */
    const val GSV_STREAM_FIRST = 15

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
        /** Ming 音色名（[MingVoices]） */
        val mingVoice: String = MingVoices.BUILTIN,
        /** Ming 的 flow_head 走骁龙 NPU（实验） */
        val mingNpu: Boolean = false,
        /** GSV 首段切短先出（[TtsText.leadSplit]），首块更快 */
        val leadChunk: Boolean = true,
        /** 切句方式（C2-20）与段间停顿 */
        val cut: TtsText.Cut = TtsText.Cut.DEFAULT,
        val pauseMs: Int = TtsText.PAUSE_MS,
        /** GSV 语义 token 流式（实验，默认关）：有流式 VITS（vits_stream.onnx）时段内边生成边出声，首块不再随句长变长 */
        val gsvStream: Boolean = false,
        /** 流式时 AR 与 SoVITS 两个线程并行（false = 同一线程交替） */
        val gsvStreamParallel: Boolean = true,
        /** 流式首块 / 最小块 token 数（25 Hz，1 个 = 40 ms；上游默认 8，这里默认 [GSV_STREAM_FIRST]） */
        val gsvStreamFirst: Int = GSV_STREAM_FIRST,
    ) {
        /** 本次 GSV 流式配置；关闭时 null */
        fun gsvStreamConfig(): micmask.core.GsvStreamConfig? =
            if (gsvStream) micmask.core.GsvStreamConfig(block = gsvStreamFirst.coerceIn(8, 128), parallel = gsvStreamParallel) else null

        companion object {
            fun fromPrefs(ctx: Context): Opts {
                val p = Prefs.main(ctx)
                return Opts(
                    backend = p.getString("ttsBackend", GSV) ?: GSV,
                    voice = p.getString("ttsEmotion", "calm") ?: "calm",
                    gsvVoice = p.getString("ttsGsvVoice", "") ?: "",
                    seedLocked = p.getBoolean("ttsSeedLocked", false), seed = p.getLong("ttsSeed", -1L),
                    temperature = p.getFloat("ttsTemperature", 1.0f), topK = p.getInt("ttsTopK", 15),
                    topP = p.getFloat("ttsTopP", 1.0f), repetition = p.getFloat("ttsRepetition", 1.35f),
                    remote = TtsRemoteConfig.fromJson(p.getString("ttsRemote", null)),
                    mingVoice = p.getString("ttsMingVoice", MingVoices.BUILTIN) ?: MingVoices.BUILTIN,
                    mingNpu = p.getBoolean("ttsMingNpu", false),
                    leadChunk = p.getBoolean("ttsLeadChunk", true),
                    cut = TtsText.Cut.of(p.getString("ttsCut", null)), pauseMs = p.getInt("ttsPauseMs", TtsText.PAUSE_MS),
                    gsvStream = p.getBoolean("ttsGsvStream", false), gsvStreamParallel = p.getBoolean("ttsGsvStreamPar", true),
                    gsvStreamFirst = p.getInt("ttsGsvStreamFirst", GSV_STREAM_FIRST),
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
    fun interface AudioSink { fun on(pcm: FloatArray, sampleRate: Int) }

    /** [stage] 给人看的阶段；[progress] 0..1；[steps] 累计 AR 步 / 帧 */
    fun interface Progress { fun on(stage: String, progress: Float, steps: Int) }

    private val lock = Any()
    private var backend: TtsBackend? = null
    private var backendKey = ""
    val cache = TtsPcmCache()

    @Volatile var busy = false; private set

    private fun keyOf(o: Opts) = when (o.backend) { REMOTE -> REMOTE + o.remote.toJson(); MING -> MING + (if (o.mingNpu) ":npu" else ""); else -> o.backend }

    private fun create(ctx: Context, o: Opts): TtsBackend = when (o.backend) {
        MING -> MingBackend(ctx, o.mingNpu)
        REMOTE -> RemoteBackend(o.remote)
        else -> {
            // 系统 TTS / 本机接口可能在 TTS 页打开前就用到：先补齐随 APK 的中文文本前端资源
            runCatching { TtsAssetStore.unpackTextAssets(ctx) }   // 英文前端是可选包（gsv-en-frontend），不在 APK 里
            GsvBackend(TtsAssetStore.dir(ctx)) { v -> gsvRef(ctx, v) }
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
        MING -> if (MingAssetStore.ready(ctx)) null else tr("Ming 离线模型还没下载")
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
        // 含汉字就做数字规范化（只改数字、单位、日期，英文原样）：Ming 直接读阿拉伯数字会念错（沙盒实测「2026年12月27日」读成乱码）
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
        val segs = if (o.backend == GSV && o.leadChunk && o.cut != TtsText.Cut.NONE && !tokenStream)
            TtsText.leadSplit(cutSegs, pauseMs = minOf(TtsText.LEAD_PAUSE_MS, o.pauseMs.coerceAtLeast(0)),
                fallbackPauseMs = minOf(TtsText.LEAD_FALLBACK_PAUSE_MS, o.pauseMs.coerceAtLeast(0)),
                wordEnds = { be.wordEnds(it) }) else cutSegs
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
        for ((k, seg) in segs.withIndex()) {
            val segTag = if (n > 1) tr("第 {0}/{1} 段，", k + 1, n) else ""
            val p0 = 0.3f + 0.65f * k / n; val span = 0.65f / n
            val req = TtsRequest(seg.text, when (o.backend) { GSV -> gKey; MING -> o.mingVoice; else -> "-" }, TtsSeed.forSegment(baseSeed, k),
                o.temperature, o.topK, o.topP, o.repetition, opening = k == 0)
            // 流式与整段的噪声排布不同，结果不逐位相同：缓存分开
            val ck = req.cacheKey(if (tokenStream) be.id + ":stream" else be.id)
            val cached = cache.get(ck)
            if (cached != null) {
                hits++; pieces.add(cached); out(cached)
                segTimings += SegTiming(k, seg.text, true, 0, 0, cached.size.toDouble() / sr, seg.pauseAfterMs, emptyMap())
                if (n > 1) sb.append(tr("段 {0}：复用缓存\n", k + 1))
            } else {
                progress?.on(tr("推理中（{0}…）", segTag.trimEnd('，')), p0, steps)
                val onStep: (Int) -> Unit = { step ->
                    val p = p0 + span * (0.9f * (1f - kotlin.math.exp(-step / 60f)))
                    if (step % 10 == 0) L.i("tts> 段 %d/%d 第 %d 步，已用 %.1f 秒".format(k + 1, n, step, (System.currentTimeMillis() - tAr) / 1000f))
                    progress?.on(tr("推理中（{0}第 %d 步，%.0f 秒）…", segTag).format(step, (System.currentTimeMillis() - tAr) / 1000f), p, steps + step)
                }
                val r = if (onAudio != null) be.synthesizeStream(req, onStep) { out(it) } else be.synthesize(req, onStep)
                cache.put(ck, r.audio); pieces.add(r.audio)
                segTimings += SegTiming(k, seg.text, false, r.steps, r.totalMs, r.audio.size.toDouble() / sr, seg.pauseAfterMs, LinkedHashMap(r.stageMs))
                if (k == 0) firstSegMs = System.currentTimeMillis() - tAr
                for ((name, ms) in r.stageMs) stageMs[name] = (stageMs[name] ?: 0L) + ms
                steps += r.steps
                if (n > 1) sb.append(tr("段 {0}：{1} 步，{2} ms\n", k + 1, r.steps, r.totalMs))
            }
            if (seg.pauseAfterMs > 0 && k < n - 1) FloatArray(sr * seg.pauseAfterMs / 1000).let { pieces.add(it); out(it) }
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
