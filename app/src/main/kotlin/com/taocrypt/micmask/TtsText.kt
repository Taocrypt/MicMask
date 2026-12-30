package com.taocrypt.micmask

import micmask.core.LangSplit

/**
 * 文字转语音的文本层：数字规范化 + 长文本切句。不依赖 Android，GSV 与以后的 Ming 后端共用。
 *
 * ## 规范化（[normalize]）
 *
 * 端侧 G2P 只认汉字，以前「2026年」「50%」「13800138000」会被整段丢掉。这里先把它们读成汉字：
 *
 * | 输入 | 输出 |
 * |---|---|
 * | 2026年12月27日、2026-12-27 | 二零二六年十二月二十七日 |
 * | 12:30 / 8:05:09 | 十二点三十分 / 八点零五分零九秒 |
 * | 50% / 3.5% | 百分之五十 / 百分之三点五 |
 * | 3.14 / -5 | 三点一四 / 负五 |
 * | 3-5 / 3~5 | 三到五 |
 * | 13800138000、010-12345678 | 逐位读，1 读「幺」 |
 * | 1,234,567 | 一百二十三万四千五百六十七 |
 * | 5km 3kg 20℃ | 五公里 三公斤 二十摄氏度 |
 *
 * 规则思路参考 Ming-3.0-tts 的 TalkerTN（MIT，inclusionAI），代码是按需重写的精简版，未复制其规则表。
 *
 * ## 切句（[split] / [cut]）
 *
 * 切句方式见 [Cut]（默认按标点）。按标点时先按句末标点（。！？；…和换行）切，太短的句子并到后一句，超过上限的再按逗号切，
 * 仍超的硬切。长度按「可读字符」数（汉字、字母、数字），标点不计。
 * GSV 每段建议 ≤ 50 字；Ming 每次调用上限 140 帧（约 11 秒，约 45 个汉字）。
 */
object TtsText {

    /** 一段待合成文本，以及它之后要插的停顿（毫秒） */
    data class Segment(val text: String, val pauseAfterMs: Int)

    /** 默认段间停顿；段落之间再多停 [PARAGRAPH_EXTRA_MS]（默认合计 [PARAGRAPH_PAUSE_MS]） */
    const val PAUSE_MS = 300
    const val PARAGRAPH_EXTRA_MS = 200
    const val PARAGRAPH_PAUSE_MS = PAUSE_MS + PARAGRAPH_EXTRA_MS

    private val DIGIT = "零一二三四五六七八九"

    // ------------------------------------------------------------------ 规范化

    /**
     * 中英混合：按 [LangSplit] 切段，只把中文段做 [normalize]（数字读成汉字），英文段原样留给英文前端（上游按英文读数字）。
     * 不含拉丁字母时等于 [normalize]。
     */
    fun normalizeMixed(input: String): String {
        if (!LangSplit.hasLatin(input)) return normalize(input)
        val s = toHalfWidth(input)
        return LangSplit.split(s).joinToString("") { if (it.lang == LangSplit.ZH) normalize(it.text) else it.text }
    }

