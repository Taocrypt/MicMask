package com.taocrypt.micmask

/**
 * 播放器卡片的歌词（纯 Kotlin，JVM 单测 LyricsTest）。
 * - [Lrc]：LRC 解析（[mm:ss.xx] 可多个时间标签、[offset:±ms]），没有时间轴的按纯文本（不同步，不滚动高亮）。
 * - [CarLyric]：车载 / 蓝牙歌词检测（播放器把当前句写进会话 TITLE / ARTIST / ALBUM / 副标题的做法，或扩展键直接给出当前句）。
 * - [EmbeddedLyrics]：从音频文件头部取内嵌歌词：ID3v2 USLT / SYLT、FLAC Vorbis comment LYRICS / UNSYNCEDLYRICS、MP4 ©lyr。
 */
/** [words]：增强 LRC 的逐字时间（`<mm:ss.xx>` 标签），每项 = 从 [text] 第 [LyricWord.at] 个字符起在 [LyricWord.ms] 开始唱；没有 = 空 */
data class LyricLine(val ms: Long, val text: String, val words: List<LyricWord> = emptyList())
data class LyricWord(val at: Int, val ms: Long)

/** [synced] = 有时间轴；[lines] 按时间排序（不同步时 ms 全为 -1） */
class Lyrics(val lines: List<LyricLine>, val synced: Boolean) {
    val isEmpty get() = lines.none { it.text.isNotBlank() }
    /** 当前句下标（同步歌词）；还没到第一句 = -1 */
    fun indexAt(ms: Long): Int {
        if (!synced || lines.isEmpty()) return -1
        var lo = 0; var hi = lines.size - 1; var ans = -1
        while (lo <= hi) { val m = (lo + hi) ushr 1; if (lines[m].ms <= ms) { ans = m; lo = m + 1 } else hi = m - 1 }
        return ans
    }
    /** 显示用的当前句：[indexAt] 落在空行（间奏 / 空时间戳行）时保持上一句非空行；前面都没有非空行 = -1 */
    fun shownAt(ms: Long): Int {
        var i = indexAt(ms)
        while (i >= 0 && lines[i].text.isBlank()) i--
        return i
    }
    /** [i] 之前 / 之后最近的非空行下标，没有 = -1 */
    fun prevText(i: Int): Int { var k = i - 1; while (k >= 0 && lines[k].text.isBlank()) k--; return k }
    fun nextText(i: Int): Int { var k = i + 1; while (k < lines.size && lines[k].text.isBlank()) k++; return if (k < lines.size) k else -1 }
    /**
     * 当前句 [i] 在 [ms] 时「划过」到第几个字符（可带小数，0..text.length；给歌词划过高亮用）。
     * 有逐字时间按字；没有就按本句开始到下一句开始线性推进（最后一句按 4 秒）。不同步歌词 / 下标不对 = -1。
     */
    fun sweepChars(i: Int, ms: Long): Float {
        if (!synced) return -1f
        val l = lines.getOrNull(i) ?: return -1f
        val n = l.text.length
        if (n == 0) return 0f
        val nextMs = lines.getOrNull(i + 1)?.ms ?: (l.ms + 4000)
        if (l.words.isNotEmpty()) {
            var k = -1
            for (j in l.words.indices) if (l.words[j].ms <= ms) k = j else break
            if (k < 0) return 0f
            val w = l.words[k]
            val endAt = l.words.getOrNull(k + 1)?.at ?: n
            val endMs = l.words.getOrNull(k + 1)?.ms ?: maxOf(nextMs, w.ms + 1)
            val f = ((ms - w.ms).toFloat() / (endMs - w.ms).coerceAtLeast(1)).coerceIn(0f, 1f)
            return (w.at + f * (endAt - w.at)).coerceIn(0f, n.toFloat())
        }
        val f = ((ms - l.ms).toFloat() / (nextMs - l.ms).coerceAtLeast(1)).coerceIn(0f, 1f)
        return f * n
    }
    fun toLrc(): String = if (!synced) lines.joinToString("\n") { it.text } else lines.joinToString("\n") { l ->
        val t = l.ms.coerceAtLeast(0); "[%02d:%02d.%02d]%s".format(t / 60000, t / 1000 % 60, t % 1000 / 10, l.text) }
}

object Lrc {
    private val TAG = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val WTAG = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val META = Regex("""^\[(ar|ti|al|by|re|ve|length|au|la|id|#):.*]$""", RegexOption.IGNORE_CASE)

