package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * G2PW 多音字消歧（可选模型）—— GPT-SoVITS 中文前端里 `text/g2pw/onnx_api.py` 的端侧移植。
 *
 * 来源与许可：算法与数据流照 GPT-SoVITS（MIT）`GPT_SoVITS/text/g2pw/`（其本身改自 PaddleSpeech / GitYCC g2pW，Apache-2.0）
 * 与 tuxKOH/GPT-SoViTs-android（GPL-3.0-or-later）的 G2pwOnnx 思路重写；MicMask 为 GPL-3.0-or-later。
 * 简繁转换按 opencc-python-reimplemented（Apache-2.0）的 s2tw 算法（每个词典取「最长、最左」匹配，分组内先词后字，再台湾异体字），
 * 词典数据来自 OpenCC（Apache-2.0）。模型是上游 G2PWModel 的 g2pW.onnx（bert-base-chinese 微调）做 int8 动态量化。
 *
 * 文件（随「GPT-SoVITS 多音字模型」包导入，缺了就不用，前端退回词典 + 首选读音）：
 *  - `g2pw.onnx`：输入 input_ids / token_type_ids / attention_mask [B,L]、phoneme_mask [N,1305]、char_ids [N]、position_ids [N]，输出 probs [N,1305]
 *  - `g2pw_meta.txt`：分节文本 `#poly`（字\t注音调，= POLYPHONIC_CHARS.txt）、`#bopomofo`（注音\t拼音）、
 *    `#st_phrases` / `#st_chars` / `#tw_variants`（OpenCC 词典，键\t值[ 值…]）
 *  - 词表用 TTS 资源里的 `bert_vocab.txt`（与 bert-base-chinese 逐行相同）
 *
 * 与上游一致的细节：句子先 s2tw 转繁体（长度不变才用）；只对多音字集合（去掉上游 non_polyphonic 里的 19 个字）跑模型；
 * 送模型的文本裁到「首个多音字左 16 字 ~ 末个多音字右 16 字」；同一文本只跑一次 BERT（input_ids 批大小 1，查询字批量）；
 * 输出注音 → 拼音 + 调（tone3，如 hang2）。
 */
