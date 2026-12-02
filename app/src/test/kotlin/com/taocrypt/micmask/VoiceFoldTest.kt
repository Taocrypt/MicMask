package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地音色过多时折叠：超过 8 个显示前 6 个，选中的音色总会显示 */
class VoiceFoldTest {
    private fun voices(n: Int) = (1..n).map { "v$it" }

    @Test fun thresholds() {
        assertFalse(VoiceFold.folds(8))
        assertTrue(VoiceFold.folds(9))
        assertEquals(voices(8), VoiceFold.visible(voices(8), "v8", expanded = false))
        assertEquals(voices(6), VoiceFold.visible(voices(9), "v1", expanded = false))
        assertEquals(voices(20), VoiceFold.visible(voices(20), "v1", expanded = true))
        assertEquals(voices(6), VoiceFold.visible(voices(9), null, expanded = false))
    }

    @Test fun selectedAlwaysVisible() {
        val all = voices(12)
        assertEquals(voices(5) + "v10", VoiceFold.visible(all, "v10", expanded = false))
        assertEquals(voices(6), VoiceFold.visible(all, "v6", expanded = false))
        assertEquals(voices(6), VoiceFold.visible(all, "gone", expanded = false))
    }

    @Test fun dragIndicesMapToFullList() {
        val all = voices(12)
        val prefix = VoiceFold.visible(all, "v2", false)
        assertEquals(1 to 4, VoiceFold.fullMove(all, prefix, 1, 4))
        val injected = VoiceFold.visible(all, "v10", false)   // v1..v5, v10
        // 选中音色往上拖：从实际位置 9 移到第 1 位
        assertEquals(9 to 0, VoiceFold.fullMove(all, injected, 5, 0))
        // 往下拖到补显示的选中音色那一格：落在 v5 的位置，而不是跳到 v10 的实际位置
        assertEquals(1 to 4, VoiceFold.fullMove(all, injected, 1, 5))
        assertEquals(-1 to -1, VoiceFold.fullMove(all, injected, 7, 0))
    }
}
