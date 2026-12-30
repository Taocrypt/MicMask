package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * GSV 文本前端单测（资源取 app/src/main/assets/tts，夹具在 src/test/resources/tts）：
 *  - 纯中文、不装 G2PW 时与改动前逐位一致（zh_golden.txt 由改动前的 TextFrontend 生成）
 *  - 中英切段与上游 LangSegmenter 的典型输出一致
 *  - 英文数字读法与 inflect 一致（en_numbers.txt）
 *  - 英文前端与上游 clean_text(…, "en") 对拍（en_golden.json，上游 GPT-SoVITS 生成）
 */
class TtsFrontendTest {
    private val assets = File(System.getProperty("user.dir")).resolve("../app/src/main/assets/tts").canonicalFile
    /** 可选英文前端包（不随 APK）：仓库里的源文件，或用 GSV_EN_DIR 指到解开的 gsv-en-frontend-model.zip */
    private val enDir = (System.getenv("GSV_EN_DIR")?.let(::File)
        ?: File(System.getProperty("user.dir")).resolve("../packs/gsv-en-frontend")).canonicalFile
    private val res = File(System.getProperty("user.dir")).resolve("src/test/resources/tts").canonicalFile

    @Test fun chineseWithoutG2pwIsUnchanged() {
        val fe = TextFrontend(assets)
        val sents = File(res, "zh_golden_sents.txt").readLines().filter { it.isNotBlank() }
        val gold = File(res, "zh_golden.txt").readLines()
        assertEquals(sents.size, gold.size)
        for ((s, g) in sents.zip(gold)) {
            val p = g.split('\t')
            val r = fe.g2p(s)
            assertEquals(s, p[0], r.phones.joinToString(" "))
            assertEquals(s, p[1], r.word2ph.joinToString(" "))
            assertEquals(s, p[2], r.norm)
            // 中英混合入口：不含拉丁字母时只有一段，且与 g2p 相同
            val m = fe.g2pMixed(s, EnglishG2p(enDir))
            if (!LangSplit.hasLatin(s)) {
                assertEquals(1, m.size)
                assertEquals(s, p[0], m[0].phones.joinToString(" "))
            }
        }
    }

    @Test fun wordEndsFollowSegmenter() {
        val fe = TextFrontend(assets)
        val t = "相应的解决方法如果人声小建议换麦克风"
        val ends = fe.wordEnds(t)
        assertTrue(ends.contains(t.length))
        // 词典里的词（解决、麦克风）不在中间断开；词前后是边界
        val j = t.indexOf("解决"); val m = t.indexOf("麦克风")
        assertTrue(ends.contains(j) && !ends.contains(j + 1) && ends.contains(j + 2))
        assertTrue(ends.contains(m) && !ends.contains(m + 1) && !ends.contains(m + 2))
        assertEquals(emptySet<Int>(), fe.wordEnds(""))
    }

    @Test fun langSplitMatchesUpstreamExamples() {
        fun sp(s: String) = LangSplit.split(s).map { it.lang to it.text }
        assertEquals(listOf("zh" to "当时", "en" to "ThinkPad T", "zh" to "60刚刚发布，一同推出的还有一款名为", "en" to "Advanced Dock", "zh" to "的扩展坞配件。"),
            sp("当时ThinkPad T60刚刚发布，一同推出的还有一款名为Advanced Dock的扩展坞配件。"))
        assertEquals(listOf("en" to "I have 3 apples，", "zh" to "你呢？"), sp("I have 3 apples，你呢？"))
        assertEquals(listOf("zh" to "我用", "en" to "GPT-SoVITS", "zh" to "做", "en" to "TTS。"), sp("我用GPT-SoVITS做TTS。"))
        assertEquals(listOf("zh" to "今天天气不错, ", "en" to "let's go hiking!"), sp("今天天气不错, let's go hiking!"))
        assertEquals(listOf("zh" to "我有3个", "en" to "apple"), sp("我有3个apple"))
        assertEquals(listOf("en" to "apple 3", "zh" to "个"), sp("apple 3个"))
        assertEquals(listOf("en" to "version 2.0", "zh" to "版本"), sp("version 2.0版本"))
        assertEquals(listOf("en" to "GPT4", "zh" to "很强"), sp("GPT4很强"))
        assertEquals(listOf("en" to "123abc，", "zh" to "好的"), sp("123abc，好的"))
        assertEquals(listOf("zh" to "他说：\"", "en" to "OK!\"", "zh" to "然后走了。"), sp("他说：\"OK!\"然后走了。"))
        assertEquals(listOf("zh" to "（注：", "en" to "see above）"), sp("（注：see above）"))
        assertEquals(listOf("zh" to "早上8点", "en" to "meeting"), sp("早上8点meeting"))
        assertEquals(listOf("en" to "Hello world."), sp("Hello world."))
        assertTrue(!LangSplit.hasLatin("纯中文，没有字母。123"))
    }