class G2pw private constructor(
    private val vocab: Map<String, Int>,
    private val meta: Meta,
) : AutoCloseable, TextFrontend.PolyphonePredictor {

    class Meta(
        /** 排序后的标签（注音+调），下标即输出列 */
        val labels: List<String>,
        /** 字 → 可选标签下标 */
        val char2phonemes: Map<Char, IntArray>,
        /** 字 → char_ids（排序后字表里的下标） */
        val char2id: Map<Char, Int>,
        val polyphonic: Set<Char>,
        val bopomofo: Map<String, String>,
        val s2tw: OpenCcS2tw,
    )

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null

    companion object {
        const val MODEL = "g2pw.onnx"
        const val META = "g2pw_meta.txt"
        val FILES = listOf(MODEL, META)
        const val CONTEXT = 16
        private const val MAX_LEN = 512
        /** 上游 non_polyphonic：这些字即使在多音字表里也不跑模型 */
        private const val NON_POLYPHONIC = "一不和咋嗲剖差攢倒難奔勁拗肖瘙誒泊听噢"

        fun present(dir: File): Boolean = FILES.all { File(dir, it).let { f -> f.isFile && f.length() > 16 } }

        fun parseMeta(text: String): Meta {
            val sec = HashMap<String, ArrayList<String>>()
            var cur = ArrayList<String>()
            for (raw in text.split('\n')) {
                val l = raw.trimEnd('\r')
                if (l.startsWith("#")) { cur = sec.getOrPut(l.substring(1).trim()) { ArrayList() }; continue }
                if (l.isNotEmpty()) cur.add(l)
            }
            val poly = (sec["poly"] ?: emptyList<String>()).mapNotNull { l ->
                val p = l.split('\t'); if (p.size == 2 && p[0].length == 1) p[0][0] to p[1] else null
            }
            val labels = poly.map { it.second }.toSortedSet().toList()
            val labelIdx = HashMap<String, Int>().also { m -> labels.forEachIndexed { i, s -> m[s] = i } }
            val c2p = LinkedHashMap<Char, ArrayList<Int>>()
            for ((c, ph) in poly) c2p.getOrPut(c) { ArrayList() }.add(labelIdx.getValue(ph))
            val chars = c2p.keys.sorted()
            val char2id = HashMap<Char, Int>().also { m -> chars.forEachIndexed { i, c -> m[c] = i } }
            val polyphonic = HashSet(chars).also { s -> for (c in NON_POLYPHONIC) s.remove(c) }
            val bopo = HashMap<String, String>()
            for (l in sec["bopomofo"] ?: emptyList<String>()) { val p = l.split('\t'); if (p.size == 2) bopo[p[0]] = p[1] }
            fun dict(name: String) = OpenCcS2tw.Dict.of(sec[name] ?: emptyList())
            return Meta(labels, c2p.mapValues { it.value.toIntArray() }, char2id, polyphonic, bopo,
                OpenCcS2tw(listOf(dict("st_phrases"), dict("st_chars")), listOf(dict("tw_variants"))))
        }

        /** bert_vocab.txt：行号即 id */
        fun readVocab(f: File): Map<String, Int> {
            val m = HashMap<String, Int>(32768)
            var i = 0
            f.forEachLine(Charsets.UTF_8) { m[it.trimEnd('\r')] = i; i++ }
            return m
        }

        /** 只解析数据、不开 ORT 会话（单测 / 预处理对拍用） */
        fun dataOnly(metaFile: File, vocabFile: File): G2pw =
            G2pw(readVocab(vocabFile), parseMeta(metaFile.readText(Charsets.UTF_8)))

        fun open(dir: File, vocabFile: File, threads: Int = 2, opts: OrtSession.SessionOptions? = null): G2pw {
            val g = dataOnly(File(dir, META), vocabFile)
            val env = OrtEnvironment.getEnvironment()
            val o = opts ?: OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads.coerceIn(1, 4))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            g.env = env
            g.session = env.createSession(File(dir, MODEL).absolutePath, o)
            return g
        }
    }

    val labelCount: Int get() = meta.labels.size

    /** 一次模型查询（同一段文本里的一个多音字） */
    class Query(val sentIdx: Int, val charIdx: Int, val textForModel: String, val queryInText: Int)

    /** 模型输入（同一文本的查询共享 input_ids） */
    class Batch(val text: String, val inputIds: LongArray, val queries: List<Query>, val positionIds: LongArray, val charIds: LongArray)

    /** 繁体化（长度不变才用转换结果） */
    fun toTraditional(s: String): String {
        val t = meta.s2tw.convert(s)
        return if (t.length == s.length) t else s
    }

    /** 上游 _prepare_data + prepare_onnx_input：按文本分组 */
    fun prepare(sentences: List<String>): List<Batch> {
        val qs = ArrayList<Query>()
        for ((si, sent) in sentences.withIndex()) {
            val tr = toTraditional(sent)
            val idx = tr.indices.filter { tr[it] in meta.polyphonic }
            if (idx.isEmpty()) continue
            val left = maxOf(0, idx.first() - CONTEXT)
            val right = minOf(tr.length, idx.last() + CONTEXT + 1)
            val sub = tr.substring(left, right)
            for (i in idx) qs += Query(si, i, sub, i - left)
        }
        val groups = LinkedHashMap<String, ArrayList<Query>>()
        for (q in qs) groups.getOrPut(q.textForModel) { ArrayList() }.add(q)
        val out = ArrayList<Batch>()
        for ((text, list) in groups) {
            val low = lowerAscii(text)
            val tk = tokenize(low)
            var tokens = tk.first; var t2t = tk.second
            var startTok = 0
            // 超长（>510 token）时以第一个查询为中心截一窗（上游逐查询截，端侧文本已按标点切短，基本走不到）
            if (tokens.size > MAX_LEN - 2) {
                val center = t2t[list[0].queryInText] ?: 0
                startTok = (center - (MAX_LEN - 2) / 2).coerceIn(0, tokens.size - (MAX_LEN - 2))
                tokens = tokens.subList(startTok, startTok + MAX_LEN - 2)
            }
            val ids = LongArray(tokens.size + 2)
            ids[0] = (vocab["[CLS]"] ?: 101).toLong()
            for (i in tokens.indices) ids[i + 1] = (vocab[tokens[i]] ?: vocab["[UNK]"] ?: 100).toLong()
            ids[ids.size - 1] = (vocab["[SEP]"] ?: 102).toLong()
            val keep = list.filter { q -> val p = t2t[q.queryInText]; p != null && p - startTok in tokens.indices }
            if (keep.isEmpty()) continue
            out += Batch(text, ids, keep,
                LongArray(keep.size) { (t2t[keep[it].queryInText]!! - startTok + 1).toLong() },
                LongArray(keep.size) { (meta.char2id[text[keep[it].queryInText]] ?: 0).toLong() })
        }
        return out
    }

    /**
     * 逐句预测：返回每句一个数组（与句子等长），多音字位置是 tone3 拼音（如 "hang2"），其余为 null。
     */
    override fun predict(sentences: List<String>): List<Array<String?>> {
        val res = sentences.map { arrayOfNulls<String>(it.length) }
        val s = session ?: return res
        val e = env ?: return res
        for (b in prepare(sentences)) {
            val n = b.queries.size
            val l = b.inputIds.size.toLong()
            val nl = meta.labels.size
            val mask = FloatArray(n * nl)
            for ((k, q) in b.queries.withIndex()) {
                val c = b.text[q.queryInText]
                for (j in meta.char2phonemes[c] ?: IntArray(0)) mask[k * nl + j] = 1f
            }
            val tensors = ArrayList<OnnxTensor>()
            fun i64(a: LongArray, shape: LongArray) = OnnxTensor.createTensor(e, LongBuffer.wrap(a), shape).also { tensors += it }
            try {
                val inputs = mapOf(
                    "input_ids" to i64(b.inputIds, longArrayOf(1, l)),
                    "token_type_ids" to i64(LongArray(b.inputIds.size), longArrayOf(1, l)),
                    "attention_mask" to i64(LongArray(b.inputIds.size) { 1L }, longArrayOf(1, l)),
                    "phoneme_mask" to OnnxTensor.createTensor(e, FloatBuffer.wrap(mask), longArrayOf(n.toLong(), nl.toLong())).also { tensors += it },
                    "char_ids" to i64(b.charIds, longArrayOf(n.toLong())),
                    "position_ids" to i64(b.positionIds, longArrayOf(n.toLong())),
                )
                s.run(inputs).use { outs ->
                    val t = outs.get(0) as OnnxTensor
                    val fb = t.floatBuffer
                    val probs = FloatArray(fb.remaining()); fb.get(probs)
                    for ((k, q) in b.queries.withIndex()) {
                        var bi = 0; var bv = Float.NEGATIVE_INFINITY
                        for (j in 0 until nl) { val v = probs[k * nl + j]; if (v > bv) { bv = v; bi = j } }
                        res[q.sentIdx][q.charIdx] = toPinyin(meta.labels[bi])
                    }
                }
            } finally { tensors.forEach { it.close() } }
        }
        return res
    }

    /** 注音+调 → 拼音+调；查不到返回 null（上游同样打印警告后返回 None） */
    fun toPinyin(bopomofoTone: String): String? {
        if (bopomofoTone.isEmpty()) return null
        val tone = bopomofoTone.last()
        if (tone !in '1'..'5') return null
        val c = meta.bopomofo[bopomofoTone.dropLast(1)] ?: return null
        return c + tone
    }

    private fun lowerAscii(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) sb.append(if (c in 'A'..'Z') c + 32 else c)
        return sb.toString()
    }

    /**
     * 上游 tokenize_and_map：空格不出 token；连续 [a-zA-Z0-9] 作一个词走 WordPiece；其余每字单独查词表，查不到记 [UNK]。
     * 返回 token 列表与「字 → token 下标」（空格为 null）。
     */
    fun tokenize(text: String): Pair<List<String>, Array<Int?>> {
        val tokens = ArrayList<String>()
        val t2t = arrayOfNulls<Int>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == ' ') { i++; continue }
            if (isAlnum(c)) {
                var j = i + 1
                while (j < text.length && isAlnum(text[j])) j++
                val pieces = wordPiece(text.substring(i, j))
                var pos = i
                for (p in pieces) {
                    val len = if (p == "[UNK]") j - pos else p.removePrefix("##").length
                    for (k in pos until minOf(j, pos + len)) t2t[k] = tokens.size
                    tokens += p; pos += len
                }
                i = j; continue
            }
            // 单字：BertTokenizer 对空白 / 控制字符给出空列表 → 上游记 [UNK]
            val tok = if (Character.isWhitespace(c) || Character.isISOControl(c)) "[UNK]"
                else if (vocab.containsKey(c.toString())) c.toString() else "[UNK]"
            t2t[i] = tokens.size; tokens += tok; i++
        }
        return tokens to t2t
    }

    private fun isAlnum(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    /** 贪心最长匹配 WordPiece；任一片段查不到则整词 [UNK] */
    private fun wordPiece(w: String): List<String> {
        if (w.length > 100) return listOf("[UNK]")
        val out = ArrayList<String>()
        var start = 0
        while (start < w.length) {
            var end = w.length; var cur: String? = null
            while (start < end) {
                val sub = (if (start > 0) "##" else "") + w.substring(start, end)
                if (vocab.containsKey(sub)) { cur = sub; break }
                end--
            }
            if (cur == null) return listOf("[UNK]")
            out += cur; start = end
        }
        return out
    }

    override fun close() {
        runCatching { session?.close() }
        session = null
    }
}