    fun normalize(input: String): String {
        var s = toHalfWidth(input)
        // 千分位：1,234,567 直接读成整数（只认三位一组；先于电话规则，免得被当成长编号逐位读）
        s = Regex("""(?<![\d.])\d{1,3}(?:,\d{3})+(?![\d,])""").replace(s) { int(it.value.replace(",", "")) }
        // 单位（放在数字转换前，靠数字定位）
        s = Regex("""(\d)\s*(°C|℃)""").replace(s) { it.groupValues[1] + "摄氏度" }
        s = Regex("""(\d)\s*(km|KM|Km)(?![A-Za-z])""").replace(s) { it.groupValues[1] + "公里" }
        s = Regex("""(\d)\s*(kg|KG|Kg)(?![A-Za-z])""").replace(s) { it.groupValues[1] + "公斤" }
        s = Regex("""(\d)\s*cm(?![A-Za-z])""").replace(s) { it.groupValues[1] + "厘米" }
        s = Regex("""(\d)\s*mm(?![A-Za-z])""").replace(s) { it.groupValues[1] + "毫米" }
        s = Regex("""(\d)\s*(ml|mL)(?![A-Za-z])""").replace(s) { it.groupValues[1] + "毫升" }
        // 日期
        s = Regex("""(?<!\d)(\d{4})-(\d{1,2})-(\d{1,2})(?!\d)""").replace(s) {
            digits(it.groupValues[1], yao = false) + "年" + int(it.groupValues[2]) + "月" + int(it.groupValues[3]) + "日"
        }
        s = Regex("""(?<!\d)(\d{4})\s*年""").replace(s) { digits(it.groupValues[1], yao = false) + "年" }
        s = Regex("""(\d{1,2})\s*月""").replace(s) { int(it.groupValues[1]) + "月" }
        s = Regex("""(\d{1,2})\s*([日号])""").replace(s) { int(it.groupValues[1]) + it.groupValues[2] }
        // 时刻
        s = Regex("""(?<!\d)(\d{1,2}):(\d{2})(?::(\d{2}))?(?!\d)""").replace(s) { m ->
            val h = m.groupValues[1].toInt(); val mi = m.groupValues[2]; val se = m.groupValues[3]
            if (h > 24 || mi.toInt() > 59) return@replace m.value
            val sb = StringBuilder(int(h.toString())).append('点')
            if (mi != "00" || se.isNotEmpty()) sb.append(minSec(mi)).append('分')
            if (se.isNotEmpty()) sb.append(minSec(se)).append('秒')
            sb.toString()
        }
        // 电话 / 长编号：带区号的 0xx-xxxxxxx，或连续 7 位以上，逐位读
        s = Regex("""(?<!\d)0\d{2,3}-\d{7,8}(?!\d)""").replace(s) { m ->
            m.value.split('-').joinToString("，") { digits(it, yao = true) }
        }
        s = Regex("""(?<![\d.])\d{7,}(?![\d.])""").replace(s) { digits(it.value, yao = true) }
        // 百分数
        s = Regex("""(-?)(\d+(?:\.\d+)?)\s*%""").replace(s) { m ->
            (if (m.groupValues[1].isNotEmpty()) "负" else "") + "百分之" + number(m.groupValues[2])
        }
        // 范围 3-5 / 3~5
        s = Regex("""(\d+(?:\.\d+)?)\s*[-~～]\s*(\d+(?:\.\d+)?)""").replace(s) {
            number(it.groupValues[1]) + "到" + number(it.groupValues[2])
        }
        // 负数：前面不是字母数字时的 -5
        s = Regex("""(?<![\dA-Za-z])-(\d)""").replace(s) { "负" + it.groupValues[1] }
        // 其余数字（含小数）
        s = Regex("""\d+(?:\.\d+)?""").replace(s) { number(it.value) }
        return s
    }

