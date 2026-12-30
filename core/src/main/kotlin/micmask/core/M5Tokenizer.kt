package micmask.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.regex.Pattern

/**
 * M5-TTS 的 Llama-3 字节级 BPE 分词器（只编码），读 M5 Lite 的 tokenizer.bin（M5TK1 二进制，大端）。
 * 按 HuggingFace tokenizers 对官方 tokenizer.json 的行为独立实现（未参照上游 Android 代码）：
 *  1. 先按 added tokens（`<​|caption_begin|>` 等特殊词）整词切开，最长优先，不做规范化；
 *  2. 其余文本不做规范化 → Llama-3 预分词正则（Isolated）→ 字节转成单字节 token；
 *  3. ignore_merges：整个片段本身就在词表里时直接取它；否则按 merges 排名合并；
 *  4. 首尾加 BOS / EOS（TemplateProcessing）。
 *
 * M5TK1 布局（由文件本身和 tokenizer.json 逐项核对得出，见 notes / tools/m5_fixture.py）：
 * `"M5TK1" | i32 bos | i32 eos | str 预分词正则 | i32 nVocab {str token, i32 id}* | 256 × {i32 字符码, i32 id}（下标 = 字节）|
 *  i32 nMerges {i32 左, i32 右, i32 合并结果}*（下标 = 排名）| i32 nAdded {str 内容, i32 id}*`，str = i32 字节数 + UTF-8。
 *
 * 正则：Android 的 java.util.regex 不支持 UNICODE_CHARACTER_CLASS，所以 \s 展开成 Unicode White_Space 显式字符集
 * （与 Rust 正则的 \s 相同），(?i:'s|…) 写成显式大小写（含 ſ，Unicode 大小写折叠里它等于 s）。
 */