    private fun ms(m: MatchResult): Long {
        val f = m.groupValues[3]; val frac = when (f.length) { 0 -> 0L; 1 -> f.toLong() * 100; 2 -> f.toLong() * 10; else -> f.take(3).toLong() }
        return m.groupValues[1].toLong() * 60000 + m.groupValues[2].toLong() * 1000 + frac
    }
    /** 去掉增强 LRC 的 `<mm:ss.xx>` 逐字标签，记下每段开始的字符位置与时间 */
    private fun words(body: String, off: Long): Pair<String, List<LyricWord>> {
        if (!body.contains('<')) return body to emptyList()
        val sb = StringBuilder(); val w = ArrayList<LyricWord>(); var i = 0
        for (m in WTAG.findAll(body)) {
            sb.append(body, i, m.range.first); i = m.range.last + 1
            val t = (ms(m) - off).coerceAtLeast(0)
            if (w.isNotEmpty() && w.last().at == sb.length) w[w.size - 1] = LyricWord(sb.length, t) else w += LyricWord(sb.length, t)
        }
        sb.append(body, i, body.length)
        val text = sb.toString()
        // 末尾的结束标签（指向串尾）只表示最后一个字唱完，不算一段
        val ws = w.filter { it.at < text.length }
        val lead = text.length - text.trimStart().length
        return text.trim() to ws.map { LyricWord((it.at - lead).coerceAtLeast(0), it.ms) }
    }

    fun parse(text: String): Lyrics {
        val src = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
        val off = OFFSET.find(src)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val out = ArrayList<LyricLine>(); val plain = ArrayList<String>()
        var anyTag = false
        for (raw in src.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) { plain += ""; continue }
            if (META.matches(line) || OFFSET.matches(line)) continue
            var i = 0; val ts = ArrayList<Long>()
            while (true) {
                val m = TAG.find(line, i) ?: break
                if (m.range.first != i) break
                val mm = m.groupValues[1].toLong(); val ss = m.groupValues[2].toLong()
                val f = m.groupValues[3]; val frac = when (f.length) { 0 -> 0L; 1 -> f.toLong() * 100; 2 -> f.toLong() * 10; else -> f.take(3).toLong() }
                ts += mm * 60000 + ss * 1000 + frac
                i = m.range.last + 1
            }
            val (body, words) = words(line.substring(i).trim(), off)
            if (ts.isEmpty()) plain += line else { anyTag = true; for (t in ts) out += LyricLine((t - off).coerceAtLeast(0), body, words) }
        }
        if (anyTag) { out.sortBy { it.ms }; return Lyrics(out, true) }
        // 纯文本：去掉首尾空行
        val p = plain.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        return Lyrics(p.map { LyricLine(-1, it) }, false)
    }
}

/**
 * 车载 / 蓝牙歌词检测（启发式，未经各播放器真机验证）：网易云、QQ 音乐、酷狗、汽水音乐等打开「车载 / 蓝牙歌词」后，把当前句写进会话的
 * TITLE（多数），也有写进 ARTIST、ALBUM 或 DISPLAY_SUBTITLE 的。逐个字段看：播放中某个字段 60 s 内变了 ≥ 3 次、相邻两次间隔 1–[MAX_GAP_MS]
 * （像逐句换），且 TITLE / ARTIST / ALBUM 里其它字段这段时间没变 → 认定这个字段是歌词，之后它每变一次就是新的一句。
 *
 * 状态按包名分开保存（cd1c4f1 真机：悬浮窗仍在三行与「歌词 · 歌名」单行之间跳，暂停再播放能恢复）：
 * - 别的包名的一帧（getSessions 一时返回 0 个会话、掉到 dumpsys 读到 telecom 等）不再清掉当前播放器的识别状态；
 * - 全空的一帧（标题 / 歌手 / 专辑都没有）不改任何状态；
 * - 换歌（包名不变、队列 id / 时长变，或歌词字段以外两个字段同时变）只清这首歌的句子和计数，**歌词模式保持**；
 * - 暂停中歌词字段变了不当成一句（有的播放器暂停时把真歌名写回 TITLE）。
 * 退出只有一种：歌词模式下累计播放 [EXIT_QUIET_MS] 歌词字段一次都没变（可能用户关了车载歌词）。
 * 同一个播放器认出过歌词字段后记住（[hint]，可由调用方持久化），之后该字段变 1 次就进入。
 *
 * 歌名行永远不放歌词：[realTitle] 在歌词在 TITLE、或 TITLE 这首歌里已变过（疑似歌词、还没凑够次数）时，取 DISPLAY_TITLE（与当前 TITLE 不同且非空）
 * → 队列当前项标题（同上）→ 这首歌第一次出现时的 TITLE；否则就是 TITLE。歌词在 ARTIST 时歌手取这首歌第一次的值。
 * 播放器直接给出当前句（会话元数据里名字含 lyric 的扩展键，单行）时用 [external]，不必猜。
 */
