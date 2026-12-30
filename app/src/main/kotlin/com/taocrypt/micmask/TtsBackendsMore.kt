package com.taocrypt.micmask

import micmask.core.Resampler
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 远程合成服务的配置（存主配置，App 私有）。 */
data class TtsRemoteConfig(
    /** "gsv"：GPT-SoVITS api_v2（GET /tts）；"openai"：OpenAI 兼容 POST /v1/audio/speech */
    val kind: String = "gsv",
    val baseUrl: String = "",
    val apiKey: String = "",
    /** gsv：服务端上的参考音频路径与其文本、语言 */
    val refAudioPath: String = "",
    val promptText: String = "",
    val promptLang: String = "zh",
    val textLang: String = "zh",
    /** openai：模型与音色 */
    val model: String = "tts-1",
    val voice: String = "alloy",
) {
    val usable get() = baseUrl.startsWith("http://") || baseUrl.startsWith("https://")

    fun toJson(): String = JSONObject().apply {
        put("kind", kind); put("baseUrl", baseUrl); put("apiKey", apiKey); put("refAudioPath", refAudioPath)
        put("promptText", promptText); put("promptLang", promptLang); put("textLang", textLang); put("model", model); put("voice", voice)
    }.toString()

    companion object {
        fun fromJson(s: String?): TtsRemoteConfig = runCatching {
            val o = JSONObject(s ?: return TtsRemoteConfig())
            TtsRemoteConfig(o.optString("kind", "gsv"), o.optString("baseUrl"), o.optString("apiKey"), o.optString("refAudioPath"),
                o.optString("promptText"), o.optString("promptLang", "zh"), o.optString("textLang", "zh"),
                o.optString("model", "tts-1"), o.optString("voice", "alloy"))
        }.getOrDefault(TtsRemoteConfig())
    }
}

/**
 * 远程后端：调用户自己的合成服务，返回的 WAV 统一重采样到 [sampleRate]（32 kHz，与 GSV 端侧一致）。
 * 种子：gsv 传 seed（api_v2 支持），openai 无此参数。
 */
class RemoteBackend(private val cfg: TtsRemoteConfig) : TtsBackend {
    /** 配置变了缓存 key 就变 */
    override val id = "remote:" + cfg.kind + ":" + Integer.toHexString(cfg.toJson().hashCode())
    override val sampleRate = 32000
    override val maxSegmentUnits = 120
    override val latinOk = true
    private var ok = false
    override val loaded get() = ok

    override fun load(threads: Int): String {
        ok = cfg.usable
        return if (ok) "remote ${cfg.kind} ${cfg.baseUrl.trimEnd('/')}" else tr("远程合成地址无效：{0}", cfg.baseUrl)
    }

    override fun synthesize(req: TtsRequest, onStep: ((Int) -> Unit)?): TtsSegmentResult {
        val t0 = System.currentTimeMillis()
        val base = cfg.baseUrl.trimEnd('/')
        val bytes = when (cfg.kind) {
            "openai" -> http("$base/v1/audio/speech", JSONObject().apply {
                put("model", cfg.model); put("input", req.text); put("voice", cfg.voice); put("response_format", "wav")
            }.toString())
            else -> {
                fun q(s: String) = URLEncoder.encode(s, "UTF-8")
                http("$base/tts?text=${q(req.text)}&text_lang=${q(cfg.textLang)}&ref_audio_path=${q(cfg.refAudioPath)}" +
                    "&prompt_lang=${q(cfg.promptLang)}&prompt_text=${q(cfg.promptText)}&media_type=wav&streaming_mode=false" +
                    "&seed=${req.seed}&top_k=${req.topK}&top_p=${req.topP}&temperature=${req.temperature}&repetition_penalty=${req.repetition}", null)
            }
        }
        val netMs = System.currentTimeMillis() - t0
        val (pcm, sr) = WavBytes.decode(bytes)
        val out = if (sr == sampleRate) pcm else Resampler(sr, sampleRate).resample(pcm)
        return TtsSegmentResult(out, 0, linkedMapOf("network" to netMs, "decode" to System.currentTimeMillis() - t0 - netMs),
            System.currentTimeMillis() - t0)
    }

    private fun http(url: String, jsonBody: String?): ByteArray {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 180_000
            setRequestProperty("User-Agent", "MicMask")
            if (cfg.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer " + cfg.apiKey)
            if (jsonBody != null) {
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(jsonBody.toByteArray()) }
            }
        }
        try {
            val code = c.responseCode
            if (code != 200) {
                val msg = runCatching { c.errorStream?.use { it.readBytes().decodeToString().take(300) } }.getOrNull()
                throw java.io.IOException("HTTP $code ${msg ?: ""}".trim())
            }
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    override fun close() { ok = false }
}

/** 最小 WAV 解析：PCM 16/24/32 位或 32 位浮点，多声道取均值。 */
object WavBytes {
    fun decode(b: ByteArray): Pair<FloatArray, Int> {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        require(b.size >= 12 && String(b, 0, 4) == "RIFF" && String(b, 8, 4) == "WAVE") { tr("返回的不是 WAV（{0} 字节）", b.size) }
        var pos = 12; var fmt = 0; var ch = 1; var sr = 0; var bits = 16; var dataOff = -1; var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4); val len = bb.getInt(pos + 4)
            if (id == "fmt ") { fmt = bb.getShort(pos + 8).toInt() and 0xFFFF; ch = bb.getShort(pos + 10).toInt(); sr = bb.getInt(pos + 12); bits = bb.getShort(pos + 22).toInt() }
            if (id == "data") { dataOff = pos + 8; dataLen = if (len <= 0 || dataOff + len > b.size) b.size - dataOff else len; break }
            pos += 8 + len + (len and 1)
        }
        require(dataOff > 0 && sr > 0 && ch > 0) { tr("WAV 头不完整") }
        val isFloat = fmt == 3
        val bps = bits / 8; val frames = dataLen / (bps * ch)
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            var acc = 0f
            for (c in 0 until ch) {
                val o = dataOff + (i * ch + c) * bps
                acc += when {
                    isFloat && bits == 32 -> bb.getFloat(o)
                    bits == 16 -> bb.getShort(o) / 32768f
                    bits == 24 -> (((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o + 2].toInt() shl 16)) / 8388608f)
                    bits == 32 -> bb.getInt(o) / 2147483648f
                    else -> error(tr("不支持 {0} 位 WAV", bits))
                }
            }
            out[i] = acc / ch
        }
        return out to sr
    }

    /** 16 位 PCM 单声道 WAV（本机接口与系统 TTS 用） */
    fun encode16(pcm: FloatArray, sr: Int): ByteArray {
        val o = ByteArrayOutputStream(44 + pcm.size * 2)
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(sr).putInt(sr * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(pcm.size * 2)
        o.write(h.array())
        val d = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in pcm) d.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        o.write(d.array())
        return o.toByteArray()
    }
}
