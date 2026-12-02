package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** NPU 组件下载 ENOENT：写文件前确保目录存在，建不成时请系统重建一次，仍不行抛 DirUnavailable */
class QnnPackDirTest {
    @Test fun createsMissingDir() {
        val root = Files.createTempDirectory("qnn").toFile()
        val dir = File(root, "files/qnn-2.42.0-V81")
        var recreated = 0
        QnnPack.ensureDir(dir, recreate = { recreated++ })
        assertTrue(dir.isDirectory)
        assertEquals(0, recreated)   // mkdirs 一次就成，不需要重建
        root.deleteRecursively()
    }

    @Test fun recreateThenRetry() {
        val root = Files.createTempDirectory("qnn").toFile()
        val files = File(root, "files")
        files.writeText("挡路的文件")   // 模拟 Android/data/<包名>/files 不可用：mkdirs 失败
        val dir = File(files, "qnn-2.42.0-V81")
        var recreated = 0
        QnnPack.ensureDir(dir, recreate = { recreated++; files.delete(); files.mkdirs() })   // 系统重建外部目录
        assertEquals(1, recreated)
        assertTrue(dir.isDirectory)
        root.deleteRecursively()
    }

    @Test fun failsWithClearMessage() {
        val root = Files.createTempDirectory("qnn").toFile()
        val files = File(root, "files").apply { writeText("x") }
        val dir = File(files, "qnn-2.42.0-V81")
        val logs = mutableListOf<String>()
        try {
            QnnPack.ensureDir(dir, recreate = {}, log = { logs += it }); fail("应抛 DirUnavailable")
        } catch (e: QnnPack.DirUnavailable) {
            assertEquals(false, e.gone)
            assertEquals(dir, e.dir)
            assertEquals("无法创建 NPU 组件目录：${dir.path}（可能被清理软件删除或无权限，请重启 App 再试）", e.message)
        }
        assertTrue(logs.isNotEmpty())
        root.deleteRecursively()
    }

    @Test fun dirStateForLog() {
        val s = QnnPack.dirState(File("/nonexistent/qnn"), "mounted")
        assertTrue(s, s.contains("存在=false") && s.contains("外部存储=mounted"))
    }
}
