package com.taocrypt.micmask.desktop

/**
 * 12-19（用户定）：照搬手机 LogExportCheck.kt（逐行一致，只改包名和对象名），电脑「反馈问题」「导出日志」用同一套规则。
 * 导出日志前的填写校验（纯逻辑，便于单测）：标题、「遇到的具体问题」必填；具体问题至少 [MIN_REASON] 个「有效字」，且不能靠重复凑字数。
 * 选填的 QQ 号见 [qqValid]。
 *
 * 判重规则（大小写不敏感，只数字母 / 数字 / 汉字，空白和标点不算）：
 * 1. **有效字数** ≥ 20：只数 [Character.isLetterOrDigit] 的字符（汉字、英文字母、数字），空格、标点、表情不算。
 * 2. **紧挨着的重复折叠**：同一个字连续 ≥3 次（「啊啊啊啊」）、或同一段 2–10 字连续 ≥2 次（「卡顿卡顿卡顿」「没声音没声音」）
 *    只算一份。叠字「谢谢」「看看」「QQ」（单字连续 2 次）照常算，不误伤。
 * 3. **隔开的重复片段**：折叠后，一段 ≥4 字在前文已经完整出现过（「变声没声音，真的，变声没声音」），整段只算 1 字。
 *    3 字以内的复现（「变声」「语音」反复出现）是正常表达，照常算。
 * 4. **不同字太少**：去重后不到 [MIN_DISTINCT] 个不同的字（「一二一二……」之类），判为凑字数。
 * 第 2、3 条处理后的「有效内容」仍需 ≥ 20，才算通过。
 */
object DeskTextCheck {
    const val MIN_REASON = 20
    const val MIN_TITLE = 2
    const val MIN_DISTINCT = 8

    /** 选填 QQ 号：留空通过；填了必须是 5–12 位数字（前后空格忽略） */
    fun qqValid(qq: String): Boolean = qq.trim().let { it.isEmpty() || Regex("[0-9]{5,12}").matches(it) }
    /** 校验只看前这么多有效字：足够判定，又不让很长的描述在每次按键时拖慢界面 */
    private const val SCAN_LIMIT = 600

    enum class Issue { NONE, TITLE_EMPTY, REASON_SHORT, REASON_REPEAT }

    data class Result(val issue: Issue, val reasonCount: Int) {
        val ok get() = issue == Issue.NONE
    }

    /** 有效字（小写化的码点）：字母、数字、汉字 */
    internal fun effective(s: String): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i < s.length && out.size < SCAN_LIMIT) {
            val cp = s.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) out += Character.toLowerCase(cp)
            i += Character.charCount(cp)
        }
        return out
    }

    /** 规则 2：紧挨着的重复只留一份（单字需连续 ≥3 次，2–10 字的片段连续 ≥2 次） */
    internal fun collapse(s: List<Int>): List<Int> {
        val out = ArrayList<Int>(s.size)
        var i = 0
        while (i < s.size) {
            var bestUnit = 0; var bestSpan = 0
            for (u in 1..10) {
                if (i + 2 * u > s.size) break
                var k = 1
                while (i + (k + 1) * u <= s.size && (0 until u).all { s[i + k * u + it] == s[i + it] }) k++
                val need = if (u == 1) 3 else 2
                if (k >= need && u * k > bestSpan) { bestUnit = u; bestSpan = u * k }
            }
            if (bestUnit > 0) {
                for (t in 0 until bestUnit) out += s[i + t]
                i += bestSpan
            } else { out += s[i]; i++ }
        }
        return out
    }

    /** 规则 3：前文完整出现过的 ≥4 字片段整段只算 1；到 [cap] 就停（够用了） */
    internal fun novelty(s: List<Int>, cap: Int = Int.MAX_VALUE): Int {
        val seen = HashMap<Long, MutableList<Int>>()
        fun gram(p: Int): Long = (s[p].toLong() shl 42) xor (s[p + 1].toLong() shl 28) xor (s[p + 2].toLong() shl 14) xor s[p + 3].toLong()
        var indexed = 0   // 已登记的 4 字片段起点 < indexed
        var score = 0; var i = 0
        while (i < s.size && score < cap) {
            // 只登记完全位于 i 之前的片段（来源与当前不重叠）
            while (indexed + 4 <= i) { seen.getOrPut(gram(indexed)) { ArrayList(2) } += indexed; indexed++ }
            var best = 0
            if (i + 4 <= s.size) for (j in seen[gram(i)].orEmpty()) {
                var l = 0
                while (i + l < s.size && j + l < i && s[j + l] == s[i + l]) l++
                if (l > best) best = l
            }
            score++
            i += if (best >= 4) best else 1
        }
        return score
    }

    /** 「遇到的具体问题」的「有效内容」字数（已按规则 2、3 去掉凑数部分）；最多数到 [cap] */
    fun reasonCount(reason: String, cap: Int = Int.MAX_VALUE): Int = novelty(collapse(effective(reason)), cap)

    fun check(title: String, reason: String): Result {
        val raw = effective(reason)
        if (effective(title).size < MIN_TITLE) return Result(Issue.TITLE_EMPTY, minOf(raw.size, MIN_REASON))
        if (raw.size < MIN_REASON) return Result(Issue.REASON_SHORT, raw.size)
        val n = novelty(collapse(raw), MIN_REASON)
        if (n < MIN_REASON || raw.toSet().size < MIN_DISTINCT) return Result(Issue.REASON_REPEAT, n)
        return Result(Issue.NONE, n)
    }

    /** 导出文件名清洗：去掉文件系统非法字符和控制字符，压空白，限长；清洗后为空返回 null */
    fun safeExportName(title: String): String? {
        val t = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").replace(Regex("\\s+"), " ").trim().trim('.', ' ', '_')
        return t.take(60).trim().ifEmpty { null }
    }

    /** 导出 zip 主名：选了问题类型时前加「【类型】」，收到日志时一眼能分类；标题为空用 micmask-logs-时间 */
    fun exportBaseName(title: String, kind: String, ts: String): String {
        val base = safeExportName(title) ?: "micmask-logs-$ts"
        val k = safeExportName(kind) ?: return base
        return "【$k】$base"
    }
}
