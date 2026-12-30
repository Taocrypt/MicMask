package com.taocrypt.micmask

import com.taocrypt.micmask.inject.MediaNow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** 播放器卡片：LRC 解析、车载歌词检测、内嵌歌词解析、队列窗口 */
class LyricsTest {
    @Test fun lrcParse() {
        val l = Lrc.parse("\uFEFF[ti:歌]\n[ar:人]\n[offset:+500]\n[00:01.50][00:10.00]第一句\n[00:05.2]第二句\n[01:02.345]第三句\n")
        assertTrue(l.synced)
        assertEquals(listOf(1000L, 4700L, 9500L, 61845L), l.lines.map { it.ms })
        assertEquals("第一句", l.lines[0].text); assertEquals("第二句", l.lines[1].text); assertEquals("第一句", l.lines[2].text)
        assertEquals(-1, l.indexAt(500)); assertEquals(1, l.indexAt(5000)); assertEquals(3, l.indexAt(999999))
        val p = Lrc.parse("\n\n第一行\n\n第二行\n\n")
        assertFalse(p.synced); assertEquals(listOf("第一行", "", "第二行"), p.lines.map { it.text }); assertEquals(-1, p.indexAt(1000))
        assertTrue(Lrc.parse("[ar:x]\n").isEmpty)
        // 往返
        assertEquals(l.lines.map { it.ms / 10 }, Lrc.parse(l.toLrc()).lines.map { it.ms / 10 })
    }

    private fun ci(title: String, album: String, dur: Long, playing: Boolean, t: Long, artist: String = "歌手", dt: String = "", ds: String = "", qid: Long = -1, qt: String = "") =
        CarLyric.In("p", title, artist, album, dt, ds, dur, playing, qid, qt, t)

    @Test fun carLyric() {
        val c = CarLyric()
        var t = 0L
        assertFalse(c.feed(ci("真歌名", "专辑", 200_000, true, t)))
        assertEquals("真歌名", c.realTitle)
        // 逐句换 TITLE（间隔 3 s）
        // 真歌名停留 20 s（前奏）后逐句换 TITLE（间隔 3 s）
        for ((i, line) in listOf("第一句歌词", "第二句歌词", "第三句歌词", "第四句歌词").withIndex()) { t += if (i == 0) 20_000 else 3000; c.feed(ci(line, "专辑", 200_000, true, t)); if (i < 2) assertFalse(c.active) }
        assertTrue(c.active); assertEquals(CarLyric.F_TITLE, c.lyricField)
        assertEquals("真歌名", c.realTitle)
        assertEquals("第四句歌词", c.history.last())
        // 认定前的几句也补进历史
        assertEquals(listOf("第一句歌词", "第二句歌词", "第三句歌词", "第四句歌词"), c.history)
        val s0 = c.seq
        t += 3000; c.feed(ci("第五句", "专辑", 200_000, true, t)); assertEquals(s0 + 1, c.seq)
        // 换歌（时长变）→ 歌词模式保持（同一播放器）；开头那帧当真歌名；歌词区保留上一首最后几句直到新歌第一句
        t += 3000; assertTrue(c.feed(ci("下一首", "专辑", 180_000, true, t))); assertEquals("下一首", c.realTitle); assertEquals("第五句", c.history.last()); assertEquals(c.history, c.lines)
        // 暂停时改 TITLE 不计数；间隔太短（< 1 s）不计数
        val d = CarLyric(); var u = 0L
        d.feed(ci("A", "x", 1000, false, u))
        for (k in 0 until 5) { u += 3000; d.feed(ci("A$k", "x", 1000, false, u)) }
        assertFalse(d.active)
        for (k in 0 until 5) { u += 300; d.feed(ci("B$k", "x", 1000, true, u)) }
        assertFalse(d.active)
        // 显示标题与 TITLE 不同 → 用显示标题当真歌名；否则队列当前项标题
        val e = CarLyric(); var w = 0L
        e.feed(ci("s", "al", 1000, true, w))
        for (k in 0 until 4) { w += 2000; e.feed(ci("句$k", "al", 1000, true, w, dt = "歌名X")) }
        assertTrue(e.active); assertEquals("歌名X", e.realTitle)
        w += 2000; e.feed(ci("句9", "al", 1000, true, w, qt = "队列歌名")); assertEquals("队列歌名", e.realTitle)
        // 歌词写进 ARTIST：歌名不变，歌手取第一次的值
        val f = CarLyric(); var x = 0L
        f.feed(ci("歌", "al", 5000, true, x, artist = "真歌手"))
        for (k in 0 until 4) { x += if (k == 0) 20_000 else 2500; f.feed(ci("歌", "al", 5000, true, x, artist = "词$k")) }
        assertEquals(CarLyric.F_ARTIST, f.lyricField); assertEquals("真歌手", f.realArtist); assertEquals("歌", f.realTitle); assertEquals("词3", f.history.last())
        // 歌词模式中歌词字段以外的专辑也变 = 换歌：歌词模式保持，歌词区先保留上一首最后一句
        x += 2500; assertTrue(f.feed(ci("新歌", "新专辑", 5000, true, x, artist = "新歌手"))); assertEquals("词3", f.history.last()); assertEquals("新歌", f.realTitle)
        // 扩展键直接给出当前句
        val g = CarLyric()
        assertTrue(g.external("当前句", ci("歌", "al", 5000, true, 0)))
        g.external("当前句", ci("歌", "al", 5000, true, 100)); g.external("下一句", ci("歌", "al", 5000, true, 200))
        assertEquals(listOf("当前句", "下一句"), g.history); assertEquals(2, g.seq)
    }