    private fun toHalfWidth(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) sb.append(
            when (c) {
                in '０'..'９' -> '0' + (c - '０')
                '％' -> '%'; '．' -> '.'; '：' -> if (sb.lastOrNull()?.isDigit() == true) ':' else c
                '－' -> '-'; '～' -> '~'
                else -> c
            }
        )
        return sb.toString()
    }

    /** 逐位读（年份、电话）；yao=true 时 1 读「幺」 */
    fun digits(d: String, yao: Boolean): String = buildString {
        for (c in d) if (c.isDigit()) append(if (yao && c == '1') '幺' else DIGIT[c - '0'])
    }

    private fun minSec(two: String): String =
        if (two.length == 2 && two[0] == '0') "零" + DIGIT[two[1] - '0'] else int(two)

    /** 整数或小数 */
    fun number(n: String): String {
        val dot = n.indexOf('.')
        if (dot < 0) return int(n)
        return int(n.substring(0, dot)) + "点" + digits(n.substring(dot + 1), yao = false)
    }

    /** 整数读法，支持到千亿；更长的退回逐位读 */
    fun int(n: String): String {
        val t = n.trimStart('0')
        if (t.isEmpty()) return "零"
        if (t.length > 12) return digits(t, yao = false)
        val v = t.toLong()
        val groups = longArrayOf(v / 100_000_000, (v / 10_000) % 10_000, v % 10_000)
        val names = arrayOf("亿", "万", "")
        val out = StringBuilder()
        var gap = false
        for (k in 0..2) {
            val g = groups[k].toInt()
            if (g == 0) { if (out.isNotEmpty()) gap = true; continue }
            if (out.isNotEmpty() && (gap || g < 1000)) out.append('零')
            out.append(under10k(g, out.isNotEmpty())).append(names[k])
            gap = false
        }
        return out.toString()
    }

    /** 0 < x < 10000；inner=true 表示前面已有高位（十位的「一」要读出来，如「一万零一十」） */
    private fun under10k(x: Int, inner: Boolean): String {
        val units = arrayOf("", "十", "百", "千")
        val ds = x.toString().map { it - '0' }
        val sb = StringBuilder()
        var zero = false
        for ((i, d) in ds.withIndex()) {
            val pos = ds.size - 1 - i
            if (d == 0) { zero = sb.isNotEmpty(); continue }
            if (zero) { sb.append('零'); zero = false }
            // 10–19 开头不读「一十」
            if (!(d == 1 && pos == 1 && sb.isEmpty() && !inner)) sb.append(DIGIT[d])
            sb.append(units[pos])
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 切句

    private const val STOP = "。！？!?；;…"
    private const val COMMA = "，,、：:"
    private const val CLOSE = "”’」』\"')）"

    private fun speakable(c: Char) = c.isLetterOrDigit()
    private fun latin(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '\''

    /** 切成计数单位：一个拉丁词（字母数字连写）算一个记号、权重 2（读起来约等于两个汉字）；其余可读字符各一个、权重 1；标点空白权重 0 */
    private fun tokens(s: String): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (latin(c) && c != '\'') {
                var j = i + 1
                while (j < s.length && latin(s[j])) j++
                out += s.substring(i, j) to 2; i = j
            } else { out += c.toString() to (if (speakable(c)) 1 else 0); i++ }
        }
        return out
    }

    /** 可读长度（汉字 1，拉丁词 2） */
    fun units(s: String): Int = tokens(s).sumOf { it.second }

    /** 汉字占可读字符一半以上（含）：按中文处理（数字读成汉字） */
    fun mostlyChinese(s: String): Boolean {
        val cjk = s.count { it in '\u4e00'..'\u9fff' }
        val words = tokens(s).count { it.second == 2 && it.first.any { c -> c.isLetter() } }
        return cjk > 0 && cjk >= words * 2
    }

    /**
     * 切句方式（C2-20），对应桌面版 GPT-SoVITS 的 cut0–cut5，思路相同、代码自写：
     *
     * | id | 方式 | 先切开的位置 | 再合并 |
     * |---|---|---|---|
     * | cut0 | 不切 | 只按换行 | — |
     * | cut1 | 凑四句一切 | 所有标点 | 每 4 小句一段 |
     * | cut2 | 凑50字一切 | 所有标点 | 贪心凑到不超过 50 字 |
     * | cut3 | 按中文句号 | 。 | — |
     * | cut4 | 按英文句号 | .（数字里的小数点不算） | — |
     * | cut5 | 按标点符号（默认） | 句末标点 。！？；… | 见 [split] |
     *
     * 所有方式都先按换行分段（段落间停顿更长），都把太短的小句并到后一句，
     * 超过上限的段都按逗号再切、仍超就硬切（上限由调用方给，见 [TtsBackend.hardMaxUnits]）。
     */
    enum class Cut(val id: String) {
        NONE("cut0"), FOUR("cut1"), FIFTY("cut2"), ZH_PERIOD("cut3"), EN_PERIOD("cut4"), PUNCT("cut5");
        companion object {
            val DEFAULT = PUNCT
            fun of(id: String?): Cut = values().firstOrNull { it.id == id } ?: DEFAULT
        }
    }

    /** 凑四句一切的句数、凑50字一切的字数 */
    const val CUT_SENTENCES = 4
    const val CUT_UNITS = 50

    /**
     * 切成若干段（按标点，默认方式）。
     * @param maxUnits 每段最多可读字符数
     * @param minUnits 少于这个数的句子并到后一句
     */
    fun split(text: String, maxUnits: Int = 50, minUnits: Int = 6): List<Segment> = cut(text, Cut.PUNCT, maxUnits, minUnits)

    /**
     * 按 [mode] 切成若干段。
     * @param maxUnits 每段上限（超了按逗号再切、仍超硬切）
     * @param minUnits 少于这个数的句子并到后一句（不跨段落）
     * @param pauseMs 段间停顿；段落之间再多停 [PARAGRAPH_EXTRA_MS]
     */
    fun cut(text: String, mode: Cut, maxUnits: Int = 50, minUnits: Int = 6, pauseMs: Int = PAUSE_MS): List<Segment> {
        data class Piece(val text: String, val paragraphEnd: Boolean)
        val brk: (String, Int) -> Boolean = when (mode) {
            Cut.NONE -> { _, _ -> false }
            Cut.PUNCT -> { t, i -> t[i] in STOP }
            Cut.ZH_PERIOD -> { t, i -> t[i] == '。' }
            Cut.EN_PERIOD -> { t, i -> t[i] == '.' && !(i > 0 && t[i - 1].isDigit() && i + 1 < t.length && t[i + 1].isDigit()) }
            Cut.FOUR, Cut.FIFTY -> { t, i -> t[i] in STOP || t[i] in COMMA }
        }
        // 1. 换行分段 + 按方式切小句
        val raw = ArrayList<Piece>()
        val cur = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\n' || c == '\r') {
                if (cur.isNotBlank()) raw.add(Piece(cur.toString().trim(), true))
                else if (raw.isNotEmpty()) raw[raw.size - 1] = raw.last().copy(paragraphEnd = true)
                cur.clear(); i++; continue
            }
            cur.append(c)
            if (brk(text, i)) {
                // 连续的句末标点和右引号跟着上一句走
                while (i + 1 < text.length && (text[i + 1] in STOP || text[i + 1] in CLOSE)) {
                    i++; cur.append(text[i])
                }
                if (cur.isNotBlank()) raw.add(Piece(cur.toString().trim(), false))
                cur.clear()
            }
            i++
        }
        if (cur.isNotBlank()) raw.add(Piece(cur.toString().trim(), false))

        // 2. 凑句：同一段落里按句数 / 字数合并
        val grouped = if (mode != Cut.FOUR && mode != Cut.FIFTY) raw else {
            val out = ArrayList<Piece>()
            val acc = StringBuilder(); var cnt = 0
            for (p in raw) {
                if (mode == Cut.FIFTY && acc.isNotEmpty() && units(acc.toString()) + units(p.text) > CUT_UNITS) {
                    out.add(Piece(acc.toString(), false)); acc.clear(); cnt = 0
                }
                acc.append(p.text); cnt++
                if (p.paragraphEnd || (mode == Cut.FOUR && cnt >= CUT_SENTENCES)) {
                    out.add(Piece(acc.toString(), p.paragraphEnd)); acc.clear(); cnt = 0
                }
            }
            if (acc.isNotEmpty()) out.add(Piece(acc.toString(), false))
            out
        }

        // 3. 超长句按逗号再切，仍超就硬切
        val pieces = ArrayList<Piece>()
        for (p in grouped) {
            if (units(p.text) <= maxUnits) { pieces.add(p); continue }
            val parts = cutAt(p.text, COMMA, maxUnits).flatMap { hardCut(it, maxUnits) }
            parts.forEachIndexed { k, s -> pieces.add(Piece(s, p.paragraphEnd && k == parts.lastIndex)) }
        }

        // 4. 太短的并到后一句（不跨段落）
        val merged = ArrayList<Piece>()
        var acc: Piece? = null
        for (p in pieces) {
            val a = acc
            acc = if (a == null) p
            else if (!a.paragraphEnd && units(a.text) < minUnits && units(a.text) + units(p.text) <= maxUnits)
                Piece(a.text + p.text, p.paragraphEnd)
            else { merged.add(a); p }
        }
        acc?.let { last ->
            // 最后一句太短就并到前一句
            val prev = merged.lastOrNull()
            if (prev != null && !prev.paragraphEnd && units(last.text) < minUnits &&
                units(prev.text) + units(last.text) <= maxUnits
            ) merged[merged.size - 1] = Piece(prev.text + last.text, last.paragraphEnd)
            else merged.add(last)
        }

        val out = merged.filter { units(it.text) > 0 }
        val pause = pauseMs.coerceAtLeast(0)
        return out.mapIndexed { k, p ->
            Segment(p.text, if (k == out.lastIndex) 0 else if (p.paragraphEnd) pause + PARAGRAPH_EXTRA_MS else pause)
        }
    }

    // ------------------------------------------------------------------ 首段切短（阶段 C2-19）

    /** 首段短块的可读字符下限 / 上限：GSV 前 45 步禁 EOS（约 1.8 s），太短会拖音；太长首块又慢 */
    const val LEAD_MIN = 6
    const val LEAD_MAX = 14
    /** 短块与本句其余部分之间的停顿（逗号处，比句间停顿短） */
    const val LEAD_PAUSE_MS = 120
    /**
     * 兜底短块的可读字符下限：上限内没有逗号时在词边界硬切，短块至少这么长。
     * 中文语速约 4–5 字/秒，10 字约 2–2.5 s，留出 GSV 前 45 步（约 1.8 s）不能停的余量，不会拖音。
     */
    const val LEAD_FALLBACK_MIN = 10
    /** 兜底短块后的停顿：切在句子中间（不是逗号处），只留很短的气口 */
    const val LEAD_FALLBACK_PAUSE_MS = 60

    /**
     * 首段切短先出：第一段超过 [max] 字时，在第一个逗号类停顿处（，、：；以及空格）把它切成「短块 + 其余」，
     * 短块取第一个落在 [min]..[max] 的切点，其余部分也要至少 [min] 字。
     *
     * 上限内没有合适的逗号时兜底（2026-12-29 真机：首段 45 字、第一个逗号在第 27 字，首块要 16 s）：
     * 在 [fallbackMin]..[max] 字之间找一个安全切点硬切，停顿用 [fallbackPauseMs]。安全切点要求：
     *  - 两边都是汉字（不切进拉丁词 / 数字，也不切在标点、引号旁）；
     *  - 不在两个数字汉字之间（「三百二十」「一点五」这类读数不拆开）；
     *  - 有分词结果（[wordEnds]，如 GSV 前端的最长匹配）时只切在词尾；
     * 在合格的切点里优先「前一字是虚词（的了着过…）」或「后一字像短语开头（会、在、并、如果…）」的，同分取最靠前的（首块最快）。
     * 找不到就不切。只改第一段，后面各段不动；GSV 整段合成，首块时间约正比于首段长度。
     */
    fun leadSplit(
        segs: List<Segment>, min: Int = LEAD_MIN, max: Int = LEAD_MAX, pauseMs: Int = LEAD_PAUSE_MS,
        fallbackMin: Int = LEAD_FALLBACK_MIN, fallbackPauseMs: Int = LEAD_FALLBACK_PAUSE_MS,
        wordEnds: ((String) -> Set<Int>?)? = null,
    ): List<Segment> {
        val first = segs.firstOrNull() ?: return segs
        val t = first.text
        val total = units(t)
        if (total <= max) return segs
        val toks = tokens(t)
        fun split(cut: Int, pause: Int): List<Segment>? {
            val head = t.substring(0, cut).trim(); val rest = t.substring(cut).trim()
            if (head.isEmpty() || rest.isEmpty()) return null
            return listOf(Segment(head, pause), Segment(rest, first.pauseAfterMs)) + segs.drop(1)
        }
        var n = 0
        var off = 0
        for (tok in toks) {
            n += tok.second; off += tok.first.length
            if (n > max) break
            val c = tok.first.singleOrNull() ?: continue
            if ((c in LEAD_SEP) && n >= min && total - n >= min) return split(off, pauseMs) ?: segs
        }
        return leadFallback(t, toks, total, min, max, fallbackMin, wordEnds)?.let { split(it, fallbackPauseMs) } ?: segs
    }

    // ------------------------------------------------------------------ 段间并行时限制段长（2026-12-30）

    /**
     * GSV 段间并行 + 边生成边播时每段的可读字符上限。vivo V2329A（发热）实测 AR 约 22 ms/帧、SoVITS 约 35 ms/帧、音频 40 ms/帧：
     * 下一段要等「它自己的 AR + SoVITS」才出声，一段太长（30–60 字）就比前一段的播放长、中间断粮。
     * 时间线模型（work/b1230/sim，估算）：上限 20 字时 159 字长文断粮从约 17 s 降到约 1–2 s，再配合起播等待基本不断。
     */
    const val PIPE_SEG_UNITS = 20

    /**
     * 第一段（首句短块）之后、超过 [cap] 字的段在逗号类停顿处（，,、：:）再切，贪心凑到不超过 [cap]；每段至少 [min] 字（不够就并进前一段），
     * 切点间停顿 [pauseMs]（同首句短块，比句间停顿短）；原来的段尾停顿留在最后一块。逗号两边都是数字（1,000）不切。
     * 没有逗号的长段不硬切（硬切伤韵律，交给起播等待）。第一段不动。
     * 上游 GPT-SoVITS 的「按标点符号切」本来就在逗号处切，所以逗号级的段是上游常见用法。
     */
    fun capSegments(segs: List<Segment>, cap: Int = PIPE_SEG_UNITS, min: Int = LEAD_MIN, pauseMs: Int = LEAD_PAUSE_MS): List<Segment> {
        if (segs.size < 2 || cap <= 0) return segs
        val out = ArrayList<Segment>(segs.size * 2)
        out.add(segs[0])
        for (seg in segs.drop(1)) {
            if (units(seg.text) <= cap) { out.add(seg); continue }
            val parts = commaParts(seg.text)
            val pu = parts.map { units(it) }
            val acc = StringBuilder(); var accU = 0
            for (i in parts.indices) {
                val rest = pu.subList(i, pu.size).sum()
                if (accU > 0 && accU + pu[i] > cap && accU >= min && rest >= min) {
                    out.add(Segment(acc.toString().trim(), pauseMs)); acc.clear(); accU = 0
                }
                acc.append(parts[i]); accU += pu[i]
            }
            if (acc.isNotBlank()) out.add(Segment(acc.toString().trim(), seg.pauseAfterMs))
        }
        return out
    }

    /** 在逗号类标点之后切开（标点留在左边）；两边都是数字的逗号（1,000）不切 */
    private fun commaParts(s: String): List<String> {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        for (i in s.indices) {
            val c = s[i]
            cur.append(c)
            val digits = i > 0 && i + 1 < s.length && s[i - 1].isDigit() && s[i + 1].isDigit()
            if (c in COMMA && !digits) { parts.add(cur.toString()); cur.clear() }
        }
        if (cur.isNotEmpty()) parts.add(cur.toString())
        return parts
    }

    /** 兜底切点（字符下标，切在它前面），见 [leadSplit] */
    private fun leadFallback(
        t: String, toks: List<Pair<String, Int>>, total: Int, min: Int, max: Int, fallbackMin: Int,
        wordEnds: ((String) -> Set<Int>?)?,
    ): Int? {
        val lo = maxOf(fallbackMin, min)
        if (lo > max) return null
        val ends = wordEnds?.let { f -> runCatching { f(t) }.getOrNull() }?.takeIf { it.isNotEmpty() }
        var best = -1; var bestScore = -1
        var n = 0; var off = 0
        for (k in toks.indices) {
            val tok = toks[k]
            n += tok.second; off += tok.first.length
            if (n > max) break
            if (n < lo || total - n < min || k + 1 >= toks.size) continue
            val prev = tok.first.singleOrNull() ?: continue
            val next = toks[k + 1].first.singleOrNull() ?: continue
            if (!han(prev) || !han(next)) continue
            if (prev in NUM_HAN && next in NUM_HAN) continue
            if (ends != null && off !in ends) continue
            val score = if (prev in LEAD_PARTICLE || next in LEAD_STARTER) 1 else 0
            if (score > bestScore) { best = off; bestScore = score }
        }
        return best.takeIf { it > 0 }
    }

    private fun han(c: Char) = c in '\u4e00'..'\u9fff'
    /** 读数用的汉字：两个挨着的不拆开 */
    private const val NUM_HAN = "零〇一二两三四五六七八九十百千万亿点几"
    /** 句中虚词：在它后面断开较自然 */
    private const val LEAD_PARTICLE = "的了着过地得吗呢吧啊呀么"
    /** 常作短语开头的字：在它前面断开较自然 */
    private const val LEAD_STARTER = "会能要可就也都还又并而但和与或如若因所在是把被让给对向从将再才"

    private const val LEAD_SEP = "，,、：:；; "

    /** 在 seps 之后切，贪心凑到不超过 max */
    private fun cutAt(s: String, seps: String, max: Int): List<String> {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        for (c in s) { cur.append(c); if (c in seps) { parts.add(cur.toString()); cur.clear() } }
        if (cur.isNotEmpty()) parts.add(cur.toString())
        val out = ArrayList<String>()
        val acc = StringBuilder()
        for (p in parts) {
            if (acc.isNotEmpty() && units(acc.toString()) + units(p) > max) { out.add(acc.toString()); acc.clear() }
            acc.append(p)
        }
        if (acc.isNotEmpty()) out.add(acc.toString())
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun hardCut(s: String, max: Int): List<String> {
        if (units(s) <= max) return listOf(s)
        val out = ArrayList<String>()
        val cur = StringBuilder(); var n = 0
        for ((t, w) in tokens(s)) {
            if (w > 0 && n > 0 && n + w > max) { out.add(cur.toString()); cur.clear(); n = 0 }
            cur.append(t); n += w
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }
}
