package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 阶段 B7：文件变声在 App 进程里加载 QNN，先把外部目录的组件复制到 App 内部目录（大小 / 版本变化才重新复制，SHA-256 校验） */
class QnnPackLocalCopyTest {
    private val arch = "V75"

    private fun setup(): Triple<File, File, Map<String, String?>> {
        val root = Files.createTempDirectory("qnnlocal").toFile()
        val src = File(root, "ext/qnn-${QnnPack.VERSION}-$arch").apply { mkdirs() }
        val r = java.util.Random(7)
        val hashes = HashMap<String, String?>()
        for (n in QnnPack.files(arch)) {
            val f = File(src, n); f.writeBytes(ByteArray(1000 + r.nextInt(500)).also { r.nextBytes(it) })
            hashes[n] = QnnPack.sha256(f)
        }
        File(src, "ok.txt").writeText("ok")
        return Triple(root, src, hashes)
    }

    @Test fun copiesThenReuses() {
        val (root, src, h) = setup()
        val dst = File(root, "nobackup/qnn-load")
        val (d1, why1) = QnnPack.localCopy(src, dst, arch, h)
        assertEquals(File(dst, "qnn-${QnnPack.VERSION}-$arch"), d1)
        assertTrue(why1, why1.contains("复制"))
        assertTrue(QnnPack.installed(d1, arch))
        for (n in QnnPack.files(arch)) assertEquals(h[n], QnnPack.sha256(File(d1, n)))
        val stamp = File(d1, QnnPack.files(arch)[0]).lastModified()
        Thread.sleep(20)
        val (d2, why2) = QnnPack.localCopy(src, dst, arch, h)
        assertEquals(d1, d2)
        assertTrue(why2, why2.startsWith("沿用"))
        assertEquals(stamp, File(d2, QnnPack.files(arch)[0]).lastModified())
        root.deleteRecursively()
    }

    @Test fun recopiesWhenSizeChangesAndDropsOldVersions() {
        val (root, src, h) = setup()
        val dst = File(root, "qnn-load")
        val old = File(dst, "qnn-2.40.0-$arch").apply { mkdirs(); File(this, "libQnnSystem.so").writeText("旧版本") }
        val (d, _) = QnnPack.localCopy(src, dst, arch, h)
        assertFalse("旧版本目录应删掉", old.exists())
        File(d, "libQnnHtp.so").writeText("短")   // 大小变了
        val (_, why) = QnnPack.localCopy(src, dst, arch, h)
        assertTrue(why, why.contains("复制"))
        assertEquals(h["libQnnHtp.so"], QnnPack.sha256(File(d, "libQnnHtp.so")))
        root.deleteRecursively()
    }

    @Test fun rejectsBadSource() {
        val (root, src, h) = setup()
        File(src, "libQnnSystem.so").appendText("被改过")
        try { QnnPack.localCopy(src, File(root, "qnn-load"), arch, h); fail("源文件校验不符应抛异常") } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("libQnnSystem.so"))
        }
        assertFalse(QnnPack.installed(File(root, "qnn-load/qnn-${QnnPack.VERSION}-$arch"), arch))
        root.deleteRecursively()
    }

    @Test fun inUseDirIsNotTouched() {
        val (root, src, h) = setup()
        val dst = File(root, "qnn-load")
        val (d, _) = QnnPack.localCopy(src, dst, arch, h)
        File(d, "libQnnHtp.so").writeText("短")
        val (d2, why) = QnnPack.localCopy(src, dst, arch, h, inUse = { it == d })
        assertEquals(d, d2)
        assertTrue(why, why.contains("已从这里加载"))
        assertEquals("短", File(d, "libQnnHtp.so").readText())
        root.deleteRecursively()
    }
}
