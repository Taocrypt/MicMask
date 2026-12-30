package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import micmask.core.Resampler
import micmask.core.Wav
import org.json.JSONObject
import java.io.File
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import micmask.core.EnglishG2p
import micmask.core.LangSplit
import micmask.core.TextFrontend

/**
 * GPT-SoVITS 自定义音色（路线第 11 / 24 步）：3–10 秒参考音频 + 它的原话 → refbin（与内置语气同格式），合成时当参考。
 *
 * 端侧流程与上游 `inference_webui.get_tts_wav` 的参考部分逐项对应：
 *  - 32 kHz 幅度谱（[GsvRefDsp.spectrogram]）→ vits 的 `refer`；
 *  - 16 kHz kaldi fbank（不减均值）→ `gsv_sv.onnx`（ERes2NetV2 forward3）→ `sv_emb` 20480 维；
 *  - 16 kHz 末尾补 0.3 s 静音 → `gsv_ssl_codes.onnx`（chinese-hubert-base → ssl_proj → RVQ 码本）→ `prompt`；
 *  - 原话（中文）→ 端侧 G2P 得参考 phone；合成时引擎按原话现算参考 BERT（[TtsEngine.RefFeatures.refTextZh]）。
 * 两个模型由 tools/gsv_export_refmodels.py 导出（权重以 fp16 存、加载时转 fp32，与 PyTorch 逐码一致），
 * 放在 TTS 目录（与合成模型同处，「导入模型」或仓库下载都行）。
 *
 * 存放：<tts>/voices/<id>.refbin + <id>.json（名称、原话、时长）+ <id>.wav（处理后的 32 kHz 参考，留着试听 / 以后重算）。
 * 合成选项里的音色 key：内置 = ""（按语气取 ref_<语气>.refbin），自定义 = "u:<id>"。
 */
object GsvVoices {
    const val MIN_SEC = 3.0f
    const val MAX_SEC = 10.0f
    const val PREFIX = "u:"
    const val SSL_MODEL = "gsv_ssl_codes.onnx"
    const val SV_MODEL = "gsv_sv.onnx"
    val MODELS = listOf(SSL_MODEL, SV_MODEL)
    /** 两个建音色模型合计（fp16 权重），界面提示用 */
    const val MODELS_MB = 271

    class Entry(val id: String, val name: String, val text: String, val seconds: Float, val time: Long) {
        val key: String get() = PREFIX + id
    }

    fun dir(ctx: Context) = File(TtsAssetStore.dir(ctx), "voices").apply { mkdirs() }

    fun modelsReady(ctx: Context) = MODELS.all { TtsAssetStore.locate(ctx, it) != null }

