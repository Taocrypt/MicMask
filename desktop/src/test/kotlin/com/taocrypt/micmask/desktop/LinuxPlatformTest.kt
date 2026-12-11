package com.taocrypt.micmask.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxPlatformTest {
    @Test
    fun dataDirectoryUsesXdgDataHomeOrLocalShareFallback() {
        assertEquals(File("/srv/user-data/micmask"), DesktopPlatform.linuxDataDirectory(File("/home/test"), "/srv/user-data"))
        assertEquals(File("/home/test/.local/share/micmask"), DesktopPlatform.linuxDataDirectory(File("/home/test"), null))
        assertEquals(File("/home/test/.local/share/micmask"), DesktopPlatform.linuxDataDirectory(File("/home/test"), "relative/path"))
    }

    @Test
    fun linuxConfigurationAndStateShareTheDataDirectory() {
        if (!DesktopPlatform.isLinux) return
        assertEquals(DesktopPlatform.dataDir.canonicalFile, DesktopPlatform.configDir.canonicalFile)
        assertEquals(DesktopPlatform.dataDir.canonicalFile, DesktopPlatform.stateDir.canonicalFile)
        assertEquals("micmask", DesktopPlatform.dataDir.name)
    }

    @Test
    fun legacyLogsAreCopiedWithoutDeletingOrOverwriting() {
        val root = Files.createTempDirectory("micmask-path-test").toFile()
        try {
            val first = File(root, "old-state/logs").apply { mkdirs() }
            val second = File(root, "legacy/logs").apply { mkdirs() }
            val target = File(root, "new-share/micmask/logs")
            val name = "micmask-desktop-20261210.log"
            File(first, name).writeText("state log")
            File(second, name).writeText("legacy log")
            File(first, "other-program.log").writeText("must not import")

            DesktopPlatform.importLegacyLogFiles(listOf(first, second), target)

            assertTrue(File(first, name).isFile)
            assertTrue(File(second, name).isFile)
            val imported = target.listFiles()?.filter { it.name.startsWith("micmask-desktop-") && it.extension == "log" }.orEmpty()
            assertEquals(2, imported.size)
            assertEquals(setOf("state log", "legacy log"), imported.map { it.readText() }.toSet())
            assertFalse(imported.any { it.name == "other-program.log" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun crashReportsAreCollectedOnlyWhenTheyBelongToMicMaskAndArePrivate() {
        val root = Files.createTempDirectory("micmask-crash-test").toFile()
        try {
            val source = File(root, "tmp").apply { mkdirs() }
            val destination = File(root, "share/micmask/logs")
            val report = "hs_err_pid12345.log"
            val unrelated = "hs_err_pid54321.log"
            val body = "Native frames: com.taocrypt.micmask.desktop.MainKt"
            File(source, report).writeText(body)
            File(source, unrelated).writeText("a crash report for another Java application")

            val collected = CrashFiles.collectFrom(listOf(source), destination)

            assertEquals(1, collected.size)
            assertTrue(File(destination, report).isFile)
            assertEquals(body, File(destination, report).readText())
            assertFalse(File(source, report).exists())
            assertTrue(File(source, unrelated).isFile)
            if (DesktopPlatform.isLinux) {
                assertEquals(0b111000000, Files.getPosixFilePermissions(destination.toPath()).fold(0) { n, p -> n or when (p) {
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ -> 0b100000000
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE -> 0b010000000
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE -> 0b001000000
                    else -> 0
                } })
                assertEquals(setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(File(destination, report).toPath()))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
