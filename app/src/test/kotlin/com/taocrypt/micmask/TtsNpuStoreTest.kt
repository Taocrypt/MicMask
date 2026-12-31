package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 2026-12-31：M5 NPU 包（骁龙 npu/ + 天玑 npu-mtk/）与 GSV NPU 包（TTS 目录 npu/）的导入目标、钉值、选芯片、仓库白名单 */
class TtsNpuStoreTest {
    @Test fun m5ImportTargets() {
        assertEquals("npu/codec_npu4_fp16.onnx", M5NpuStore.importTarget("m5/npu/codec_npu4_fp16.onnx"))
        assertEquals("npu/codec_npu4_fp16.onnx.data", M5NpuStore.importTarget("codec_npu4_fp16.onnx.data"))
        assertEquals("npu/LICENSE.txt", M5NpuStore.importTarget("m5/npu/LICENSE.txt"))
        assertEquals("npu-mtk/m5_codec_mtk_f16w.tflite", M5NpuStore.importTarget("m5/npu-mtk/m5_codec_mtk_f16w.tflite"))
        assertEquals("npu-mtk/m5_codebooks_16x2048x256.f16", M5NpuStore.importTarget("m5_codebooks_16x2048x256.f16"))
        assertEquals("npu-mtk/NOTICE.txt", M5NpuStore.importTarget("m5/npu-mtk/NOTICE.txt"))
        assertNull(M5NpuStore.importTarget("LICENSE.txt"))
        assertNull(M5NpuStore.importTarget("m5/LICENSE"))
        assertNull(M5NpuStore.importTarget("m5/npu-mtk/README.md"))
    }

    @Test fun m5PinnedShaByDir() {
        val m5 = File("/x/m5")
        assertEquals(M5NpuStore.MODELS[1].sha256, M5NpuStore.pinnedSha(File(m5, "npu/codec_npu4_fp16.onnx.data"), m5))
        assertEquals(M5NpuStore.MTK_MODELS[0].sha256, M5NpuStore.pinnedSha(File(m5, "npu-mtk/m5_codec_mtk_f16w.tflite"), m5))
        // 同名 NOTICE 两个包内容不同：按目录取各自的钉值
        assertEquals(M5NpuStore.MTK_LEGAL[1].sha256, M5NpuStore.pinnedSha(File(m5, "npu-mtk/NOTICE.txt"), m5))
        assertEquals(M5NpuStore.LEGAL[1].sha256, M5NpuStore.pinnedSha(File(m5, "npu/NOTICE.txt"), m5))
        assertNull(M5NpuStore.pinnedSha(File(m5, "backbone.onnx"), m5))
    }

    /** 第 2 版图（QNN 2.42 修复）权重 .data 没变：缓存 / 失败记录必须按图 .onnx 的 sha + 版本号，旧图的 .fail.json 名字对不上 */
    @Test fun m5CacheKeyFollowsGraph() {
        val n = M5NpuStore.baseName("V75")
        assertEquals("codec_npu4_fp16.r${M5NpuStore.GRAPH_REV}_${M5NpuStore.MODELS[0].sha256.take(8)}_V75_${QnnPack.VERSION}", n)
        assertTrue(M5NpuStore.GRAPH_REV >= 2)
        val old = "codec_npu4_fp16.${M5NpuStore.MODELS[1].sha256.take(8)}_V75_${QnnPack.VERSION}"
        assertTrue(!"$old.fail.json".startsWith("$n."))
    }

    @Test fun vendorChoice() {
        assertEquals(M5NpuStore.Vendor.MTK, M5NpuStore.vendorOf(true, true, null))
        assertNull(M5NpuStore.vendorOf(true, false, null))
        assertEquals(M5NpuStore.Vendor.QNN, M5NpuStore.vendorOf(false, false, "V75"))
        assertNull(M5NpuStore.vendorOf(false, false, "V69"))
        assertNull(M5NpuStore.vendorOf(false, false, null))
    }

    @Test fun gsvImportTargets() {
        assertEquals("npu/vits_head.onnx", GsvNpuStore.importTarget("gsv/npu/vits_head.onnx"))
        assertEquals("npu/vits_head.onnx", GsvNpuStore.importTarget("vits_head.onnx"))
        assertEquals("npu/dec_w96_f16w.onnx", GsvNpuStore.importTarget("dec_w96_f16w.onnx"))
        assertEquals("npu/dec_w96_mtk.tflite", GsvNpuStore.importTarget("gsv/npu/dec_w96_mtk.tflite"))
        assertEquals("npu/check_ref.f32", GsvNpuStore.importTarget("gsv/npu/check_ref.f32"))
        assertEquals("npu/LICENSE.txt", GsvNpuStore.importTarget("gsv/npu/LICENSE.txt"))
        assertNull(GsvNpuStore.importTarget("check_ref.f32"))
        assertNull(GsvNpuStore.importTarget("m5/npu/LICENSE.txt"))
        assertNull(GsvNpuStore.importTarget("npu/NOTICE.txt"))
        // 互不抢：M5 的 NPU 包不认 GSV 的文件，GSV 不认 M5 的
        assertNull(M5NpuStore.importTarget("gsv/npu/vits_head.onnx"))
        assertNull(GsvNpuStore.importTarget("m5/npu/codec_npu4_fp16.onnx"))
    }

    @Test fun gsvPinnedSha() {
        val tts = File("/x/tts")
        assertEquals(GsvNpuStore.MTK_DEC.sha256, GsvNpuStore.pinnedSha(File(tts, "npu/dec_w96_mtk.tflite"), tts))
        assertNull(GsvNpuStore.pinnedSha(File(tts, "vits_head.onnx"), tts))
        assertEquals(setOf(GsvNpuStore.HEAD, GsvNpuStore.CHECK_Z, GsvNpuStore.CHECK_G, GsvNpuStore.CHECK_REF, GsvNpuStore.DEC_MTK),
            GsvNpuStore.models(M5NpuStore.Vendor.MTK).map { it.file }.toSet())
        assertTrue(GsvNpuStore.models(M5NpuStore.Vendor.QNN).any { it.file == GsvNpuStore.DEC_QNN })
    }

    @Test fun repoPackAllowList() {
        val ok = com.taocrypt.micmask.repo.ModelRepo.TTS_PACK_FILES.getValue(com.taocrypt.micmask.repo.ModelRepo.PACK_NPU)
        assertTrue("npu/vits_head.onnx" in ok && "npu/dec_w96_f16w.onnx" in ok && "npu/dec_w96_mtk.tflite" in ok && "npu/check_z.f32" in ok)
        assertTrue("vits_head.onnx" !in ok && "../vits.onnx" !in ok)
    }
}
