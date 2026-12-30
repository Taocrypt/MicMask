package com.taocrypt.micmask

import java.io.File
import micmask.core.GsvStreamConfig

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
    /** 段内按语义 token 流式出声（GSV 有拆分 vits 且开了流式）：编排层不必再切首段短块 */
    val tokenStreaming: Boolean get() = false
    /** 一段之内就分块送出音频（M5、GSV 段内流式）；false = 整段合成完一次送出（编排层可在送出前决定起播等待） */
    val chunkStreaming: Boolean get() = tokenStreaming

    /** 加载模型，返回给日志看的说明；失败时 [loaded] 仍为 false */
    fun load(threads: Int): String
    fun synthesize(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSegmentResult
    /**
     * 流式合成：边合成边用 [onAudio] 送出本段的 PCM 块（[sampleRate]），返回的 audio 是这些块的拼接。
     * 默认整段合成完一次送出；能流式的后端（M5、GSV 段内流式）覆盖它。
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
    /** 一次合成的第一段（GSV 流式：短首句也分块出声） */
    val opening: Boolean = true,
) {
    /** 同一后端下决定输出的全部输入 */
    fun cacheKey(backend: String): String =
        "$backend|$voice|$seed|$temperature|$topK|$topP|$repetition|$text"
}

class TtsSegmentResult(
    val audio: FloatArray,
    val steps: Int,
    /** 分阶段耗时（毫秒），名字随后端；累计后写进日志 */
    val stageMs: LinkedHashMap<String, Long>,
    val totalMs: Long,
)

/** GPT-SoVITS v2ProPlus（端侧 ONNX）。参考特征来自 refbin，按语气取。 */
class GsvBackend(
    private val dir: File,
    /** AR 侧（BERT / encoder / prefill / decode）线程数；≤0 = 与 SoVITS 相同（见 [TtsEngine.load]） */
    private val arThreads: Int = 0,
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
    /** 语义 token 流式配置（[TtsHub] 每次合成前按设置写入）；null = 整段解码 */
    @Volatile var stream: GsvStreamConfig? = null
    /** 模型里有流式 VITS（vits_stream.onnx） */
    val canStream: Boolean get() = engine?.canStream == true
    override val tokenStreaming: Boolean get() = stream != null && canStream

    override fun load(threads: Int): String {
        engine?.close()
        val e = TtsEngine(dir, dir)
        val info = e.load(threads, arThreads)
        if (!e.loaded) { e.close(); engine = null } else engine = e
        return info
    }

    override fun synthesize(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSegmentResult = run(req, onStep, null)

    override fun synthesizeStream(req: TtsRequest, onStep: ((Int) -> Unit)?, onAudio: (FloatArray) -> Unit): TtsSegmentResult =
        if (tokenStreaming) run(req, onStep, onAudio) else synthesize(req, onStep).also { onAudio(it.audio) }

    private fun run(req: TtsRequest, onStep: ((Int) -> Unit)?, onAudio: ((FloatArray) -> Unit)?): TtsSegmentResult {
        val e = engine ?: error(tr("未加载"))
        val sc = if (onAudio != null) stream else null
        val (ref, refText) = refs(req.voice) ?: error(tr("读取参考特征失败：ref_{0}.refbin", req.voice))
        val (audio, tm) = e.synthesize(
            text = req.text, refText = refText, ref = ref,
            temperature = req.temperature, topK = req.topK, topP = req.topP,
            repetition = req.repetition, minSteps = 45,
            seed = req.seed, noiseSeed = req.seed, onStep = onStep,
            stream = sc, onAudio = onAudio, opening = req.opening,
        )
        val st = linkedMapOf(
            "G2P" to tm.g2pMs, "BERT" to tm.bertMs, "encoder" to tm.encoderMs,
            "prefill" to tm.prefillMs, "AR" to tm.arMs, "vits" to tm.vitsMs,
        )
        if (sc != null && tm.streamChunks > 0) { st["drain"] = tm.drainMs; st["backpressure"] = tm.backpressureMs }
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
