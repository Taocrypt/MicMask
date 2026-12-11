package com.taocrypt.micmask.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxAutoStartTest {
    @Test
    fun xdgConfigHomeAcceptsOnlyAbsolutePath() {
        val home = File("/home/test")
        assertEquals(File("/srv/config"), AutoStart.linuxConfigHome(home, "/srv/config"))
        assertEquals(File("/home/test/.config"), AutoStart.linuxConfigHome(home, "relative/config"))
        assertEquals(File("/home/test/.config"), AutoStart.linuxConfigHome(home, ""))
        assertEquals(File("/srv/config/autostart/micmask.desktop"), AutoStart.linuxAutostartFile(home, "/srv/config"))
    }

    @Test
    fun execEscapesDesktopEntrySpecialCharactersAndDoesNotUseShell() {
        val path = "/opt/Mic Mask\\bin\"app"
        assertEquals("Exec=\"/opt/Mic Mask\\\\bin\\\"app\" --tray", AutoStart.linuxExec(path))
    }

    @Test
    fun desktopEntryHasExpectedAppImageCommand() {
        val text = AutoStart.linuxDesktop("/tmp/MicMask.AppImage")
        assertTrue(text.contains("Type=Application"))
        assertTrue(text.contains("X-MicMask-AutoStart=true"))
        assertTrue(text.contains("Exec=\"/tmp/MicMask.AppImage\" --tray"))
        assertFalse(text.contains("sh -c"))
    }

    @Test
    fun autostartPathShapeMatchesXdgContract() {
        val root = Files.createTempDirectory("micmask-autostart-test").toFile()
        try {
            val file = AutoStart.linuxAutostartFile(root, File(root, "config").absolutePath)
            assertEquals("micmask.desktop", file.name)
            assertEquals("autostart", file.parentFile.name)
        } finally {
            root.deleteRecursively()
        }
    }
}
