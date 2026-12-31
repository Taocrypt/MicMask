package micmask.core

/**
 * M5 跨段续写（2026-12-31）：长文分段合成时，第 n>0 段的提示 = 音色参考 + 前缀段（文字 + 生成的码；App 里是第 1 段），
 * 与上游建音色的提示格式相同（generator.py：文字段 = 参考文字 + 目标文字，后接参考码；见 [M5Engine.promptIds]），
 * 模型把「参考 + 前缀段」当成已经说过的话接着往下说，各段的音色都向前缀段看齐。
 * 前缀段的码是提示的一部分，解码时只当左上下文（[M5Engine.synthesize] 只送出新生成的帧），所以输出里不会重复它。
 * 沙盒对比（内置音色、5 段中文、CAM++）：逐段接上一段会累积漂移（音高逐段下降、段间最低相似度反而变差），
 * 所以 App 固定接第 1 段（见 TtsHub）；本对象只管拼提示。
 *
 * 前缀段太长时只取尾巴：从后往前按标点取整句 / 小句，帧数按可读字数比例切（文字与码只能近似对齐，
 * 所以只在小句边界切，且至少留 [MIN_TAIL_UNITS] 个字）；取不出合适的尾巴就整段不接（退回只用参考）。
 * 位置预算：提示 + [M5Engine.MAX_FRAMES] 帧不超过 [M5Engine.MAX_SEQUENCE]，超了也不接。
 */
object M5Continuation {
    /** 上一段最多接多少帧（12.5 帧/秒，200 帧 = 16 秒）：再长 prefill 变慢而音色收益不再增加 */
    const val MAX_PREV_FRAMES = 200
    /** 尾巴至少几个可读字（太短对齐误差占比大） */
    const val MIN_TAIL_UNITS = 6
    private const val PUNCT = "，。！？；：、,.!?;:…"

    /** 可读字数：标点和空白不算 */
    fun units(s: String): Int = s.count { !it.isWhitespace() && it !in PUNCT && it !in "“”‘’\"'《》（）()—-" }

    /** 两段文字相接：左边以字母数字结尾、右边以字母数字开头（英文）时加空格，其它直接接（与参考文字 + 目标文字的接法一致） */
    fun join(a: String, b: String): String {
        if (a.isEmpty() || b.isEmpty()) return a + b
        val l = a.last(); val r = b.first()
        fun latin(c: Char) = c.code < 0x3000 && !c.isWhitespace()
        return if (latin(l) && latin(r) && (r.isLetterOrDigit() || l in ".,!?;:")) "$a $b" else a + b
    }

    /**
     * 上一段可接的部分：(文字, 码[帧×16])。不超过 [maxFrames] 帧时整段；否则从后往前在标点后切出最长的、帧数不超过 [maxFrames] 的尾巴；
     * 切不出（没有标点、尾巴字数 < [MIN_TAIL_UNITS]）返回 null。
     */
    fun tail(prevText: String, prevCodes: IntArray, maxFrames: Int = MAX_PREV_FRAMES): Pair<String, IntArray>? {
        val cb = M5Engine.CODEBOOKS
        val text = prevText.trim()
        val frames = prevCodes.size / cb
        if (text.isEmpty() || frames == 0) return null
        if (frames <= maxFrames) return text to prevCodes
        val total = units(text).takeIf { it > 0 } ?: return null
        for (i in 0 until text.length - 1) {
            if (text[i] !in PUNCT || text[i + 1] in PUNCT) continue
            val t = text.substring(i + 1).trim()
            val u = units(t)
            if (u < MIN_TAIL_UNITS) return null
            val f = Math.round(frames.toDouble() * u / total).toInt()
            if (f in 1..maxFrames) return t to prevCodes.copyOfRange((frames - f) * cb, frames * cb)
        }
        return null
    }

    /** 续写用的「音色」：参考码 ++ 上一段（尾巴）的码，参考文字 ++ 上一段（尾巴）的文字 */
    fun voice(base: M5Engine.Voice, prevText: String, prevCodes: IntArray, maxFrames: Int = MAX_PREV_FRAMES): M5Engine.Voice? {
        val (t, c) = tail(prevText, prevCodes, maxFrames) ?: return null
        return M5Engine.Voice(base.codes + c, join(base.refText, t))
    }

    /** 提示长度 [promptLen]（token + 参考帧）还够生成满 [M5Engine.MAX_FRAMES] 帧 */
    fun fits(promptLen: Int): Boolean = promptLen + M5Engine.MAX_FRAMES <= M5Engine.MAX_SEQUENCE
}