    /** 车载歌词粘滞（ph-0433：悬浮窗歌词在三行与「歌词 · 歌名」单行之间跳）：读不到时长的一帧、单个非歌词字段来回变都不退出歌词模式；同一播放器下一首变 1 次就进入 */
    @Test fun carLyricSticky() {
        val c = CarLyric(); var t = 0L
        c.feed(ci("真歌名", "专辑", 200_000, true, t, artist = "歌手"))
        for (k in 0 until 3) { t += if (k == 0) 20_000 else 3000; c.feed(ci("词$k", "专辑", 200_000, true, t, artist = "歌手")) }
        assertTrue(c.active); assertEquals("真歌名", c.realTitle)
        // 一帧时长读不到（0）、标题换成下一句：仍在歌词模式，真歌名不变
        t += 3000; assertTrue(c.feed(ci("词3", "专辑", 0, true, t, artist = "歌手"))); assertEquals("真歌名", c.realTitle); assertEquals("词3", c.history.last())
        // 歌手字段单独变（有的播放器在歌手 / 歌名间来回写）：不算换歌
        t += 3000; assertTrue(c.feed(ci("词4", "专辑", 200_000, true, t, artist = "真歌名 - 歌手")))
        t += 3000; assertTrue(c.feed(ci("词5", "专辑", 200_000, true, t, artist = "歌手")))
        assertEquals("真歌名", c.realTitle); assertEquals("词5", c.history.last())
        // 时长差 1 s 以内不算换歌
        t += 3000; assertTrue(c.feed(ci("词6", "专辑", 200_800, true, t, artist = "歌手")))
        // 换歌（时长变）→ 歌词模式保持；换歌那帧先当真歌名，歌词区仍是上一首最后几句
        t += 3000; assertTrue(c.feed(ci("下一首", "专辑2", 150_000, true, t, artist = "歌手2")))
        assertEquals("下一首", c.realTitle); assertEquals("词6", c.history.last())
        // 3 s 后就变了 = 换歌那帧也是一句（不到一句的上限）：补进歌词区，歌名行不再用它 → 拿不到真歌名，只显示歌手
        t += 3000; assertTrue(c.feed(ci("新词1", "专辑2", 150_000, true, t, artist = "歌手2")))
        assertEquals(listOf("下一首", "新词1"), c.history); assertEquals("", c.realTitle); assertTrue(c.titleFixed); assertEquals("歌手2", c.realArtist)
        // 再下一首：换歌那帧停留 20 s 才变 → 可信，是真歌名
        t += 3000; c.feed(ci("第三首", "专辑3", 170_000, true, t, artist = "歌手3"))
        t += 20_000; c.feed(ci("三词1", "专辑3", 170_000, true, t, artist = "歌手3"))
        assertEquals("第三首", c.realTitle); assertEquals(listOf("三词1"), c.history)
        // 另一个播放器没有记忆：仍要 3 次
        val d = CarLyric(); var u = 0L
        d.feed(CarLyric.In("q", "歌", "人", "辑", "", "", 100_000, true, -1, "", u))
        u += 3000; d.feed(CarLyric.In("q", "句1", "人", "辑", "", "", 100_000, true, -1, "", u))
        assertFalse(d.active); assertTrue(d.suspect)   // 只算疑似（歌词区先显示），没进歌词模式
    }

