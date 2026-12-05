package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** NPU 组件目录：真实原因、内部备用目录（仅系统权限模式）、下载完成前整体校验、两处都认 / 都删 */
class QnnPackFallbackTest {
    private fun blocked(root: File): File = File(root, "files").apply { writeText("挡路的文件") }

    @Test fun defaultRuntimeKeepsTheMainlineArchitecture() {
        assertEquals("V75", QnnPack.deviceArch("SM8635", qairt252 = false))
        assertEquals("V79", QnnPack.deviceArch("SM8735", qairt252 = false))
        assertEquals("V73", QnnPack.deviceArch("SM8635", qairt252 = true))
        assertEquals("V73", QnnPack.deviceArch("SM8735", qairt252 = true))
        assertNull(QnnPack.deviceArch("SM8950", qairt252 = false))
    }

    @Test fun mkdirsWhyGivesRealCause() {
        val root = Files.createTempDirectory("qnn").toFile()
        val why = Dirs.mkdirsWhy(File(blocked(root), "qnn-2.42.0-V81"))
        assertNotNull(why)
        assertTrue(why!!, why.contains("Exception"))   // 异常类名 + 信息，不再是 mkdirs 的 false
        assertNull(Dirs.mkdirsWhy(File(root, "ok/a/b")))
        root.deleteRecursively()
    }

    @Test fun failureCarriesWhy() {
        val root = Files.createTempDirectory("qnn").toFile()
        val dir = File(blocked(root), "qnn-2.42.0-V81")
        try { QnnPack.ensureDir(dir, recreate = {}); fail() } catch (e: QnnPack.DirUnavailable) {
            assertFalse(e.gone); assertNotNull(e.why)
        }
        root.deleteRecursively()
    }

    @Test fun pickDirUsesFallbackOnlyWhenGiven() {
        val root = Files.createTempDirectory("qnn").toFile()
        val primary = File(blocked(root), "qnn-2.42.0-V81")
        val fb = QnnPack.fallbackDir(File(root, "internal"), "V81")
        val logs = mutableListOf<String>()
        assertEquals(fb, QnnPack.pickDir(primary, fb, recreate = {}, log = { logs += it }))
        assertTrue(fb.isDirectory)
        assertTrue(logs.any { it.contains("备用目录") })
        try { QnnPack.pickDir(primary, null, recreate = {}); fail("没有备用目录应直接报错") } catch (e: QnnPack.DirUnavailable) { assertEquals(primary, e.dir) }
        val ok = File(root, "ext/qnn-2.42.0-V81")
        assertEquals(ok, QnnPack.pickDir(ok, fb, recreate = {}))   // 外部能建就用外部
        root.deleteRecursively()
    }

    @Test fun verifyFilesBeforeMark() {
        val root = Files.createTempDirectory("qnn").toFile()
        val d = File(root, "q").apply { mkdirs() }
        File(d, "a.so").writeText("hello")
        val good = QnnPack.sha256(File(d, "a.so"))
        assertNull(QnnPack.verifyFiles(d, listOf("a.so"), mapOf("a.so" to good)))
        assertEquals("缺少 b.so", QnnPack.verifyFiles(d, listOf("a.so", "b.so"), mapOf("a.so" to good, "b.so" to good)))
        assertTrue(QnnPack.verifyFiles(d, listOf("a.so"), mapOf("a.so" to "00"))!!.contains("校验不符"))
        d.deleteRecursively()
        assertTrue(QnnPack.verifyFiles(d, listOf("a.so"), mapOf("a.so" to good))!!.startsWith("目录不存在"))
        root.deleteRecursively()
    }

    @Test fun installedDirFindsEither() {
        val root = Files.createTempDirectory("qnn").toFile()
        val ext = File(root, "ext/qnn-2.42.0-V81"); val inn = File(root, "in/qnn-2.42.0-V81")
        inn.mkdirs()
        QnnPack.files("V81").forEach { File(inn, it).writeText("x") }
        File(inn, "ok.txt").writeText("qnn")
        assertEquals(inn, QnnPack.installedDir(listOf(ext, inn), "V81"))
        assertNull(QnnPack.installedDir(listOf(ext), "V81"))
        assertTrue(QnnPack.deleteAll(listOf(ext, inn)))
        assertFalse(inn.exists())
        root.deleteRecursively()
    }

