package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * M5-TTS-50M 端侧推理，权重用 watertang/M5-TTS-50M-ONNX-iOS-Lite（Weight-Only INT8，Apache-2.0；
 * 上游 ASLP-lab/M5-TTS-50M-ONNX，Apache-2.0；codec 来自 Qwen3-TTS 12Hz，Apache-2.0）。
 * 按模型文件的输入输出与 manifest / codec_cached.json 独立实现，未参照上游 Android 代码（上游代码仓库无 LICENSE）。
 *
 * 流水线（12.5 帧/秒，每帧 16 个码、1920 样本 @24 kHz）：
 * ```
 * 提示词 = text_emb[BOS caption… lang_begin 语言 lang_end 参考文字+目标文字 EOS] ++ Σ_k audio_emb[参考码_k + 1 + k·2051]
 * backbone(提示词) → last_hidden；循环：depth_frame(last_hidden, 噪声, allow_eos) → 16 码 + next_hidden；全 0 = 结束；
 * backbone(next_hidden) → …；codec_decoder_cached 每 4 帧增量解码（KV + 21 个卷积状态）
 * ```
 * 解码口径与上游流式一致：参考码只留最后 [LEFT_CONTEXT] 帧作左上下文，先攒 4 帧、之后每 4 帧解一次，
 * 留 100 ms（[HOLD_BACK]）尾巴到下一块，结尾那 100 ms 丢掉。整段与流式走同一条路，输出逐样本相同。
 *
 * 采样噪声：16×2051 的指数分布（depth 图内 argmax(p / noise)），用 SplitMix64 生成（[M5Noise]），
 * Python 参照实现（tools/m5_fixture.py）用同一算法，同种子同输入时码逐帧可对拍。
 *
 * [parallelCodec]：codec 在单独线程解码，与自回归并行（真机多核时应更快；沙盒 2 核无收益）。输出与串行逐样本相同。
 *
 * [npuOpen]（实验，2026-12-31，未真机验证）：非空时 [load] 先试 NPU 静态 codec（[M5NpuCodec]：骁龙 [M5CodecNpu] /
 * 天玑 App 的 M5CodecMtk，宿主建好），成功就不再加载 CPU codec（省约 +428 MiB）；实现给出首次校验（[M5NpuCodec.firstUseCheck]）时
 * 先与 CPU codec 跑同一组固定码比 SNR，不通过就关掉 NPU 用 CPU（校验时临时加载的 CPU codec 通过后放掉）；建会话失败、或合成中 NPU 出错，都回退 CPU codec 并经 [log] 写原因，不抛到调用方。
 * NPU 图每块固定 4 帧：左上下文取 4 的倍数帧（参考码 ≥8 帧时就是 8，与 CPU 相同），只有最后一块可能不足 4 帧。
 * 合成中途出错：按同样的块回放已送过的码给 CPU codec 重建状态，再接着解（之后这个引擎都用 CPU）。
 */