    /** cd1c4f1 真机：仍在三行与「歌词 · 歌名」单行间跳、暂停再播放能恢复——别的包名 / 全空帧 / 暂停都不能让识别状态丢失 */
    @Test fun carLyricPerPackage() {
        val logs = ArrayList<String>()
        val c = CarLyric { logs += it }; var t = 0L
        fun p(title: String, playing: Boolean = true, pkg: String = "k", dur: Long = 200_000, artist: String = "歌手") =
            c.feed(CarLyric.In(pkg, title, artist, "专辑", "", "", dur, playing, -1, "", t))
        p("真歌名")
        for (k in 0 until 3) { t += if (k == 0) 20_000 else 3000; p("词$k") }
        assertTrue(c.active); assertEquals(1, logs.count { it.contains("进入歌词模式") })
        // telecom 的空帧（dumpsys）：不改状态
        t += 1000; assertTrue(c.feed(CarLyric.In("com.android.server.telecom", "", "", "", "", "", 0, false, -1, "", t)))
        // 另一个播放器的一帧（荣耀云音乐有标题）：切过去，回来后酷狗的识别状态还在
        t += 1000; assertFalse(p("别的歌", pkg = "h", dur = 100_000))
        t += 1000; assertTrue(p("词3")); assertEquals("真歌名", c.realTitle); assertEquals("词3", c.history.last())
        // 暂停时播放器把真歌名写回 TITLE：不当成一句、不退出；继续播放下一句接上
        t += 2000; assertTrue(p("真歌名", playing = false)); assertEquals("词3", c.history.last())
        t += 5000; assertTrue(p("词4")); assertEquals("词4", c.history.last()); assertEquals("真歌名", c.realTitle)
        // 读不到时长的帧（dumpsys）也不算换歌
        t += 3000; assertTrue(p("词5", dur = 0)); assertEquals("词5", c.history.last())
    }

    /** 歌名行永远不放歌词：识别前（只变了 1 次）也用这首歌第一次的标题 */
    @Test fun titleRowNeverLyric() {
        val c = CarLyric(); var t = 0L
        c.feed(ci("真歌名", "专辑", 200_000, true, t))
        // 疑似阶段：变化的标题先放进歌词区，歌名行仍是原名（原名停留 20 s，可信）
        t += 20_000; assertTrue(c.feed(ci("第一句", "专辑", 200_000, true, t)))
        assertFalse(c.active); assertTrue(c.suspect); assertEquals(listOf("第一句"), c.lines)
        assertEquals("真歌名", c.realTitle)
        // 有显示标题时优先用显示标题
        t += 3000; c.feed(ci("第二句", "专辑", 200_000, true, t, dt = "显示歌名")); assertEquals("显示歌名", c.realTitle)
        // 普通播放器换歌（只有标题变、间隔远大于一句）：歌名行跟着换
        val d = CarLyric(); var u = 0L
        d.feed(ci("歌一", "专辑", 0, true, u))
        u += 200_000; d.feed(ci("歌二", "专辑", 0, true, u)); assertEquals("歌二", d.realTitle); assertFalse(d.active)
    }