class CarLyric(
    /** 识别进入 / 退出等事件（同一原因 [LOG_GAP_MS] 内只记一次）；null = 不记 */
    var log: ((String) -> Unit)? = null,
) {
    class In(val pkg: String, val title: String, val artist: String, val album: String, val displayTitle: String, val displaySubtitle: String,
             val durMs: Long, val playing: Boolean, val queueId: Long, val queueTitle: String, val nowMs: Long)

    private class St {
        var kQ = -1L; var kDur = 0L
        val first = Array(F_N) { "" }
        val last = Array(F_N) { "" }
        val lastChange = LongArray(F_N)
        val changes = Array(F_N) { ArrayDeque<Long>() }
        val recent = Array(F_N) { ArrayList<String>() }
        /** 这首歌里 TITLE 第一次变化前，原值停留了多久（逐句歌词通常 < 45 s；换歌是整首歌长） */
        var firstGap = Long.MAX_VALUE
        var lyricField = -1; var ext = false
        val history = ArrayList<String>()
        var lastNow = -1L
        /** 歌词模式下累计播放而歌词字段没变的毫秒数 */
        var quietMs = 0L
    }
    private val states = HashMap<String, St>()
    private var curPkg = ""
    private fun st(): St? = states[curPkg]

    /** 每个播放器（包名）认出过的歌词字段：之后只要这个字段变 1 次就进入歌词模式 */
    val hint = HashMap<String, Int>()
    /** 认定为歌词的字段（[F_TITLE] 等），-1 = 不是歌词模式（当前播放器） */
    val lyricField: Int get() = st()?.lyricField ?: -1
    val active: Boolean get() = st()?.let { it.lyricField >= 0 || it.ext } ?: false
    /** 歌词模式下保留的最近几句（最后一项 = 当前句；当前播放器） */
    val history: List<String> get() = st()?.history ?: emptyList()
    /** 收到过的句数（每来一句 +1，界面据此判断「换下一句」做滚动过渡） */
    var seq = 0; private set
    var realTitle = ""; private set
    var realArtist = ""; private set

    private val logAt = HashMap<String, Long>()
    private fun note(key: String, now: Long, msg: () -> String) {
        val l = log ?: return
        val t = logAt[key]
        if (t != null && now - t < LOG_GAP_MS) return
        logAt[key] = now; l(msg())
    }

    private fun vals(i: In) = arrayOf(i.title, i.artist, i.album, i.displaySubtitle)

    /** 同一播放器里是否换了一首（队列 id / 时长，读不到的值不参与比较） */
    private fun newSong(s: St, i: In): Boolean =
        (i.queueId >= 0 && s.kQ >= 0 && i.queueId != s.kQ) || (i.durMs > 0 && s.kDur > 0 && kotlin.math.abs(i.durMs - s.kDur) > 1500)

    /** 换歌：清这首歌的句子与计数，歌词模式与外部歌词标记保持 */
    private fun songReset(s: St, i: In, v: Array<String>, now: Long) {
        s.kQ = i.queueId; s.kDur = i.durMs; s.history.clear(); s.quietMs = 0; s.firstGap = Long.MAX_VALUE
        for (f in 0 until F_N) { s.first[f] = v[f]; s.last[f] = v[f]; s.lastChange[f] = now; s.changes[f].clear(); s.recent[f].clear() }
    }

    private fun blank(i: In) = i.title.isBlank() && i.artist.isBlank() && i.album.isBlank()

    /** 每次读到快照调用；返回是否处于歌词模式 */
    fun feed(i: In): Boolean {
        if (blank(i)) return active          // 全空的一帧：不改状态（显示由调用方决定）
        val v = vals(i); val now = i.nowMs
        val fresh = !states.containsKey(i.pkg)
        val s = states.getOrPut(i.pkg) { St() }
        if (i.pkg != curPkg) {
            if (curPkg.isNotEmpty()) note("pkg|${i.pkg}", now) { "车载歌词：播放器 $curPkg → ${i.pkg}（各自的识别状态保留，${i.pkg} ${if (s.lyricField >= 0) "沿用歌词模式（${FN[s.lyricField]}）" else "未在歌词模式"}）" }
            curPkg = i.pkg
        }
        val dt = if (s.lastNow in 0..now) minOf(now - s.lastNow, 3000L) else 0L
        s.lastNow = now
        if (fresh) songReset(s, i, v, now)
        else {
            if (s.kQ < 0 && i.queueId >= 0) s.kQ = i.queueId
            if (s.kDur <= 0 && i.durMs > 0) s.kDur = i.durMs
            val changed = (0 until F_N).filter { v[it] != s.last[it] }
            val twoFields = changed.count { it != s.lyricField && (it == F_TITLE || it == F_ARTIST || it == F_ALBUM) } >= 2
            if (newSong(s, i) || (twoFields && !s.ext)) {
                songReset(s, i, v, now)
                if (s.lyricField >= 0) note("song|${i.pkg}", now) { "车载歌词：${i.pkg} 换歌（${if (twoFields) "两个非歌词字段同时变" else "队列 / 时长变"}），保持歌词模式（${FN[s.lyricField]}）" }
            } else for (f in changed) {
                val gap = now - s.lastChange[f]
                if (i.playing && gap >= 1000) { if (f == F_TITLE && s.changes[f].isEmpty()) s.firstGap = gap; s.changes[f].addLast(now) }
                s.lastChange[f] = now; s.last[f] = v[f]
                if (i.playing) { s.recent[f] += v[f]; while (s.recent[f].size > 6) s.recent[f].removeAt(0) }
                if (f == s.lyricField) { s.quietMs = 0; if (i.playing) push(s, v[f]) }
            }
        }
        for (f in 0 until F_N) while (s.changes[f].isNotEmpty() && now - s.changes[f].first() > 60_000) s.changes[f].removeFirst()
        if (s.lyricField >= 0 && i.playing) {
            s.quietMs += dt
            if (s.quietMs >= EXIT_QUIET_MS) {
                val f = s.lyricField
                s.lyricField = -1; s.history.clear(); s.quietMs = 0; hint.remove(i.pkg)
                note("exit|${i.pkg}", now) { "车载歌词：${i.pkg} 退出歌词模式（播放 ${EXIT_QUIET_MS / 1000} s ${FN[f]} 一次都没变，可能关了车载歌词）" }
            }
        }
        if (s.lyricField < 0 && !s.ext) {
            val h = hint[i.pkg]
            val f = ORDER.firstOrNull { cand(s, it, if (it == h) 1 else 3) }
            if (f != null) {
                s.lyricField = f; hint[i.pkg] = f; s.history.clear(); s.quietMs = 0
                // 记住过的字段只变了 1 次就进入：这首歌开头那一帧多半是真歌名，不当歌词（recent 只收变化后的值）
                for (t in s.recent[f]) push(s, t)
                note("enter|${i.pkg}", now) { "车载歌词：${i.pkg} 进入歌词模式（${FN[f]}，${if (f == h) "记住过的字段变了 1 次" else "播放中逐句变 ${s.changes[f].size} 次"}）" }
            }
        }
        realTitle = titleOf(s, i)
        realArtist = if (s.lyricField == F_ARTIST) s.first[F_ARTIST] else i.artist
        return active
    }

    /** 字段 [f] 像歌词：最近 [need] 次变化相邻间隔都在 1–[MAX_GAP_MS]，且这段时间 TITLE / ARTIST / ALBUM 里别的字段没变 */
    private fun cand(s: St, f: Int, need: Int): Boolean {
        val c = s.changes[f]
        if (c.size < need) return false
        val from = c[c.size - need]
        for (k in c.size - need + 1 until c.size) if (c[k] - c[k - 1] > MAX_GAP_MS) return false
        for (o in intArrayOf(F_TITLE, F_ARTIST, F_ALBUM)) if (o != f && s.lastChange[o] >= from && s.last[o] != s.first[o]) return false
        return true
    }

    /** 歌名行：只放真实歌名（见类说明） */
    private fun titleOf(s: St, i: In): String {
        val c = s.changes[F_TITLE]
        // 疑似（还没凑够次数）：记住过 TITLE 是歌词且这首歌里 TITLE 变过；或最近两次变化相隔不超过 MAX_GAP_MS；
        // 或只变了 1 次、原标题只停留了不到 FIRST_GAP_MS 且离现在不超过 MAX_GAP_MS（像逐句换，不像换歌）
        val suspect = s.lyricField < 0 && !s.ext && i.title != s.first[F_TITLE] && c.isNotEmpty() &&
            (hint[i.pkg] == F_TITLE || (c.size >= 2 && c[c.size - 1] - c[c.size - 2] <= MAX_GAP_MS) ||
                (c.size == 1 && s.firstGap <= FIRST_GAP_MS && i.nowMs - c.last() <= MAX_GAP_MS))
        val lyricInTitle = s.lyricField == F_TITLE || suspect
        if (!lyricInTitle) return i.title
        return when {
            i.displayTitle.isNotBlank() && i.displayTitle != i.title -> i.displayTitle
            i.queueTitle.isNotBlank() && i.queueTitle != i.title -> i.queueTitle
            s.first[F_TITLE].isNotBlank() -> s.first[F_TITLE]
            else -> i.title
        }
    }

    /** 播放器直接给出的当前句（单行）；空 = 没有 */
    fun external(line: String, i: In): Boolean {
        val s = states.getOrPut(i.pkg) { St().also { st0 -> songReset(st0, i, vals(i), i.nowMs) } }
        curPkg = i.pkg
        if (!s.ext) note("ext|${i.pkg}", i.nowMs) { "车载歌词：${i.pkg} 会话扩展键直接给出当前句" }
        s.ext = true
        if (s.history.lastOrNull() != line) push(s, line)
        realTitle = i.title; realArtist = i.artist
        return true
    }

    private fun push(s: St, t: String) { if (t.isBlank()) return; s.history += t; seq++; while (s.history.size > 6) s.history.removeAt(0) }

    companion object {
        const val F_TITLE = 0; const val F_ARTIST = 1; const val F_ALBUM = 2; const val F_SUB = 3
        private const val F_N = 4
        private val FN = arrayOf("标题", "歌手", "专辑", "副标题")
        /** 几个字段同时像歌词时的优先顺序 */
        private val ORDER = intArrayOf(F_TITLE, F_SUB, F_ARTIST, F_ALBUM)
        /** 逐句换的相邻间隔上限（歌词一句 1–10 s，留一点余量） */
        const val MAX_GAP_MS = 12_000L
        /** 歌词模式下累计播放这么久歌词字段没变 → 退出 */
        const val EXIT_QUIET_MS = 90_000L
        /** 只变了 1 次时，原标题停留不超过这么久才算疑似歌词（否则更像换歌） */
        const val FIRST_GAP_MS = 45_000L
        const val LOG_GAP_MS = 10_000L
    }
}

