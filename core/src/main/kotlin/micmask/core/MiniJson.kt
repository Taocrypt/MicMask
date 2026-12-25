package micmask.core

/**
 * 很小的 JSON 读取器（core 不依赖 org.json）：对象 → Map<String, Any?>，数组 → List<Any?>，
 * 数字 → Double，true/false → Boolean，null → null。只用于读小配置文件（如 SVC 的 MoeVS json）。
 */
object MiniJson {
    class Bad(msg: String) : IllegalArgumentException(msg)

    fun parse(text: String): Any? {
        val p = P(text)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (p.i != text.length) throw Bad("多余内容 @${p.i}")
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(depth: Int): Any? {
            if (depth > 64) throw Bad("嵌套太深")
            if (i >= s.length) throw Bad("意外结束")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw Bad("无法识别的字符 '$c' @$i")
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) throw Bad("应为 $w @$i"); i += w.length; return v }
        fun num(): Double {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) i++
            return s.substring(st, i).toDoubleOrNull() ?: throw Bad("数字格式不对 @$st")
        }
        fun str(): String {
            i++ // "
            val b = StringBuilder()
            while (true) {
                if (i >= s.length) throw Bad("字符串没有结束")
                val c = s[i++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> {
                        if (i >= s.length) throw Bad("字符串没有结束")
                        when (val e = s[i++]) {
                            '"' -> b.append('"'); '\\' -> b.append('\\'); '/' -> b.append('/')
                            'b' -> b.append('\b'); 'f' -> b.append('\u000C'); 'n' -> b.append('\n'); 'r' -> b.append('\r'); 't' -> b.append('\t')
                            'u' -> { if (i + 4 > s.length) throw Bad("\\u 不完整"); b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> throw Bad("未知转义 \\$e")
                        }
                    }
                    else -> b.append(c)
                }
            }
        }
        fun arr(depth: Int): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                ws(); out += value(depth + 1); ws()
                if (i >= s.length) throw Bad("数组没有结束")
                when (s[i++]) { ',' -> continue; ']' -> return out; else -> throw Bad("数组里应为 , 或 ] @${i - 1}") }
            }
        }
        fun obj(depth: Int): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') throw Bad("对象里应为键名 @$i")
                val k = str(); ws()
                if (i >= s.length || s[i] != ':') throw Bad("键名后应为 : @$i")
                i++; ws()
                out[k] = value(depth + 1); ws()
                if (i >= s.length) throw Bad("对象没有结束")
                when (s[i++]) { ',' -> continue; '}' -> return out; else -> throw Bad("对象里应为 , 或 } @${i - 1}") }
            }
        }
    }
}
