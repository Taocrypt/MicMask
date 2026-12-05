package com.taocrypt.micmask

import com.taocrypt.micmask.repo.RepoShare
import com.taocrypt.micmask.repo.RepoShare.Fill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RepoShareTest {
    private val u = "https://cnb.cool/someone/voices"

    @Test fun formatWithName() = assertEquals("MicMask 模型仓库：我的音色\n$u", RepoShare.format(" 我的音色 ", u))
    @Test fun formatNoName() = assertEquals("MicMask 模型仓库\n$u", RepoShare.format("", u))
    @Test fun formatEnglish() = assertEquals("MicMask model repo: Mine\n$u", RepoShare.format("Mine", u, english = true))

    @Test fun roundTrip() {
        assertEquals(RepoShare.Parsed("我的音色", u), RepoShare.parseShare(RepoShare.format("我的音色", u)))
        assertEquals(RepoShare.Parsed("", u), RepoShare.parseShare(RepoShare.format("", u)))
        assertEquals(RepoShare.Parsed("Mine", u), RepoShare.parseShare(RepoShare.format("Mine", u, true)))
    }
    @Test fun parseLenient() {
        // 前后有别的文字、半角冒号、多余空行、地址有全角符号
        assertEquals(RepoShare.Parsed("A", u), RepoShare.parseShare("看看这个\n  MicMask 模型仓库: A \n\n https：//cnb.cool/someone/voices \n"))
        // 地址和标题同一行
        assertEquals(RepoShare.Parsed("", u), RepoShare.parseShare("MicMask 模型仓库：$u"))
    }
    @Test fun parseNotShare() {
        assertNull(RepoShare.parseShare(u))
        assertNull(RepoShare.parseShare("MicMask 模型仓库：A"))
        assertNull(RepoShare.parseShare(null))
        assertNull(RepoShare.parseShare("MicMask 模型仓库：A\n随便一句话"))
    }

    @Test fun repoLinks() {
        assertEquals(u, RepoShare.repoLink(" $u "))
        assertEquals("https://cnb.build/someone/voices", RepoShare.repoLink("cnb.build/someone/voices"))
        assertEquals("https://modelscope.cn/models/someone/voices", RepoShare.repoLink("https://www.modelscope.cn/models/someone/voices".replace("www.", "")))
        assertEquals("https://github.com/someone/voices", RepoShare.repoLink("https://github.com/someone/voices"))
        assertEquals("https://example.com/a/models.json", RepoShare.repoLink("https://example.com/a/models.json"))
        assertEquals("https://example.com/a/models.json?x=1", RepoShare.repoLink("https://example.com/a/models.json?x=1"))
    }
    @Test fun notRepoLinks() {
        assertNull(RepoShare.repoLink("https://example.com/page"))
        assertNull(RepoShare.repoLink("https://github.com/someone"))
        assertNull(RepoShare.repoLink("https://cnb.cool"))
        assertNull(RepoShare.repoLink("someone/voices"))
        assertNull(RepoShare.repoLink("今天吃什么"))
        assertNull(RepoShare.repoLink("$u\n$u"))
        assertNull(RepoShare.repoLink(""))
        assertNull(RepoShare.repoLink(null))
    }

    @Test fun clipFill() {
        assertEquals(Fill.Filled("A", u), RepoShare.clipFill(RepoShare.format("A", u), emptyList()))
        assertEquals(Fill.Filled("", u), RepoShare.clipFill(u, listOf("https://cnb.cool/other/x")))
        assertEquals(Fill.None, RepoShare.clipFill("hello", emptyList()))
        assertEquals(Fill.None, RepoShare.clipFill(null, emptyList()))
    }
    @Test fun clipFillExists() {
        assertEquals(Fill.Exists(u), RepoShare.clipFill(u, listOf(u)))
        // 写法不同但清单地址相同（末尾斜杠）也算已添加
        assertEquals(Fill.Exists(u), RepoShare.clipFill(RepoShare.format("A", u), listOf("$u/")))
    }
}
