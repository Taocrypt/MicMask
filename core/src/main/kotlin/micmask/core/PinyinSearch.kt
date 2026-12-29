package micmask.core

import java.io.InputStream

/**
 * 列表搜索：原文子串，或拼音（全拼 / 首字母 / 混着打）。思路来自 Goosepaware/GPT-SoVITS-Studio-for-Android 的拼音首字母搜索
 * （该仓库无许可证，只借思路，代码自写）。
 *
 * 读音来自 TTS 前端的 charmap.txt（字\t读音1,读音2…，tone3），多音字的每个读音都算：搜「zl」能找到「重量」（zhong liang）。
 * 匹配规则：从文本某个字起连续往后，每个汉字吃掉查询里它某个读音的一个非空前缀（所以首字母、全拼、半拼都行），
 * 字母数字吃掉同一个字符（不分大小写），空格和标点跳过；查询吃完即命中。查询里含汉字等非 ASCII 字符时只做子串匹配。
 * 查询里的空格分开的多个词须全部命中（顺序不限）。纯 Kotlin，可单测。
 */
class PinyinSearch(private val readings: Map<Char, Array<String>>) {

    companion object {
        /** 读 charmap.txt：每行「字\tni3,ni2」→ 去掉声调、去重 */
        fun load(input: InputStream): PinyinSearch {
            val m = HashMap<Char, Array<String>>(24000)
            input.bufferedReader(Charsets.UTF_8).forEachLine { l ->
                val tab = l.indexOf('\t')
                if (tab == 1) {
                    val r = l.substring(2).trimEnd('\r').split(',').map { it.trimEnd { c -> c in '0'..'9' } }
                        .filter { it.isNotEmpty() }.distinct()
                    if (r.isNotEmpty()) m[l[0]] = r.toTypedArray()
                }
            }
            return PinyinSearch(m)
        }
    }

    private fun isAsciiAlnum(c: Char) = c in 'a'..'z' || c in '0'..'9'

    /** 多个词（空格分隔）都命中才算 */
    fun matches(text: String, query: String): Boolean {
        val words = query.trim().lowercase().split(' ', '\t', '\u3000').filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val low = text.lowercase()
        return words.all { w -> low.contains(w) || (w.all { isAsciiAlnum(it) } && pinyinMatch(low, w)) }
    }

    private fun pinyinMatch(text: String, q: String): Boolean {
        for (start in text.indices) {
            val c = text[start]
            // 起点必须是能吃字符的字（汉字或字母数字）
            if (readings[c] == null && !isAsciiAlnum(c)) continue
            if (from(text, start, q, 0, HashSet())) return true
        }
        return false
    }

    /** 文本第 i 个字起、查询第 j 个字符起能否吃完查询 */
    private fun from(text: String, iIn: Int, q: String, j: Int, dead: HashSet<Long>): Boolean {
        if (j == q.length) return true
        var i = iIn
        // 跳过空白和标点
        while (i < text.length && readings[text[i]] == null && !isAsciiAlnum(text[i])) {
            if (text[i].isLetterOrDigit()) return false   // 不认识的字（无读音的生僻字、其他文字）断开
            i++
        }
        if (i >= text.length) return false
        val key = i.toLong() * 1024 + j
        if (key in dead) return false
        val c = text[i]
        val ok = if (isAsciiAlnum(c)) q[j] == c && from(text, i + 1, q, j + 1, dead)
        else readings[c]!!.any { s ->
            var k = 0
            var hit = false
            while (!hit && k < s.length && j + k < q.length && s[k] == q[j + k]) {
                k++
                if (from(text, i + 1, q, j + k, dead)) hit = true
            }
            hit
        }
        if (!ok) dead.add(key)
        return ok
    }
}
