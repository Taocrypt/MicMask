package com.taocrypt.micmask

import java.io.File

/**
 * 文字转语音后端。界面编排（规范化、切句、停顿、种子、缓存、落盘）只认这个接口，
 * 实现：[GsvBackend]、[M5Backend]（M5-TTS Lite，实验）、[RemoteBackend]。
 *
 * 约定：[synthesize] 每次只合成一段（[TtsText.split] 切好的），返回 [sampleRate] 的单声道 PCM。
 */
interface TtsBackend {
    /** 稳定 id，进缓存 key 和日志 */
    val id: String
    val sampleRate: Int
    /** 每段最多可读字符数，交给 [TtsText.split]（默认「按标点」切句时的上限） */
    val maxSegmentUnits: Int
    /** 引擎能接受的一段最长可读字符数：用户选了别的切句方式（不切、凑四句…）时的上限，默认同 [maxSegmentUnits] */
    val hardMaxUnits: Int get() = maxSegmentUnits
    val loaded: Boolean
    /** 能读英文 / 原样数字（M5、远程、带英文前端的 GSV）；false 时编排层先做中文数字规范化并只保留含汉字的段 */
    val latinOk: Boolean get() = false
    /** 中英混合文本只把中文段的数字读成汉字、英文段留给后端自己读（GSV 英文前端会按上游规则读英文数字） */
    val mixedNormalize: Boolean get() = false
    /** 一段之内就分块送出音频（M5）；false = 整段合成完一次送出（编排层可在送出前决定起播等待） */
    val chunkStreaming: Boolean get() = false
    /** 进短句缓存 key 的后端标识：同一后端换了会改变输出的模型变体（GSV INT8 SoVITS）时要不同，默认 = [id] */
    val cacheTag: String get() = id
    /**
     * 跨段续写（M5，2026-12-31）：true 时编排层给第 n>0 段的请求填 [TtsRequest.prev]（第 1 段请求的 [TtsRequest.chainId]，按 [id] 算），
     * 后端拿那一段的文字和生成结果当前缀接着合成。缓存 key 因此含前缀那段。
     */
    val continuation: Boolean get() = false

