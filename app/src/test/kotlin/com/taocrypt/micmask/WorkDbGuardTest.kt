package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** fb-crash-2240：no_backup/androidx.work.workdb 不可读时整组删掉，删不掉报失败；正常时不动 */
class WorkDbGuardTest {
    private val files = listOf("androidx.work.workdb", "androidx.work.workdb-shm", "androidx.work.workdb-wal", "com.google.android.gms.appid-no-backup", "other.db").map { File("/nb", it) }

    @Test fun allReadableDoesNothing() {
        val deleted = mutableListOf<String>()
        val r = WorkDbGuard.check(files, { true }) { deleted += it.name; true }
        assertFalse(r.acted)
        assertTrue(deleted.isEmpty())
    }

    @Test fun unreadableDeletesWholeGroupOnly() {
        val deleted = mutableListOf<String>()
        val r = WorkDbGuard.check(files, { it.name != "androidx.work.workdb" }) { deleted += it.name; true }
        assertTrue(r.acted)
        assertEquals(listOf("androidx.work.workdb"), r.unreadable)
        assertEquals(listOf("androidx.work.workdb", "androidx.work.workdb-shm", "androidx.work.workdb-wal"), deleted)
        assertTrue(r.failed.isEmpty())
    }

    @Test fun deleteFailureReported() {
        val r = WorkDbGuard.check(files, { false }) { it.name.endsWith("-wal") }
        assertEquals(listOf("androidx.work.workdb", "androidx.work.workdb-shm"), r.failed)
        assertEquals(listOf("androidx.work.workdb-wal"), r.deleted)
    }

    @Test fun noWorkDbNoAction() {
        assertFalse(WorkDbGuard.check(listOf(File("/nb/x")), { false }) { true }.acted)
    }

    /** 真文件：可读的不删 */
    @Test fun realReadableFileKept() {
        val d = kotlin.io.path.createTempDirectory("wdb").toFile()
        val f = File(d, "androidx.work.workdb").apply { writeText("x") }
        val r = WorkDbGuard.check(d.listFiles()!!.toList(), { it.canRead() }) { it.delete() }
        assertFalse(r.acted); assertTrue(f.exists())
        d.deleteRecursively()
    }
}