    @Test fun numbersMatchInflect() {
        for (l in File(res, "en_numbers.txt").readLines().filter { it.isNotBlank() }) {
            val p = l.split('\t')
            assertEquals(p[0], p[1], EnNum.cardinal(p[0], ""))
            assertEquals(p[0], p[2], EnNum.cardinal(p[0], "and"))
            assertEquals(p[0], p[4], EnNum.wordsOfOrdinal(EnNum.ordinalDigits(p[0])))
            // 上游 _expand_number（年份两位一组等）
            assertEquals(p[0], p[3], EnNormalize.normalize(p[0]))
        }
    }

    @Test fun wordSegmentAndNet() {
        val en = EnglishG2p(enDir)
        assertEquals(listOf("HH", "AH0", "L", "OW1"), en.qryword("hello"))
        // 复合词走 wordsegment（与上游一致的切分）
        assertEquals(en.qryword("live") + en.qryword("stream"), en.qryword("livestream"))
        // 词典外且切不开的词走 g2p_en 神经网络（上游输出）
        assertEquals("V OW1 K OW0 D ER0", en.qryword("vocoder").joinToString(" "))
    }

    @Test fun englishMatchesUpstream() {
        val en = EnglishG2p(enDir)
        val symbols = File(assets, "symbols.txt").readLines().map { it.trimEnd('\r') }.toSet()
        @Suppress("UNCHECKED_CAST")
        val items = MiniJson.parse(File(res, "en_golden.json").readText()) as List<Map<String, Any?>>
        var same = 0
        val diff = ArrayList<String>()
        for (it in items) {
            val s = it["s"] as String
            val r = en.g2p(s, symbols)
            assertEquals("norm「$s」", it["norm"], r.norm)
            @Suppress("UNCHECKED_CAST") val want = it["phones"] as List<String>
            if (want == r.phones) same++ else diff += s
        }
        println("英文前端与上游一致 $same/${items.size}；不同：$diff")
        // 差别只来自同形异音词的词性判断（上游用 nltk 词性标注），见 notes
        assertTrue("一致率太低：$same/${items.size}", same >= items.size - 4)
    }

    /** 英文前端是可选包：APK assets 里不能再有 en_*，包目录文件齐、SHA256SUMS 对得上（导入时按它校验） */
    @Test fun englishFrontendIsOptionalPack() {
        for (n in EnglishG2p.FILES) assertTrue("assets 里不该有 $n（改成可选包 gsv-en-frontend）", !File(assets, n).exists())
        assertTrue("英文前端包不全：$enDir", EnglishG2p.present(enDir))
        val sums = PackCheck.parse("SHA256SUMS", File(enDir, "SHA256SUMS").readText())
        for (n in EnglishG2p.FILES) {
            val got = File(enDir, n).inputStream().use { PackCheck.copyHashing(it, java.io.OutputStream.nullOutputStream()) }
            assertEquals("SHA256SUMS: $n", sums[n], got)
        }
    }

    /** 没装英文前端包（en = null）：含英文的文本不崩，英文略过、中文与纯中文前端逐位相同；纯英文得到空音素（编排层报「没有可读的汉字」） */
    @Test fun withoutEnglishPackLatinIsSkipped() {
        val fe = TextFrontend(assets)
        for (s in listOf("我用GPT-SoVITS做TTS。", "当时ThinkPad T60刚刚发布，一同推出的还有一款名为Advanced Dock的扩展坞配件。", "今天天气不错, let's go hiking!")) {
            val m = fe.g2pMixed(s, null)
            assertEquals(s, 1, m.size)
            assertEquals(s, LangSplit.ZH, m[0].lang)
            val r = fe.g2p(s)
            assertEquals(s, r.phones.joinToString(" "), m[0].phones.joinToString(" "))
            assertTrue(s, m[0].phones.isNotEmpty())
        }
        val en = fe.g2pMixed("Hello world.", null)
        val enIds = listOf("HH", "AH0", "L", "OW1", "W", "ER1", "D").map { fe.symbolId(it) }.toSet()
        assertTrue(en.all { p -> p.lang == LangSplit.ZH && p.phones.none { it in enIds } })
        // 有包时同一句会切出英文段
        assertTrue(fe.g2pMixed("我用GPT-SoVITS做TTS。", EnglishG2p(enDir)).any { it.lang == LangSplit.EN })
    }
}