    /** 加载模型，返回给日志看的说明；失败时 [loaded] 仍为 false */
    fun load(threads: Int): String
    fun synthesize(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSegmentResult
    /**
     * 流式合成：边合成边用 [onAudio] 送出本段的 PCM 块（[sampleRate]），返回的 audio 是这些块的拼接。
     * 默认整段合成完一次送出；能流式的后端（M5）覆盖它。
     */
    fun synthesizeStream(req: TtsRequest, onStep: ((Int) -> Unit)?, onAudio: (FloatArray) -> Unit): TtsSegmentResult =
        synthesize(req, onStep).also { onAudio(it.audio) }
    fun close()
    /** 分词词尾下标（给首段兜底切短用，见 [TtsText.leadSplit]）；后端没有分词器时为 null */
    fun wordEnds(text: String): Set<Int>? = null
}

/**
 * 两段式后端（GSV：AR 出语义 token → SoVITS 出音频）。编排层可以让第 n+1 段的 [semantic] 与第 n 段的 [vocode]
 * 在两个线程同时跑（段间并行，2026-12-30）；同一时间最多一个 [semantic]、一个 [vocode]。
 * semantic + vocode 的结果与一次 [TtsBackend.synthesize] 逐位相同。
 */
interface TtsTwoStage {
    fun semantic(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSemantic
    fun vocode(s: TtsSemantic): TtsSegmentResult
}

/** [TtsTwoStage.semantic] 的结果（[payload] 由后端解释）；[arMs] = 这一步的耗时 */
class TtsSemantic(val payload: Any, val steps: Int, val arMs: Long)

/** 一段合成请求。[voice] 由后端解释：GSV 是语气 key（calm/joy…）。 */
data class TtsRequest(
    val text: String,
    val voice: String,
    val seed: Long,
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val repetition: Float,
    /** 一次合成的第一段 */
    val opening: Boolean = true,
    /** 跨段续写（[TtsBackend.continuation]）：当前缀的那一段（M5 是第 1 段）请求的 [chainId]；空 = 不接 */
    val prev: String = "",
) {
    /** 同一后端下决定输出的全部输入（续写时含前缀那段的 [chainId]） */
    fun cacheKey(backend: String): String =
        "$backend|$voice|$seed|$temperature|$topK|$topP|$repetition|$text" + (if (prev.isNotEmpty()) "|prev=$prev" else "")

    /** [cacheKey] 的短摘要（SHA-256 前 16 字节 hex），给后面各段的 [prev] 用 */
    fun chainId(backend: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(cacheKey(backend).toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
}

class TtsSegmentResult(
    val audio: FloatArray,
    val steps: Int,
    /** 分阶段耗时（毫秒），名字随后端；累计后写进日志 */
    val stageMs: LinkedHashMap<String, Long>,
    val totalMs: Long,
)

/**
 * GPT-SoVITS v2ProPlus（端侧 ONNX）。参考特征来自 refbin，按语气取。
 * 2026-12-30 起只有整段解码（段内语义 token 流式真机卡顿，已移除；core/GsvStream.kt 留着不接）。
 */
class GsvBackend(
    private val dir: File,
    /** AR 侧（BERT / encoder / prefill / decode）线程数；≤0 = 与 SoVITS 相同（见 [TtsEngine.load]） */
    private val arThreads: Int = 0,
    /** 装了 vits_int8.onnx 时用它（[TtsEngine.VITS_INT8]） */
    private val useInt8: Boolean = true,
    /** ORT 线程池自旋（[TtsEngine.load]） */
    private val spin: Boolean = true,
    /** 非空 = SoVITS 声码器用 NPU（实验，pref ttsGsvNpu，[GsvNpuStore]；不可用时自动整段走 CPU） */
    private val npuCtx: android.content.Context? = null,
    private val refs: (String) -> Pair<TtsEngine.RefFeatures, String>?,
) : TtsBackend, TtsTwoStage {
    override val id = "gsv"
    override val sampleRate = TtsEngine.SAMPLE_RATE
    override val maxSegmentUnits = 50
    /** AR 上限 1500 步（25 Hz，60 秒）；120 字约 30 秒，留一半余量 */
    override val hardMaxUnits = 120

    private var engine: TtsEngine? = null
    override val loaded: Boolean get() = engine?.loaded == true
    /** 英文前端资源在（随 APK 解包）就能读中英混合 */
    override val latinOk: Boolean get() = engine?.english != null
    override val mixedNormalize: Boolean get() = latinOk
    /** 用的是 INT8 SoVITS（输出与 fp32 不逐位相同，缓存分开） */
    val vitsInt8: Boolean get() = engine?.vitsInt8 == true
    override val cacheTag: String get() = (if (vitsInt8) "$id:int8" else id) + (engine?.decKind?.takeIf { it != "cpu" }?.let { ":$it" } ?: "")

    override fun load(threads: Int): String {
        engine?.close()
        val e = TtsEngine(dir, dir)
        npuCtx?.let { c ->
            val why = when {
                !M5NpuStore.socSupported() -> "本机芯片不支持（${QnnPack.deviceSoc() ?: "?"}）"
                !GsvNpuStore.ready(c) -> "没装 GSV NPU 包（${GsvNpuStore.PACK}）"
                else -> null
            }
            if (why != null) L.w("GSV SoVITS dec=cpu（声码器用 NPU 已打开，但$why）")
            else { e.npuDecOpen = { env -> GsvNpuStore.open(c, env) }; e.npuHeadFile = java.io.File(GsvNpuStore.dir(c), GsvNpuStore.HEAD) }
        }
        val info = e.load(threads, arThreads, useInt8, spin)
        if (!e.loaded) { e.close(); engine = null } else engine = e
        return info + (if (e.npuDecInfo.isNotEmpty()) " npu=${e.npuDecInfo}" else "")
    }

    override fun synthesize(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSegmentResult {
        val e = engine ?: error(tr("未加载"))
        val (ref, refText) = refs(req.voice) ?: error(tr("读取参考特征失败：ref_{0}.refbin", req.voice))
        val (audio, tm) = e.synthesize(
            text = req.text, refText = refText, ref = ref,
            temperature = req.temperature, topK = req.topK, topP = req.topP,
            repetition = req.repetition, minSteps = 45,
            seed = req.seed, noiseSeed = req.seed, onStep = onStep,
        )
        val st = linkedMapOf(
            "G2P" to tm.g2pMs, "BERT" to tm.bertMs, "encoder" to tm.encoderMs,
            "prefill" to tm.prefillMs, "AR" to tm.arMs, "vits" to tm.vitsMs,
        )
        return TtsSegmentResult(audio, tm.arSteps, st, tm.totalMs)
    }

    override fun semantic(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSemantic {
        val e = engine ?: error(tr("未加载"))
        val (ref, refText) = refs(req.voice) ?: error(tr("读取参考特征失败：ref_{0}.refbin", req.voice))
        val s = e.semantic(req.text, refText, ref, req.temperature, req.topK, req.topP, req.repetition, minSteps = 45,
            seed = req.seed, noiseSeed = req.seed, onStep = onStep)
        return TtsSemantic(s, s.timings.arSteps, s.timings.totalMs)
    }

    override fun vocode(s: TtsSemantic): TtsSegmentResult {
        val e = engine ?: error(tr("未加载"))
        val (audio, tm) = e.vocode(s.payload as TtsEngine.Semantic)
        val st = linkedMapOf(
            "G2P" to tm.g2pMs, "BERT" to tm.bertMs, "encoder" to tm.encoderMs,
            "prefill" to tm.prefillMs, "AR" to tm.arMs, "vits" to tm.vitsMs,
        )
        return TtsSegmentResult(audio, tm.arSteps, st, tm.totalMs)
    }

    override fun close() { engine?.close(); engine = null }

    override fun wordEnds(text: String): Set<Int>? = engine?.frontend?.wordEnds(text)
}

/**
 * 已合成片段的内存缓存（LRU，按样本数计容量）。同一文本、语气、参数、种子再合成时直接复用，
 * 主要用在锁定种子后只改了其中一句的长文本：没改的段不用重跑。
 */
class TtsPcmCache(private val maxSamples: Int = DEFAULT_MAX_SAMPLES) {
    companion object {
        /** 24 MiB 的 float，32 kHz 下约 3 分钟 */
        const val DEFAULT_MAX_SAMPLES = 24 * 1024 * 1024 / 4
    }

    private val map = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {}
    private var total = 0

    @Synchronized fun get(key: String): FloatArray? = map[key]?.copyOf()

    @Synchronized fun put(key: String, pcm: FloatArray) {
        if (pcm.size > maxSamples) return
        map.remove(key)?.let { total -= it.size }
        map[key] = pcm.copyOf(); total += pcm.size
        val it = map.entries.iterator()
        while (total > maxSamples && it.hasNext()) { total -= it.next().value.size; it.remove() }
    }

    @Synchronized fun clear() { map.clear(); total = 0 }
    @Synchronized fun size(): Int = map.size
}

/** 种子：锁定时用 [locked] 值，否则每次合成随机取一个，结果里显示出来便于复用。第 k 段用 base + k。 */
object TtsSeed {
    fun base(locked: Boolean, value: Long, rnd: java.util.Random = java.util.Random()): Long =
        if (locked && value >= 0) value else (rnd.nextInt(Int.MAX_VALUE).toLong())

    fun forSegment(base: Long, k: Int): Long = base + k
}
