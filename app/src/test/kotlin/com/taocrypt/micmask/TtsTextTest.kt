package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsTextTest {
    private fun n(s: String) = TtsText.normalize(s)

    @Test fun integers() {
        assertEquals("零", TtsText.int("0"))
        assertEquals("十", TtsText.int("10"))
        assertEquals("十五", TtsText.int("15"))
        assertEquals("一百一十五", TtsText.int("115"))
        assertEquals("一千零五", TtsText.int("1005"))
        assertEquals("一万零一十", TtsText.int("10010"))
        assertEquals("十万", TtsText.int("100000"))
        assertEquals("十一万", TtsText.int("110000"))
        assertEquals("一百万零一百", TtsText.int("1000100"))
        assertEquals("一百万一千", TtsText.int("1001000"))
        assertEquals("一亿零一", TtsText.int("100000001"))
        assertEquals("一百二十三万四千五百六十七", TtsText.int("1234567"))
    }

    @Test fun datesTimes() {
        assertEquals("二零二六年十二月二十七日", n("2026年12月27日"))
        assertEquals("二零二六年十二月二十七日", n("2026-12-27"))
        assertEquals("三十年", n("30年"))
        assertEquals("十二点三十分", n("12:30"))
        assertEquals("八点零五分零九秒", n("8:05:09"))
        assertEquals("九点开会", n("9:00开会"))
    }

    @Test fun percentDecimalRange() {
        assertEquals("百分之五十", n("50%"))
        assertEquals("百分之三点五", n("3.5％"))
        assertEquals("三点一四", n("3.14"))
        assertEquals("零下负五度", n("零下-5度"))
        assertEquals("三到五天", n("3-5天"))
        assertEquals("三到五天", n("3~5天"))
    }

    @Test fun phonesUnitsGrouping() {
        assertEquals("幺三八零零幺三八零零零", n("13800138000"))
        assertEquals("零幺零，幺二三四五六七八", n("010-12345678"))
        assertEquals("一百二十三万四千五百六十七元", n("1,234,567元"))
        assertEquals("五公里三公斤二十摄氏度", n("5km3kg20℃"))
        assertEquals("第三名", n("第３名"))
    }

    @Test fun splitShortAndLong() {
        val segs = TtsText.split("你好。今天天气不错，我们出去走走吧！好的。")
        // 「你好。」太短并到下一句；最后的「好的。」太短并到前一句
        assertEquals(1, segs.size)
        assertEquals(0, segs.last().pauseAfterMs)

        val long = "第一句话说得比较长一些用来测试。" + "这是一段没有句号但是有逗号，".repeat(6) + "结束。"
        val out = TtsText.split(long, maxUnits = 30)
        assertTrue(out.size >= 3)
        out.forEach { assertTrue(it.text, TtsText.units(it.text) <= 30) }
        assertEquals(TtsText.units(long), out.sumOf { TtsText.units(it.text) })
    }

    @Test fun splitParagraphPause() {
        val out = TtsText.split("第一段的第一句话在这里。\n第二段的第一句话在这里。第二段第二句也够长了。")
        assertEquals(3, out.size)
        assertEquals(TtsText.PARAGRAPH_PAUSE_MS, out[0].pauseAfterMs)
        assertEquals(TtsText.PAUSE_MS, out[1].pauseAfterMs)
        assertEquals(0, out[2].pauseAfterMs)
    }

    @Test fun hardCutWithoutPunctuation() {
        val out = TtsText.split("啊".repeat(120), maxUnits = 50)
        assertEquals(listOf(50, 50, 20), out.map { TtsText.units(it.text) })
    }

    @Test fun latinWordsCountAsTwoAndNeverSplitMidWord() {
        assertEquals(4, TtsText.units("hello world"))
        assertEquals(5, TtsText.units("你好 world 啊"))
        val en = (1..60).joinToString(" ") { "word$it" }
        val out = TtsText.split(en, maxUnits = 40)
        out.forEach { seg -> assertTrue(seg.text, TtsText.units(seg.text) <= 40) }
        // 每段的词都是完整的
        assertEquals(en.split(" "), out.flatMap { it.text.trim().split(" ") })
    }

    @Test fun mostlyChinese() {
        assertTrue(TtsText.mostlyChinese("我今年25岁"))
        assertTrue(!TtsText.mostlyChinese("The year 2026 is here"))
        assertTrue(TtsText.mostlyChinese("你好 world"))
    }

    @Test fun leadSplitShortFirstChunk() {
        // zh-short：第一段 21 字，在第一个逗号处切出 10 字短块
        val segs = TtsText.split("傍晚的风从山口吹过来，远处的云慢慢染成了金色。")
        val out = TtsText.leadSplit(segs)
        assertEquals(listOf("傍晚的风从山口吹过来，", "远处的云慢慢染成了金色。"), out.map { it.text })
        assertEquals(TtsText.LEAD_PAUSE_MS, out[0].pauseAfterMs)
        assertEquals(0, out[1].pauseAfterMs)
        // zh-long 开头：「清晨的校园里，」6 字正好够下限
        val long = TtsText.leadSplit(TtsText.split("清晨的校园里，鸟鸣声从树梢间传来，学生们拎着书包从校门口走进来。第二句话也写得长一些好了。"))
        assertEquals("清晨的校园里，", long[0].text)
        assertEquals(3, long.size)
        assertEquals(TtsText.PAUSE_MS, long[1].pauseAfterMs)
    }

    @Test fun leadSplitKeepsWhenNoGoodBoundary() {
        // 本来就短
        val short = TtsText.split("今天天气不错，出去走走。")
        assertEquals(short, TtsText.leadSplit(short))
        // 逗号太靠前（不足下限）、后面再没有逗号落在上限内
        val early = TtsText.split("好吧，我们今天下午三点在学校门口的那家咖啡店见面吧。")
        assertEquals(early, TtsText.leadSplit(early))
        // 没有逗号
        val none = TtsText.split("我们今天下午三点在学校门口的那家咖啡店见面吧。")
        assertEquals(none, TtsText.leadSplit(none))
        // 剩下的不足下限
        val tail = TtsText.split("我们今天下午三点在学校门口，好吗。")
        assertEquals(tail, TtsText.leadSplit(tail))
        assertEquals(emptyList<TtsText.Segment>(), TtsText.leadSplit(emptyList()))
    }

    // ---------------------------------------------------------------- 切句方式（C2-20）

    private val story = "第一句话在这里。第二句话，带一个逗号！第三句话也在这里？第四句。第五句话写长一点点，好让它够长。"
    private fun texts(mode: TtsText.Cut, t: String = story, max: Int = 120) = TtsText.cut(t, mode, maxUnits = max).map { it.text }

    @Test fun cutIdsRoundTrip() {
        assertEquals(TtsText.Cut.PUNCT, TtsText.Cut.of(null))
        assertEquals(TtsText.Cut.PUNCT, TtsText.Cut.of("bogus"))
        for (c in TtsText.Cut.values()) assertEquals(c, TtsText.Cut.of(c.id))
        assertEquals(listOf("cut0", "cut1", "cut2", "cut3", "cut4", "cut5"), TtsText.Cut.values().map { it.id }.sorted())
    }

    @Test fun punctIsDefaultSplit() {
        val long = "第一句话说得比较长一些用来测试。" + "这是一段没有句号但是有逗号，".repeat(6) + "结束。\n第二段的第一句话在这里。"
        assertEquals(TtsText.split(long, maxUnits = 30), TtsText.cut(long, TtsText.Cut.PUNCT, maxUnits = 30))
        assertEquals(TtsText.split(story), TtsText.cut(story, TtsText.Cut.DEFAULT))
    }

    @Test fun cutNoneKeepsParagraphs() {
        assertEquals(listOf(story), texts(TtsText.Cut.NONE))
        val two = TtsText.cut("第一段的第一句。第一段的第二句。\n第二段只有这一句话。", TtsText.Cut.NONE)
        assertEquals(listOf("第一段的第一句。第一段的第二句。", "第二段只有这一句话。"), two.map { it.text })
        assertEquals(TtsText.PARAGRAPH_PAUSE_MS, two[0].pauseAfterMs)
        // 超过上限仍按逗号切
        val capped = TtsText.cut("这是一段没有句号但是有逗号，".repeat(6), TtsText.Cut.NONE, maxUnits = 30)
        assertTrue(capped.size > 1)
        capped.forEach { assertTrue(it.text, TtsText.units(it.text) <= 30) }
    }

    @Test fun cutFourSentences() {
        // 所有标点都算小句，共 7 句：前 4 句一段，剩 3 句一段
        assertEquals(listOf("第一句话在这里。第二句话，带一个逗号！第三句话也在这里？", "第四句。第五句话写长一点点，好让它够长。"), texts(TtsText.Cut.FOUR))
    }

    @Test fun cutFiftyUnits() {
        val t = "这是第一个小句子，".repeat(12)   // 每小句 8 字
        // 6 句 48 字一段，第 7 句会超过 50
        assertEquals(listOf(48, 48), texts(TtsText.Cut.FIFTY, t).map { TtsText.units(it) })
    }

    @Test fun cutZhPeriodOnly() {
        assertEquals(listOf("第一句话在这里。", "第二句话，带一个逗号！第三句话也在这里？第四句。", "第五句话写长一点点，好让它够长。"), texts(TtsText.Cut.ZH_PERIOD))
    }

    @Test fun cutEnPeriodSkipsDecimals() {
        val t = "Pi is about 3.14 today. The second sentence is here. And the third one ends now."
        assertEquals(listOf("Pi is about 3.14 today.", "The second sentence is here.", "And the third one ends now."), texts(TtsText.Cut.EN_PERIOD, t))
        // 中文句号不切
        assertEquals(listOf(story), texts(TtsText.Cut.EN_PERIOD))
    }

    @Test fun customPause() {
        val out = TtsText.cut("第一段的第一句话在这里。\n第二段的第一句话在这里。第二段第二句也够长了。", TtsText.Cut.PUNCT, pauseMs = 800)
        assertEquals(listOf(800 + TtsText.PARAGRAPH_EXTRA_MS, 800, 0), out.map { it.pauseAfterMs })
        assertTrue(TtsText.cut(story, TtsText.Cut.PUNCT, pauseMs = 0).all { it.pauseAfterMs == 0 })
        assertEquals(listOf(TtsText.PARAGRAPH_EXTRA_MS, 0), TtsText.cut("第一段的第一句话在这里。\n第二段的第一句话在这里。", TtsText.Cut.PUNCT, pauseMs = -5).map { it.pauseAfterMs })
    }

    @Test fun shortPiecesMergeInEveryMode() {
        for (m in TtsText.Cut.values()) {
            val out = TtsText.cut("好。今天天气不错我们出去走走吧。行。", m)
            out.forEach { assertTrue("$m ${it.text}", TtsText.units(it.text) >= 6) }
        }
    }

    @Test fun leadSplitRespectsPause() {
        val out = TtsText.leadSplit(TtsText.cut("傍晚的风从山口吹过来，远处的云慢慢染成了金色。", TtsText.Cut.PUNCT), pauseMs = 50)
        assertEquals(50, out[0].pauseAfterMs)
    }

    /** 中英混合：只读中文段里的数字，英文段原样（留给英文前端按英文读）；不含字母时与 normalize 完全相同 */
    @Test fun mixedNormalize() {
        for (t in listOf("今天是2026年12月29日，气温-5℃。", "电话13800138000", "50%的人", "价格3.5元")) assertEquals(n(t), TtsText.normalizeMixed(t))
        assertEquals("我有三个apple", TtsText.normalizeMixed("我有3个apple"))
        assertEquals("I have 3 apples，你呢？", TtsText.normalizeMixed("I have 3 apples，你呢？"))
        assertEquals("他在Google工作了五年。", TtsText.normalizeMixed("他在Google工作了5年。"))
        assertEquals("请在下午三点三十分之前提交report。", TtsText.normalizeMixed("请在下午3:30之前提交report。"))
        assertEquals("version 2.0版本", TtsText.normalizeMixed("version 2.0版本"))
        assertEquals("It costs \$3.50 at 13:30.", TtsText.normalizeMixed("It costs \$3.50 at 13:30."))
    }
}
