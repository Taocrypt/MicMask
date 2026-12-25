package com.taocrypt.micmask

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 B12：「分离人声和伴奏」不可用就置灰 */
class SepSwitchTest {
    @Test fun notReadyGreyed() {
        val s = SepSwitch.of(stored = false, keepStored = true, ready = false, busy = false)
        assertFalse(s.checked); assertFalse(s.enabled); assertFalse(s.keepChecked); assertFalse(s.keepEnabled); assertTrue(s.showGetModel)
        assertFalse(SepSwitch.accept(true, ready = false))          // 点不开
        assertFalse(SepSwitch.effective(true, ready = false))
    }

    @Test fun readyAfterDownloadNotAutoOn() {
        var stored = false
        stored = SepSwitch.storedAfter(stored, ready = true)       // 下载 / 导入校验通过
        val s = SepSwitch.of(stored, keepStored = false, ready = true, busy = false)
        assertTrue(s.enabled); assertFalse(s.checked); assertFalse(s.showGetModel)
        assertFalse(s.keepEnabled)                                  // 主开关关着时另存也不可点
        assertTrue(SepSwitch.accept(true, ready = true))
        val on = SepSwitch.of(true, keepStored = true, ready = true, busy = false)
        assertTrue(on.checked && on.keepChecked && on.keepEnabled)
        assertFalse(SepSwitch.of(true, true, ready = true, busy = true).enabled)   // 转换中不可改
    }

    @Test fun storedOnButModelGone() {
        var stored = true
        val s = SepSwitch.of(stored, keepStored = true, ready = false, busy = false)
        assertFalse(s.checked); assertFalse(s.enabled); assertFalse(s.keepChecked); assertTrue(s.showGetModel)
        assertFalse(SepSwitch.effective(stored, ready = false))      // 运行时不分离
        stored = SepSwitch.storedAfter(stored, ready = false)
        assertFalse(stored)
        // 之后重新下载好：可用但保持关
        val again = SepSwitch.of(SepSwitch.storedAfter(stored, ready = true), keepStored = true, ready = true, busy = false)
        assertTrue(again.enabled); assertFalse(again.checked)
    }
}