class M5Engine(
    private val dir: File, var parallelCodec: Boolean = false,
    /** 建 NPU codec（失败抛异常）；null = 只用 CPU */
    var npuOpen: ((OrtEnvironment) -> M5NpuCodec)? = null,
    /** 日志：warn=true 为警告 */
    var log: (warn: Boolean, msg: String) -> Unit = { _, _ -> },
) {
    companion object {
        const val SAMPLE_RATE = 24000
        const val HOP = 1920
        const val CODEBOOKS = 16
        const val AUDIO_VOCAB = 2051
        const val HIDDEN = 512
        const val MAX_FRAMES = 500
        const val MAX_SEQUENCE = 2048
        /** 第 i 帧（0 起）起允许结束：i > 6（manifest min_frames 6） */
        const val MIN_FRAMES = 6
        const val LEFT_CONTEXT = 8
        const val CHUNK = 4
        const val HOLD_BACK = 2400
        const val LAYERS = 8
        const val KV_HEADS = 2
        const val HEAD_DIM = 64

        const val BACKBONE = "backbone.onnx"
        const val DEPTH = "depth_frame.onnx"
        const val CODEC = "codec_decoder_cached.onnx"
        const val TEXT_EMB = "text_embeddings.qint8.bin"
        const val TOKENIZER = "tokenizer.bin"
        const val CODEC_META = "codec_cached.json"
        const val MANIFEST = "manifest.json"
        /** 建音色另需（官方 FP32，可选下载） */
        const val ENCODER = "codec_encoder.onnx"
        val FILES = listOf(BACKBONE, DEPTH, CODEC, TEXT_EMB, TOKENIZER, CODEC_META, MANIFEST)

        /** 进程峰值常驻内存（VmHWM，MiB）；读不到返回 -1 */
        fun peakRssMiB(): Long = runCatching {
            File("/proc/self/status").readLines().first { it.startsWith("VmHWM") }.split(Regex("\\s+"))[1].toLong() / 1024
        }.getOrDefault(-1L)

        /** 一段文字的语言标签：汉字多于拉丁字母的一半算中文 */
        fun lang(text: String): String =
            if (text.count { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF } * 2 >= text.count { it in 'a'..'z' || it in 'A'..'Z' }) "Chinese" else "English"

        /**
         * 参考音频（[SAMPLE_RATE] 单声道，已过 [M5RefAudio.prepare]）→ 音色码，用官方 codec_encoder.onnx（FP32，可选下载）。
         * 编码器单独开会话、用完即关（加载约 +200 MiB）。
         */
        fun encodeVoice(encoder: File, audio24k: FloatArray, refText: String, threads: Int = 4): Voice {
            val e = OrtEnvironment.getEnvironment()
            val codes = OrtSession.SessionOptions().use { o ->
                o.setIntraOpNumThreads(threads)
                e.createSession(encoder.absolutePath, o).use { s ->
                    OnnxTensor.createTensor(e, FloatBuffer.wrap(audio24k), longArrayOf(1, audio24k.size.toLong())).use { a ->
                        s.run(mapOf(s.inputNames.first() to a)).use { r ->
                            val t = r.get(0) as OnnxTensor
                            val shape = t.info.shape   // [1, 16, T]
                            require(shape.size == 3 && shape[1] == CODEBOOKS.toLong()) { "codec_encoder 输出形状 ${shape.toList()}" }
                            val total = shape[2].toInt()
                            val lb = t.longBuffer; val all = LongArray(lb.remaining()).also { lb.get(it) }
                            val nf = minOf(total, (audio24k.size + HOP - 1) / HOP)
                            IntArray(nf * CODEBOOKS) { i -> all[(i % CODEBOOKS) * total + i / CODEBOOKS].toInt() }
                        }
                    }
                }
            }
            return Voice(codes, refText.trim())
        }
    }

    /** 音色：参考音频的码 [frames × 16]（帧优先）+ 参考音频说的话 */
    class Voice(val codes: IntArray, val refText: String) {
        val frames: Int get() = codes.size / CODEBOOKS
        init { require(codes.size % CODEBOOKS == 0 && codes.isNotEmpty()) { "音色码长度 ${codes.size} 不是 16 的倍数" } }
    }

    class Timings {
        var tokenizeMs = 0L; var embedMs = 0L; var prefillMs = 0L; var backboneMs = 0L; var depthMs = 0L; var codecMs = 0L
        var frames = 0; var promptTokens = 0; var firstAudioMs = 0L; var totalMs = 0L
        /** 并行时 AR 结束后还要等 codec 的时间 */
        var drainMs = 0L
        /** 这次用的 codec："npu-qnn" / "npu-mtk" / "cpu"（NPU 中途出错回退时为 "npu-…→cpu"） */
        var codecKind = "cpu"
        /** 每块 codec 耗时（毫秒） */
        val chunkMs = ArrayList<Long>()
        override fun toString() = "tok=$tokenizeMs embed=$embedMs prefill=$prefillMs($promptTokens) backbone=$backboneMs depth=$depthMs " +
            "codec=$codecMs($codecKind) drain=$drainMs frames=$frames first=$firstAudioMs total=$totalMs"
    }

    private var env: OrtEnvironment? = null
    private var opts: OrtSession.SessionOptions? = null
    private var backbone: OrtSession? = null
    private var depth: OrtSession? = null
    private var codec: OrtSession? = null
    private var npu: M5NpuCodec? = null
    /** NPU codec 合成中出过错（之后用 CPU）的原因 */
    @Volatile var npuFailed: String? = null; private set
    /** 当前合成会用的 codec：NPU 会话在且没出过错 */
    val codecKind: String get() = npu?.takeIf { npuFailed == null }?.kind ?: "cpu"
    /** 加载时 NPU 的说明（成功：加载耗时；失败：原因），没试为空 */
    var npuInfo: String = ""; private set
    private var codecMeta: CodecMeta? = null
    var tokenizer: M5Tokenizer? = null; private set
    private var textEmb: M5Q8Embedding? = null
    private var audioEmb: QInt8Rows? = null
    private var worker: ExecutorService? = null

    val loaded get() = backbone != null && depth != null && (codec != null || npu != null) && tokenizer != null && textEmb != null && audioEmb != null

    fun missing(): List<String> = FILES.filter { !File(dir, it).isFile }

    fun load(threads: Int = 4): String {
        close()
        val miss = missing(); require(miss.isEmpty()) { "M5 模型缺文件：${miss.joinToString()}" }
        checkManifest(File(dir, MANIFEST))
        val e = OrtEnvironment.getEnvironment(); env = e
        val o = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads); setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addConfigEntry("session.inter_op.allow_spinning", "0")
        }
        opts = o
        val t0 = System.currentTimeMillis()
        tokenizer = M5Tokenizer.load(File(dir, TOKENIZER))
        textEmb = M5Q8Embedding(File(dir, TEXT_EMB))
        audioEmb = QInt8Rows(File(dir, DEPTH), "audio_embeddings.weight__qint8", "audio_embeddings.weight__scale16")
        require(textEmb!!.dim == HIDDEN && audioEmb!!.dim == HIDDEN && audioEmb!!.rows == CODEBOOKS * AUDIO_VOCAB) { "嵌入表形状不符" }
        val tTok = System.currentTimeMillis() - t0
        fun open(n: String) = e.createSession(File(dir, n).absolutePath, o)
        backbone = open(BACKBONE); depth = open(DEPTH)
        codecMeta = CodecMeta.parse(File(dir, CODEC_META).readText())
        npuOpen?.let { op ->
            val tn = System.currentTimeMillis()
            npu = try { op(e) } catch (t: Throwable) {
                npuInfo = "NPU 不可用：${t.message ?: t.javaClass.simpleName}"
                log(true, "M5 codec=cpu（NPU 不可用，回退 CPU）：${t.message ?: t}"); null
            }
            npu?.let { n ->
                val ready = System.currentTimeMillis() - tn
                log(false, "M5 codec=${n.kind} 就绪 $ready ms")
                val c = runCatching { n.firstUseCheck() }.onFailure { log(true, "M5 codec=${n.kind} 取首次校验失败：${it.message}") }.getOrNull()
                val ok = c == null || checkNpu(n, c)
                if (ok) npuInfo = "NPU（${n.kind}）就绪 $ready ms"
                else { runCatching { n.close() }; npu = null; npuInfo = "NPU（${n.kind}）校验不通过，用 CPU" }
                if (ok && codec != null) { runCatching { codec?.close() }; codec = null; log(false, "M5：校验用的 CPU codec 已放掉 rss=${peakRssMiB()}MiB") }
            }
        }
        if (npu == null && codec == null) codec = open(CODEC)
        return "m5 loaded ${System.currentTimeMillis() - t0} ms (tokenizer+emb $tTok ms) codec=$codecKind rss=${peakRssMiB()}MiB"
    }

    fun close() {
        listOf(backbone, depth, codec).forEach { runCatching { it?.close() } }
        runCatching { npu?.close() }; npu = null; npuFailed = null; npuInfo = ""
        backbone = null; depth = null; codec = null; tokenizer = null; textEmb = null; audioEmb = null; codecMeta = null
        runCatching { opts?.close() }; opts = null
        worker?.shutdownNow(); worker = null
    }

    private fun checkManifest(f: File) {
        @Suppress("UNCHECKED_CAST") val m = MiniJson.parse(f.readText()) as Map<String, Any?>
        fun int(k: String) = (m[k] as? Number)?.toInt()
        require(int("sample_rate") == SAMPLE_RATE && int("hop_length") == HOP && int("codebooks") == CODEBOOKS &&
            int("audio_vocab") == AUDIO_VOCAB && int("hidden_size") == HIDDEN && int("layers") == LAYERS) { "manifest.json 与引擎不符：$m" }
    }

    /** 提示词 token：BOS + 说明槽（空）+ 说话人 None + 语言 + 参考文字 + 目标文字 + EOS */
    fun promptIds(refText: String, text: String, language: String = lang(text)): IntArray {
        val t = tokenizer ?: error("未加载")
        fun sp(n: String) = t.specialText(n)
        val s = sp("caption_begin") + sp("caption_end") + sp("accent_begin") + sp("accent_end") + sp("speaker_start") + "None" +
            sp("speaker_end") + sp("lang_begin") + language + sp("lang_end") + refText + text
        return t.encode(s)
    }

    /** 提示长度（token + 参考帧），即 prefill 的位置数 */
    fun promptLength(text: String, voice: Voice, language: String = lang(text)): Int = promptIds(voice.refText, text, language).size + voice.frames

    /** 提示词嵌入 [tokens + 参考帧, 512] */
    fun promptEmbedding(ids: IntArray, voice: Voice): FloatArray {
        val te = textEmb!!; val ae = audioEmb!!
        val n = ids.size + voice.frames
        val out = FloatArray(n * HIDDEN)
        for ((i, id) in ids.withIndex()) te.row(id, out, i * HIDDEN)
        for (f in 0 until voice.frames) for (k in 0 until CODEBOOKS)
            ae.addRow(voice.codes[f * CODEBOOKS + k] + 1 + k * AUDIO_VOCAB, out, (ids.size + f) * HIDDEN)
        return out
    }

    private fun f32(a: FloatArray, vararg shape: Long) = OnnxTensor.createTensor(env, FloatBuffer.wrap(a), shape)
    private fun i64(a: LongArray, vararg shape: Long) = OnnxTensor.createTensor(env, LongBuffer.wrap(a), shape)

    /**
     * 合成一段。[onFrame] 每生成一帧回调（帧序号从 1 起）；[onAudio] 有新定稿的 PCM 就送出（并行时在 codec 线程上调用，按顺序）。
     * [noise] 默认按 [seed] 的 SplitMix64；测试可传别的噪声源。[codesOut] 非空时收集生成的码（帧优先）。
     */
    fun synthesize(
        text: String, voice: Voice, seed: Long, language: String = lang(text),
        onFrame: ((Int) -> Unit)? = null, onAudio: ((FloatArray) -> Unit)? = null,
        noise: M5Noise = M5Noise(seed), codesOut: MutableList<IntArray>? = null,
    ): Pair<FloatArray, Timings> {
        check(loaded) { "未加载" }
        val bb = backbone!!; val dp = depth!!
        val tm = Timings(); val t0 = System.currentTimeMillis()
        val ids = promptIds(voice.refText, text, language)
        tm.tokenizeMs = System.currentTimeMillis() - t0
        val tE = System.currentTimeMillis()
        val emb = promptEmbedding(ids, voice)
        tm.embedMs = System.currentTimeMillis() - tE
        val len = ids.size + voice.frames
        tm.promptTokens = len
        val maxFrames = minOf(MAX_FRAMES, MAX_SEQUENCE - len)
        require(maxFrames > MIN_FRAMES + 1) { "文本太长（提示词 $len 个位置），请切短" }

        // ---- 解码侧：与上游流式口径相同 ----
        val prompt = voice.codes; val pf = voice.frames
        val useNpu = codecKind != "cpu"
        // NPU 图固定 4 帧一块：左上下文取 4 的倍数（参考 ≥8 帧时仍是 8，与 CPU 相同）
        val cstart = maxOf(0, pf - if (useNpu) minOf(pf, LEFT_CONTEXT).let { it - it % CHUNK } else LEFT_CONTEXT)
        val gen = ArrayList<IntArray>()
        val out = ArrayList<FloatArray>()
        val dec = Codec(if (useNpu) npu else null, tm)
        var fed = 0          // 已送进 codec 的帧数（= codec 内部 offset，AR 线程按确定性推算）
        var decoded = 0      // 已解码的生成帧数
        var pending = FloatArray(0)
        val pool = if (parallelCodec) (worker ?: Executors.newSingleThreadExecutor { r -> Thread(r, "m5-codec").apply { isDaemon = true } }.also { worker = it }) else null
        val futures = ArrayList<Future<*>>()
        fun emit(pcm: FloatArray) {
            if (pcm.isEmpty()) return
            if (tm.firstAudioMs == 0L) tm.firstAudioMs = (System.currentTimeMillis() - t0).coerceAtLeast(1)
            out.add(pcm); onAudio?.invoke(pcm)
        }
        fun decodeTask(newc: IntArray, n: Int, drop: Int, final: Boolean) {
            val tc = System.currentTimeMillis()
            val parts = ArrayList<FloatArray>()
            var i = 0
            while (i < n) { val m = minOf(CHUNK, n - i); parts.add(dec.run(newc, i, m, final && i + m == n)); i += m }
            val pcm = FloatArray(parts.sumOf { it.size }).also { a -> var o = 0; for (p in parts) { System.arraycopy(p, 0, a, o, p.size); o += p.size } }
            val r = if (drop >= pcm.size) FloatArray(0) else pcm.copyOfRange(drop, pcm.size)
            var buf = FloatArray(pending.size + r.size).also { System.arraycopy(pending, 0, it, 0, pending.size); System.arraycopy(r, 0, it, pending.size, r.size) }
            if (buf.size > HOLD_BACK) { emit(buf.copyOfRange(0, buf.size - HOLD_BACK)); buf = buf.copyOfRange(buf.size - HOLD_BACK, buf.size) }
            pending = buf
            tm.codecMs += System.currentTimeMillis() - tc
            if (final) dec.close()
        }
        fun decodeNew(final: Boolean) {
            val cs = cstart + fed
            val fromPrompt = if (cs < pf) pf - cs else 0
            val g0 = maxOf(cs, pf) - pf
            val n = fromPrompt + (gen.size - g0)
            val newc = IntArray(n * CODEBOOKS)
            if (fromPrompt > 0) System.arraycopy(prompt, cs * CODEBOOKS, newc, 0, fromPrompt * CODEBOOKS)
            for (j in g0 until gen.size) System.arraycopy(gen[j], 0, newc, (fromPrompt + j - g0) * CODEBOOKS, CODEBOOKS)
            val drop = (pf + decoded - cs) * HOP
            fed += n; decoded = gen.size
            if (pool != null) futures.add(pool.submit { decodeTask(newc, n, drop, final) }) else decodeTask(newc, n, drop, final)
        }

        // ---- 自回归 ----
        val nbuf = ByteBuffer.allocateDirect(CODEBOOKS * AUDIO_VOCAB * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val narr = FloatArray(CODEBOOKS * AUDIO_VOCAB)
        var bbRes: OrtSession.Result? = null
        var dpRes: OrtSession.Result? = null
        try {
            val tp = System.currentTimeMillis()
            f32(emb, 1, len.toLong(), HIDDEN.toLong()).use { h ->
                i64(LongArray(len) { it.toLong() }, 1, len.toLong()).use { p ->
                    OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(LAYERS.toLong(), 2, 1, KV_HEADS.toLong(), 0, HEAD_DIM.toLong())).use { past ->
                        bbRes = bb.run(mapOf("hidden" to h, "positions" to p, "past" to past))
                    }
                }
            }
            tm.prefillMs = System.currentTimeMillis() - tp
            var pos = len.toLong()
            for (i in 0 until maxFrames) {
                if (i > 0) {
                    val tb = System.currentTimeMillis()
                    val nb = i64(longArrayOf(pos), 1, 1).use { p ->
                        bb.run(mapOf("hidden" to dpRes!!.get(1) as OnnxTensor, "positions" to p, "past" to bbRes!!.get(1) as OnnxTensor))
                    }
                    bbRes!!.close(); bbRes = nb; dpRes!!.close(); dpRes = null
                    pos++
                    tm.backboneMs += System.currentTimeMillis() - tb
                }
                noise.fill(narr); nbuf.clear(); nbuf.put(narr); nbuf.flip()
                val td = System.currentTimeMillis()
                val r = OnnxTensor.createTensor(env, nbuf, longArrayOf(CODEBOOKS.toLong(), 1, AUDIO_VOCAB.toLong())).use { nz ->
                    OnnxTensor.createTensor(env, booleanArrayOf(i > MIN_FRAMES)).use { ae ->
                        dp.run(mapOf("hidden" to bbRes!!.get(0) as OnnxTensor, "noise" to nz, "allow_eos" to ae))
                    }
                }
                tm.depthMs += System.currentTimeMillis() - td
                dpRes = r
                val lb = (r.get(0) as OnnxTensor).longBuffer
                val c = LongArray(CODEBOOKS).also { lb.get(it) }
                if (c.all { it == 0L }) break
                val frame = IntArray(CODEBOOKS) { (c[it] - 1).coerceIn(0, 2047).toInt() }
                gen.add(frame); codesOut?.add(frame)
                tm.frames = gen.size
                onFrame?.invoke(gen.size)
                if (gen.size - decoded >= CHUNK) decodeNew(false)
            }
        } finally {
            runCatching { bbRes?.close() }; runCatching { dpRes?.close() }
        }
        val tDrain = System.currentTimeMillis()
        if (gen.size > decoded) decodeNew(true)
        else if (pool != null) futures.add(pool.submit { dec.close() }) else dec.close()
        try { for (f in futures) f.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        tm.drainMs = System.currentTimeMillis() - tDrain
        if (tm.chunkMs.isNotEmpty()) {
            val sorted = tm.chunkMs.sorted()
            log(false, "M5 codec=${tm.codecKind} 块数=${sorted.size} 中位=${sorted[sorted.size / 2]}ms 最大=${sorted.last()}ms 合计=${tm.codecMs}ms 每块=${tm.chunkMs.joinToString(",")}")
        }
        // 结尾的 HOLD_BACK 丢掉（与上游一致）
        val audio = FloatArray(out.sumOf { it.size }).also { a -> var o = 0; for (p in out) { System.arraycopy(p, 0, a, o, p.size); o += p.size } }
        tm.totalMs = System.currentTimeMillis() - t0
        if (tm.firstAudioMs == 0L) tm.firstAudioMs = tm.totalMs
        return audio to tm
    }

    /**
     * 首次校验：固定样本码按 4 帧一块同时过 CPU codec 与 NPU（各自从零状态），整段波形 SNR 交给 [M5NpuFirstUseCheck.decide]。
     * NPU 出错算不通过（decide(null, 原因)）。日志：codec=<kind> 校验 每块 NPU 耗时、SNR、结论。
     */
    private fun checkNpu(n: M5NpuCodec, c: M5NpuFirstUseCheck): Boolean {
        val frames = (c.codes.size / CODEBOOKS) / CHUNK * CHUNK
        if (frames == 0) { log(true, "M5 codec=${n.kind} 校验样本不足 4 帧，跳过校验"); return true }
        val t0 = System.currentTimeMillis()
        var sig = 0.0; var err = 0.0
        val ms = ArrayList<Long>()
        val res = runCatching {
            cpuCodec()
            val cr = CodecRun(); val nr = n.newRun()
            try {
                var i = 0
                while (i < frames) {
                    val a = cr.run(c.codes, i, CHUNK)
                    val tn = System.nanoTime(); val b = nr.run(c.codes, i, CHUNK, false); ms += (System.nanoTime() - tn) / 1_000_000
                    require(a.size == b.size) { "NPU 输出 ${b.size} 样本，CPU ${a.size}" }
                    for (j in a.indices) { val r = a[j].toDouble(); val d = r - b[j]; sig += r * r; err += d * d
                        require(b[j].isFinite()) { "NPU 输出含非有限值" } }
                    i += CHUNK
                }
            } finally { runCatching { nr.close() }; runCatching { cr.close() } }
            10 * Math.log10(sig / maxOf(err, 1e-30))
        }
        val snr = res.getOrNull()
        val detail = if (snr != null) "与 CPU codec 同码 ${frames / CHUNK} 块 SNR ${"%.1f".format(snr)} dB，NPU 每块 ${ms.joinToString(",")} ms"
            else "校验时 NPU 出错：${res.exceptionOrNull()?.message ?: res.exceptionOrNull()}"
        val ok = runCatching { c.decide(snr, detail) }.getOrDefault(false)
        log(!ok, "M5 codec=${n.kind} 首次校验：$detail（${System.currentTimeMillis() - t0} ms）→ ${if (ok) "通过" else "不通过，改用 CPU"}")
        return ok
    }

    /** NPU 出错回退时按需加载 CPU codec */
    @Synchronized private fun cpuCodec(): OrtSession = codec ?: env!!.createSession(File(dir, CODEC).absolutePath, opts!!).also {
        codec = it; log(false, "M5：已加载 CPU codec（NPU 回退）rss=${peakRssMiB()}MiB")
    }

    /**
     * 一次合成的 codec：NPU（[npuIn] 非空）或 CPU。NPU 出错时记下原因（[npuFailed]），按原来的块把已送过的码回放给 CPU codec 重建状态，
     * 再用 CPU 解当前块和之后的块。每块耗时记进 [Timings.chunkMs]。
     */
    private inner class Codec(npuIn: M5NpuCodec?, private val tm: Timings) {
        private val kind = npuIn?.kind ?: "cpu"
        private var nr: M5NpuCodec.Run? = npuIn?.newRun()
        private var cpu: CodecRun? = if (nr == null) { cpuCodec(); CodecRun() } else null
        private val history = ArrayList<IntArray>()
        init { tm.codecKind = if (nr != null) kind else "cpu" }

        fun run(codes: IntArray, from: Int, n: Int, last: Boolean): FloatArray {
            val t0 = System.nanoTime()
            val r = nr?.let { run ->
                try { run.run(codes, from, n, last).also { if (!last) history += codes.copyOfRange(from * CODEBOOKS, (from + n) * CODEBOOKS) } }
                catch (t: Throwable) { fallback(t); null }
            } ?: cpu!!.run(codes, from, n)
            tm.chunkMs += (System.nanoTime() - t0) / 1_000_000
            return r
        }

        private fun fallback(t: Throwable) {
            val why = t.message ?: t.javaClass.simpleName
            npuFailed = why
            log(true, "M5 codec=$kind 第 ${history.size + 1} 块出错，回退 CPU（回放 ${history.size} 块重建状态）：$why")
            runCatching { nr?.close() }; nr = null
            cpuCodec()
            val c = CodecRun()
            for (h in history) c.run(h, 0, h.size / CODEBOOKS)
            history.clear()
            cpu = c
            tm.codecKind = "$kind→cpu"
        }

        fun close() { runCatching { nr?.close() }; nr = null; cpu?.close(); cpu = null }
    }

    /** codec_decoder_cached 的一次合成的状态（KV + 卷积状态），上一轮的输出张量直接当下一轮输入 */
    private inner class CodecRun {
        private val meta = codecMeta!!
        private var off = 0L
        private var prev: OrtSession.Result? = null
        private val init: List<OnnxTensor> = run {
            val l = ArrayList<OnnxTensor>()
            l += OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(meta.layers.toLong(), 2, 1, meta.kvHeads.toLong(), 0, meta.headDim.toLong()))
            for (s in meta.stateShapes) l += OnnxTensor.createTensor(env, FloatBuffer.allocate(s.fold(1L) { a, b -> a * b }.toInt()), s)
            l
        }

        /** 解码 codes[from, from+n) 帧（帧优先，每帧 16 码）→ n·1920 样本 */
        fun run(codes: IntArray, from: Int, n: Int): FloatArray {
            val c = LongArray(CODEBOOKS * n)
            for (t in 0 until n) for (k in 0 until CODEBOOKS) c[k * n + t] = codes[(from + t) * CODEBOOKS + k].toLong()
            val states: List<OnnxTensor> = prev?.let { p -> (1 until 1 + 1 + meta.stateShapes.size).map { p.get(it) as OnnxTensor } } ?: init
            val r = i64(c, 1, CODEBOOKS.toLong(), n.toLong()).use { ct ->
                i64(longArrayOf(off), 1).use { ot ->
                    val feed = LinkedHashMap<String, OnnxTensor>()
                    feed[meta.inputs[0]] = ct; feed[meta.inputs[1]] = ot
                    for ((k, s) in states.withIndex()) feed[meta.inputs[2 + k]] = s
                    codec!!.run(feed)
                }
            }
            prev?.close() ?: init.forEach { it.close() }
            prev = r
            off += n
            val fb = (r.get(0) as OnnxTensor).floatBuffer
            return FloatArray(fb.remaining()).also { fb.get(it) }
        }

        fun close() { prev?.close() ?: init.forEach { runCatching { it.close() } }; prev = null }
    }

    class CodecMeta(val layers: Int, val kvHeads: Int, val headDim: Int, val stateShapes: List<LongArray>, val inputs: List<String>) {
        companion object {
            @Suppress("UNCHECKED_CAST")
            fun parse(json: String): CodecMeta {
                val m = MiniJson.parse(json) as Map<String, Any?>
                val st = (m["states"] as List<Map<String, Any?>>).map { s -> (s["shape"] as List<Number>).map { it.toLong() }.toLongArray() }
                val inputs = (m["inputs"] as List<String>)
                require(inputs.size == 3 + st.size) { "codec_cached.json 输入数 ${inputs.size} 与状态数 ${st.size} 不符" }
                return CodecMeta((m["layers"] as Number).toInt(), (m["kv_heads"] as Number).toInt(), (m["head_dim"] as Number).toInt(), st, inputs)
            }
        }
    }
}

