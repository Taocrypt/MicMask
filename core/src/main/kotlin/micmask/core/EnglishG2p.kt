package micmask.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer

/**
 * GPT-SoVITS 英文前端（`text/english.py` 的 `clean_text(text, "en", "v2")`）端侧移植：英文文本 → v2 符号表里的 ARPAbet 音素。
 *
 * 来源与许可：流程照 GPT-SoVITS（MIT）`GPT_SoVITS/text/english.py` 与 `en_normalization/expend.py`；
 * 未登录词的神经网络预测照 g2p_en（Kyubyong Park，Apache-2.0）的 GRU 编码-解码（权重 checkpoint20.npz 转成 en_g2p.bin）；
 * 复合词切分照 wordsegment（Grant Jenks，Apache-2.0，数据为 Peter Norvig 的 Google Web 1T 词频）；
 * 数字读法按 inflect（MIT）的 number_to_words 规则重写；思路也参考 tuxKOH/GPT-SoViTs-android（GPL-3.0）的 EnglishFrontend。
 * 词典：CMUdict（BSD）+ 上游 cmudict-fast / engdict-hot / namedict。MicMask 为 GPL-3.0-or-later。
 *
 * 与上游的差别（都在对拍里量过，见 notes/tts-roadmap）：
 *  - 词性：上游用 nltk 感知机词性标注只为区分 ~370 个同形异音词（record / read / live…）。端侧不带标注器，
 *    用前后词的启发式判断动词 / 名词（[homographIsVerb]），其余词与词性无关。
 *  - 分词：上游 nltk TweetTokenizer；这里只保留规范化之后还可能出现的几类（裸域名、带 ' - 的词、普通词、省略号、单个符号）。
 *
 * 资源（可选包 gsv-en-frontend，导入到 TTS 模型目录；源文件在仓库 packs/gsv-en-frontend/，tools/gsv_en_pack.py 打包）：en_dict.txt（词\t音素，按字节序排好）、en_names.txt、en_homographs.txt、
 * en_g2p.bin、en_ws_uni.txt、en_ws_bi.txt（wordsegment 词频，只在遇到未登录词时才加载）。
 */
class EnglishG2p(private val dir: File) {

    companion object {
        val FILES = listOf("en_dict.txt", "en_names.txt", "en_homographs.txt", "en_g2p.bin", "en_ws_uni.txt", "en_ws_bi.txt")
        fun present(dir: File): Boolean = FILES.all { File(dir, it).let { f -> f.isFile && f.length() > 16 } }

        /** 规范化后 g2p 输出里要剔除的记号（上游 g2p() 的过滤表，注意包括不带重音的 UW） */
        private val DROP = setOf(" ", "<pad>", "UW", "</s>", "<s>")
    }

    private val cmu = SortedTsv(File(dir, "en_dict.txt"))
    private val names = SortedTsv(File(dir, "en_names.txt"))
    private val homographs: Map<String, Triple<List<String>, List<String>, String>> = run {
        val m = HashMap<String, Triple<List<String>, List<String>, String>>()
        val f = File(dir, "en_homographs.txt")
        if (f.isFile) f.forEachLine(Charsets.UTF_8) { l ->
            val p = l.trimEnd('\r').split('\t')
            if (p.size == 4) m[p[0]] = Triple(p[1].split(' '), p[2].split(' '), p[3])
        }
        m
    }
    private val net by lazy { G2pNet(File(dir, "en_g2p.bin")) }
    private val ws by lazy { WordSegment(SortedTsv(File(dir, "en_ws_uni.txt")), SortedTsv(File(dir, "en_ws_bi.txt"))) }

    val loaded: Boolean get() = cmu.size > 0

    class Result(val phones: List<String>, val norm: String)

    /** = 上游 clean_text(text, "en", "v2")：返回音素（已映射到 [symbols]，不在表里的记 UNK）与规范化文本 */
    fun g2p(text: String, symbols: Set<String>): Result {
        val norm = EnNormalize.textNormalize(text)
        val prons = call(norm)
        val phones = ArrayList<String>()
        for (ph in prons) {
            if (ph in DROP) continue
            val p = if (ph == "<unk>") "UNK" else ph
            when {
                p in symbols -> phones += p
                p == "'" -> phones += "-"
                // 上游 replace_phs：其余丢弃（打印 ph not in symbols）
            }
        }
        val out = if (phones.size < 4) listOf(",") + phones else phones
        return Result(out.map { if (it in symbols) it else "UNK" }, norm)
    }