    @Test fun corruptComponentDoesNotPublishShellCache() {
        val root = Files.createTempDirectory("qnn-transfer").toFile()
        val arch = "V68"
        try {
            val failure = runCatching { QnnPack.installFromApp(root, arch) { it.writeText("corrupt") } }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("校验不符"))
            assertFalse(QnnPack.installed(File(root, QnnPack.dirName(arch)), arch))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun shellSourcesInternalOnlyInPrivMode() {
        val shell = QnnPack.shellSources("com.taocrypt.micmask", "V81")
        assertEquals(listOf("com.taocrypt.micmask", BuildConfig.APPLICATION_ID).distinct().map {
            File("/storage/emulated/0/Android/data/$it/files/qnn-2.42.0-V81")
        }, shell)
        assertTrue(QnnPack.shellSources(null, "V81").first().path.contains(BuildConfig.APPLICATION_ID))
        val priv = QnnPack.shellSources("com.taocrypt.micmask", "V81", File("/data/user/0/com.taocrypt.micmask/files"))
        assertEquals(File("/data/user/0/com.taocrypt.micmask/files/qnn-2.42.0-V81"), priv.last())
        assertEquals(QnnPack.fallbackDir(File("/data/user/0/com.taocrypt.micmask/files"), "V81"), priv.last())
    }

    @Test fun extOrInternalForAppOnlyDirs() {
        val root = Files.createTempDirectory("qnn").toFile()
        val logs = mutableListOf<String>()
        val inn = File(root, "in/tts")
        assertEquals(inn, Dirs.extOrInternal(File(blocked(root), "tts"), inn, "TTS") { logs += it })
        assertTrue(inn.isDirectory); assertEquals(1, logs.size)
        val ext = File(root, "ext/tts")
        assertEquals(ext, Dirs.extOrInternal(ext, inn, "TTS") { logs += it })
        root.deleteRecursively()
    }

    @Test fun snapdragonEditionSelects252From888WithoutTheRawHubertPlugin() {
        val supported = listOf("SM8350", "SM8350P", "SM8450", "SM8475", "SM8550", "SM8550-AC", "SM8650", "SM8750", "SM8850", "SM8950")
        supported.forEach { soc ->
            val arch = requireNotNull(QnnPack.archOf(soc))
            assertEquals(soc, "2.52.0", QnnPack.runtimeVersion(soc, arch, true))
            assertEquals(soc, "2.42.0", QnnPack.runtimeVersion(soc, arch, false))
        }
        assertEquals("2.42.0", QnnPack.runtimeVersion("SM7550", "V73", true))
        assertEquals("2.42.0", QnnPack.runtimeVersion("SM8350", "V75", true))
        assertFalse(QnnPack.rawHubertSupported("SM8350"))
    }

    @Test fun dualHtpIsLimitedToEligibleHighEndTargets() {
        listOf("SM8750", "SM8850", "SM8950").forEach { assertTrue(S5Hubert.dualSocSupported(it)) }
        listOf("SM8350", "SM8650", "SM8735", "SM7550").forEach { assertFalse(S5Hubert.dualSocSupported(it)) }
    }

    @Test fun rawHubertRequiresFlagshipSocEvenWhenTheHtpArchMatches() {
        val supported = mapOf(
            "SM8550" to "V73", "SM8635" to "V73", "SM8650" to "V75",
            "SM8735" to "V73", "SM8750" to "V79", "SM8845" to "V81",
            "SM8850" to "V81", "SM8950" to "V85", "SM8975" to "V85",
        )
        supported.forEach { (soc, arch) ->
            assertTrue(soc, QnnPack.rawHubertSupported(soc))
            assertEquals(arch, QnnPack.archOf(soc))
            assertEquals(soc != "SM8635" && soc != "SM8735", QnnPack.rawHubertCanCompile(soc))
        }
        assertTrue(QnnPack.rawHubertSupported(" sm8650p "))
        listOf(null, "SM8475", "SM7550", "SM7675", "SM7635", "SM9999").forEach {
            assertFalse(QnnPack.rawHubertSupported(it))
        }
    }

    @Test fun sm8635UsesV73LibrariesAndRemainsUnverified() {
        val arch = requireNotNull(QnnPack.archOf("SM8635"))
        assertEquals("V73", arch)
        assertEquals(arch, QnnPack.archOf("SM8635P"))
        assertEquals("V75", QnnPack.archOf("SM8650"))
        assertTrue("libQnnHtpV73Stub.so" in QnnPack.files(arch))
        assertTrue("libQnnHtpV73Skel.so" in QnnPack.files(arch))
        assertFalse(QnnPack.verified(arch))
    }
}
