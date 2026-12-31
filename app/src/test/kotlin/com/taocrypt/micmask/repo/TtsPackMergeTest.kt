package com.taocrypt.micmask.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-31：清单 "ttsPacks"（TTS 可选包）多仓库按 id 合并、同 sha 文件当镜像、文件名白名单 */
class TtsPackMergeTest {
    private val sha1 = "a".repeat(64)
    private val sha2 = "b".repeat(64)
    private fun f(p: String, url: String, sha: String = sha1, size: Long = 10, parts: List<String> = emptyList()) =
        ModelRepo.RTts(p, url, sha, size, parts)
    private fun pack(id: String, vararg files: ModelRepo.RTts, name: String = id) = ModelRepo.RTtsPack(id, name, files = files.toList())

    @Test fun firstRepoWinsById() {
        val a = listOf(pack("gsv-g2pw", f("g2pw.onnx", "https://a/g2pw.onnx"), name = "A"))
        val b = listOf(pack("gsv-g2pw", f("g2pw.onnx", "https://b/g2pw.onnx"), name = "B"), pack("gsv-en-frontend", f("en_g2p.bin", "https://b/en_g2p.bin")))
        val out = ModelRepo.mergeTtsPacks(listOf(a, b))
        assertEquals(listOf("gsv-g2pw", "gsv-en-frontend"), out.map { it.id })
        assertEquals("A", out[0].name)
        assertEquals("https://a/g2pw.onnx", out[0].files[0].url)
    }

    @Test fun sameShaBecomesMirrorWithParts() {
        val a = listOf(pack("gsv-voice", f("gsv_sv.onnx", "https://a/p00", parts = listOf("https://a/p00", "https://a/p01"))))
        val b = listOf(pack("gsv-voice", f("gsv_sv.onnx", "https://b/gsv_sv.onnx")))
        val c = listOf(pack("gsv-voice", f("gsv_sv.onnx", "https://c/gsv_sv.onnx", sha = sha2)))   // 版本不同：不当镜像
        val d = listOf(pack("gsv-voice", f("gsv_sv.onnx", "https://d/gsv_sv.onnx", size = 11)))   // 大小不同：不当镜像
        val file = ModelRepo.mergeTtsPacks(listOf(a, b, c, d)).single().files.single()
        assertEquals(listOf(listOf("https://a/p00", "https://a/p01"), listOf("https://b/gsv_sv.onnx")), file.sources)
    }

    @Test fun duplicateSourceNotRepeated() {
        val a = listOf(pack("gsv-g2pw", f("g2pw_meta.txt", "https://x/m.txt")))
        val b = listOf(pack("gsv-g2pw", f("g2pw_meta.txt", "https://x/m.txt")))
        assertEquals(listOf(listOf("https://x/m.txt")), ModelRepo.mergeTtsPacks(listOf(a, b)).single().files.single().sources)
    }

    @Test fun emptyShaNeverMirrors() {
        val a = listOf(pack("gsv-g2pw", f("g2pw.onnx", "https://a/g", sha = "")))
        val b = listOf(pack("gsv-g2pw", f("g2pw.onnx", "https://b/g", sha = "")))
        assertEquals(1, ModelRepo.mergeTtsPacks(listOf(a, b)).single().files.single().sources.size)
    }

    @Test fun noPacks() {
        assertTrue(ModelRepo.mergeTtsPacks(listOf(emptyList(), emptyList())).isEmpty())
    }

    @Test fun allowListPerPack() {
        assertTrue(ModelRepo.ttsPackPathOk(ModelRepo.PACK_EN, "en_g2p.bin"))
        assertTrue(ModelRepo.ttsPackPathOk(ModelRepo.PACK_EN, "en_ws_bi.txt"))
        assertTrue(ModelRepo.ttsPackPathOk(ModelRepo.PACK_G2PW, "g2pw.onnx"))
        assertTrue(ModelRepo.ttsPackPathOk(ModelRepo.PACK_G2PW, "g2pw_meta.txt"))
        assertTrue(ModelRepo.ttsPackPathOk(ModelRepo.PACK_VOICE, "gsv_ssl_codes.onnx"))
        assertTrue(ModelRepo.ttsPackPathOk(ModelRepo.PACK_VOICE, "gsv_sv.onnx"))
        // 别的包的文件、基础模型、目录穿越、未知包都不认
        assertFalse(ModelRepo.ttsPackPathOk(ModelRepo.PACK_VOICE, "g2pw.onnx"))
        assertFalse(ModelRepo.ttsPackPathOk(ModelRepo.PACK_EN, "bert.onnx"))
        assertFalse(ModelRepo.ttsPackPathOk(ModelRepo.PACK_EN, "../en_g2p.bin"))
        assertFalse(ModelRepo.ttsPackPathOk(ModelRepo.PACK_G2PW, "sub/g2pw.onnx"))
        assertFalse(ModelRepo.ttsPackPathOk("other", "g2pw.onnx"))
    }

    @Test fun packSize() {
        assertEquals(30L, pack("gsv-g2pw", f("g2pw.onnx", "u", size = 20), f("g2pw_meta.txt", "v", size = 10)).size)
    }
}