/** 内嵌歌词（只读文件头部若干 MB；读不到 = null） */
object EmbeddedLyrics {
    fun extract(b: ByteArray): String? = runCatching {
        when {
            b.size >= 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte() -> id3(b)
            b.size >= 4 && String(b, 0, 4, Charsets.ISO_8859_1) == "fLaC" -> flac(b)
            b.size >= 8 && String(b, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> mp4(b, 0, b.size, 0)
            else -> null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun u32(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)
    private fun le32(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    private fun syncsafe(b: ByteArray, o: Int) = ((b[o].toInt() and 0x7f) shl 21) or ((b[o + 1].toInt() and 0x7f) shl 14) or ((b[o + 2].toInt() and 0x7f) shl 7) or (b[o + 3].toInt() and 0x7f)

    private fun id3(b: ByteArray): String? {
        val ver = b[3].toInt()
        val size = syncsafe(b, 6)
        val end = minOf(b.size, 10 + size)
        var o = 10
        if (b[5].toInt() and 0x40 != 0) o += if (ver >= 4) syncsafe(b, 10) else u32(b, 10) + 4   // 扩展头
        var uslt: String? = null; var sylt: String? = null
        while (o + 10 <= end) {
            val id = String(b, o, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            val fs = if (ver >= 4) syncsafe(b, o + 4) else u32(b, o + 4)
            val d = o + 10
            if (fs <= 0 || d + fs > end) break
            if (id == "USLT" && uslt == null && fs > 4) {
                val enc = b[d].toInt(); var p = d + 4      // 编码 + 3 字节语言
                p = skipStr(b, p, d + fs, enc)              // 内容描述
                uslt = dec(b, p, d + fs, enc)
            } else if (id == "SYLT" && sylt == null && fs > 6) {
                val enc = b[d].toInt(); val fmt = b[d + 4].toInt()   // 时间戳格式：2 = 毫秒
                var p = skipStr(b, d + 6, d + fs, enc)
                val sb = StringBuilder()
                while (p < d + fs) {
                    val e = strEnd(b, p, d + fs, enc)
                    val txt = dec(b, p, e, enc).trim('\n', '\r')
                    p = e + term(enc)
                    if (p + 4 > d + fs) break
                    val t = u32(b, p).toLong(); p += 4
                    if (fmt == 2) sb.append("[%02d:%02d.%02d]%s\n".format(t / 60000, t / 1000 % 60, t % 1000 / 10, txt))
                }
                sylt = sb.toString()
            }
            o = d + fs
        }
        return sylt?.takeIf { it.isNotBlank() } ?: uslt
    }
    private fun term(enc: Int) = if (enc == 1 || enc == 2) 2 else 1
    private fun strEnd(b: ByteArray, p0: Int, end: Int, enc: Int): Int {
        var p = p0
        if (term(enc) == 2) { while (p + 1 < end && !(b[p].toInt() == 0 && b[p + 1].toInt() == 0)) p += 2; return minOf(p, end) }
        while (p < end && b[p].toInt() != 0) p++
        return p
    }
    private fun skipStr(b: ByteArray, p: Int, end: Int, enc: Int) = minOf(end, strEnd(b, p, end, enc) + term(enc))
    private fun dec(b: ByteArray, p: Int, end0: Int, enc: Int): String {
        var end = end0
        while (end > p && b[end - 1].toInt() == 0) end--
        if (end <= p) return ""
        return when (enc) {
            1 -> String(b, p, end - p, Charsets.UTF_16)
            2 -> String(b, p, end - p, Charsets.UTF_16BE)
            3 -> String(b, p, end - p, Charsets.UTF_8)
            else -> String(b, p, end - p, Charsets.ISO_8859_1)
        }
    }

    private fun flac(b: ByteArray): String? {
        var o = 4
        while (o + 4 <= b.size) {
            val hdr = b[o].toInt() and 0xff
            val type = hdr and 0x7f; val last = hdr and 0x80 != 0
            val len = ((b[o + 1].toInt() and 0xff) shl 16) or ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)
            val d = o + 4
            if (d + len > b.size) return null
            if (type == 4) {   // VORBIS_COMMENT
                var p = d; val vl = le32(b, p); p += 4 + vl
                val n = le32(b, p); p += 4
                var un: String? = null
                for (i in 0 until n) {
                    if (p + 4 > d + len) break
                    val cl = le32(b, p); p += 4
                    if (cl < 0 || p + cl > d + len) break
                    val c = String(b, p, cl, Charsets.UTF_8); p += cl
                    val eq = c.indexOf('='); if (eq <= 0) continue
                    val k = c.substring(0, eq).uppercase()
                    if (k == "LYRICS" || k == "SYNCEDLYRICS") return c.substring(eq + 1)
                    if (k == "UNSYNCEDLYRICS" || k == "UNSYNCED LYRICS") un = c.substring(eq + 1)
                }
                return un
            }
            if (last) return null
            o = d + len
        }
        return null
    }

    private fun mp4(b: ByteArray, from: Int, to: Int, depth: Int): String? {
        if (depth > 6) return null
        var o = from
        while (o + 8 <= to) {
            var sz = u32(b, o).toLong(); val type = String(b, o + 4, 4, Charsets.ISO_8859_1)
            var hdr = 8
            if (sz == 1L && o + 16 <= to) { sz = (u32(b, o + 8).toLong() shl 32) or (u32(b, o + 12).toLong() and 0xffffffffL); hdr = 16 }
            if (sz == 0L) sz = (to - o).toLong()
            if (sz < hdr || o + sz > to) return null
            val end = (o + sz).toInt()
            when (type) {
                "moov", "udta", "ilst" -> mp4(b, o + hdr, end, depth + 1)?.let { return it }
                "meta" -> mp4(b, o + hdr + 4, end, depth + 1)?.let { return it }   // meta 带 4 字节版本 / 标志
                "\u00A9lyr" -> {
                    // 子 atom "data"：4 字节大小 + "data" + 4 字节类型 + 4 字节 locale + 内容
                    val p = o + hdr
                    if (p + 16 <= end && String(b, p + 4, 4, Charsets.ISO_8859_1) == "data") return String(b, p + 16, end - p - 16, Charsets.UTF_8)
                }
            }
            o = end
        }
        return null
    }
}
