package com.taocrypt.micmask

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService

/**
 * 系统 TTS 引擎：在「设置 → 无障碍 / 语言 → 文字转语音输出」里选 MicMask 后，任何 App（读屏、阅读器）调系统 TTS 都走这里。
 * 后端与参数用 TTS 页的当前设置（[TtsHub.Opts.fromPrefs]）。端侧模型首次加载要几秒。
 * 正常语速时流式交给系统（[TtsHub.AudioSink]，M5 段内每 4 帧出一块；GSV/远程按段出）；改语速时整段合成后重采样再交。
 * 语言：GSV 只读中文（装了英文前端包也报中文）；M5 / 远程中英文都报支持。
 */
class MicMaskTtsService : TextToSpeechService() {
    @Volatile private var stopped = false

    override fun onCreate() { super.onCreate(); I18n.init(applicationContext) }

    private fun latinOk() = TtsHub.Opts.fromPrefs(this).backend != TtsHub.GSV

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val l = lang?.lowercase() ?: return TextToSpeech.LANG_NOT_SUPPORTED
        return when {
            l.startsWith("zh") || l == "zho" || l == "chi" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            (l.startsWith("en") || l == "eng") && latinOk() -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            else -> TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onGetLanguage(): Array<String> = arrayOf("zho", "CHN", "")
    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int = onIsLanguageAvailable(lang, country, variant)
    override fun onStop() { stopped = true }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopped = false
        val text = request.charSequenceText?.toString() ?: request.text ?: ""
        val opts = TtsHub.Opts.fromPrefs(this)
        TtsHub.unavailable(this, opts)?.let { L.w("系统 TTS：$it"); callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET); return }
        if (text.isBlank()) { callback.done(); return }
        val rate = (request.speechRate.coerceIn(50, 200)) / 100f
        // 正常语速时流式：后端出一块就交给系统（M5 首块约 0.2 s 音频，不必等整句）；改语速要整段重采样，仍整段出
        if (kotlin.math.abs(rate - 1f) <= 0.05f) { streamed(text, opts, callback); return }
        val r = runCatching { TtsHub.synthesize(this, text, opts) }.getOrElse {
            L.w("系统 TTS 合成失败：${it.message}"); callback.error(TextToSpeech.ERROR_SYNTHESIS); return
        }
        if (stopped) { callback.done(); return }
        // 语速：系统 100 = 正常；只在 0.5–2 倍之间用简单重采样改变（会连带音高，够用）
        var pcm = peakNorm(r.audio)
        if (kotlin.math.abs(rate - 1f) > 0.05f) {
            val n = (pcm.size / rate).toInt(); val src = pcm
            pcm = FloatArray(n) { i -> val x = i * rate; val k = x.toInt().coerceAtMost(src.size - 2); val f = x - k; src[k] * (1 - f) + src[k + 1] * f }
        }
        if (callback.start(r.sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) return
        val bytes = WavBytes.encode16(pcm, r.sampleRate)
        val max = callback.maxBufferSize
        var off = 44
        while (off < bytes.size && !stopped) {
            val n = minOf(max, bytes.size - off)
            if (callback.audioAvailable(bytes, off, n) != TextToSpeech.SUCCESS) break
            off += n
        }
        callback.done()
        L.i("系统 TTS：${r.backend} ${text.length} 字，${r.synthMs} ms")
    }

    /** 流式：每块削顶后转 16 位交给系统（整段 peakNorm 做不了；M5 / GSV 输出一般不满幅，削顶基本不触发） */
    private fun streamed(text: String, opts: TtsHub.Opts, callback: SynthesisCallback) {
        var started = false; var failed = false
        val max = callback.maxBufferSize
        val r = runCatching {
            TtsHub.synthesize(this, text, opts, onAudio = { pcm, sr ->
                if (stopped || failed) return@synthesize
                if (!started) {
                    if (callback.start(sr, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) { failed = true; return@synthesize }
                    started = true
                }
                val bytes = ByteArray(pcm.size * 2)
                for (i in pcm.indices) {
                    val v = (pcm[i].coerceIn(-1f, 1f) * 32767f).toInt()
                    bytes[2 * i] = v.toByte(); bytes[2 * i + 1] = (v shr 8).toByte()
                }
                var off = 0
                while (off < bytes.size && !stopped) {
                    val n = minOf(max, bytes.size - off)
                    if (callback.audioAvailable(bytes, off, n) != TextToSpeech.SUCCESS) { failed = true; break }
                    off += n
                }
            })
        }.getOrElse {
            L.w("系统 TTS 合成失败：${it.message}")
            callback.error(TextToSpeech.ERROR_SYNTHESIS); return
        }
        callback.done()
        L.i("系统 TTS（流式）：${r.backend} ${text.length} 字，首块 ${r.firstAudioMs} ms，共 ${r.synthMs} ms")
    }
}
