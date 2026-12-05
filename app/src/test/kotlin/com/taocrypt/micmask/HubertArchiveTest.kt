package com.taocrypt.micmask

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HubertArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val encoder = byteArrayOf(1, 2, 3)
    private val front = byteArrayOf(4, 5)

    @Test fun importsRootAndWrappedPackagesWithMetadata() {
        val expected = expectedModels()
        for (prefix in listOf("", "MicMask-models/")) {
            val target = temp.newFolder()
            val bytes = zip(prefix + "README.txt" to byteArrayOf(7), prefix + HubertNpu.TAIL to encoder,
                prefix + HubertNpu.FRONT to front)
            HubertNpu.installArchive(bytes.inputStream(), target, expected)
            assertArrayEquals(encoder, File(target, HubertNpu.TAIL).readBytes())
            assertArrayEquals(front, File(target, HubertNpu.FRONT).readBytes())
        }
    }

    @Test fun reportsMissingEntryAndPreservesVerifiedFileOnCorruptReplacement() {
        val expected = expectedModels()
        val target = temp.newFolder()
        val old = File(target, HubertNpu.TAIL).apply { writeBytes(encoder) }
        val wrong = zip(HubertNpu.TAIL to byteArrayOf(8, 9, 10), HubertNpu.FRONT to front)
        val hashFailure = assertThrows(IllegalStateException::class.java) {
            HubertNpu.installArchive(wrong.inputStream(), target, expected)
        }
        assertTrue(hashFailure.message.orEmpty().contains("SHA-256"))
        assertArrayEquals(encoder, old.readBytes())
        val missing = assertThrows(IllegalStateException::class.java) {
            HubertNpu.installArchive(zip(HubertNpu.TAIL to encoder).inputStream(), target, expected)
        }
        assertTrue(missing.message.orEmpty().contains(HubertNpu.FRONT))
        assertFalse(File(target, HubertNpu.FRONT).exists())
    }

    private fun expectedModels(): Map<String, Pair<Long, String>> {
        val reference = temp.newFolder()
        return mapOf(HubertNpu.TAIL to encoder, HubertNpu.FRONT to front).mapValues { (name, bytes) ->
            bytes.size.toLong() to QnnPack.sha256(File(reference, name).apply { writeBytes(bytes) })
        }
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(content)
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}