    /** 间隔超过一句的上限不算逐句换；累计播放 90 s 歌词字段没变才退出（有日志） */
    @Test fun carLyricGapAndExit() {
        val c = CarLyric(); var t = 0L
        c.feed(ci("A", "x", 300_000, true, t))
        for (k in 0 until 4) { t += 20_000; c.feed(ci("A$k", "x", 300_000, true, t)) }
        assertFalse(c.active)
        val logs = ArrayList<String>()
        val d = CarLyric { logs += it }; var u = 0L
        d.feed(ci("歌", "x", 300_000, true, u))
        for (k in 0 until 3) { u += 3000; d.feed(ci("句$k", "x", 300_000, true, u)) }
        assertTrue(d.active)
        // 暂停 5 分钟不计入
        for (k in 0 until 300) { u += 1000; d.feed(ci("句2", "x", 300_000, false, u)) }
        assertTrue(d.active)
        for (k in 0 until 91) { u += 1000; d.feed(ci("句2", "x", 300_000, true, u)) }
        assertFalse(d.active); assertTrue(logs.any { it.contains("退出歌词模式") })
    }

    /** 修法 2：记住过歌词字段的播放器，新状态第一帧就按歌词模式处理（不预热），这一帧当一句；暂停中的第一帧不当歌词 */
    @Test fun hintFirstFrame() {
        val logs = ArrayList<String>()
        val c = CarLyric { logs += it }
        c.hint["p"] = CarLyric.F_TITLE
        assertTrue(c.feed(ci("当前句A", "专辑", 200_000, true, 0)))
        assertTrue(c.active); assertEquals(listOf("当前句A"), c.history)
        // 没有显示标题 / 队列项、首帧又当成了歌词 → 歌名行只显示歌手
        assertEquals("", c.realTitle); assertTrue(c.titleFixed); assertEquals("歌手", c.realArtist)
        assertTrue(logs.any { it.contains("第一帧就按歌词模式处理") })
        // 下一句 3 s 后进来：直接接上，首帧不重复
        assertTrue(c.feed(ci("当前句B", "专辑", 200_000, true, 3000)))
        assertEquals(listOf("当前句A", "当前句B"), c.history); assertEquals("", c.realTitle)
        // 有显示标题（且不是歌词）→ 用显示标题
        val d = CarLyric(); d.hint["p"] = CarLyric.F_TITLE
        d.feed(ci("某句", "专辑", 200_000, true, 0, dt = "真歌名")); assertEquals("真歌名", d.realTitle); assertEquals(listOf("某句"), d.history)
        // 暂停中的第一帧：进入歌词模式但不当一句（有的播放器暂停时写回真歌名），歌名行可以用它
        val e = CarLyric(); e.hint["p"] = CarLyric.F_TITLE
        assertTrue(e.feed(ci("真歌名", "专辑", 200_000, false, 0))); assertTrue(e.history.isEmpty()); assertEquals("真歌名", e.realTitle)
        // 别的播放器没有记忆：不受影响
        val f = CarLyric(); f.hint["other"] = CarLyric.F_TITLE
        assertFalse(f.feed(ci("歌名", "专辑", 200_000, true, 0))); assertEquals("歌名", f.realTitle); assertFalse(f.titleFixed)
    }

    /** 修法 3：歌名行不放本首出现过的任何歌词句，显示标题 / 队列项是歌词时也不用；都拿不到只显示歌手 */
    @Test fun titleRowNeverSeenLyric() {
        val c = CarLyric(); c.hint["p"] = CarLyric.F_TITLE
        c.feed(ci("句1", "专辑", 200_000, true, 0))
        // 显示标题是上一句歌词（有的播放器显示标题落后一帧）
        c.feed(ci("句2", "专辑", 200_000, true, 3000, dt = "句1")); assertEquals("", c.realTitle)
        // 队列当前项也是歌词：跳过
        c.feed(ci("句3", "专辑", 200_000, true, 6000, dt = "句2", qt = "句1")); assertEquals("", c.realTitle)
        // 队列当前项是真歌名：用它
        c.feed(ci("句4", "专辑", 200_000, true, 9000, qt = "队列真名")); assertEquals("队列真名", c.realTitle)
        // 换歌后：上一首的歌词也不进歌名行
        c.feed(ci("句4", "新专辑", 150_000, true, 12_000, artist = "新歌手", dt = "句3")); assertEquals("句4", c.history.last())
        assertEquals("", c.realTitle); assertEquals("新歌手", c.realArtist)
        // 不在歌词模式的普通播放器：当前标题就是歌名
        val d = CarLyric(); d.feed(ci("普通歌", "专辑", 200_000, true, 0)); assertEquals("普通歌", d.realTitle); assertFalse(d.titleFixed)
    }

