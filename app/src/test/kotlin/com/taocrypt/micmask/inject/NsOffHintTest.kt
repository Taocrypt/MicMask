package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch33（追加）：系统降噪没生效时的提示按模式区分 */
class NsOffHintTest {
    @Test fun pick() {
        // AI 变声：不论后期效果是不是声卡卡片，都提示输入降噪；已开则不提示
        assertEquals(NsOffHint.AI_DN_IN, NsOffHint.pick(0, false))
        assertEquals(NsOffHint.NONE, NsOffHint.pick(0, true))
        // 虚拟声卡照旧提示清理卡（与 AI 输入降噪无关）
        assertEquals(NsOffHint.CLEAN_CARD, NsOffHint.pick(2, false))
        assertEquals(NsOffHint.CLEAN_CARD, NsOffHint.pick(2, true))
        assertEquals(NsOffHint.NONE, NsOffHint.pick(1, false))
    }
    @Test fun logTail() {
        assertTrue(NsOffHint.logTail(false, true).contains("「清理」卡"))
        assertTrue(NsOffHint.logTail(true, false).contains("输入降噪"))
        assertTrue(NsOffHint.logTail(true, true).contains("不提示"))
    }
}
