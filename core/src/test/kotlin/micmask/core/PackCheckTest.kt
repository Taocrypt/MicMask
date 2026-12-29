package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class PackCheckTest {
    private val h1 = "3068fddeb367fdd20941466809048ed31be9addf99ca6dec3824cbb5be1d05e1"
    private val h2 = "36bc6bfc4cfb80ec087efe3a325d520e97bf8025f5b907edf3b38fcb2ff239bd"

    @Test fun parsesSha256sumAndManifest() {
        val m = PackCheck.parse("SHA256SUMS", "$h1  g2pw.onnx\n${h2.uppercase()} *dir/g2pw_meta.txt\n# 注释\nbad line\n")
        assertEquals(mapOf("g2pw.onnx" to h1, "g2pw_meta.txt" to h2), m)
        val j = PackCheck.parse("manifest.json", "{\"files\":{\"a.onnx\":\"$h1\"}}")
        assertEquals(mapOf("a.onnx" to h1), j)
        val j2 = PackCheck.parse("x/manifest.json", "{\"files\":[{\"name\":\"b.txt\",\"sha256\":\"$h2\"}]}")
        assertEquals(mapOf("b.txt" to h2), j2)
        assertTrue(PackCheck.isManifest("pack/SHA256SUMS") && PackCheck.isManifest("g2pw.onnx.sha256") && !PackCheck.isManifest("g2pw.onnx"))
    }

    @Test fun hashesWhileCopying() {
        val out = ByteArrayOutputStream()
        val h = PackCheck.copyHashing(ByteArrayInputStream("abc".toByteArray()), out)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", h)
        assertEquals("abc", out.toString())
    }
}
