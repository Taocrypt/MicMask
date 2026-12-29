package micmask.core

/**
 * 中英混合文本按语言切段，对应 GPT-SoVITS「中英混合」（language="zh"）里 `LangSegmenter.getTexts(text)` + 把非英文都并成中文的那一步。
 *
 * 上游靠 split_lang（fast_langdetect 语种识别）先切，再按数字规则归属；端侧只分中 / 英两种，按字符类别切即可，
 * 数字段的归属照抄上游 getTexts 的 have_num 规则（看前后段、标点、长度）。思路自写，与上游在对拍集上的一致率见 notes/tts-roadmap。
 *
 * 规则：
 *  - 拉丁字母（ASCII 与带重音的拉丁字母）→ en；其他文字（汉字、假名、谚文…）→ zh；ASCII 数字 → 数字段；
 *  - 空白和标点跟在前一段后面（开头的跟后一段），相邻同语言段合并；
 *  - 数字段按上游规则并入前段或后段。
 */
object LangSplit {
    data class Part(val lang: String, val text: String)

    const val ZH = "zh"
    const val EN = "en"
    private const val DIGIT = "digit"
    private const val PUNCT = ",.!?，。！？"

    private fun isLatin(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || (c.code in 0xC0..0x24F && c.isLetter())
    private fun isDigit(c: Char) = c in '0'..'9'

    /** 是否需要切（含拉丁字母）；不含时调用方应走纯中文路径（与以前逐位一致） */
    fun hasLatin(s: String): Boolean = s.any { isLatin(it) }

    private class Item(var lang: String, val sb: StringBuilder) { val text get() = sb.toString() }

    private fun merge(list: MutableList<Item>, lang: String, text: String) {
        val last = list.lastOrNull()
        if (last != null && last.lang == lang) last.sb.append(text) else list.add(Item(lang, StringBuilder(text)))
    }

    fun split(text: String): List<Part> {
        // 1. 按字符类别切成原始段
        val raw = ArrayList<Item>()
        val lead = StringBuilder()
        for (c in text) {
            val lang = when {
                isLatin(c) -> EN
                isDigit(c) -> DIGIT
                c.isLetter() -> ZH
                else -> null
            }
            if (lang == null) {
                if (raw.isEmpty()) lead.append(c) else raw.last().sb.append(c)
                continue
            }
            val last = raw.lastOrNull()
            if (last != null && last.lang == lang) last.sb.append(c)
            else {
                val it = Item(lang, StringBuilder())
                if (raw.isEmpty() && lead.isNotEmpty()) { it.sb.append(lead); lead.setLength(0) }
                it.sb.append(c); raw.add(it)
            }
        }
        if (raw.isEmpty()) return if (text.isEmpty()) emptyList() else listOf(Part(ZH, text))
        // 2. 数字归属（上游 getTexts 的 have_num 分支，原样）
        val out = ArrayList<Item>()
        for ((i, it) in raw.withIndex()) {
            var lang = it.lang
            if (lang == DIGIT) {
                val n = raw.size
                lang = when {
                    out.isNotEmpty() && i == n - 1 -> out.last().lang
                    out.isEmpty() && i < n - 1 -> raw[1].lang
                    out.isNotEmpty() && i < n - 1 -> {
                        val prev = out.last(); val next = raw[i + 1]
                        when {
                            prev.lang == next.lang -> prev.lang
                            prev.text.last() in PUNCT -> next.lang
                            next.text.first() in PUNCT -> prev.lang
                            it.text.last() in "。." -> prev.lang
                            prev.text.length >= next.text.length -> prev.lang
                            else -> next.lang
                        }
                    }
                    else -> ZH
                }
                if (lang == DIGIT) lang = ZH
            }
            merge(out, lang, it.text)
        }
        return out.map { Part(it.lang, it.text) }
    }
}
