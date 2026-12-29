/*
 * GPT-SoVITS v2ProPlus 段内语义 token 流式解码（AR 边出 token，SoVITS 边分块出声）。
 *
 * 移植自 bailu-dev/gpt-sovits-onnx-rs（MIT）src/token_stream.rs 与 src/vocoder.rs（commit 856e1d1）：
 *   https://github.com/bailu-dev/gpt-sovits-onnx-rs/blob/856e1d17bd1da738fef0bf6bc3e49209bf5bbcc0/src/token_stream.rs
 * 移植部分：块调度（首块 / 最小块、前瞻 6、重叠 2、按播放余量自适应加大块 PlaybackProgress.next_block）、
 * PrefixAudio 拼接（只取新样本 + Hann 交叉淡化）、生成器左侧 11 帧光晕、渲染线程 + 1 格队列背压、短句整句渲染规则。
 * 改动：Kotlin 重写；噪声为外部输入（逐帧生成，与总长无关）；可关并行（同线程交替）与自适应（固定 ×grow 增长）；
 * 渲染用 MicMask 的 vits_stream.onnx（tools/gsv_stream_vits.py，由上游同一项目的 scripts/vits_streaming.py 改编）。
 *
 * MIT License
 *
 * Copyright (c) 2025 null-define
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 流式配置。默认值同 gpt-sovits-onnx-rs（block 8、前瞻 6、重叠 2、光晕 11 帧、最大块 128、自适应、并行）。
 * 1 个语义 token = 2 个潜变量帧 = 1280 样本 = 40 ms（25 Hz，32 kHz）。
 */
data class GsvStreamConfig(
    /** 首块与之后每块的最小 token 数（上游 --block-tokens，8..128） */
    val block: Int = 8,
    val lookahead: Int = 6,
    val overlap: Int = 2,
    /** 生成器左侧光晕（潜变量帧） */
    val haloFrames: Int = 11,
    val maxBlock: Int = 128,
    /** 按播放余量加大后续块（上游 Adaptive）；false 时每块 ×[grow]（≤ maxBlock） */
    val adaptive: Boolean = true,
    val grow: Float = 1.5f,
    /** 渲染在另一线程（上游默认）；false 时 AR 线程上交替 */
    val parallel: Boolean = true,
    /** 音素少于这个数的句子不流式，EOS 后整句渲染（首句且 block==8 时放宽到 [minOpeningPhones]） */
    val minStreamPhones: Int = 24,
    val minOpeningPhones: Int = 12,
) {
    fun describe() = "block=$block LA=$lookahead ov=$overlap halo=$haloFrames max=$maxBlock " +
        (if (adaptive) "adaptive" else "grow=$grow") + " par=$parallel"

    fun streamSentence(phones: Int, opening: Boolean): Boolean =
        phones >= minStreamPhones || (opening && block == 8 && phones >= minOpeningPhones)
}

/** 上游 PlaybackProgress：按「已交给播放器的音频」估播放余量，决定下一块多大（纯逻辑，可桌面单测） */
class GsvPlayback(private val clock: () -> Long = System::nanoTime) {
    /** 预计播完的时刻（ns）；还没出声为 null */
    var playbackEnd: Long? = null; private set
    private var lastOutput: Long? = null
    var secondsPerToken: Double? = null; private set
    var completedTokens = 0; private set

    fun nextBlock(minimum: Int, previous: Int, submitted: Int, maxBlock: Int): Int {
        val maximum = minOf((previous * 3 + 1) / 2, maxBlock)
        // 首块还在渲染：让 AR 先攒一个更大的第二块
        if (playbackEnd == null && submitted == previous) return maximum
        val end = playbackEnd ?: return minimum
        val cost = secondsPerToken ?: return minimum
        val slack = maxOf(0L, end - clock()) / 1e9
        val budget = (maxOf(slack - 0.1, 0.0) / (1.25 * cost)).toInt()
        val pending = maxOf(0, submitted - completedTokens)
        return maxOf(0, budget - pending).coerceIn(minimum, maxOf(minimum, maximum))
    }

    fun observe(renderStarted: Long, samples: Int, sampleRate: Int, newTokens: Int, finalChunk: Boolean) {
        val now = clock()
        val dur = (samples.toDouble() / sampleRate * 1e9).toLong()
        val end = playbackEnd?.let { maxOf(it, now) } ?: now
        playbackEnd = end + dur
        if (!finalChunk && newTokens > 0) {
            // 文本特征与预填只推迟第一块：首次估计用渲染耗时，之后用两次出声的间隔
            val cost = (now - (lastOutput ?: renderStarted)) / 1e9 / newTokens
            secondsPerToken = maxOf(cost, (secondsPerToken ?: 0.0) * 0.8)
        }
        lastOutput = now
        completedTokens += newTokens
    }
}