    /** 上游 en_G2p.__call__（输入已规范化） */
    fun call(text: String): List<String> {
        val words = EnTokenizer.tokenize(text)
        val prons = ArrayList<String>()
        for ((k, oWord) in words.withIndex()) {
            val word = oWord.lowercase()
            val pron: List<String> = when {
                word.none { it in 'a'..'z' } -> listOf(word)
                word.length == 1 -> if (oWord == "A") listOf("EY1") else cmuFirst(word) ?: emptyList()
                homographs.containsKey(word) -> {
                    val (p1, p2, pos1) = homographs.getValue(word)
                    if (homographPick1(word, pos1, words, k)) p1 else p2
                }
                else -> qryword(oWord)
            }
            prons.addAll(pron); prons.add(" ")
        }
        if (prons.isNotEmpty()) prons.removeAt(prons.size - 1)
        return prons
    }

    private fun cmuFirst(w: String): List<String>? = cmu.get(w)?.split(' ')

    /** 上游 qryword：查词典 → 姓名 → ≤3 字母逐个读 → 所有格 → wordsegment 拆复合词 → 神经网络预测 */
    fun qryword(oWord: String): List<String> {
        val word = oWord.lowercase()
        if (word.length > 1) cmuFirst(word)?.let { return it }
        if (isTitle(oWord)) names.get(word)?.let { return it.split(' ') }
        if (word.length <= 3) {
            val ph = ArrayList<String>()
            for (c in word) when {
                c == 'a' -> ph += "EY1"
                !c.isLetter() -> ph += c.toString()
                else -> cmuFirst(c.toString())?.let { ph.addAll(it) }
            }
            return ph
        }
        if (word.endsWith("'s") && word.length > 2 && word.dropLast(2).all { it in 'a'..'z' }) {
            val ph = ArrayList(qryword(word.dropLast(2)))
            when (ph.lastOrNull()) {
                "P", "T", "K", "F", "TH", "HH" -> ph += "S"
                "S", "Z", "SH", "ZH", "CH", "JH" -> { ph += "AH0"; ph += "Z" }
                else -> ph += "Z"
            }
            return ph
        }
        val comps = ws.segment(word)
        if (comps.size == 1) return net.predict(word)
        return comps.flatMap { qryword(it) }
    }

    /** Python str.istitle() */
    private fun isTitle(s: String): Boolean {
        var cased = false; var prevCased = false
        for (c in s) {
            if (c.isUpperCase()) { if (prevCased) return false; prevCased = true; cased = true }
            else if (c.isLowerCase()) { if (!prevCased) return false; prevCased = true; cased = true }
            else prevCased = false
        }
        return cased
    }

    // ---------------------------------------------------------------- 同形异音词（替代 nltk 词性标注）

    private val verbBefore = setOf("to", "will", "would", "shall", "should", "can", "could", "may", "might", "must",
        "do", "does", "did", "don't", "doesn't", "didn't", "won't", "wouldn't", "can't", "couldn't", "shouldn't", "mustn't",
        "please", "let's", "i", "we", "you", "they", "not", "never", "also", "just", "always", "often", "usually")
    private val thirdPerson = setOf("he", "she", "it", "who", "which", "that", "this")
    private val nounBefore = setOf("a", "an", "the", "this", "that", "these", "those", "my", "your", "his", "her", "its",
        "our", "their", "of", "in", "on", "at", "for", "with", "from", "by", "about", "some", "any", "no", "every", "each",
        "another", "such", "into", "as")
    private val objectStart = setOf("a", "an", "the", "my", "your", "his", "her", "its", "our", "their", "this", "that",
        "these", "those", "it", "them", "him", "me", "us", "some", "all")
    private val beForms = setOf("have", "has", "had", "having", "was", "were", "been", "be", "is", "are", "am", "being", "get", "got")

