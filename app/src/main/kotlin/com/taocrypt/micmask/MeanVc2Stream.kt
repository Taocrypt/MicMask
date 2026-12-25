package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.taocrypt.micmask.OrtLoad.closeOwned
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * MeanVC2 流式推理（120ms 模型，16 kHz 进 / 16 kHz 出），P0 测速用（feat/meanvc2）。
 *
 * 逐行移植自 kiarina/meanvc2_onnx（Apache-2.0）lib/src/stream.dart 与 tool/onnx_stream.py，
 * 后者是上游 ASLP-lab/MeanVC2 runtime/run_rt.py `VCRunner.process_chunk` 的 ONNX 版。
 * 模型（int8 套装：fbank、asr.int8、gtm、dit.int8、vocos.int8）从「设置 → 模型仓库」的官方仓库 meanvc2/ 下载，见 [MeanVc2Store]。
 *
 * 每次 [process] 喂任意长度（通常 160 ms = [CHUNK]）的 16 kHz 单声道 float，返回这次产出的转换后样本（可能为空，
 * 之后按 0/1/2 个 120 ms 突发产出；首段输出约在 330–400 ms 输入之后）。不可并发调用。
 * 缓存（ASR att/cnn、DiT KV）每步拷回 FloatArray 再喂下一步：KV 最长 36 帧，拷贝开销可忽略，省掉张量生命周期管理。
 */