/** M5Q8 文本嵌入（"M5Q8" | u32 版本 | u32 行 | u32 列 | f32 scale[行] | int8 [行×列]，小端），mmap 按行反量化 */
class M5Q8Embedding(file: File) {
    val rows: Int
    val dim: Int
    private val buf: MappedByteBuffer
    private val dataOff: Int

    init {
        buf = RandomAccessFile(file, "r").use { raf -> raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length()) }
        buf.order(ByteOrder.LITTLE_ENDIAN)
        val mag = ByteArray(4).also { for (i in 0 until 4) it[i] = buf.get(i) }
        require(String(mag, Charsets.US_ASCII) == "M5Q8") { "${file.name} 不是 M5Q8 文件" }
        rows = buf.getInt(8); dim = buf.getInt(12)
        dataOff = 16 + 4 * rows
        require(buf.capacity().toLong() == dataOff.toLong() + rows.toLong() * dim) { "${file.name} 长度与形状 ${rows}×$dim 不符" }
    }

    /** out[off until off+dim] = 行 [id] */
    fun row(id: Int, out: FloatArray, off: Int) {
        require(id in 0 until rows) { "token id 越界：$id" }
        val s = buf.getFloat(16 + 4 * id); val base = dataOff + id * dim
        for (k in 0 until dim) out[off + k] = buf.get(base + k) * s
    }
}