/**
 * OpenCC s2tw（简体 → 台湾正体）按 opencc-python-reimplemented 的算法：
 * 转换链每一步是一组词典；对每个待处理片段找「最长、同长取最左」的命中，命中部分定稿，两侧片段继续用同一词典找，
 * 一个词典处理完后剩下的未命中片段再交给组内下一个词典；一步结束后拼接，交给下一步。多个候选取第一个。
 * 外层先按 OpenCC 的句子分隔符切开（分隔符原样保留）。
 */
class OpenCcS2tw(private val groups: List<List<Dict>>) {
    constructor(step1: List<Dict>, step2: List<Dict>) : this(listOf(step1, step2))

    class Dict(val map: Map<String, String>, val maxLen: Int, val minLen: Int) {
        companion object {
            fun of(lines: List<String>): Dict {
                val m = HashMap<String, String>(lines.size * 2)
                var mx = 1; var mn = 1000
                for (l in lines) {
                    val p = l.split('\t'); if (p.size != 2 || p[0].isEmpty()) continue
                    m[p[0]] = p[1].substringBefore(' ')
                    mx = maxOf(mx, p[0].length); mn = minOf(mn, p[0].length)
                }
                if (m.isEmpty()) mn = 1
                return Dict(m, mx, mn)
            }
        }
    }