class MeanVc2Stream private constructor(private val env: OrtEnvironment, private val s: Map<String, OrtSession>,
                                        var steps: Int, val loadMs: Long, val threads: Int,
                                        /** false = [fork] 出来的副本：共用会话，不负责关闭 */
                                        private val owner: Boolean = true) : AutoCloseable {
    companion object {
        const val CHUNK = 2560          // 160 ms @ 16 kHz
        const val SR = 16000
        private const val BN_WINDOW = 19
        private const val BN_STRIDE = 16
        private const val REQUIRED_CACHE = 8
        private const val ASR_OFFSET_INIT = 8
        private const val ASR_OFFSET_STEP = 4
        private const val CHUNK_SIZE = 12   // DiT 每步 12 帧 = 120 ms
        private const val BLOCK_SIZE = 4    // 前瞻 4 帧 = 40 ms
        private const val VOCODER_OVERLAP = 2
        private const val WAV_OVERLAP = 160
        private const val WAV_PAD = (VOCODER_OVERLAP - 1) * 160 - WAV_OVERLAP   // 0
        private const val LAYERS = 4

        /** 图名 → 文件名（int8 套装；fbank、gtm 上游只有 fp32） */
        val FILES = linkedMapOf("fbank" to "fbank.onnx", "asr" to "asr.int8.onnx", "gtm" to "gtm.onnx",
            "dit" to "dit.int8.onnx", "vocos" to "vocos.int8.onnx")

        /** 交给 shell 进程时用的扁平文件名（shell 模型目录不建子目录）：图名 → mv2_<文件名> */
        val SHELL = FILES.mapValues { "mv2_" + it.value }
        /** 声纹音色文件交给 shell 时的统一名字（256 个浮点数，文本） */
        const val SHELL_EMB = "mv2_voice.emb"

        fun load(dir: File, threads: Int, steps: Int = 3): MeanVc2Stream = load({ g -> File(dir, FILES.getValue(g)) }, threads, steps)

        /**
         * [file] 图名（fbank/asr/gtm/dit/vocos）→ 文件。
         * [fileMode] = 文件变声用（阶段 B5）：关内存池与内存规划（[micmask.core.FileVcOrt]），中间内存每次 run 完就还；实时不用。
         */
        fun load(file: (String) -> File?, threads: Int, steps: Int = 3, fileMode: Boolean = false): MeanVc2Stream {
            val env = OrtEnvironment.getEnvironment()
            val t0 = System.nanoTime()
            val out = LinkedHashMap<String, OrtSession>()
            try {
                for (g in FILES.keys) out[g] = OrtLoad.create(env, file(g)?.takeIf { it.isFile } ?: throw IllegalStateException("缺 MeanVC2 模型 ${FILES[g]}")) {
                    OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(threads); setInterOpNumThreads(1)
                        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        if (fileMode) micmask.core.FileVcOrt.applyFileMode(this)
                    }
                }
            } catch (t: Throwable) { out.values.forEach { runCatching { it.closeOwned() } }; throw t }
            return MeanVc2Stream(env, out, steps, (System.nanoTime() - t0) / 1_000_000, threads)
        }
    }

    /**
     * 文件变声几段并发用（阶段 B5）：共用同一组会话（ORT 会话可多线程同时 run），流式状态各自一份；目标声纹照抄，不再跑 gtm。
     * 副本 close() 不关会话，原件关了副本就不能再用。
     */
    fun fork(): MeanVc2Stream = MeanVc2Stream(env, s, steps, 0, threads, owner = false).also { c ->
        c.spk = spk?.copyOf(); c.kMem = kMem?.copyOf(); c.vMem = vMem?.copyOf()
    }

    /** 各图累计耗时（ms）：fbank、asr、dit、vocos */
    val timing = DoubleArray(4)
    private val rng = java.util.Random(0)

    private var spk: FloatArray? = null
    private var kMem: FloatArray? = null
    private var vMem: FloatArray? = null

    // 流式状态
    private var samplesCache = FloatArray(0)
    private var frameCache: FloatArray? = null      // 行 × 80
    private var encoderOutputCache: FloatArray? = null  // 1 行 × 256
    private var asrOffset = ASR_OFFSET_INIT
    private var att = FloatArray(6 * 4 * REQUIRED_CACHE * 128); private var attShape = longArrayOf(6, 4, REQUIRED_CACHE.toLong(), 128)
    private var cnn = FloatArray(6 * 256 * 8); private var cnnShape = longArrayOf(6, 1, 256, 8)
    private var kv = Array(2 * LAYERS) { FloatArray(0) }
    private var vcOffset = 0
    private var noiseCache: FloatArray? = null   // 4 × 80
    private var vocoderCache: FloatArray? = null // 80 × 2（[c][t]）
    private var lastWav: FloatArray? = null
    private var bnBuffer: FloatArray? = null     // 行 × 256

    private fun ft(a: FloatArray, vararg shape: Long) = OnnxTensor.createTensor(env, FloatBuffer.wrap(a), shape)
    private fun lt(v: Long) = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(v)), LongArray(0))
    private fun OrtSession.Result.f(name: String): FloatArray {
        val t = get(name).get() as OnnxTensor
        val b = t.floatBuffer; return FloatArray(b.remaining()).also { b.get(it) }
    }
    private fun OrtSession.Result.shape(name: String): LongArray = (get(name).get() as OnnxTensor).info.shape

    private inline fun <T> run(g: String, idx: Int, inputs: Map<String, OnnxTensor>, read: (OrtSession.Result) -> T): T {
        val t0 = System.nanoTime()
        try { return s.getValue(g).run(inputs).use(read) }
        finally { inputs.values.forEach { it.close() }; if (idx >= 0) timing[idx] += (System.nanoTime() - t0) / 1e6 }
    }

    /** 设目标音色（256 维声纹，[SpeakerEmbedding] 由编码器离线生成）并清空流式状态 */
    fun setTarget(emb: FloatArray) {
        require(emb.size == 256) { "声纹应为 256 维，实际 ${emb.size}" }
        spk = emb.copyOf()
        run("gtm", -1, mapOf("spks" to ft(emb, 1, 256))) { r -> kMem = r.f("k_mem"); vMem = r.f("v_mem") }
        reset()
    }

    /** 清空流式状态（目标音色保留）。两段不该接起来的话之间调用 */
    fun reset() {
        samplesCache = FloatArray(0); frameCache = null; encoderOutputCache = null
        asrOffset = ASR_OFFSET_INIT
        att = FloatArray(6 * 4 * REQUIRED_CACHE * 128); attShape = longArrayOf(6, 4, REQUIRED_CACHE.toLong(), 128)
        cnn = FloatArray(6 * 256 * 8); cnnShape = longArrayOf(6, 1, 256, 8)
        kv = Array(2 * LAYERS) { FloatArray(0) }
        vcOffset = 0; noiseCache = null; vocoderCache = null; lastWav = null; bnBuffer = null
        timing.fill(0.0)
    }

    private fun cat(a: FloatArray?, b: FloatArray): FloatArray = if (a == null || a.isEmpty()) b else a + b

    // ---------------------------------------------------------------- ASR
    private fun encodeChunk(samples: FloatArray): FloatArray? {
        val padded = cat(samplesCache, samples)
        if (padded.size < 400) { samplesCache = padded; return null }
        val n = 1 + (padded.size - 400) / 160
        val frames = FloatArray(n * 400)
        for (f in 0 until n) for (i in 0 until 400) frames[f * 400 + i] = padded[f * 160 + i] * 32768f
        var fb = run("fbank", 0, mapOf("frames" to ft(frames, n.toLong(), 400))) { it.f("fbank") }
        samplesCache = padded.copyOfRange(160 * n, padded.size)
        fb = cat(frameCache, fb)
        val rows = fb.size / 80
        if (asrOffset >= 4000) asrOffset = maxOf(REQUIRED_CACHE, asrOffset - 4000)
        val bns = ArrayList<FloatArray>()
        var i = 0
        while (i + BN_WINDOW <= rows) {
            val xs = fb.copyOfRange(i * 80, (i + BN_WINDOW) * 80)
            run("asr", 1, mapOf("xs" to ft(xs, 1, BN_WINDOW.toLong(), 80), "offset" to lt(asrOffset.toLong()),
                "required_cache_size" to lt(REQUIRED_CACHE.toLong()), "att_cache" to ft(att, *attShape), "cnn_cache" to ft(cnn, *cnnShape))) { r ->
                bns += r.f("bn")
                att = r.f("new_att_cache"); attShape = r.shape("new_att_cache")
                cnn = r.f("new_cnn_cache"); cnnShape = r.shape("new_cnn_cache")
            }
            asrOffset += ASR_OFFSET_STEP
            i += BN_STRIDE
        }
        frameCache = fb.copyOfRange(i * 80, fb.size)
        if (bns.isEmpty()) return null
        var bn = bns.reduce { a, b -> a + b }
        bn = cat(encoderOutputCache, bn)
        val nb = bn.size / 256
        encoderOutputCache = bn.copyOfRange((nb - 1) * 256, nb * 256)
        if (nb < 2) return null
        return interp(bn, nb, 17, 256, dropFirst = true)
    }

    /** F.interpolate(mode='linear', align_corners=True)，按行；dropFirst 去掉第一行（与上游一致） */
    private fun interp(x: FloatArray, n: Int, size: Int, c: Int, dropFirst: Boolean): FloatArray {
        val start = if (dropFirst) 1 else 0
        val out = FloatArray((size - start) * c)
        if (n == 1) { for (j in 0 until size - start) System.arraycopy(x, 0, out, j * c, c); return out }
        val scale = (n - 1).toDouble() / (size - 1)
        for (j in start until size) {
            val pos = j * scale
            val lo = minOf(kotlin.math.floor(pos).toInt(), n - 2)
            val w = (pos - lo).toFloat()
            val o = (j - start) * c
            for (k in 0 until c) out[o + k] = x[lo * c + k] * (1 - w) + x[(lo + 1) * c + k] * w
        }
        return out
    }

    // ---------------------------------------------------------------- DiT
    private fun vcStep(cond: FloatArray, frames: Int): FloatArray {
        val n = steps
        val dt = 1f / n
        var x = FloatArray(frames * 80) { rng.nextGaussian().toFloat() }
        noiseCache?.let { System.arraycopy(it, 0, x, 0, it.size) }
        noiseCache = x.copyOfRange((frames - BLOCK_SIZE) * 80, frames * 80)
        if (vcOffset >= 4000) { vcOffset = 0; kv = Array(2 * LAYERS) { FloatArray(0) } }
        val e = spk!!; val km = kMem!!; val vm = vMem!!
        var newKv: Array<FloatArray>? = null
        for (i in 0 until n) {
            val tVal = 1f - i * dt
            val rVal = maxOf(0f, tVal - dt)
            val feed = linkedMapOf("cond" to ft(cond, 1, frames.toLong(), 256), "spks" to ft(e, 1, 256),
                "k_mem" to ft(km, 1, 32, 256), "v_mem" to ft(vm, 1, 32, 256), "offset" to lt(vcOffset.toLong()),
                "x" to ft(x, 1, frames.toLong(), 80), "t" to ft(floatArrayOf(tVal), 1), "r" to ft(floatArrayOf(rVal), 1))
            for (j in 0 until LAYERS) {
                // 各层 / k、v 的缓存长度可以不同（12-13 SM8650 实测：一层 36 帧、另一层 24 帧），按各自大小算形状
                feed["k_cache$j"] = ft(kv[2 * j], 1, 2, (kv[2 * j].size / 128).toLong(), 64)
                feed["v_cache$j"] = ft(kv[2 * j + 1], 1, 2, (kv[2 * j + 1].size / 128).toLong(), 64)
            }
            val last = i == n - 1
            val u = run("dit", 2, feed) { r ->
                if (last) {
                    newKv = Array(2 * LAYERS) { k ->
                        val name = if (k % 2 == 0) "new_k_cache${k / 2}" else "new_v_cache${k / 2}"
                        val sh = r.shape(name)
                        check(sh.size == 4 && sh[0] == 1L && sh[1] == 2L && sh[3] == 64L) { "$name 形状 ${sh.contentToString()} 不是 [1,2,T,64]" }
                        r.f(name)
                    }
                }
                r.f("u")
            }
            val nx = FloatArray(x.size)
            for (k in x.indices) nx[k] = x[k] - dt * u[k]
            x = nx
        }
        kv = newKv!!
        vcOffset += CHUNK_SIZE
        // mel [1, 80, 12]：mel[c][t] = x[t][c]
        val mel = FloatArray(80 * CHUNK_SIZE)
        for (t in 0 until CHUNK_SIZE) for (c in 0 until 80) mel[c * CHUNK_SIZE + t] = x[t * 80 + c]
        return mel
    }

    // ---------------------------------------------------------------- 声码器
    private fun decodeMel(mel: FloatArray, frames: Int): FloatArray {
        var t = frames
        var m = mel
        vocoderCache?.let { vc ->
            val ct = VOCODER_OVERLAP
            val joined = FloatArray(80 * (ct + t))
            for (c in 0 until 80) {
                for (k in 0 until ct) joined[c * (ct + t) + k] = vc[c * ct + k]
                for (k in 0 until t) joined[c * (ct + t) + ct + k] = m[c * t + k]
            }
            m = joined; t += ct
        }
        val cache = FloatArray(80 * VOCODER_OVERLAP)
        for (c in 0 until 80) for (k in 0 until VOCODER_OVERLAP) cache[c * VOCODER_OVERLAP + k] = m[c * t + t - VOCODER_OVERLAP + k]
        vocoderCache = cache
        val scaled = FloatArray(m.size) { (m[it] + 1) / 2 }
        var wav = run("vocos", 3, mapOf("mel" to ft(scaled, 1, 80, t.toLong()))) { it.f("wav") }
        if (lastWav != null && WAV_PAD > 0) wav = wav.copyOfRange(WAV_PAD, wav.size)
        val lw = lastWav
        val result: FloatArray
        if (lw == null) result = wav.copyOfRange(0, wav.size - WAV_OVERLAP)
        else {
            result = FloatArray(wav.size - WAV_OVERLAP)
            for (k in 0 until WAV_OVERLAP) { val up = k.toFloat() / (WAV_OVERLAP - 1); result[k] = lw[k] * (1 - up) + wav[k] * up }
            System.arraycopy(wav, WAV_OVERLAP, result, WAV_OVERLAP, wav.size - 2 * WAV_OVERLAP)
        }
        lastWav = wav.copyOfRange(wav.size - WAV_OVERLAP, wav.size)
        return result
    }

    /** 喂 16 kHz 样本，返回这次产出的转换后样本（可能为空） */
    fun process(samples: FloatArray): FloatArray {
        check(spk != null) { "先 setTarget" }
        val bnNew = encodeChunk(samples) ?: return FloatArray(0)
        bnBuffer = cat(bnBuffer, bnNew)
        val need = CHUNK_SIZE + BLOCK_SIZE
        var out = FloatArray(0)
        repeat(4) {
            val buf = bnBuffer!!
            if (buf.size / 256 < need) return out
            val cond = buf.copyOfRange(0, need * 256)
            bnBuffer = buf.copyOfRange(CHUNK_SIZE * 256, buf.size)
            out += decodeMel(vcStep(cond, need), CHUNK_SIZE)
        }
        return out
    }

    override fun close() { if (owner) s.values.forEach { runCatching { it.closeOwned() } } }
}
