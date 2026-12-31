package com.taocrypt.micmask

/**
 * 系统 TTS 引擎（[MicMaskTtsService]）的语言判断，纯逻辑（不碰 Android，JVM 单测可跑）。
 *
 * - 中文：所有后端都报支持。
 * - 英文 / 中英混合：M5 原生支持；远程按支持报（服务端能否读英文由服务决定）；
 *   GSV 只有装了英文前端包（[TtsAssetStore.EN_FILES]，[TtsAssetStore.enReady]）才报支持。
 *   没装时中文请求里夹的英文照旧（由合成端自行处理），这里只影响系统问「能不能读英文」时的回答。
 *
 * 返回值的含义与 TextToSpeech.LANG_* 一致，由 [Avail.code] 映射（避免单测依赖 android.jar 常量）。
 */
object SysTtsLang {
    /** [iso3]/[country3] 给 onGetLanguage；[iso2]/[country2] 给 java.util.Locale（Voice 用） */
    enum class Lang(val iso3: String, val country3: String, val iso2: String, val country2: String) {
        ZH("zho", "CHN", "zh", "CN"), EN("eng", "USA", "en", "US")
    }

    /** 与 TextToSpeech.LANG_NOT_SUPPORTED / LANG_AVAILABLE / LANG_COUNTRY_AVAILABLE 同值 */
    enum class Avail(val code: Int) { NOT_SUPPORTED(-2), LANG(0), COUNTRY(1) }

    /** 当前后端能不能读英文（[backend] 用 [TtsHub.GSV] 等 id；[enPackReady] = GSV 英文前端包已装） */
    fun englishOk(backend: String, enPackReady: Boolean): Boolean = when (backend) {
        TtsHub.M5, TtsHub.REMOTE -> true
        else -> enPackReady   // GSV（及迁移后按 GSV 处理的未知 id）
    }

    /** 语言码（2 位或 3 位，大小写不限）→ [Lang]；不认识返回 null */
    fun parse(lang: String?): Lang? {
        val l = lang?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_') ?: return null
        return when (l) {
            "zh", "zho", "chi", "cmn" -> Lang.ZH
            "en", "eng" -> Lang.EN
            else -> null
        }
    }

    private fun countryMatches(lang: Lang, country: String): Boolean = when (lang) {
        Lang.ZH -> country == "CHN" || country == "CN"
        Lang.EN -> country == "USA" || country == "US"
    }

    /**
     * 系统问「这个语言能不能读」：国家对上（zh-CHN、en-USA）报 COUNTRY，只给语言或别的地区报 LANG（按语言读，口音不保证），不支持报 NOT_SUPPORTED。
     */
    fun availability(lang: String?, country: String?, englishOk: Boolean): Avail {
        val l = parse(lang) ?: return Avail.NOT_SUPPORTED
        if (l == Lang.EN && !englishOk) return Avail.NOT_SUPPORTED
        val c = country?.trim()?.uppercase().orEmpty()
        return if (c.isNotEmpty() && countryMatches(l, c)) Avail.COUNTRY else Avail.LANG
    }

    /** onLoadLanguage 成功后 onGetLanguage 要报的 {语言, 国家, 变体}（ISO 3 位）；不支持返回 null（保持原来的） */
    fun loaded(lang: String?, country: String?, englishOk: Boolean): Array<String>? {
        val a = availability(lang, country, englishOk)
        if (a == Avail.NOT_SUPPORTED) return null
        val l = parse(lang)!!
        return arrayOf(l.iso3, if (a == Avail.COUNTRY) l.country3 else "", "")
    }

    /** 本引擎列给系统的语言（onGetVoices 用）：中文总在；英文按 [englishOk] */
    fun supported(englishOk: Boolean): List<Lang> = if (englishOk) listOf(Lang.ZH, Lang.EN) else listOf(Lang.ZH)

    /** 每种语言一个音色名（BCP-47 标签，系统默认 onLoadVoice 也能按它解析回语言） */
    fun voiceName(lang: Lang): String = when (lang) { Lang.ZH -> "zh-CN"; Lang.EN -> "en-US" }

    /** 音色名 → 语言（onIsValidVoiceName / onLoadVoice 用） */
    fun langOfVoice(name: String?): Lang? = when (name?.trim()?.lowercase()?.replace('_', '-')) {
        "zh-cn", "zh" -> Lang.ZH
        "en-us", "en" -> Lang.EN
        else -> null
    }
}