    private fun prevWord(words: List<String>, k: Int): String? {
        var i = k - 1
        while (i >= 0) { val w = words[i]; if (w.any { it.isLetter() }) return w.lowercase(); if (w in listOf(",", ".", "!", "?")) return null; i-- }
        return null
    }

    /** true = 用第一个读音（上游 pos.startswith(pos1)，或 pos 是 pos1 的前缀） */
    private fun homographPick1(word: String, pos1: String, words: List<String>, k: Int): Boolean {
        val prev = prevWord(words, k)
        val next = words.getOrNull(k + 1)
        return when (pos1) {
            // read（上游改为 VBP）：VB / VBP 读 R IY1 D，过去式 / 过去分词读 R EH1 D
            "VBP" -> prev != null && prev !in beForms && (prev in verbBefore || prev in setOf("and", "or"))
            // complex（上游改为 JJ）：形容词（后面接词）读 K AH0 M P L EH1 K S
            "JJ" -> next != null && next.any { it.isLetter() }
            // used：过去分词（被动 / 完成）读 Y UW1 Z D，过去式与 used to 读 Y UW1 S T
            "VBN" -> prev != null && prev in beForms
            "VBD" -> prev != null && prev !in beForms && prev !in verbBefore
            // closer / content：名词
            "N" -> prev != null && prev in nounBefore
            // let me / help us + 动词
            // 第三人称单数 -s 后面直接跟宾语（限定词 / 代词 / 专有名词）时多半是动词：the feature uses GPS
            "V" -> homographIsVerb(word, prev) ||
                (prev != null && prev !in nounBefore && word.endsWith("s") && next != null &&
                    (next.lowercase() in objectStart || next.first().isUpperCase())) ||
                (prev in setOf("me", "us", "him", "them") && prev2Word(words, k) in setOf("let", "help", "make", "watch"))
            else -> false   // ADJ：Penn 标签里没有以 ADJ 开头的，上游总取第二读音
        }
    }

    /** 启发式：情态词 / to / 主语代词之后是动词；限定词 / 介词之后是名词；第三人称单数主语后带 -s 的是动词 */
    private fun homographIsVerb(word: String, prev: String?): Boolean {
        if (prev == null) return false
        if (prev in nounBefore) return false
        if (prev in verbBefore) return true
        if (prev in thirdPerson && word.endsWith("s")) return true
        return false
    }

    private fun prev2Word(words: List<String>, k: Int): String? {
        var i = k - 1; var seen = 0
        while (i >= 0) { val w = words[i]; if (w.any { it.isLetter() }) { seen++; if (seen == 2) return w.lowercase() } else if (w in listOf(",", ".", "!", "?")) return null; i-- }
        return null
    }
}

/**
 * 按键字节序排好的 `键\t值` 文本，整文件读进一个 ByteArray，用行首偏移二分查找（不建 HashMap，十几万条只占文件本身的内存）。
 */
class SortedTsv(f: File) {
    private val data: ByteArray = if (f.isFile) f.readBytes() else ByteArray(0)
    private val offs: IntArray
    val size: Int get() = offs.size

    init {
        var n = 0
        for (i in data.indices) if (data[i] == '\n'.code.toByte()) n++
        if (data.isNotEmpty() && data.last() != '\n'.code.toByte()) n++
        val o = IntArray(n); var k = 0; var start = 0
        for (i in data.indices) if (data[i] == '\n'.code.toByte()) { if (i > start) o[k++] = start; start = i + 1 }
        if (start < data.size) o[k++] = start
        offs = if (k == n) o else o.copyOf(k)
    }

    private fun cmpKey(off: Int, key: ByteArray): Int {
        var i = 0
        while (true) {
            val b = if (off + i < data.size) data[off + i].toInt() and 0xff else '\n'.code
            val kb = if (i < key.size) key[i].toInt() and 0xff else -1
            val bEnd = b == '\t'.code || b == '\n'.code || b == '\r'.code
            if (kb == -1) return if (bEnd) 0 else 1
            if (bEnd) return -1
            if (b != kb) return b - kb
            i++
        }
    }

