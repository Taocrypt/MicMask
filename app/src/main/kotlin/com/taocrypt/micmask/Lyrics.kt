package com.taocrypt.micmask

/**
 * 播放器卡片的歌词（纯 Kotlin，JVM 单测 LyricsTest）。
 * - [Lrc]：LRC 解析（[mm:ss.xx] 可多个时间标签、[offset:±ms]），没有时间轴的按纯文本（不同步，不滚动高亮）。
 * - [CarLyric]：车载 / 蓝牙歌词检测（播放器把当前句写进会话 TITLE 的做法）。
 * - [EmbeddedLyrics]：从音频文件头部取内嵌歌词：ID3v2 USLT / SYLT、FLAC Vorbis comment LYRICS / UNSYNCEDLYRICS、MP4 ©lyr。
 */
data class LyricLine(val ms: Long, val text: String)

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
    fun toLrc(): String = if (!synced) lines.joinToString("\n") { it.text } else lines.joinToString("\n") { l ->
        val t = l.ms.coerceAtLeast(0); "[%02d:%02d.%02d]%s".format(t / 60000, t / 1000 % 60, t % 1000 / 10, l.text) }
}

object Lrc {
    private val TAG = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val META = Regex("""^\[(ar|ti|al|by|re|ve|length|au|la|id|#):.*]$""", RegexOption.IGNORE_CASE)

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
            val body = line.substring(i).trim()
            if (ts.isEmpty()) plain += line else { anyTag = true; for (t in ts) out += LyricLine((t - off).coerceAtLeast(0), body) }
        }
        if (anyTag) { out.sortBy { it.ms }; return Lyrics(out, true) }
        // 纯文本：去掉首尾空行
        val p = plain.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        return Lyrics(p.map { LyricLine(-1, it) }, false)
    }
}

/**
 * 车载 / 蓝牙歌词检测（启发式，未经各播放器真机验证）：网易云、QQ 音乐、酷狗、椒盐等打开「车载 / 蓝牙歌词」后，会把当前句写进会话 TITLE，
 * 原歌名常挪到专辑 / 歌手 / 副标题等字段（各家不同）。判定：同一首歌（时长与专辑不变）播放中 60 s 内 TITLE 变了 ≥ 3 次、
 * 相邻两次间隔 ≥ 1 s（像逐句换）→ 视为歌词模式，直到换歌（时长或专辑变）。
 * 真实歌名：这首歌第一次出现时的 TITLE（多数播放器换歌时先发一次真歌名再开始逐句）；若副标题 / 显示标题和 TITLE 不同且非空，优先用它们。
 */
class CarLyric {
    private var key = ""
    private var firstTitle = ""
    private var lastTitle = ""
    private var lastChange = 0L
    private val changes = ArrayDeque<Long>()
    var active = false; private set
    /** 歌词模式下保留的最近几句（最后一项 = 当前句） */
    val history = ArrayList<String>()
    var realTitle = ""; private set

    /** 每次读到快照调用；返回是否处于歌词模式 */
    fun feed(title: String, album: String, durMs: Long, playing: Boolean, displayTitle: String, displaySubtitle: String, nowMs: Long): Boolean {
        val k = "$album|$durMs"
        if (k != key) { key = k; firstTitle = title; lastTitle = title; changes.clear(); active = false; history.clear(); lastChange = nowMs }
        if (title != lastTitle) {
            if (playing && nowMs - lastChange >= 1000) changes.addLast(nowMs)
            lastChange = nowMs; lastTitle = title
            if (active) push(title)
        }
        while (changes.isNotEmpty() && nowMs - changes.first() > 60_000) changes.removeFirst()
        if (!active && changes.size >= 3 && durMs > 0) { active = true; history.clear(); push(title) }
        realTitle = when {
            !active -> title
            displayTitle.isNotBlank() && displayTitle != title -> displayTitle
            displaySubtitle.isNotBlank() && displaySubtitle != title && !displaySubtitle.contains(title) -> displaySubtitle
            else -> firstTitle
        }
        return active
    }
    private fun push(t: String) { if (t.isBlank()) return; history += t; while (history.size > 6) history.removeAt(0) }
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