/**
 * 采样噪声：SplitMix64 → u ∈ [0,1)（高 53 位）→ −ln(1−u)，再取 max(·, float 最小正规数)，与 numpy 的 np.maximum(…, tiny) 同下限。
 * Python 参照（tools/m5_fixture.py）用同一算法。
 */
class M5Noise(seed: Long) {
    private var s = seed
    fun next(): Long {
        s += -7046029254386353131L   // 0x9E3779B97F4A7C15
        var z = s
        z = (z xor (z ushr 30)) * -4658895280553007687L   // 0xBF58476D1CE4E5B9
        z = (z xor (z ushr 27)) * -7723592293110705685L   // 0x94D049BB133111EB
        return z xor (z ushr 31)
    }
    fun fill(out: FloatArray) {
        for (i in out.indices) {
            val u = (next() ushr 11) * (1.0 / (1L shl 53))
            out[i] = maxOf((-Math.log(1.0 - u)).toFloat(), java.lang.Float.MIN_NORMAL)
        }
    }
}

/** 参考音频预处理：单声道 → 24 kHz → 峰值归一 → 去掉长于 0.15 s 的静音（各段两侧留 50 ms）→ 截到 [maxSec] 秒 */
object M5RefAudio {
    fun prepare(mono: FloatArray, rate: Int, maxSec: Double = 10.0): FloatArray {
        val sr = M5Engine.SAMPLE_RATE
        val a = (if (rate == sr) mono.copyOf() else Resampler.convert(mono, rate, sr))
        var peak = 0f; for (v in a) peak = maxOf(peak, kotlin.math.abs(v))
        val g = 1f / (peak + 1e-8f); for (i in a.indices) a[i] *= g
        val th = if (a.size > 10 * sr) 0.02f else 0.015f
        val gap = (0.15 * sr).toInt(); val pad = sr / 20
        // 有声样本下标，按 >0.15 s 的空隙分段
        val segs = ArrayList<IntArray>()
        var st = -1; var last = -1
        for (i in a.indices) if (kotlin.math.abs(a[i]) > th) {
            if (st < 0) st = i else if (i - last > gap) { segs.add(intArrayOf(st, last + 1)); st = i }
            last = i
        }
        if (st < 0) return a.copyOf(minOf(a.size, (maxSec * sr).toInt()))
        // 末尾静音不足 0.15 s 时保留到结尾
        segs.add(intArrayOf(st, if (a.size - last - 1 >= gap) last + 1 else a.size))
        val parts = segs.map { (x, y) -> a.copyOfRange(maxOf(0, x - pad), minOf(a.size, y + pad)) }
        val outN = minOf(parts.sumOf { it.size }, (maxSec * sr).toInt())
        val res = FloatArray(outN); var off = 0
        for (p in parts) { val n = minOf(p.size, outN - off); if (n <= 0) break; System.arraycopy(p, 0, res, off, n); off += n }
        return res
    }
}