    fun get(key: String): String? {
        val kb = key.toByteArray(Charsets.UTF_8)
        var lo = 0; var hi = offs.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = cmpKey(offs[mid], kb)
            if (c == 0) {
                val s = offs[mid] + kb.size + 1
                var e = s
                while (e < data.size && data[e] != '\n'.code.toByte() && data[e] != '\r'.code.toByte()) e++
                return if (s > data.size) "" else String(data, s, e - s, Charsets.UTF_8)
            }
            if (c < 0) lo = mid + 1 else hi = mid - 1
        }
        return null
    }

    fun contains(key: String): Boolean = get(key) != null
}

/** wordsegment 1.3 的 Segmenter（unigram + bigram「stupid backoff」，按 Python 元组比较取最大） */
class WordSegment(private val uni: SortedTsv, private val bi: SortedTsv) {
    private val total = 1024908267229.0
    private val limit = 24
    private val pow10 = DoubleArray(260) { "1e$it".toDouble() }

    private fun uniCount(w: String): Double? = uni.get(w)?.toDoubleOrNull()

    private fun score(word: String, previous: String?): Double {
        if (previous == null) {
            uniCount(word)?.let { return it / total }
            return 10.0 / (total * pow10[minOf(word.length, pow10.size - 1)])
        }
        val b = bi.get("$previous $word")?.toDoubleOrNull()
        if (b != null && uniCount(previous) != null) return b / total / score(previous, null)
        return score(word, null)
    }

    private class Cand(val score: Double, val words: List<String>)

    /** Python max((score, words))：分数相同比较词表（字典序） */
    private fun better(a: Cand, b: Cand): Boolean {
        if (a.score != b.score) return a.score > b.score
        val n = minOf(a.words.size, b.words.size)
        for (i in 0 until n) { val c = a.words[i].compareTo(b.words[i]); if (c != 0) return c > 0 }
        return a.words.size > b.words.size
    }

    fun clean(text: String): String = buildString { for (c in text.lowercase()) if (c in 'a'..'z' || c in '0'..'9') append(c) }

    fun segment(text: String): List<String> {
        val memo = HashMap<String, Cand>()
        fun search(t: String, previous: String): Cand {
            if (t.isEmpty()) return Cand(0.0, emptyList())
            var best: Cand? = null
            for (pos in 1..minOf(t.length, limit)) {
                val prefix = t.substring(0, pos); val suffix = t.substring(pos)
                val ps = Math.log10(score(prefix, previous))
                val key = suffix + "\u0000" + prefix
                val sub = memo[key] ?: search(suffix, prefix).also { memo[key] = it }
                val c = Cand(ps + sub.score, listOf(prefix) + sub.words)
                if (best == null || better(c, best)) best = c
            }
            return best!!
        }
        val ct = clean(text)
        val out = ArrayList<String>()
        var prefix = ""
        var off = 0
        while (off < ct.length) {
            val chunk = ct.substring(off, minOf(ct.length, off + 250))
            val words = search(prefix + chunk, "<s>").words.toMutableList()
            val tail = words.takeLast(5)
            prefix = tail.joinToString("")
            repeat(tail.size) { words.removeAt(words.size - 1) }
            out.addAll(words)
            off += 250
        }
        out.addAll(search(prefix, "<s>").words)
        return out
    }
}

/**
 * g2p_en 的 GRU 编码-解码（贪心解码，最多 20 步）。en_g2p.bin：魔数 "G2PEN001"，随后 12 个 float32 小端数组，
 * 顺序 enc_emb[29,256] enc_w_ih[768,256] enc_w_hh[768,256] enc_b_ih[768] enc_b_hh[768]
 * dec_emb[74,256] dec_w_ih[768,256] dec_w_hh[768,256] dec_b_ih[768] dec_b_hh[768] fc_w[74,256] fc_b[74]（g2p_en 源码注释写的 64/128 不对）。
 */
