package com.taocrypt.micmask

import android.content.Context
import android.net.Uri
import micmask.core.M5Continuation
import micmask.core.M5Engine
import micmask.core.M5RefAudio
import micmask.core.M5VoiceFile
import java.io.File
import java.nio.ByteOrder

/**
 * M5-TTS-50M Lite 端侧后端（实验，建议旗舰机）。模型来自 [M5AssetStore]，引擎 [M5Engine]（core）。
 * 24 kHz，中英文；段内 4 帧（0.32 s）一块流式出声。每段 ≤500 帧（40 s），中文按约 4 字/秒取 60 字一段、最长 120 字。
 * 音色：内置一个（上游参考音频 lingguang.wav 预算的码，assets/m5/voice_lingguang.m5vc），用户可用 3–10 秒人声 + 原话自建（[M5Voices]）。
 * [npu]（实验，「M5 解码用 NPU」）：装了本机那家的 NPU 包（[M5NpuStore]：骁龙 8 Gen 2+ 走 QNN HTP，天玑走 LiteRT NeuroPilot）时 codec 上 NPU，
 * 建会话失败、首次校验不通过或合成中出错自动回退 CPU（原因写日志，codec=npu-qnn / npu-mtk）。
 * [continueSegments]（「分段之间统一音色」，pref [PREF_CONTINUE]，默认开，2026-12-31）：第 n>0 段的提示 = 音色 + 第 1 段的文字和生成的码
 * （[M5Continuation]），各段都以第 1 段的声音为准，段间音色更一致；第 1 段的码按 [TtsRequest.prev] 从 [PrevStore] 取，
 * 取不到（进程重启后只剩音频缓存）就这段只用音色并写日志。不逐段接上一段：会累积漂移（见 TtsHub）。
 */
class M5Backend(private val ctx: Context, private val parallelCodec: Boolean = true, private val npu: Boolean = false) : TtsBackend {
    override val id = TtsHub.M5
    override val sampleRate = M5Engine.SAMPLE_RATE
    companion object {
        const val PREF_CONTINUE = "ttsM5Continue"
    }

    override val maxSegmentUnits = 60
    override val hardMaxUnits = 120
    /** 跨段续写开关（编排层每次合成前按设置写） */
    @Volatile var continueSegments = true
    override val continuation: Boolean get() = continueSegments
    override val latinOk = true
    /** 段内每 4 帧送出一块 */
    override val chunkStreaming = true

    private var engine: M5Engine? = null
    private var voiceName = ""
    private var voice: M5Engine.Voice? = null
    override val loaded: Boolean get() = engine?.loaded == true
    /** NPU codec 输出与 CPU 有细微差别：缓存分开 */
    override val cacheTag: String get() = engine?.codecKind?.takeIf { it.startsWith("npu") }?.let { "$id:$it" } ?: id

    override fun load(threads: Int): String {
        close()
        val miss = M5AssetStore.missing(ctx)
        if (miss.isNotEmpty()) return tr("M5 模型缺 {0} 个文件，请先在 TTS 页下载", miss.size)
        val e = M5Engine(M5AssetStore.dir(ctx), parallelCodec, log = { warn, m -> if (warn) L.w(m) else L.i(m) })
        if (npu) {
            val why = when {
                !M5NpuStore.socSupported() -> "本机芯片不支持（${QnnPack.deviceSoc() ?: "?"}）"
                !M5NpuStore.ready(ctx) -> "没装 NPU 包（${M5NpuStore.packName(M5NpuStore.uiVendor())}）"
                else -> null
            }
            if (why != null) L.w("M5 codec=cpu（解码用 NPU 已打开，但$why）")
            else e.npuOpen = { env -> M5NpuStore.open(ctx, env) }
        }
        val info = runCatching { e.load(threads) }.getOrElse { e.close(); return tr("M5 加载失败：{0}", it.message) }
        engine = e
        L.i("M5 加载：$info${if (e.npuInfo.isNotEmpty()) "；${e.npuInfo}" else ""}")
        return info + (if (parallelCodec) "; codec 并行" else "") + (if (e.npuInfo.isNotEmpty()) "; ${e.npuInfo}" else "")
    }