/** 上游 PrefixAudio：渲染结果只取没送出过的样本，开头与上块留下的重叠做 Hann 交叉淡化（纯逻辑，可桌面单测） */
class GsvPrefixAudio(private val overlapSamples: Int) {
    /** 已送出的样本数（在整句时间轴上） */
    var emitted = 0; private set
    private var overlap = FloatArray(0)

    /** [audio] 从整句第 [startSample] 个样本开始；末尾 [lookaheadSamples] 是前瞻，不送出（其中前 overlap 留作下次淡化） */
    fun append(audio: FloatArray, startSample: Int, lookaheadSamples: Int): FloatArray {
        val end = maxOf(0, audio.size - lookaheadSamples)
        val from = emitted - startSample
        require(from in 0..end) { "VITS prefix ended before the emitted PCM ($from, $end)" }
        val chunk = audio.copyOfRange(from, end)
        val k = minOf(overlap.size, chunk.size)
        val den = maxOf(k - 1, 1).toFloat()
        for (i in 0 until k) {
            val w = (0.5 - 0.5 * cos(PI * i / den)).toFloat()
            chunk[i] = overlap[i] * (1f - w) + chunk[i] * w
        }
        emitted = startSample + end
        overlap = audio.copyOfRange(end, minOf(end + overlapSamples, audio.size))
        return chunk
    }
}

/**
 * 一段（一句）的流式渲染。AR 线程每出一个 token 调 [offer]，EOS 后调 [finish]；[sink] 按顺序收到 PCM（32 kHz）。
 * [vits] = vits_stream.onnx 会话（输入 codes,text_seq,refer,sv_emb,noise,stream_start_frame），调用方持有、这里不关。
 */