    fun list(ctx: Context): List<Entry> =
        dir(ctx).listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            val id = f.name.removeSuffix(".json")
            if (!File(f.parentFile, "$id.refbin").isFile) return@mapNotNull null
            runCatching {
                val j = JSONObject(f.readText())
                Entry(id, j.optString("name", id), j.optString("text"), j.optDouble("sec", 0.0).toFloat(), j.optLong("time", f.lastModified()))
            }.getOrNull()
        }.sortedBy { it.time }

    /** 按 id 直接读（也认本机接口的临时音色 tmp/<hash>，它们不在 [list] 里） */
    fun get(ctx: Context, id: String): Entry? {
        if (id.isEmpty() || id.contains("..")) return null
        val f = File(dir(ctx), "$id.json")
        if (!f.isFile || !File(dir(ctx), "$id.refbin").isFile) return null
        return runCatching {
            val j = JSONObject(f.readText())
            Entry(id, j.optString("name", id), j.optString("text"), j.optDouble("sec", 0.0).toFloat(), j.optLong("time", f.lastModified()))
        }.getOrNull()
    }

    // ------------------------------------------------------------ 本机接口的请求级临时音色

    const val TEMP_DIR = "tmp"
    private const val TEMP_KEEP = 8

    /**
     * 请求里带参考音频（思路同 tuxKOH/GPT-SoViTs-android 的请求级临时参考，代码自写）：按「音频字节 + 原话」的 sha256 缓存成
     * voices/tmp/<hash>，同一段参考第二次请求直接复用；只留最近 [TEMP_KEEP] 个，不出现在音色列表里。
     * 调用方须在 [TtsHub.exclusive] 里调用（建音色要先放掉合成引擎腾内存）。
     */
    fun temp(ctx: Context, wav: ByteArray, text: String): Entry {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(wav); md.update(0); md.update(text.trim().toByteArray(Charsets.UTF_8))
        val id = TEMP_DIR + "/" + micmask.core.PackCheck.hex(md.digest()).take(16)
        get(ctx, id)?.let { File(dir(ctx), "$id.json").setLastModified(System.currentTimeMillis()); return it }
        val td = File(dir(ctx), TEMP_DIR).apply { mkdirs() }
        val clip = File(td, "in_" + System.nanoTime() + ".wav")
        try {
            clip.writeBytes(wav)
            TtsHub.release()
            val e = create(ctx, clip, "tmp", text, fixedId = id) { }
            // 清理旧的临时音色
            td.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedByDescending { it.lastModified() }.drop(TEMP_KEEP).forEach { f ->
                val base = f.name.removeSuffix(".json")
                for (ext in listOf("refbin", "json", "wav")) File(td, "$base.$ext").delete()
            }
            return e
        } finally { clip.delete() }
    }

    fun isKey(key: String) = key.startsWith(PREFIX)
    fun idOf(key: String) = key.removePrefix(PREFIX)

    /** 读自定义音色的参考特征（带原话，引擎据此现算参考 phone / BERT）；不在返回 null */
    fun load(ctx: Context, id: String): Pair<TtsEngine.RefFeatures, String>? {
        val e = get(ctx, id) ?: return null
        val r = RefFeatureStore.loadFile(File(dir(ctx), "$id.refbin"), "voice:$id") ?: return null
        return TtsEngine.RefFeatures(r.ssl, r.sv, r.prompt, r.refer, r.sslLen, r.phones, refTextZh = e.text) to e.text
    }

    fun clipFile(ctx: Context, id: String) = File(dir(ctx), "$id.wav")

    fun rename(ctx: Context, id: String, name: String) {
        val f = File(dir(ctx), "$id.json")
        val j = JSONObject(f.readText())
        j.put("name", cleanName(name).ifEmpty { j.optString("name", id) })
        f.writeText(j.toString())
    }

    fun delete(ctx: Context, id: String) {
        for (ext in listOf("refbin", "json", "wav")) File(dir(ctx), "$id.$ext").delete()
    }

    fun cleanName(s: String) = s.replace('\n', ' ').trim().take(24)

    /** 默认名：我的音色 N（N 取未用过的最小值） */
    fun defaultName(ctx: Context): String {
        val used = list(ctx).map { it.name }.toSet()
        var n = 1
        while (tr("我的音色 {0}", n) in used) n++
        return tr("我的音色 {0}", n)
    }

    // ------------------------------------------------------------ 参考片段（建音色前的试听 / 时长检查）

    /** 建音色前的参考片段：单声道 wav（原采样率），[seconds] 是裁掉首尾静音后的有效时长 */
    class Clip(val file: File, val seconds: Float, val rawSeconds: Float, val peakDb: Float, val recorded: Boolean)

    fun clipDir(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tts_ref").apply { mkdirs() }

    /** 读一个片段，算有效时长（裁首尾静音后） */
    fun inspect(f: File, recorded: Boolean): Clip {
        val d = Wav.read(f)
        val t = GsvRefDsp.trim(d.samples, d.sampleRate)
        return Clip(f, t.size.toFloat() / d.sampleRate, d.samples.size.toFloat() / d.sampleRate, GsvRefDsp.peakDb(d.samples), recorded)
    }

    /** 选的文件 → 单声道 wav（原采样率，最多 30 秒）放进 tts_ref，供试听和建音色（GSV / Ming 共用） */
    fun importClip(ctx: Context, uri: Uri): Clip {
        val tmp = File(ctx.cacheDir, "refclip_${System.currentTimeMillis()}.f32")
        try {
            val (_, raw) = AudioIo.decodeKeep(ctx, uri, tmp)
            val n = minOf(raw.frames, raw.rate.toLong() * 30).toInt()
            val mono = FloatArray(n)
            java.io.RandomAccessFile(tmp, "r").use { raf ->
                val fb = raf.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, n * 8L).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                for (i in 0 until n) mono[i] = (fb.get(2 * i) + fb.get(2 * i + 1)) * 0.5f
            }
            val name = "pick_" + java.text.SimpleDateFormat("MMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val f = AudioIo.saveLocalWav(ctx, mono, raw.rate, "tts_ref", name, normalize = false)
            return inspect(f, recorded = false)
        } finally { tmp.delete() }
    }

    /** 清掉 tts_ref 里留下的临时片段（建好音色或关掉对话框后） */
    fun dropClip(f: File?) { if (f != null && f.parentFile?.name == "tts_ref") f.delete() }

    // ------------------------------------------------------------ 建音色

    /**
     * 建音色，返回新音色。阻塞，约几秒到十几秒（hubert 约 370 MB 要临时加载）；调用方先 [TtsHub.release] 腾内存。
     * 片段裁首尾静音后须 ≥ [MIN_SEC] 秒，超过 [MAX_SEC] 秒只用前 [MAX_SEC] 秒（上游拒收 3–10 秒以外的参考）。
     */
    fun create(ctx: Context, clip: File, nameIn: String, text: String, fixedId: String? = null, progress: (String) -> Unit): Entry {
        val refText = text.replace('\n', ' ').trim()
        val enOk = EnglishG2p.present(TtsAssetStore.dir(ctx))
        require(refText.any { it in '\u4e00'..'\u9fff' } || (enOk && LangSplit.hasLatin(refText))) {
            if (enOk) tr("请填写参考音频里说的原话（中文、英文或中英混合）") else tr("请填写参考音频里说的中文原话（没装英文前端包时只支持中文）")
        }
        require(modelsReady(ctx)) { tr("建音色还缺模型：{0}", MODELS.filter { TtsAssetStore.locate(ctx, it) == null }.joinToString("、")) }
        val tdir = TtsAssetStore.dir(ctx)
        // 1. 读片段：裁静音、检查时长、响度归一
        progress(tr("处理参考音频…"))
        val d = Wav.read(clip)
        var x = GsvRefDsp.trim(d.samples, d.sampleRate)
        val sec = x.size.toFloat() / d.sampleRate
        require(sec >= MIN_SEC) { tr("参考音频有效时长只有 {0} 秒，至少要 {1} 秒", "%.1f".format(sec), MIN_SEC.toInt()) }
        if (sec > MAX_SEC) x = x.copyOf((d.sampleRate * MAX_SEC).toInt())
        x = GsvRefDsp.normalize(x, d.sampleRate)
        val a32 = if (d.sampleRate == GsvRefDsp.SR) x else Resampler.convert(x, d.sampleRate, GsvRefDsp.SR)
        val a16 = Resampler.convert(a32, GsvRefDsp.SR, 16000)
        // 2. 参考文本 phone（端侧 G2P，中英混合；只存来做长度校验，合成时引擎按原话现算）
        progress(tr("分析参考文本…"))
        val en = if (enOk) runCatching { EnglishG2p(tdir) }.getOrNull() else null
        val phones = TextFrontend(tdir).g2pMixed(TtsEngine.ensureEndPunct(refText), en) { TtsText.normalize(it) }
            .flatMap { it.phones.toList() }.toIntArray()
        require(phones.isNotEmpty()) { tr("参考文本没有可读的汉字或英文") }
        // 3. 幅度谱
        val refer = GsvRefDsp.spectrogram(a32)
        val env = OrtEnvironment.getEnvironment()
        // 4. 声纹 sv_emb
        progress(tr("提取声纹…"))
        val fb = SpeakerFbank.compute(a16, cmn = false)
        val tFb = fb.size / SpeakerFbank.MELS
        require(tFb > 0) { tr("参考音频太短") }
        val sv = withSession(env, TtsAssetStore.locate(ctx, SV_MODEL)!!, 2) { s ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(fb), longArrayOf(1, tFb.toLong(), SpeakerFbank.MELS.toLong())).use { t ->
                s.run(mapOf("fbank" to t)).use { r -> floats(r.get(0) as OnnxTensor) }
            }
        }
        require(sv.size == 20480) { "gsv_sv 输出 ${sv.size}，应为 20480" }
        // 5. 语义 prompt：16 kHz + 0.3 s 静音（上游 zero_wav = sampling_rate(32000) * 0.3 个点）
        progress(tr("提取语义特征…"))
        val w = FloatArray(a16.size + 9600).also { System.arraycopy(a16, 0, it, 0, a16.size) }
        val prompt = withSession(env, TtsAssetStore.locate(ctx, SSL_MODEL)!!, 4) { s ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(w), longArrayOf(1, w.size.toLong())).use { t ->
                s.run(mapOf("wav16k" to t)).use { r ->
                    val lb: LongBuffer = (r.get(0) as OnnxTensor).longBuffer
                    IntArray(lb.remaining()) { lb.get().toInt() }
                }
            }
        }
        require(prompt.isNotEmpty() && prompt.all { it in 0 until 1024 }) { "gsv_ssl_codes 输出不合法（${prompt.size} 个）" }
        // 6. 落盘
        progress(tr("保存音色…"))
        val id = fixedId ?: ("v" + System.currentTimeMillis())
        val vd = dir(ctx).also { File(it, "$id.json").parentFile?.mkdirs() }
        RefFeatureStore.write(File(vd, "$id.refbin"), sv, prompt, refer, phones)
        Wav.write(File(vd, "$id.wav"), a32, GsvRefDsp.SR, peak = minOf(0.95f, a32.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-6f)))
        val name = cleanName(nameIn).ifEmpty { defaultName(ctx) }
        val usedSec = minOf(sec, MAX_SEC)
        File(vd, "$id.json").writeText(JSONObject().put("name", name).put("text", refText).put("sec", usedSec.toDouble())
            .put("time", System.currentTimeMillis()).put("prompt", prompt.size).put("phones", phones.size).toString())
        L.i("GSV 音色 $id「$name」：参考 ${"%.1f".format(usedSec)} s，prompt ${prompt.size}，refer ${refer.size / 1025} 帧，phone ${phones.size}")
        return Entry(id, name, refText, usedSec, System.currentTimeMillis())
    }

    private inline fun <R> withSession(env: OrtEnvironment, f: File, threads: Int, block: (OrtSession) -> R): R =
        OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(threads)
            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            env.createSession(f.absolutePath, o).use(block)
        }

    private fun floats(t: OnnxTensor): FloatArray { val b = t.floatBuffer; return FloatArray(b.remaining()).also { b.get(it) } }
}
