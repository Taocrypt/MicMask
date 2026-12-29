package micmask.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PinyinSearchTest {
    private val ps = File(System.getProperty("user.dir")).resolve("../app/src/main/assets/tts/charmap.txt").canonicalFile
        .inputStream().use { PinyinSearch.load(it) }

    @Test fun initialsFullAndMixed() {
        assertTrue(ps.matches("你好，世界", "nh"))
        assertTrue(ps.matches("你好，世界", "nihao"))
        assertTrue(ps.matches("你好，世界", "nhsj"))       // 跳过标点
        assertTrue(ps.matches("你好，世界", "haoshi"))     // 从中间开始
        assertTrue(ps.matches("你好，世界", "nihsj"))      // 全拼和首字母混着
        assertTrue(ps.matches("我的音色 2", "wdys2"))
        assertTrue(ps.matches("重量级选手", "zl"))         // 多音字：zhong
        assertTrue(ps.matches("重新开始", "cxks"))         // 多音字：chong
        assertTrue(ps.matches("绿色", "lvse"))
        assertTrue(ps.matches("Hello 世界", "hello sj"))   // 多个词都要命中
        assertTrue(ps.matches("Hello 世界", "世界"))       // 原文子串
        assertTrue(ps.matches("MicMask 语音", "mmask") == false)
        assertTrue(ps.matches("MicMask 语音", "maskyy"))
        assertFalse(ps.matches("你好，世界", "nhx"))
        assertFalse(ps.matches("你好", "hn"))
        assertTrue(ps.matches("任何文本", ""))
    }
}
