package com.taocrypt.micmask.inject

import com.taocrypt.micmask.inject.ModuleRescueInfo.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.1.4：模块防卡开机自救的 App 侧纯逻辑 */
class ModuleRescueTest {
    private val soft = "time=2026-12-08 23:00:00 +0800\nepoch=1796742000\nmode=soft\naction=soft\nreason=micmask-zygisk\nincident=20261208-230000\nmanager=magisk\nprev_dur=200\n"

    @Test fun parsesRescue() {
        val r = ModuleRescueInfo.parseRescue(soft)!!
        assertEquals("soft", r.mode); assertEquals(1796742000L, r.epoch); assertEquals("micmask-zygisk", r.reason); assertEquals("magisk", r.manager)
        assertNull(ModuleRescueInfo.parseRescue(""))
        assertNull(ModuleRescueInfo.parseRescue("mode=normal\n"))
        assertEquals("unknown", ModuleRescueInfo.parseRescue("mode=hard\nepoch=x")!!.reason)
    }

    @Test fun currentModePrefersStatus() {
        assertEquals("soft", ModuleRescueInfo.currentMode("module=2.1.4-alpha.5\nmode=soft\nrescue=…", "mode=normal"))
        assertEquals("hard", ModuleRescueInfo.currentMode("", "mode=hard\nfail=0"))
        assertEquals("", ModuleRescueInfo.currentMode("module=2.1.1-alpha.23\nmodule_code=3", null))
    }

    @Test fun promptOnlyForNewUnresolved() {
        val r = ModuleRescueInfo.parseRescue(soft)
        assertTrue(ModuleRescueInfo.shouldPrompt(r, 0L, "soft"))
        assertTrue(ModuleRescueInfo.shouldPrompt(r, 0L, "hard"))
        assertTrue(ModuleRescueInfo.shouldPrompt(r, 0L, "partial"))
        assertFalse(ModuleRescueInfo.shouldPrompt(r, 1796742000L, "soft"))   // 已读
        assertFalse(ModuleRescueInfo.shouldPrompt(r, 0L, "normal"))          // 已全部恢复
        assertFalse(ModuleRescueInfo.shouldPrompt(r, 0L, ""))
        assertFalse(ModuleRescueInfo.shouldPrompt(null, 0L, "soft"))
    }

    @Test fun restoreScripts() {
        val p = ModuleRescueInfo.restoreScript(Kind.PRIV)
        assertTrue(p.contains("rm -f \$M/skip_mount")); assertFalse(p.contains("zygisk.off \$M/zygisk")); assertTrue(p.contains("rm -f \$M/disable"))
        val z = ModuleRescueInfo.restoreScript(Kind.ZYG)
        assertFalse(z.contains("rm -f \$M/skip_mount")); assertTrue(z.contains("mv \$M/zygisk.off \$M/zygisk"))
        val a = ModuleRescueInfo.restoreScript(Kind.ALL)
        assertTrue(a.contains("rm -f \$M/skip_mount") && a.contains("mv \$M/zygisk.off \$M/zygisk"))
        assertEquals("partial", ModuleRescueInfo.parseRestore("MM_OK mode=partial"))
        assertNull(ModuleRescueInfo.parseRestore("su: not found"))
    }
}