class GsvStreamDecoder(
    private val env: OrtEnvironment,
    private val vits: OrtSession,
    private val cfg: GsvStreamConfig,
    private val textSeq: LongArray,
    private val refer: FloatArray,
    private val sv: FloatArray,
    noiseSeed: Long?,
    opening: Boolean,
    private val sink: (FloatArray) -> Unit,
    private val maxTokens: Int = 1500,
) {
    companion object {
        const val SPT = 1280          // 每个语义 token 的样本数
        const val FRAME = 640         // 每个潜变量帧的样本数
        const val SR = 32000
    }

    private class Render(val codes: LongArray, val newTokens: Int, val final: Boolean)
    private object Stop

    private val streamSentence = cfg.streamSentence(textSeq.size, opening)
    private val rng = if (noiseSeed != null) Random(noiseSeed) else Random()
    private var noise = FloatArray(0)          // 逐帧 [frame][192]
    private var noiseFrames = 0
    private val out = GsvPrefixAudio(cfg.overlap * SPT)
    val playback = GsvPlayback()
    private val pieces = ArrayList<FloatArray>()
    private val t0 = System.nanoTime()

    // 生产者（AR 线程）状态，对应上游 produce 闭包
    private var blockTokens = cfg.block
    private var nextPreview = cfg.block + cfg.lookahead
    private var sentPreview = false
    private var committed = 0
    private var submitted = 0
    private var done = false

    // 渲染线程：1 格队列（上游 sync_channel(1)），满了 AR 就等
    private val queue: ArrayBlockingQueue<Any>? = if (cfg.parallel) ArrayBlockingQueue(1) else null
    @Volatile private var error: Throwable? = null
    private val worker: Thread? = queue?.let { q ->
        Thread({
            try {
                while (true) {
                    val j = q.take()
                    if (j === Stop) break
                    if (error == null) render(j as Render)
                }
            } catch (_: InterruptedException) {
            } catch (e: Throwable) { error = e }
        }, "gsv-stream").apply { isDaemon = true; start() }
    }

    // ---- 统计
    @Volatile var renderMs = 0L; private set
    /** 渲染过的 token 数（生成器实际算的长度，含光晕与前瞻） */
    @Volatile var renderTokens = 0.0; private set
    @Volatile var chunks = 0; private set
    /** 从构造（≈ AR 开始）到第一次 sink 的毫秒；没出声为 -1 */
    @Volatile var firstAudioMs = -1L; private set
    var drainMs = 0L; private set
    /** AR 线程因队列满等待渲染的总毫秒（并行时） */
    var backpressureMs = 0L; private set
    val streaming: Boolean get() = streamSentence

    fun offer(tokens: List<Int>) {
        if (done || !streamSentence) return
        val n = minOf(tokens.size, maxTokens)
        if (n < nextPreview) return
        val target = if (sentPreview) {
            if (cfg.adaptive) synchronized(playback) { playback.nextBlock(cfg.block, blockTokens, submitted, cfg.maxBlock) }
            else minOf(cfg.maxBlock, Math.ceil(blockTokens * cfg.grow.toDouble()).toInt())
        } else cfg.block
        val tokenEnd = committed + target + cfg.lookahead
        if (n < tokenEnd) return
        blockTokens = target
        nextPreview = tokenEnd + cfg.block
        sentPreview = true
        val prev = committed
        committed = tokenEnd - cfg.lookahead
        submitted += committed - prev
        submit(Render(codes(tokens, tokenEnd), committed - prev, false))
    }

    /** EOS：渲染剩下的（没流式过就整句），等渲染线程收尾，返回本句全部 PCM */
    fun finish(tokens: List<Int>): FloatArray {
        if (!done) {
            val n = minOf(tokens.size, maxTokens)
            if (n > committed || !sentPreview) submit(Render(codes(tokens, n), n - committed, true))
            committed = n; done = true
        }
        val tw = System.nanoTime()
        queue?.let { q -> q.put(Stop); worker?.join() }
        drainMs = (System.nanoTime() - tw) / 1_000_000
        error?.let { throw it }
        val all = FloatArray(pieces.sumOf { it.size })
        var off = 0
        for (p in pieces) { System.arraycopy(p, 0, all, off, p.size); off += p.size }
        return all
    }

    fun abort() { done = true; worker?.interrupt() }

    private fun codes(tokens: List<Int>, n: Int) = LongArray(n) { tokens[it].toLong().coerceIn(0, 1023) }

    private fun submit(r: Render) {
        val q = queue ?: return render(r)
        error?.let { throw it }
        val tw = System.nanoTime()
        q.put(r)
        backpressureMs += (System.nanoTime() - tw) / 1_000_000
    }

    private fun ensureNoise(frames: Int) {
        if (frames <= noiseFrames) return
        val nn = noise.copyOf(frames * 192)
        for (i in noiseFrames * 192 until frames * 192) nn[i] = (gauss() * 0.5).toFloat()
        noise = nn; noiseFrames = frames
    }

    /** 渲染一块（渲染线程或串行时 AR 线程） */
    private fun render(r: Render) {
        val started = System.nanoTime()
        val n = r.codes.size
        val frames = n * 2
        ensureNoise(frames)
        val nz = FloatArray(192 * frames)
        for (t in 0 until frames) { val b = t * 192; for (c in 0 until 192) nz[c * frames + t] = noise[b + c] }
        val emittedFrames = out.emitted / FRAME
        val startFrame = maxOf(0, emittedFrames - cfg.haloFrames)
        val la = if (r.final) 0 else cfg.lookahead
        val tensors = ArrayList<OnnxTensor>()
        fun keep(t: OnnxTensor): OnnxTensor { tensors += t; return t }
        val audio = try {
            vits.run(mapOf(
                "codes" to keep(OnnxTensor.createTensor(env, LongBuffer.wrap(r.codes), longArrayOf(1, 1, n.toLong()))),
                "text_seq" to keep(OnnxTensor.createTensor(env, LongBuffer.wrap(textSeq), longArrayOf(1, textSeq.size.toLong()))),
                "refer" to keep(OnnxTensor.createTensor(env, FloatBuffer.wrap(refer), longArrayOf(1, 1025, (refer.size / 1025).toLong()))),
                "sv_emb" to keep(OnnxTensor.createTensor(env, FloatBuffer.wrap(sv), longArrayOf(1, sv.size.toLong()))),
                "noise" to keep(OnnxTensor.createTensor(env, FloatBuffer.wrap(nz), longArrayOf(1, 192, frames.toLong()))),
                "stream_start_frame" to keep(OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(startFrame.toLong())), longArrayOf(1))),
            )).use { res ->
                val fb = (res.get(0) as OnnxTensor).floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
        } finally { tensors.forEach { runCatching { it.close() } } }
        renderMs += (System.nanoTime() - started) / 1_000_000
        renderTokens += n - startFrame / 2.0
        val pcm = out.append(audio, startFrame * FRAME, la * SPT)
        chunks++
        synchronized(playback) { playback.observe(started, pcm.size, SR, r.newTokens, r.final) }
        if (pcm.isNotEmpty()) {
            if (firstAudioMs < 0) firstAudioMs = (System.nanoTime() - t0) / 1_000_000
            pieces += pcm
            sink(pcm)
        }
    }

    private fun gauss(): Double {
        var u: Double; var v: Double; var s: Double
        do { u = rng.nextDouble() * 2 - 1; v = rng.nextDouble() * 2 - 1; s = u * u + v * v } while (s >= 1.0 || s == 0.0)
        return u * sqrt(-2.0 * ln(s) / s)
    }
}