    override fun synthesize(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSegmentResult = run(req, onStep, null)

    /** 流式：先攒 4 帧，之后每 4 帧解一次；整段与流式走同一条路，输出逐样本相同（缓存可共用） */
    override fun synthesizeStream(req: TtsRequest, onStep: ((Int) -> Unit)?, onAudio: (FloatArray) -> Unit): TtsSegmentResult =
        run(req, onStep, onAudio)

    private fun run(req: TtsRequest, onStep: ((Int) -> Unit)?, onAudio: ((FloatArray) -> Unit)?): TtsSegmentResult {
        val e = engine ?: error(tr("未加载"))
        val want = req.voice.ifBlank { M5Voices.BUILTIN }
        if (voice == null || voiceName != want) { voice = M5Voices.load(ctx, want); voiceName = want }
        val base = voice!!
        var v = base
        var cont = 0   // 接上的前缀段帧数
        if (continueSegments && req.prev.isNotEmpty()) {
            val p = PrevStore.get(req.prev)
            val cv = p?.let { M5Continuation.voice(base, it.text, it.codes) }
            val len = cv?.let { e.promptLength(req.text, it) } ?: 0
            when {
                p == null -> L.w("M5 续写：第 1 段的码不在（可能只剩音频缓存），这段只用音色")
                cv == null -> L.w("M5 续写：第 1 段 ${p.codes.size / M5Engine.CODEBOOKS} 帧切不出合适的尾巴，这段只用音色")
                !M5Continuation.fits(len) -> L.w("M5 续写：提示 $len 个位置放不下（上限 ${M5Engine.MAX_SEQUENCE - M5Engine.MAX_FRAMES}），这段只用音色")
                else -> { v = cv; cont = cv.frames - base.frames }
            }
        }
        val codes = if (continueSegments) ArrayList<IntArray>() else null
        val (wav, tm) = e.synthesize(req.text, v, req.seed, onFrame = onStep, onAudio = onAudio, codesOut = codes)
        if (codes != null && codes.isNotEmpty()) {
            val flat = IntArray(codes.size * M5Engine.CODEBOOKS).also { a -> for ((i, f) in codes.withIndex()) System.arraycopy(f, 0, a, i * M5Engine.CODEBOOKS, M5Engine.CODEBOOKS) }
            PrevStore.put(req.chainId(id), req.text, flat)
        }
        if (cont > 0) L.i("M5 续写：接第 1 段 $cont 帧，提示 ${tm.promptTokens} 个位置，prefill ${tm.prefillMs} ms，首块 ${tm.firstAudioMs} ms")
        val st = linkedMapOf("tokenize" to tm.tokenizeMs, "embed" to tm.embedMs, "prefill" to tm.prefillMs,
            "AR" to (tm.backboneMs + tm.depthMs), "backbone" to tm.backboneMs, "depth" to tm.depthMs, "codec" to tm.codecMs, "drain" to tm.drainMs)
        return TtsSegmentResult(wav, tm.frames, st, tm.totalMs)
    }

    override fun close() { engine?.close(); engine = null; voice = null; voiceName = "" }

    /**
     * 最近合成的段：[TtsRequest.chainId]（按后端 id 算）→ 文字 + 生成的码（帧优先），给后面各段续写用。进程内、LRU [MAX] 条
     * （每条约 200 帧 × 16 码 × 4 B ≈ 13 KB），比音频缓存（[TtsPcmCache]，约 4 分钟音频）能装的段多，后端重载也还在。
     */
    object PrevStore {
        const val MAX = 96
        class Entry(val text: String, val codes: IntArray)
        private val map = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > MAX
        }
        @Synchronized fun get(key: String): Entry? = map[key]
        @Synchronized fun put(key: String, text: String, codes: IntArray) { map[key] = Entry(text, codes) }
        @Synchronized fun clear() = map.clear()
    }
}