    private val seps: Set<String> = setOf("-", ",", ".", "?", "!", "*", "　", "，", "。", "、", "；", "：", "？", "！", "…", "“", "”", "‘", "’",
        "『", "』", "「", "」", "﹁", "﹂", "—", "－", "（", "）", "《", "》", "〈", "〉", "～", "．", "／", "＼", "︒", "︑", "︔", "︓", "︿", "﹀",
        "︹", "︺", "︙", "︐", "［", "﹇", "］", "﹈", "︕", "︖", "︰", "︳", "︴", "︽", "︾", "︵", "︶", "｛", "︷", "｝", "︸", "﹃", "﹄", "【", "︻", "】", "︼")

    fun convert(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0; var start = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isWhitespace(c) || c.toString() in seps) {
                if (start < i) sb.append(convertPiece(s.substring(start, i)))
                sb.append(c); i++; start = i
            } else i++
        }
        if (start < s.length) sb.append(convertPiece(s.substring(start)))
        return sb.toString()
    }

    private class Node(var value: String, var hint: Int?) { var left: Node? = null; var right: Node? = null }

    private fun convertPiece(piece: String): String {
        var str = piece
        for (group in groups) {
            val root = Node(str, null)
            var working = arrayListOf(root)
            var unmatched = ArrayList<Node>()
            for (d in group) {
                while (working.isNotEmpty()) {
                    val cur = working.removeAt(working.size - 1)
                    val m = findMatch(cur.value, d, cur.hint)
                    if (m != null) {
                        val (value, l, r, testLen) = m
                        cur.value = value; cur.hint = null
                        if (l != null) Node(l, testLen).also { working.add(it); cur.left = it }
                        if (r != null) Node(r, testLen).also { working.add(it); cur.right = it }
                        markMatched(cur)
                    } else { unmatched.add(cur); cur.hint = null }
                }
                val t = working; working = unmatched; unmatched = t
            }
            str = inorder(root)
        }
        return str
    }

    // 命中节点不会再被处理（不在工作栈里），无需额外标记；保留函数便于阅读
    private fun markMatched(@Suppress("UNUSED_PARAMETER") n: Node) {}

    private data class Match(val value: String, val left: String?, val right: String?, val testLen: Int)

    private fun findMatch(s: String, d: Dict, hint: Int?): Match? {
        var testLen = minOf(s.length, d.maxLen)
        if (hint != null && hint > 0) testLen = minOf(testLen, hint)
        while (testLen >= d.minLen && testLen > 0) {
            for (i in 0..s.length - testLen) {
                val sub = s.substring(i, i + testLen)
                val v = d.map[sub]
                if (v != null) return Match(v, if (i > 0) s.substring(0, i) else null,
                    if (i + testLen < s.length) s.substring(i + testLen) else null, testLen)
            }
            testLen--
        }
        return null
    }

    private fun inorder(root: Node): String {
        val sb = StringBuilder()
        val stack = ArrayList<Node>()
        var cur: Node? = root
        while (true) {
            while (cur != null) { stack.add(cur); cur = cur.left }
            if (stack.isEmpty()) break
            val n = stack.removeAt(stack.size - 1)
            sb.append(n.value); cur = n.right
        }
        return sb.toString()
    }
}
