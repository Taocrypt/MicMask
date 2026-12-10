package com.taocrypt.micmask.desktop

import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeskBeaconPlatformTest {
    @Test
    fun platformIdentityMatchesDesktopPlatform() {
        assertEquals(DesktopPlatform.id, DeskBeacon.CHANNEL)
        assertEquals(DesktopPlatform.id, DeskBeacon.PLATFORM)
        assertEquals(if (DesktopPlatform.id == "linux") "Linux" else when (DesktopPlatform.id) {
            "windows" -> "Windows"
            "macos" -> "macOS"
            else -> "Desktop"
        }, DeskBeacon.osLabel(false))
    }

    @Test
    fun platformFilterAcceptsCurrentDesktopAndAllButNotOtherPlatforms() {
        assertTrue(DeskBeacon.forCurrentPlatform(JSONObject()))
        assertTrue(DeskBeacon.forCurrentPlatform(JSONObject().put("platforms", JSONArray(listOf(DesktopPlatform.id)))))
        assertTrue(DeskBeacon.forCurrentPlatform(JSONObject().put("plat", "desktop,all")))
        assertFalse(DeskBeacon.forCurrentPlatform(JSONObject().put("platforms", if (DesktopPlatform.id == "linux") "windows" else "linux")))
    }

    @Test
    fun noticesAndSlotsApplyTheSamePlatformFilter() {
        val config = JSONObject().put("notices", JSONArray(listOf(
            JSONObject().put("id", 1).put("title", "current").put("platforms", DesktopPlatform.id),
            JSONObject().put("id", 2).put("title", "windows").put("platforms", "windows"),
            JSONObject().put("id", 3).put("title", "all").put("platforms", "all"),
        ))).put("slots", JSONArray(listOf(
            JSONObject().put("id", 11).put("position", "about").put("title", "current").put("plat", DesktopPlatform.id),
            JSONObject().put("id", 12).put("position", "about").put("title", "windows").put("plat", "windows"),
            JSONObject().put("id", 13).put("position", "about").put("title", "desktop").put("plat", "desktop"),
        )))

        assertEquals(setOf(1L, 3L), DeskBeacon.notices(config).map { it.id }.toSet().let {
            if (DesktopPlatform.id == "windows") it + 2L else it
        })
        val slotIds = DeskBeacon.slots(config).map { it.id }.toSet()
        assertTrue(11L in slotIds || DesktopPlatform.id != "linux")
        assertTrue(13L in slotIds)
        if (DesktopPlatform.id == "linux") assertFalse(12L in slotIds)
    }
}