class G2pNet(f: File) {
    private val graphemes = listOf("<pad>", "<unk>", "</s>") + ('a'..'z').map { it.toString() }
    private val phonemes = listOf("<pad>", "<unk>", "<s>", "</s>", "AA0", "AA1", "AA2", "AE0", "AE1", "AE2", "AH0", "AH1", "AH2", "AO0",
        "AO1", "AO2", "AW0", "AW1", "AW2", "AY0", "AY1", "AY2", "B", "CH", "D", "DH", "EH0", "EH1", "EH2", "ER0", "ER1", "ER2", "EY0", "EY1",
        "EY2", "F", "G", "HH", "IH0", "IH1", "IH2", "IY0", "IY1", "IY2", "JH", "K", "L", "M", "N", "NG", "OW0", "OW1", "OW2", "OY0", "OY1",
        "OY2", "P", "R", "S", "SH", "T", "TH", "UH0", "UH1", "UH2", "UW", "UW0", "UW1", "UW2", "V", "W", "Y", "Z", "ZH")
    private val g2idx = graphemes.withIndex().associate { it.value to it.index }
    private val H = 256; private val E = 256
    private val encEmb: FloatArray; private val encWih: FloatArray; private val encWhh: FloatArray; private val encBih: FloatArray; private val encBhh: FloatArray
    private val decEmb: FloatArray; private val decWih: FloatArray; private val decWhh: FloatArray; private val decBih: FloatArray; private val decBhh: FloatArray
    private val fcW: FloatArray; private val fcB: FloatArray

    init {
        val bb = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8); bb.get(magic)
        require(String(magic, Charsets.US_ASCII) == "G2PEN001") { "en_g2p.bin 魔数不对" }
        fun arr(n: Int) = FloatArray(n).also { bb.asFloatBuffer().get(it); bb.position(bb.position() + n * 4) }
        encEmb = arr(29 * E); encWih = arr(3 * H * E); encWhh = arr(3 * H * H); encBih = arr(3 * H); encBhh = arr(3 * H)
        decEmb = arr(74 * E); decWih = arr(3 * H * E); decWhh = arr(3 * H * H); decBih = arr(3 * H); decBhh = arr(3 * H)
        fcW = arr(74 * H); fcB = arr(74)
    }

    private fun sigmoid(x: Float) = (1.0 / (1.0 + Math.exp(-x.toDouble()))).toFloat()

    /** PyTorch GRUCell 公式（与 g2p_en numpy 实现一致） */
    private fun cell(x: FloatArray, xOff: Int, h: FloatArray, wih: FloatArray, whh: FloatArray, bih: FloatArray, bhh: FloatArray): FloatArray {
        val gi = FloatArray(3 * H); val gh = FloatArray(3 * H)
        for (r in 0 until 3 * H) {
            var s = 0f; val o = r * E
            for (c in 0 until E) s += x[xOff + c] * wih[o + c]
            gi[r] = s + bih[r]
            var t = 0f; val oh = r * H
            for (c in 0 until H) t += h[c] * whh[oh + c]
            gh[r] = t + bhh[r]
        }
        val out = FloatArray(H)
        for (j in 0 until H) {
            val r = sigmoid(gi[j] + gh[j]); val z = sigmoid(gi[H + j] + gh[H + j])
            val n = Math.tanh((gi[2 * H + j] + r * gh[2 * H + j]).toDouble()).toFloat()
            out[j] = (1 - z) * n + z * h[j]
        }
        return out
    }

    fun predict(word: String): List<String> {
        val ids = word.map { g2idx[it.toString()] ?: 1 } + 2
        var h = FloatArray(H)
        for (id in ids) h = cell(encEmb, id * E, h, encWih, encWhh, encBih, encBhh)
        var prev = 2
        val out = ArrayList<String>()
        for (step in 0 until 20) {
            h = cell(decEmb, prev * E, h, decWih, decWhh, decBih, decBhh)
            var best = 0; var bv = Float.NEGATIVE_INFINITY
            for (p in 0 until 74) {
                var s = fcB[p]; val o = p * H
                for (c in 0 until H) s += h[c] * fcW[o + c]
                if (s > bv) { bv = s; best = p }
            }
            if (best == 3) break
            out += phonemes.getOrElse(best) { "<unk>" }
            prev = best
        }
        return out
    }
}

