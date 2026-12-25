package com.taocrypt.micmask

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RvcPolyphaseSourceTest {
    @Test fun failedCloseCannotBeWashedByNullOrAnotherSourceClose() {
        val files = RvcPolyphaseFileLease<Any>()
        val failed = Any(); assertSame(failed, files.getOrCreate { failed })
        assertNull(files.detach(sourceClosed = false, alternativeClosed = true))
        assertNull(files.detach(sourceClosed = true, alternativeClosed = true)) // null release
        val next = Any(); assertSame(next, files.getOrCreate { next })
        assertSame(next, files.detach(sourceClosed = true, alternativeClosed = true))
        assertNull(files.detach(sourceClosed = true, alternativeClosed = true))
    }
    @Test fun failedAlternativeCloseAlsoDetachesDirectoryForever() {
        val files = RvcPolyphaseFileLease<Any>(); val failed = files.getOrCreate { Any() }
        assertNull(files.detach(sourceClosed = true, alternativeClosed = false))
        val next = files.getOrCreate { Any() }; assertNotSame(failed, next)
        assertSame(next, files.detach(sourceClosed = true, alternativeClosed = true))
    }
    @Test fun exactOnnxFileCannotTrustANameOrOverwriteChangedContent() {
        val directory = Files.createTempDirectory("poly-exact-").toFile()
        try {
            val bytes = byteArrayOf(3, 5, 7)
            val file = RvcPolyphaseSource.materialize(directory, bytes)
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(file, RvcPolyphaseSource.materialize(directory, bytes))
            file.writeBytes(byteArrayOf(9, 5, 7))
            assertThrows(IllegalStateException::class.java) { RvcPolyphaseSource.materialize(directory, bytes) }
            assertArrayEquals(byteArrayOf(9, 5, 7), file.readBytes())
        } finally { directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    @Test fun sourceSnapshotIsNotANameOrStaleFileReceipt() {
        val file = Files.createTempFile("poly-source-", ".bin").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            val source = RvcPolyphaseSource.read(file)
            assertTrue(source.stamp.current()); assertEquals(64, source.stamp.sha256.length)
            file.appendBytes(byteArrayOf(4))
            assertFalse(source.stamp.current()); assertArrayEquals(byteArrayOf(1, 2, 3), source.bytes)
        } finally { file.delete() }
    }
}
