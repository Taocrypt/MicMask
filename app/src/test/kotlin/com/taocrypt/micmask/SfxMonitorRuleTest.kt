package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.1.4-alpha.4：送麦时外放 + 耳返同开，音效仍在本机外放（耳返不含音效） */
class SfxMonitorRuleTest {
    @Test fun monitorDoesNotCarrySfx() = assertFalse(SfxMonitorRule.MONITOR_HAS_SFX)

    @Test fun earMonitorOnStillPlaysLocal() {
        // 12-08 真机：耳返开 + 在送麦，旧逻辑跳过外放 → 两头都听不到
        assertTrue(SfxMonitorRule.playLocal(monSwitch = true, earMonitor = true, injLive = true))
        assertEquals("App 媒体流外放", SfxMonitorRule.localPath(true, true, true))
    }

    @Test fun otherCombos() {
        assertTrue(SfxMonitorRule.playLocal(true, false, true))
        assertTrue(SfxMonitorRule.playLocal(true, true, false))
        assertTrue(SfxMonitorRule.playLocal(true, false, false))
        for (e in listOf(true, false)) for (l in listOf(true, false)) {
            assertFalse("开关关就不外放", SfxMonitorRule.playLocal(false, e, l))
            assertEquals("无（送麦时外放关）", SfxMonitorRule.localPath(false, e, l))
        }
    }
}
