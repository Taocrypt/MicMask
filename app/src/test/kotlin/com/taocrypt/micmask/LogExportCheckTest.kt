package com.taocrypt.micmask

import com.taocrypt.micmask.LogExportCheck.Issue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 导出日志：标题 / 原因必填，原因 ≥20 有效字且不能靠重复凑字数 */
class LogExportCheckTest {
    private fun issue(reason: String, title: String = "QQ 变声没声音") = LogExportCheck.check(title, reason).issue

    @Test fun genuineReasonsPass() {
        for (r in listOf(
            "QQ语音时变声没声音，微信语音时变声正常，重启也不行",
            "开始变声后对方听不到我的声音，换了音色也一样，日志里有报错",
            "我在王者荣耀里开麦说话，队友说听到的是原声不是变声后的",
            "The voice changer stops after ten seconds in QQ calls",
            "谢谢开发者！开麦以后声音一卡一卡的，看看日志能不能找到原因",   // 叠字「谢谢」「看看」不算凑数
        )) assertEquals(r, Issue.NONE, issue(r))
    }

    @Test fun titleRequired() {
        assertEquals(Issue.TITLE_EMPTY, issue("开始变声后对方听不到我的声音，换了音色也一样", title = ""))
        assertEquals(Issue.TITLE_EMPTY, issue("开始变声后对方听不到我的声音，换了音色也一样", title = "  。！ "))
        assertEquals(Issue.TITLE_EMPTY, issue("开始变声后对方听不到我的声音，换了音色也一样", title = "a"))
    }

    @Test fun tooShortCountsOnlyLettersAndDigits() {
        val r = LogExportCheck.check("卡顿", "变声卡顿，，，，，，，，，，，，，，！！！！！！      ")
        assertEquals(Issue.REASON_SHORT, r.issue)
        assertEquals(4, r.reasonCount)
        assertEquals(Issue.REASON_SHORT, issue(""))
        assertEquals(Issue.REASON_SHORT, issue("开麦后对方听到的是原声不是变声"))   // 15 字
    }

    @Test fun repeatedPaddingRejected() {
        for (r in listOf(
            "啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊啊",
            "卡顿卡顿卡顿卡顿卡顿卡顿卡顿卡顿卡顿卡顿",
            "一二一二一二一二一二一二一二一二一二一二一二",
            "变声没声音了怎么办变声没声音了怎么办啊啊",
            "变声没声音了怎么办，真的，变声没声音了怎么办，求助",   // 隔开的整句复制
            "1234567890123456789012345",
            "abcdefghijabcdefghijabcdefghij",
            "AAAAAAAAAAaaaaaaaaaaaaaaaa",                              // 大小写不敏感
            "开麦后对方听到的是原声不是变声1111111111",               // 15 字 + 连续数字凑数
        )) assertEquals(r, Issue.REASON_REPEAT, issue(r))
    }

    @Test fun rulesInIsolation() {
        val e = LogExportCheck.effective("Ab，c d!")
        assertEquals(listOf('a'.code, 'b'.code, 'c'.code, 'd'.code), e)
        // 单字连续 2 次保留，3 次起折叠；片段连续 2 次起折叠
        assertEquals(LogExportCheck.effective("谢谢"), LogExportCheck.collapse(LogExportCheck.effective("谢谢")))
        assertEquals(LogExportCheck.effective("好"), LogExportCheck.collapse(LogExportCheck.effective("好好好好")))
        assertEquals(LogExportCheck.effective("卡顿了"), LogExportCheck.collapse(LogExportCheck.effective("卡顿卡顿卡顿了")))
        // ≥4 字的复现整段算 1，3 字以内照常算
        assertEquals(6, LogExportCheck.novelty(LogExportCheck.effective("abcdXabcd")))   // 5 个单字 + 复现的 abcd 算 1
        assertEquals(7, LogExportCheck.novelty(LogExportCheck.effective("abcXabc")))
        assertTrue(LogExportCheck.reasonCount("x".repeat(5000)) <= 2)   // 很长也很快
    }
}
