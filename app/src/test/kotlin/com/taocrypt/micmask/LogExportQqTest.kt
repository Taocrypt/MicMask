package com.taocrypt.micmask

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 导出日志选填 QQ 号：留空通过，填了必须 5–12 位数字 */
class LogExportQqTest {
    @Test fun emptyPasses() { assertTrue(LogExportCheck.qqValid("")); assertTrue(LogExportCheck.qqValid("   ")) }
    @Test fun digits5to12() {
        assertTrue(LogExportCheck.qqValid("10001"))
        assertTrue(LogExportCheck.qqValid("780988679"))
        assertTrue(LogExportCheck.qqValid("123456789012"))
        assertTrue(LogExportCheck.qqValid(" 780988679 "))
    }
    @Test fun rejectsBad() {
        assertFalse(LogExportCheck.qqValid("1234"))
        assertFalse(LogExportCheck.qqValid("1234567890123"))
        assertFalse(LogExportCheck.qqValid("12345a"))
        assertFalse(LogExportCheck.qqValid("７８０９８８６７９"))   // 全角数字不算
        assertFalse(LogExportCheck.qqValid("780 988 679"))
    }
}