    /** 修法 4：疑似阶段变化的标题放进歌词区；确认后接成歌词模式；换歌时歌词区保留上一首直到新歌第一句，任何时刻都不出现「没有歌词」 */
    @Test fun suspectInLyricArea() {
        val c = CarLyric(); var t = 0L
        c.feed(ci("歌名", "专辑", 200_000, true, t)); assertTrue(c.lines.isEmpty()); assertEquals("歌名", c.realTitle)
        t += 20_000; assertTrue(c.feed(ci("句1", "专辑", 200_000, true, t)))
        assertTrue(c.suspect); assertEquals(listOf("句1"), c.lines); assertEquals("歌名", c.realTitle)
        val s1 = c.seq
        t += 3000; assertTrue(c.feed(ci("句2", "专辑", 200_000, true, t)))
        assertFalse(c.active); assertEquals(listOf("句1", "句2"), c.lines); assertTrue(c.seq > s1); assertEquals("歌名", c.realTitle)
        t += 3000; assertTrue(c.feed(ci("句3", "专辑", 200_000, true, t)))
        assertTrue(c.active); assertEquals(listOf("句1", "句2", "句3"), c.lines); assertEquals("歌名", c.realTitle)
        // 换歌（时长变）：歌词区仍是上一首最后几句
        t += 3000; assertTrue(c.feed(ci("新歌名", "专辑", 180_000, true, t)))
        assertEquals("句3", c.lines.last()); assertEquals("新歌名", c.realTitle)
        for (k in 0 until 5) { t += 1000; assertTrue(c.feed(ci("新歌名", "专辑", 180_000, true, t))); assertTrue(c.lines.isNotEmpty()) }
        // 新歌第一句（新歌名停留 15 s）：歌词区换成新歌
        t += 10_000; assertTrue(c.feed(ci("新句1", "专辑", 180_000, true, t)))
        assertEquals(listOf("新句1"), c.lines); assertEquals("新歌名", c.realTitle)
        // 疑似但歌手也变了（普通播放器换歌）：不算疑似
        val d = CarLyric(); var u = 0L
        d.feed(ci("歌一", "专辑", 0, true, u, artist = "甲"))
        u += 20_000; d.feed(ci("歌二", "专辑", 0, true, u, artist = "甲"))
        u += 3000; assertFalse(d.feed(ci("歌二", "专辑", 0, true, u, artist = "乙")))
    }

    /** 修法 5：字段级诊断，每首歌前 10 次变化各一行（旧 / 新值截断 30 字、距上次变化），整体限频 */
    @Test fun fieldDiag() {
        val logs = ArrayList<String>()
        val c = CarLyric { logs += it }; var t = 0L
        val long = "很长的一句歌词".repeat(10)
        c.feed(ci("歌", "专辑", 300_000, true, t))
        for (k in 0 until 15) { t += 3000; c.feed(ci("$long$k", "专辑", 300_000, true, t)) }
        val d = logs.filter { it.startsWith("车载歌词字段") }
        assertEquals(CarLyric.DIAG_PER_SONG, d.size)
        assertTrue(d[0].contains("首帧"))
        assertTrue(d[1].contains("标题「歌」改为「" + long.take(30) + "…」") && d[1].contains("距上次变化 3000 ms") && d[1].contains("播放中"))
        // 换歌后重新计数
        t += 3000; c.feed(ci("下一首", "专辑", 200_000, true, t))
        t += 3000; c.feed(ci("x1", "专辑", 200_000, true, t))
        val d2 = logs.filter { it.startsWith("车载歌词字段") }
        assertEquals(CarLyric.DIAG_PER_SONG + 2, d2.size); assertTrue(d2[CarLyric.DIAG_PER_SONG].contains("换歌帧"))
        // 一分钟内换很多首：整体最多 DIAG_PER_MIN 行
        val e = ArrayList<String>(); val g = CarLyric { e += it }; var u = 0L
        for (k in 0 until 100) { u += 300; g.feed(ci("歌$k", "辑$k", 100_000L + k * 5000, true, u, artist = "人$k")) }
        assertEquals(CarLyric.DIAG_PER_MIN, e.count { it.startsWith("车载歌词字段") })
    }

