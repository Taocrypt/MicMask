package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 2.1.4：进程内供音关键系统进程硬拒绝名单（与模块 loader.cpp 一致） */
class ZygDenyTest {
    @Test fun criticalExactAndProcesses() {
        for (p in listOf("com.android.systemui", "com.android.settings", "com.android.phone", "com.miui.home",
                "com.google.android.apps.nexuslauncher", "com.android.systemui:screenshot", "android"))
            assertTrue(p, ZygDeny.isCritical(p, emptySet()))
    }

    @Test fun gmsAndProvidersByPrefix() {
        for (p in listOf("com.google.android.gms", "com.google.android.gms.persistent", "com.google.android.gms:car",
                "com.google.process.gapps", "com.android.providers.media.module", "android.process.acore"))
            assertTrue(p, ZygDeny.isCritical(p, emptySet()))
    }

    @Test fun normalAppsAllowed() {
        for (p in listOf("com.tencent.mobileqq", "com.tencent.mm", "com.tencent.tmgp.sgame", "com.discord", "com.android.chrome",
                "com.google.android.apps.messaging", "com.android.systemuix", ""))
            assertFalse(p, ZygDeny.isCritical(p, emptySet()))
    }

    @Test fun dynamicHomeApps() {
        assertFalse(ZygDeny.isCritical("com.teslacoilsw.launcher", emptySet()))
        assertTrue(ZygDeny.isCritical("com.teslacoilsw.launcher", setOf("com.teslacoilsw.launcher")))
        assertEquals("桌面（本机 HOME 应用）", ZygDeny.reason("com.teslacoilsw.launcher", setOf("com.teslacoilsw.launcher")))
    }

    @Test fun filterKeepsOrderAndRejects() {
        val sel = listOf("com.tencent.mobileqq", "com.android.systemui", "com.tencent.mm", "com.google.android.gms")
        assertEquals(listOf("com.tencent.mobileqq", "com.tencent.mm"), ZygDeny.allowed(sel, emptySet()))
        assertEquals(listOf("com.android.systemui", "com.google.android.gms"), ZygDeny.rejected(sel, emptySet()))
        assertNull(ZygDeny.reason("com.tencent.mm", emptySet()))
    }

    /** App 名单与 loader.cpp 的 kDenyExact / kDenyPrefix 一字不差（找不到源码时跳过） */
    @Test fun matchesLoader() {
        val f = listOf("../tools/magisk-module/native/loader.cpp", "tools/magisk-module/native/loader.cpp").map(::File).firstOrNull { it.isFile } ?: return
        val src = f.readText()
        fun arr(name: String) = Regex("""$name\[\]\s*=\s*\{(.*?)\};""", RegexOption.DOT_MATCHES_ALL).find(src)!!.groupValues[1]
            .lines().map { it.substringBefore("//") }.joinToString(" ")
            .let { Regex("\"([^\"]+)\"").findAll(it).map { m -> m.groupValues[1] }.toSet() }
        assertEquals(ZygDeny.EXACT.keys, arr("kDenyExact"))
        assertEquals(ZygDeny.PREFIX.keys, arr("kDenyPrefix"))
    }
}
