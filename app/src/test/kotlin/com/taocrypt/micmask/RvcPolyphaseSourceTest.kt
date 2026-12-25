package com.taocrypt.micmask

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RvcPolyphaseSourceTest {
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