/**
 * M5 音色：参考音频 + 它说的话 → 音色码（每 80 ms 一帧 16 个码，3 秒约 1.2 KB）。
 * 内置：assets m5/voice_lingguang.m5vc；用户音色：<m5 目录>/voices/<名字>.m5vc（参考文字在文件里）。
 */
object M5Voices {
    const val BUILTIN = "lingguang"
    const val REF_TEXT_DEFAULT = "诶，你今天有空吗？我们能不能聊聊这件事啊？"
    const val MAX_SEC = 10
    const val MIN_SEC = 2
    private const val EXT = ".m5vc"

    class Entry(val name: String, val builtin: Boolean, val refText: String, val frames: Int)

    fun dir(ctx: Context) = File(M5AssetStore.dir(ctx), "voices").apply { mkdirs() }

    fun list(ctx: Context): List<Entry> {
        val user = dir(ctx).listFiles { f -> f.name.endsWith(EXT) }.orEmpty().sortedBy { it.name }.mapNotNull { f ->
            runCatching { f.inputStream().use(M5VoiceFile::read).let { v -> Entry(f.name.removeSuffix(EXT), false, v.refText, v.frames) } }.getOrNull()
        }
        return listOf(Entry(BUILTIN, true, REF_TEXT_DEFAULT, 38)) + user
    }

    /** 读音色；找不到用户音色时回退到内置 */
    fun load(ctx: Context, name: String): M5Engine.Voice {
        if (name != BUILTIN) {
            val f = File(dir(ctx), name + EXT)
            if (f.isFile) return f.inputStream().use(M5VoiceFile::read)
            L.w("M5 音色 $name 不在，用内置")
        }
        return ctx.assets.open("m5/voice_$BUILTIN$EXT").use(M5VoiceFile::read)
    }

    fun delete(ctx: Context, name: String) { if (name != BUILTIN) File(dir(ctx), name + EXT).delete() }

    fun safeName(s: String) = s.trim().replace(Regex("""[\\/:*?"<>|\s]+"""), "_").take(32).ifEmpty { "voice" }

    /** 建音色；返回音色名。阻塞，几秒（编码器约 180 MiB 临时加载）。 */
    fun create(ctx: Context, uri: Uri, nameIn: String, refText: String, progress: (String) -> Unit): String {
        require(refText.isNotBlank()) { tr("请填写参考音频里说的话") }
        require(M5AssetStore.cloneReady(ctx)) { tr("建音色的模型还没下载") }
        val name = safeName(nameIn).let { if (it == BUILTIN) it + "_1" else it }
        progress(tr("解码音频…"))
        val tmp = File(ctx.cacheDir, "m5ref_${System.currentTimeMillis()}.f32")
        val (_, raw) = AudioIo.decodeKeep(ctx, uri, tmp)
        try {
            val sec = raw.frames.toDouble() / raw.rate
            require(sec >= MIN_SEC) { tr("参考音频太短（{0} 秒），至少 {1} 秒", "%.1f".format(sec), MIN_SEC) }
            // 原采样率单声道（最多读 15 秒，去静音后截到 MAX_SEC）
            val n = minOf(raw.frames, raw.rate.toLong() * 15).toInt()
            val mono = FloatArray(n)
            java.io.RandomAccessFile(tmp, "r").use { raf ->
                val fb = raf.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, n * 8L).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                for (i in 0 until n) mono[i] = (fb.get(2 * i) + fb.get(2 * i + 1)) * 0.5f
            }
            progress(tr("编码参考音频…"))
            val a = M5RefAudio.prepare(mono, raw.rate, MAX_SEC.toDouble())
            require(a.size >= M5Engine.SAMPLE_RATE) { tr("参考音频里有效语音太少") }
            val v = M5Engine.encodeVoice(M5AssetStore.encoderFile(ctx), a, refText.trim())
            File(dir(ctx), name + EXT).writeBytes(M5VoiceFile.write(v))
            L.i("M5 音色 $name：参考 ${"%.1f".format(a.size / 24000.0)} s，${v.frames} 帧")
            return name
        } finally { tmp.delete() }
    }
}