/** 音色文件："M5VC1" | i32 帧数 | i16 码[帧×16]（帧优先）| i32 字节数 + UTF-8 参考文字，小端 */
object M5VoiceFile {
    const val MAGIC = "M5VC1"
    fun write(v: M5Engine.Voice): ByteArray {
        val t = v.refText.toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.allocate(5 + 4 + v.codes.size * 2 + 4 + t.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC.toByteArray(Charsets.US_ASCII)).putInt(v.frames)
        for (c in v.codes) b.putShort(c.toShort())
        b.putInt(t.size).put(t)
        return b.array()
    }

    fun read(input: InputStream): M5Engine.Voice {
        val all = DataInputStream(input).readBytes()
        val b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN)
        require(all.size >= 13 && String(all, 0, 5, Charsets.US_ASCII) == MAGIC) { "不是 M5 音色文件" }
        b.position(5)
        val nf = b.getInt(); require(nf in 1..2000) { "音色帧数异常：$nf" }
        val codes = IntArray(nf * M5Engine.CODEBOOKS) { b.getShort().toInt() }
        require(codes.all { it in 0..2047 }) { "音色码越界" }
        val tl = b.getInt(); require(tl in 0..b.remaining()) { "音色文件参考文字长度异常" }
        val t = ByteArray(tl).also { b.get(it) }
        return M5Engine.Voice(codes, String(t, Charsets.UTF_8))
    }
}
