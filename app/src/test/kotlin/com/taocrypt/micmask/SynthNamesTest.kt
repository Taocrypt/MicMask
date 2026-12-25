package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 合成器标准名 atri48_stream_* → micmask_stream_*：名字互转、收到新名时沿用旧文件、注入进程目录旧名清理 */
class SynthNamesTest {
    @Test fun names() {
        assertEquals("atri48_stream_qdq.onnx", SynthNames.voiceFile("atri48", "micmask_stream_qdq.onnx"))   // 默认音色文件名不变
        assertEquals("abc_stream_b50_qdq.onnx", SynthNames.voiceFile("abc", "micmask_stream_b50_qdq.onnx"))
        assertEquals("abc_stream_index.bin", SynthNames.voiceFile("abc", "micmask_stream_index.bin"))
        assertEquals("hubert_dyn8.onnx", SynthNames.voiceFile("abc", "hubert_dyn8.onnx"))
        assertEquals("micmask_stream_qdq.onnx", SynthNames.canonOf("atri48_stream_qdq.onnx", "atri48"))
        assertEquals("micmask_stream_compat.onnx", SynthNames.canonOf("my_voice_stream_compat.onnx", "my_voice"))
        assertEquals("micmask_stream_fp32.onnx", SynthNames.canonOf("micmask_stream_fp32.onnx", "micmask"))   // 音色恰好叫 micmask
        assertEquals("atri48_stream_d8.onnx", SynthNames.legacyName("micmask_stream_d8.onnx"))
        assertEquals("mv2_voice.emb", SynthNames.legacyName("mv2_voice.emb"))
        assertEquals("micmask_stream_index.bin", SynthNames.fromLegacy("atri48_stream_index.bin"))
        assertEquals("atri_net_g_t1024_q8.onnx", SynthNames.fromLegacy("atri_net_g_t1024_q8.onnx"))   // 已移除的句级合成器旧文件名（升级清理前可能还在）不被当成音色改名
        assertTrue(SynthNames.isCanon("micmask_stream_qdq.onnx"))
        assertFalse(SynthNames.isCanon("atri48_stream_qdq.onnx"))
        assertTrue(SynthNames.LEGACY_FILE.matches("atri48_stream_b50_qdq.onnx.part"))
        assertFalse(SynthNames.LEGACY_FILE.matches("atri48x_stream_qdq.onnx"))
        assertFalse(SynthNames.LEGACY_FILE.matches("atri_net_g_t1024_q8.onnx"))
    }

    private fun tmp(body: (File) -> Unit) {
        val d = Files.createTempDirectory("sn").toFile()
        try { body(d) } finally { d.deleteRecursively() }
    }
    private fun File.put(name: String, n: Int = 100) = File(this, name).apply { parentFile.mkdirs(); writeBytes(ByteArray(n)) }

    @Test fun adoptKeepsMtime() = tmp { root ->
        val s = File(root, "s_1_100")
        val old = s.put("atri48_stream_qdq.onnx").apply { setLastModified(1_600_000_000_000L) }
        assertFalse(SynthNames.adoptLegacy(s, "micmask_stream_qdq.onnx", 99))   // 大小不同 = 不是同一个模型
        assertTrue(SynthNames.adoptLegacy(s, "micmask_stream_qdq.onnx", 100))
        val nw = File(s, "micmask_stream_qdq.onnx")
        assertTrue(nw.isFile && !old.exists())
        assertEquals(1_600_000_000_000L, nw.lastModified())
        assertFalse(SynthNames.adoptLegacy(s, "micmask_stream_qdq.onnx", 100))  // 已有新名
        assertFalse(SynthNames.adoptLegacy(s, "hubert_dyn8.onnx", 100))
    }

    @Test fun pruneAllDirsIdempotent() = tmp { root ->
        root.put("atri48_stream_qdq.onnx")                       // 根目录平铺旧名：删
        root.put(".ortcache/atri48_stream_qdq.onnx.100.1.v1.ort")
        root.put("hubert_dyn8.onnx")                              // 基础模型：不动
        root.put(".ortcache/hubert_dyn8.onnx.1.2.v1.ort")
        val a = File(root, "s_a_100")                            // 当前音色：已有新名（正在用）+ 旧名残留
        val cur = a.put("micmask_stream_qdq.onnx")
        a.put("atri48_stream_qdq.onnx")
        a.put(".ortcache/atri48_stream_qdq.onnx.100.5.v1.ort", 50)
        a.put(".ortcache/micmask_stream_qdq.onnx.100.5.v1.ort", 50)
        a.put(".voccache/atri48_stream_qdq__100_5_f3.mmvoc", 30)
        a.put(".voccache/atri48_stream_qdq__100_5_f3.mtk25_v2.cache/blob", 20)
        a.put(".voccache/.mtk_npu_crash_v2.json", 5)              // 本机崩溃记录：不属于某个模型，不动
        val b = File(root, "s_b_200")                            // 别的音色：只有旧名 → 改名沿用，缓存删
        b.put("atri48_stream_b50_qdq.onnx", 200).setLastModified(1_500_000_000_000L)
        b.put("atri48_stream_b50_qdq.onnx.part", 10)
        b.put(".ortcache/atri48_stream_b50_qdq.onnx.200.9.v1.ort", 40)
        b.put(".voccache/atri48_stream_b50_qdq__200_9_f3.json", 3)
        val c = File(root, "s_c_100")                            // 正在用的旧名文件（假设）：连缓存一起留着
        val busy = c.put("atri48_stream_fp32.onnx")
        c.put(".ortcache/atri48_stream_fp32.onnx.100.7.v1.ort", 10)

        val r = SynthNames.pruneLegacy(root, setOf(cur.absolutePath, busy.absolutePath))
        assertEquals(1, r.renamed)
        assertTrue(File(b, "micmask_stream_b50_qdq.onnx").isFile)
        assertEquals(1_500_000_000_000L, File(b, "micmask_stream_b50_qdq.onnx").lastModified())
        // 删掉：根 2、a 4（模型、.ort、.mmvoc、.mtk 缓存目录）、b 3（.part、.ort、.json）
        assertEquals(9, r.files)
        assertEquals(100L + 100 + 100 + 50 + 30 + 20 + 10 + 40 + 3, r.bytes)
        assertTrue(cur.isFile && File(a, ".ortcache/micmask_stream_qdq.onnx.100.5.v1.ort").isFile && File(a, ".voccache/.mtk_npu_crash_v2.json").isFile)
        assertTrue(File(root, "hubert_dyn8.onnx").isFile && File(root, ".ortcache/hubert_dyn8.onnx.1.2.v1.ort").isFile)
        assertTrue(busy.isFile && File(c, ".ortcache/atri48_stream_fp32.onnx.100.7.v1.ort").isFile)
        val again = SynthNames.pruneLegacy(root, setOf(cur.absolutePath, busy.absolutePath))
        assertEquals(0, again.files); assertEquals(0, again.renamed); assertEquals(0L, again.bytes)
    }
}