/** inflect.number_to_words 的子集（上游 expend.py 用到的：基数、andword、按两位一组读年份、序数） */
object EnNum {
    private val unit = arrayOf("", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val teen = arrayOf("ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val ten = arrayOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val mill = arrayOf("", " thousand", " million", " billion", " trillion", " quadrillion", " quintillion", " sextillion",
        " septillion", " octillion", " nonillion", " decillion")

    private fun tenfn(t: Int, u: Int): String = if (t != 1) ten[t] + (if (t != 0 && u != 0) "-" else "") + unit[u] else teen[u]

    private fun hundfn(h: Int, t: Int, u: Int, andword: String): String =
        if (h != 0) unit[h] + " hundred" + (if (t != 0 || u != 0) " $andword " else "") + tenfn(t, u)
        else tenfn(t, u)

    /** number_to_words(digits, andword=…)；超出 decillion 时逐位读（上游会抛异常，这里不让整句失败） */
    fun cardinal(digitsIn: String, andword: String = "and"): String {
        val d = digitsIn.trimStart('0')
        if (d.isEmpty()) return "zero"
        if (d == "1") return "one"
        if (d.length > mill.size * 3) return d.map { unit.getOrNull(it - '0')?.ifEmpty { "zero" } ?: "" }.joinToString(" ")
        val groups = ArrayList<Int>()   // 从低到高
        var i = d.length
        while (i > 0) { groups += d.substring(maxOf(0, i - 3), i).toInt(); i -= 3 }
        val parts = ArrayList<Pair<Int, String>>()   // (组号, 文本)，从高到低
        for (g in groups.indices.reversed()) {
            val v = groups[g]; if (v == 0) continue
            parts += g to (hundfn(v / 100, v / 10 % 10, v % 10, andword) + mill[g])
        }
        val sb = StringBuilder()
        for ((k, p) in parts.withIndex()) {
            if (k > 0) {
                val last = k == parts.size - 1
                // inflect 的 COMMA_WORD：最低一组是不足一百的单个词时用 andword 连接，否则用逗号
                sb.append(if (last && p.first == 0 && groups[0] < 100) " $andword " else ", ")
            }
            sb.append(p.second)
        }
        return sb.toString().replace(Regex("\\s+,"), ",").replace(Regex("\\s+"), " ").trim()
    }

    /** number_to_words(n, andword="", zero="oh", group=2).replace(", ", " ")，只用于 1001–2999 的年份 */
    fun year(n: Int): String {
        fun part(p: Int) = if (p >= 10) tenfn(p / 10, p % 10) else if (p > 0) "oh " + unit[p] else "oh oh"
        return part(n / 100) + " " + part(n % 100)
    }

    /** inflect.ordinal(数字串)：23 → 23rd */
    fun ordinalDigits(d: String): String {
        val n = d.takeLast(2).toIntOrNull() ?: 0
        val suf = if (n % 100 in 11..13) "th" else when (n % 10) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }
        return d + suf
    }

    private val ordSuff = listOf("ty" to "tieth", "one" to "first", "two" to "second", "three" to "third", "five" to "fifth",
        "eight" to "eighth", "nine" to "ninth", "twelve" to "twelfth")

    /** inflect._sub_ord：最后一个词改序数 */
    fun ordinalWords(w: String): String {
        for ((a, b) in ordSuff) if (w.endsWith(a)) return w.dropLast(a.length) + b
        return w + "th"
    }

    /** number_to_words("22nd") → twenty-second（默认 andword=and） */
    fun wordsOfOrdinal(s: String): String = ordinalWords(cardinal(s.dropLast(2), "and"))
}