    /** 间奏空行保持上一句（导入文件歌词「一会有一会没有」） */
    @Test fun shownSkipsBlank() {
        val l = Lrc.parse("[00:01.00]一\n[00:03.00]\n[00:05.00]二\n[00:07.00]\n")
        assertEquals(-1, l.shownAt(500)); assertEquals(0, l.shownAt(1500)); assertEquals(0, l.shownAt(4000)); assertEquals(2, l.shownAt(6000)); assertEquals(2, l.shownAt(9000))
        assertEquals(2, l.nextText(0)); assertEquals(0, l.prevText(2)); assertEquals(-1, l.nextText(2)); assertEquals(0, l.nextText(-1))
    }

    @Test fun wordsAndSweep() {
        val l = Lrc.parse("[00:01.00]<00:01.00>你<00:01.50>好<00:02.00>呀<00:03.00>\n[00:04.00]第二句")
        assertTrue(l.synced)
        assertEquals("你好呀", l.lines[0].text)
        assertEquals(listOf(LyricWord(0, 1000), LyricWord(1, 1500), LyricWord(2, 2000)), l.lines[0].words)
        assertEquals(0f, l.sweepChars(0, 900), 1e-3f)
        assertEquals(0.5f, l.sweepChars(0, 1250), 1e-3f)
        assertEquals(1f, l.sweepChars(0, 1500), 1e-3f)
        // 最后一段到下一句开始
        assertEquals(2.5f, l.sweepChars(0, 3000), 1e-3f)
        assertEquals(3f, l.sweepChars(0, 5000), 1e-3f)
        // 没有逐字：本句到下一句线性；最后一句按 4 秒
        val m = Lrc.parse("[00:00.00]abcd\n[00:02.00]xy")
        assertEquals(2f, m.sweepChars(0, 1000), 1e-3f)
        assertEquals(1f, m.sweepChars(1, 4000), 1e-3f)
        assertEquals(-1f, Lrc.parse("纯文本").sweepChars(0, 0), 0f)
        assertEquals(-1f, m.sweepChars(5, 0), 0f)
    }

    private fun be32(o: ByteArrayOutputStream, v: Int) { o.write(v ushr 24); o.write(v ushr 16); o.write(v ushr 8); o.write(v) }
    private fun le32(o: ByteArrayOutputStream, v: Int) { o.write(v); o.write(v ushr 8); o.write(v ushr 16); o.write(v ushr 24) }
    private fun syncsafe(v: Int) = byteArrayOf((v ushr 21 and 0x7f).toByte(), (v ushr 14 and 0x7f).toByte(), (v ushr 7 and 0x7f).toByte(), (v and 0x7f).toByte())

