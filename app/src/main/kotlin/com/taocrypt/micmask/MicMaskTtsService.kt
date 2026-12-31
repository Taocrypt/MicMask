package com.taocrypt.micmask

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import java.util.Locale

/**
 * 系统 TTS 引擎：在「设置 → 无障碍 / 语言 → 文字转语音输出」里选 MicMask 后，任何 App（读屏、阅读器）调系统 TTS 都走这里。
 * 后端与参数用 TTS 页的当前设置（[TtsHub.Opts.fromPrefs]）。端侧模型首次加载要几秒。
 * 一律流式交给系统（[TtsHub.AudioSink]，M5 段内每 4 帧出一块；GSV/远程按段出）；系统语速经 [TtsHub.Opts.speed] 在合成端做不变调伸缩。
 * 语言（[SysTtsLang]）：中文总报支持；英文 / 中英混合：M5、远程报支持，GSV 装了英文前端包（[TtsAssetStore.enReady]）才报支持。
 * 合成时不按请求语言拒绝：中文请求里夹的英文照旧交给后端（GSV 没装英文包时按原来的方式处理）。
 */
class MicMaskTtsService : TextToSpeechService() {
    @Volatile private var stopped = false
    /** onLoadLanguage 成功后的 {语言, 国家, 变体}，onGetLanguage 报它 */
    @Volatile private var current: Array<String> = arrayOf("zho", "CHN", "")

    override fun onCreate() { super.onCreate(); I18n.init(applicationContext) }

    private fun backend() = TtsHub.Opts.fromPrefs(this).backend
    private fun englishOk(backend: String = backend()) =
        SysTtsLang.englishOk(backend, backend == TtsHub.GSV && runCatching { TtsAssetStore.enReady(this) }.getOrDefault(false))

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int =
        SysTtsLang.availability(lang, country, englishOk()).code

    override fun onGetLanguage(): Array<String> = current.copyOf()

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        val ok = englishOk()
        SysTtsLang.loaded(lang, country, ok)?.let { current = it }
        return SysTtsLang.availability(lang, country, ok).code
    }

    /** 远程后端标「需联网」；后端还不能用（模型没下 / 没填地址）标「未安装」 */
    private fun features(backend: String): MutableSet<String> {
        val s = HashSet<String>()
        if (backend == TtsHub.REMOTE) s += TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS
        val o = TtsHub.Opts.fromPrefs(this)
        if (runCatching { TtsHub.unavailable(this, o) }.getOrNull() != null) s += TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED
        return s
    }

    override fun onGetFeaturesForLanguage(lang: String?, country: String?, variant: String?): MutableSet<String> {
        val b = backend()
        return if (SysTtsLang.availability(lang, country, englishOk(b)) == SysTtsLang.Avail.NOT_SUPPORTED) HashSet() else features(b)
    }

    override fun onGetVoices(): MutableList<Voice> {
        val b = backend(); val f = features(b); val net = b == TtsHub.REMOTE
        return SysTtsLang.supported(englishOk(b)).mapTo(ArrayList()) { l ->
            Voice(SysTtsLang.voiceName(l), Locale(l.iso2, l.country2), Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, net, f)
        }
    }

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? {
        if (SysTtsLang.availability(lang, country, englishOk()) == SysTtsLang.Avail.NOT_SUPPORTED) return null
        return SysTtsLang.parse(lang)?.let(SysTtsLang::voiceName)
    }

    override fun onIsValidVoiceName(voiceName: String?): Int {
        val l = SysTtsLang.langOfVoice(voiceName) ?: return TextToSpeech.ERROR
        return if (l in SysTtsLang.supported(englishOk())) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    }

    override fun onLoadVoice(voiceName: String?): Int {
        val l = SysTtsLang.langOfVoice(voiceName) ?: return TextToSpeech.ERROR
        if (l !in SysTtsLang.supported(englishOk())) return TextToSpeech.ERROR
        current = arrayOf(l.iso3, l.country3, "")
        return TextToSpeech.SUCCESS
    }

    override fun onStop() { stopped = true }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopped = false
        val text = request.charSequenceText?.toString() ?: request.text ?: ""
        val opts = TtsHub.Opts.fromPrefs(this)
        TtsHub.unavailable(this, opts)?.let { L.w("系统 TTS：$it"); callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET); return }
        if (text.isBlank()) { callback.done(); return }
        // 语速用系统给的（100 = 正常，夹在 0.5–2 倍），在 TtsHub 里做不变调的 WSOLA 时间伸缩，流式照出
        val rate = (request.speechRate.coerceIn(50, 200)) / 100f
        streamed(text, opts.copy(speed = rate), callback)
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