/** 上游 english.text_normalize + en_normalization/expend.normalize */
object EnNormalize {
    private val ordinalNumber = Regex("\\b([0-9]+)\\. ")
    private val commaNumber = Regex("([0-9][0-9,]+[0-9])")
    private val time = Regex("\\b([01]?[0-9]|2[0-3]):([0-5][0-9])\\b")
    private val measurement = Regex("\\b([0-9]+(\\.[0-9]+)?(m|km|km/h|ft|L|tbsp|tsp|h|min|s|°C|°F))\\b")
    private val poundsStart = Regex("£([0-9.,]*[0-9]+)")
    private val poundsEnd = Regex("([0-9.,]*[0-9]+)£")
    private val dollarsStart = Regex("\\$([0-9.,]*[0-9]+)")
    private val dollarsEnd = Regex("([(0-9.,]*[0-9]+)\\$")
    private val decimal = Regex("([0-9]+\\.\\s*[0-9]+)")
    private val fraction = Regex("([0-9]+/[0-9]+)")
    private val ordinal = Regex("[0-9]+(st|nd|rd|th)")
    private val number = Regex("[0-9]+")
    private const val SUP = "[⁰¹²³⁴⁵⁶⁷⁸⁹ˣʸⁿ]*"
    private const val OPERAND = "((-?)((\\d+)(\\.\\d+)?$SUP)|(\\.\\d+$SUP)|([A-Za-z]$SUP))"
    private val asmd = Regex("$OPERAND\\s+([+\\-×÷=])\\s+$OPERAND")
    private val integer = Regex("(?:^|\\s+)(-)(\\d+)")
    private val measureMap = mapOf("m" to listOf("meter", "meters"), "km" to listOf("kilometer", "kilometers"),
        "km/h" to listOf("kilometer per hour", "kilometers per hour"), "ft" to listOf("feet", "feet"), "L" to listOf("liter", "liters"),
        "tbsp" to listOf("tablespoon", "tablespoons"), "tsp" to listOf("teaspoon", "teaspoons"), "h" to listOf("hour", "hours"),
        "min" to listOf("minute", "minutes"), "s" to listOf("second", "seconds"), "°C" to listOf("degree celsius", "degrees celsius"),
        "°F" to listOf("degree fahrenheit", "degrees fahrenheit"))
    private val asmdMap = mapOf("+" to " plus ", "-" to " minus ", "×" to " times ", "÷" to " divided by ", "=" to " Equals ")
    private const val PUNCT = "!?…,.-"

    fun textNormalize(input: String): String {
        // 上游 rep_map 的键被 re.escape 当成字面量，实际只替换了。！？三个（；：，等由后面的字符过滤删掉）
        var t = input.replace("。", ".").replace("！", "!").replace("？", "?")
        t = normalize(t)
        return replaceConsecutivePunctuation(t)
    }