    @Test fun embeddedId3Uslt() {
        val text = "[00:01.00]你好\n[00:02.00]世界"
        val fr = ByteArrayOutputStream().apply { write(3); write("chi".toByteArray()); write(0); write(text.toByteArray(Charsets.UTF_8)) }.toByteArray()
        val frames = ByteArrayOutputStream().apply {
            write("TIT2".toByteArray()); write(syncsafe(3)); write(0); write(0); write(byteArrayOf(3, 'a'.code.toByte(), 'b'.code.toByte()))
            write("USLT".toByteArray()); write(syncsafe(fr.size)); write(0); write(0); write(fr)
        }.toByteArray()
        val f = ByteArrayOutputStream().apply { write("ID3".toByteArray()); write(4); write(0); write(0); write(syncsafe(frames.size + 20)); write(frames); write(ByteArray(20)) }.toByteArray()
        assertEquals(text, EmbeddedLyrics.extract(f))
        // UTF-16（带 BOM）v2.3
        val fr16 = ByteArrayOutputStream().apply { write(1); write("eng".toByteArray()); write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0)); write("\uFEFF歌词".toByteArray(Charsets.UTF_16LE)) }.toByteArray()
        val f3 = ByteArrayOutputStream().apply { write("ID3".toByteArray()); write(3); write(0); write(0)
            val body = ByteArrayOutputStream().apply { write("USLT".toByteArray()); be32(this, fr16.size); write(0); write(0); write(fr16) }.toByteArray()
            write(syncsafe(body.size)); write(body) }.toByteArray()
        assertEquals("歌词", EmbeddedLyrics.extract(f3))
    }

    @Test fun embeddedId3Sylt() {
        val fr = ByteArrayOutputStream().apply {
            write(3); write("chi".toByteArray()); write(2); write(1); write(0)   // UTF-8、毫秒、歌词、空描述
            write("一".toByteArray()); write(0); be32(this, 1500)
            write("二".toByteArray()); write(0); be32(this, 62000)
        }.toByteArray()
        val f = ByteArrayOutputStream().apply { write("ID3".toByteArray()); write(4); write(0); write(0)
            val body = ByteArrayOutputStream().apply { write("SYLT".toByteArray()); write(syncsafe(fr.size)); write(0); write(0); write(fr) }.toByteArray()
            write(syncsafe(body.size)); write(body) }.toByteArray()
        val l = Lrc.parse(EmbeddedLyrics.extract(f)!!)
        assertEquals(listOf(1500L, 62000L), l.lines.map { it.ms }); assertEquals("二", l.lines[1].text)
    }

    @Test fun embeddedFlacAndMp4() {
        val vc = ByteArrayOutputStream().apply {
            val vendor = "ref".toByteArray(); le32(this, vendor.size); write(vendor); le32(this, 2)
            for (c in listOf("TITLE=t", "UNSYNCEDLYRICS=纯文本歌词")) { val b = c.toByteArray(); le32(this, b.size); write(b) }
        }.toByteArray()
        val flac = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray())
            write(0); write(0); write(0); write(34); write(ByteArray(34))          // STREAMINFO
            write(0x84); write(vc.size ushr 16); write(vc.size ushr 8); write(vc.size); write(vc)   // 最后一块 VORBIS_COMMENT
        }.toByteArray()
        assertEquals("纯文本歌词", EmbeddedLyrics.extract(flac))
        fun atom(t: String, body: ByteArray) = ByteArrayOutputStream().apply { be32(this, body.size + 8); write(t.toByteArray(Charsets.ISO_8859_1)); write(body) }.toByteArray()
        val data = ByteArrayOutputStream().apply { be32(this, 1); be32(this, 0); write("MP4 歌词".toByteArray()) }.toByteArray()
        val lyr = atom("\u00A9lyr", atom("data", data))
        val meta = atom("meta", ByteArray(4) + atom("hdlr", ByteArray(25)) + atom("ilst", lyr))
        val mp4 = atom("ftyp", "M4A ".toByteArray() + ByteArray(4)) + atom("moov", atom("udta", meta))
        assertEquals("MP4 歌词", EmbeddedLyrics.extract(mp4))
        assertNull(EmbeddedLyrics.extract(ByteArray(100)))
    }

    @Test fun queueWindow() {
        val l = (0 until 300).toList()
        assertEquals(l.subList(0, 101), MediaNow.window(l, 10))
        assertEquals(l.subList(100, 201), MediaNow.window(l, 150))
        assertEquals(l.subList(199, 300), MediaNow.window(l, 299))
        assertEquals(l.subList(0, 101), MediaNow.window(l, -1))
        assertEquals(listOf(1, 2), MediaNow.window(listOf(1, 2), 0))
    }
}