class M5Tokenizer private constructor(
    val bos: Int,
    val eos: Int,
    /** 文件里记录的预分词正则（只用来核对是不是 Llama-3 那条） */
    val regex: String,
    private val vocab: HashMap<String, Int>,
    /** 字节 → 单字节 token id */
    private val byteIds: IntArray,
    /** 字节 → 词表里的可见字符（ignore_merges 查整片段用） */
    private val byteChars: CharArray,
    /** (左 id << 32 | 右 id) → (排名 << 32 | 合并结果 id) */
    private val merges: HashMap<Long, Long>,
    /** 特殊词内容 → id */
    val added: Map<String, Int>,
) {
    companion object {
        const val MAGIC = "M5TK1"
        /** 官方 tokenizer.json 的预分词正则（Llama-3） */
        const val LLAMA3_REGEX = "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}{1,3}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+"

        private const val WS = "\t\n\u000B\u000C\r\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000"
        private val PRE: Pattern = Pattern.compile(
            "'[sSſ]|'[tT]|'[rR][eE]|'[vV][eE]|'[mM]|'[lL][lL]|'[dD]" +
                "|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}{1,3}| ?[^$WS\\p{L}\\p{N}]+[\\r\\n]*" +
                "|[$WS]*[\\r\\n]+|[$WS]+(?![^$WS])|[$WS]+")

        fun load(file: File): M5Tokenizer = file.inputStream().use { read(it) }

        fun read(input: InputStream): M5Tokenizer {
            val d = DataInputStream(BufferedInputStream(input, 1 shl 16))
            fun str(): String { val n = d.readInt(); require(n in 0..(1 shl 20)) { "M5TK1 字符串长度异常：$n" }; return String(ByteArray(n).also { d.readFully(it) }, Charsets.UTF_8) }
            val magic = ByteArray(5).also { d.readFully(it) }
            require(String(magic, Charsets.US_ASCII) == MAGIC) { "不是 M5TK1 分词文件" }
            val bos = d.readInt(); val eos = d.readInt(); val regex = str()
            val nv = d.readInt(); require(nv in 1..1_000_000) { "词表大小异常：$nv" }
            val vocab = HashMap<String, Int>(nv * 2)
            repeat(nv) { val t = str(); vocab[t] = d.readInt() }
            val byteIds = IntArray(256); val byteChars = CharArray(256)
            for (b in 0 until 256) { byteChars[b] = d.readInt().toChar(); byteIds[b] = d.readInt() }
            val nm = d.readInt(); require(nm in 0..2_000_000) { "merges 数量异常：$nm" }
            val merges = HashMap<Long, Long>(nm * 2)
            for (r in 0 until nm) {
                val a = d.readInt(); val b = d.readInt(); val m = d.readInt()
                merges.putIfAbsent((a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL), (r.toLong() shl 32) or (m.toLong() and 0xFFFFFFFFL))
            }
            val na = d.readInt(); require(na in 0..100_000) { "特殊词数量异常：$na" }
            val added = LinkedHashMap<String, Int>(na * 2)
            repeat(na) { val t = str(); added[t] = d.readInt() }
            require(d.read() == -1) { "M5TK1 文件末尾有多余数据" }
            return M5Tokenizer(bos, eos, regex, vocab, byteIds, byteChars, merges, added)
        }
    }

    private val addedByFirst: Map<Char, List<String>> = added.keys.filter { it.isNotEmpty() }.groupBy { it[0] }
        .mapValues { e -> e.value.sortedByDescending { it.length } }
    private val cache = object : LinkedHashMap<String, IntArray>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, IntArray>?) = size > 4096
    }

    /** 特殊词 id：按去掉零宽空格后的名字找（`caption_begin` → `<​|caption_begin|>`） */
    fun special(name: String): Int {
        val want = "<|$name|>"
        return added.entries.firstOrNull { it.key.replace("\u200b", "") == want }?.value ?: error("分词器里没有特殊词 $name")
    }

    /** 特殊词的原文（含零宽空格），拼进提示词用 */
    fun specialText(name: String): String {
        val want = "<|$name|>"
        return added.keys.firstOrNull { it.replace("\u200b", "") == want } ?: error("分词器里没有特殊词 $name")
    }

    /** 编码并加 BOS / EOS（与 tokenizers 的 encode(text).ids 一致） */
    fun encode(text: String, addSpecial: Boolean = true): IntArray {
        val out = ArrayList<Int>(text.length + 2)
        if (addSpecial) out += bos
        var i = 0; var plain = 0
        while (i < text.length) {
            val hit = addedByFirst[text[i]]?.firstOrNull { text.startsWith(it, i) }
            if (hit == null) { i++; continue }
            if (plain < i) encodePlain(text.substring(plain, i), out)
            out += added.getValue(hit)
            i += hit.length; plain = i
        }
        if (plain < text.length) encodePlain(text.substring(plain), out)
        if (addSpecial) out += eos
        return out.toIntArray()
    }

    private fun encodePlain(s: String, out: MutableList<Int>) {
        val m = PRE.matcher(s)
        while (m.find()) {
            val piece = m.group()
            val ids = synchronized(cache) { cache[piece] } ?: bpe(piece).also { synchronized(cache) { cache[piece] = it } }
            for (id in ids) out += id
        }
    }

    private fun bpe(piece: String): IntArray {
        val bytes = piece.toByteArray(Charsets.UTF_8)
        // ignore_merges：整片段在词表里就直接用
        val sb = StringBuilder(bytes.size)
        for (b in bytes) sb.append(byteChars[b.toInt() and 0xFF])
        vocab[sb.toString()]?.let { return intArrayOf(it) }
        val word = ArrayList<Int>(bytes.size)
        for (b in bytes) word += byteIds[b.toInt() and 0xFF]
        while (word.size > 1) {
            var best = Long.MAX_VALUE; var at = -1
            for (k in 0 until word.size - 1) {
                val v = merges[(word[k].toLong() shl 32) or (word[k + 1].toLong() and 0xFFFFFFFFL)] ?: continue
                if (v < best) { best = v; at = k }   // 高 32 位是排名，比较整个 long 即按排名
            }
            if (at < 0) break
            val a = word[at]; val b = word[at + 1]; val merged = (best and 0xFFFFFFFFL).toInt()
            var k = 0
            while (k < word.size - 1) {
                if (word[k] == a && word[k + 1] == b) { word[k] = merged; word.removeAt(k + 1) }
                k++
            }
        }
        return word.toIntArray()
    }
}