    fun replaceConsecutivePunctuation(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            sb.append(c)
            if (c in PUNCT || c.isWhitespace()) {
                var j = i + 1
                while (j < s.length && s[j] in PUNCT) j++
                i = if (j > i + 1) j else i + 1
            } else i++
        }
        return sb.toString()
    }

    private fun pyInt(s: String): Long = s.toLongOrNull() ?: Long.MAX_VALUE

    private fun expandMoney(match: String, one: String, many: String, sub1: String, subMany: String): String {
        val parts = match.split('.')
        if (parts.size > 2) return "$match ${many}"
        val a = if (parts[0].isNotEmpty()) parts[0].toBigInteger() else java.math.BigInteger.ZERO
        val b = if (parts.size > 1 && parts[1].isNotEmpty()) parts[1].padEnd(2, '0').toBigInteger() else java.math.BigInteger.ZERO
        val aU = if (a == java.math.BigInteger.ONE) one else many
        val bU = if (b == java.math.BigInteger.ONE) sub1 else subMany
        return when {
            a.signum() != 0 && b.signum() != 0 -> "$a $aU and $b $bU"
            a.signum() != 0 -> "$a $aU"
            b.signum() != 0 -> "$b $bU"
            else -> "zero $many"
        }
    }

    private fun expandNumber(d: String): String {
        val n = pyInt(d)
        return if (n in 1001..2999) {
            when {
                n == 2000L -> "two thousand"
                n in 2001..2009 -> "two thousand " + EnNum.cardinal((n % 100).toString(), "and")
                n % 100 == 0L -> EnNum.cardinal((n / 100).toString(), "and") + " hundred"
                else -> EnNum.year(n.toInt())
            }
        } else EnNum.cardinal(d, "")
    }

    fun normalize(input: String): String {
        var text = ordinalNumber.replace(input) { EnNum.ordinalDigits(it.groupValues[1]) + ", " }
        while (asmd.containsMatchIn(text)) text = asmd.replace(text) { m ->
            m.groupValues[1] + asmdMap.getValue(m.groupValues[8]) + m.groupValues[9]
        }
        text = integer.replace(text) { m -> (if (m.groupValues[1].isNotEmpty()) "negative " else "") + m.groupValues[2] }
        text = commaNumber.replace(text) { it.groupValues[1].replace(",", "") }
        text = time.replace(text) { m ->
            var h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt()
            val period = if (h < 12) "a.m." else "p.m."
            if (h > 12) h -= 12
            val hw = EnNum.cardinal(h.toString())
            if (mi == 0) "$hw o'clock $period" else "$hw ${EnNum.cardinal(mi.toString())} $period"
        }
        text = measurement.replace(text) { m ->
            val sign = m.groupValues[3]
            val num = pyInt(m.groupValues[1].replace(sign, "").replace(".", ""))
            val ptr = if (m.groups[2] == null && num == 1L) 0 else 1
            m.groupValues[1].replace(sign, " " + measureMap.getValue(sign)[ptr])
        }
        text = poundsStart.replace(text) { expandMoney(it.groupValues[1], "pound", "pounds", "penny", "pence") }
        text = poundsEnd.replace(text) { expandMoney(it.groupValues[1], "pound", "pounds", "penny", "pence") }
        text = dollarsStart.replace(text) { expandMoney(it.groupValues[1], "dollar", "dollars", "cent", "cents") }
        text = dollarsEnd.replace(text) { expandMoney(it.groupValues[1], "dollar", "dollars", "cent", "cents") }
        text = decimal.replace(text) { m ->
            val parts = m.groupValues[1].split('.')
            parts[0] + " point " + parts[1].map { c -> if (c == '.') "point" else c.toString() }.joinToString(" ")
        }
        text = fraction.replace(text) { m ->
            val (a, b) = m.value.split('/').map { pyInt(it) }
            val np = EnNum.cardinal(a.toString())
            when (b) {
                2L -> "$np " + if (a == 1L) "half" else "halves"
                1L -> np
                else -> "$np " + EnNum.ordinalWords(EnNum.cardinal(b.toString())) + if (a > 1) "s" else ""
            }
        }
        text = ordinal.replace(text) { EnNum.wordsOfOrdinal(it.value) }
        text = number.replace(text) { expandNumber(it.value) }
        // 去掉重音符号（NFD 后删 Mn 类字符）
        text = Normalizer.normalize(text, Normalizer.Form.NFD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
        text = text.replace("%", " percent")
        text = text.filter { it == ' ' || it in 'A'..'Z' || it in 'a'..'z' || it in "'.,?!-" }
        text = Regex("(?i)i\\.e\\.").replace(text, "that is")
        text = Regex("(?i)e\\.g\\.").replace(text, "for example")
        // 纯大写单词拆开：不在开头、前面不是空白的大写字母前加空格（按原串判断前一个字符）
        val sb = StringBuilder()
        for (i in text.indices) {
            val c = text[i]
            if (i > 0 && c in 'A'..'Z' && !text[i - 1].isWhitespace()) sb.append(' ')
            sb.append(c)
        }
        return sb.toString()
    }
}

/** nltk TweetTokenizer 在规范化后文本（只剩 [ A-Za-z'.,?!-]）上会用到的几种规则 */
object EnTokenizer {
    private val re = Regex(
        "[A-Za-z0-9]+(?:[.\\-][A-Za-z0-9]+){0,126}[.][A-Za-z]{2,13}\\b" +       // 裸域名（如 google.com）
            "|[A-Za-z](?:[A-Za-z]|['\\-_])+[A-Za-z]" +                          // 带 ' - _ 的词
            "|[+\\-]?[0-9]+[,/.:\\-][0-9]+[+\\-]?" +
            "|[A-Za-z0-9_]+" +
            "|\\.(?:\\s*\\.)+" +
            "|\\S")

    fun tokenize(text: String): List<String> = re.findAll(text).map { it.value }.toList()
}
