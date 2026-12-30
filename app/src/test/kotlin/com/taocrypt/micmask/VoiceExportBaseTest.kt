package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** round7（第 5 项）：导出音色「同时打包基础模型」按音高算法选文件 */
class VoiceExportBaseTest {
    private val H = "hubert_dyn8.onnx"; private val R = "rmvpe_q8.onnx"; private val F = "fcpe_q8.onnx"
    private fun pick(fcpe: Boolean, have: Set<String>) = VoiceExportBase.pick(fcpe, { it in have }, H, R, F)

    @Test fun rmvpeOnlyHubertRmvpe() {
        val p = pick(false, setOf(H, R, F))
        assertEquals(listOf(H, R), p.names)
        assertFalse(p.fcpeMissing)
    }

    @Test fun fcpeAddsFcpeKeepsRmvpe() {
        val p = pick(true, setOf(H, R, F))
        assertEquals(listOf(H, F, R), p.names)
        assertFalse(p.fcpeMissing)
    }

    @Test fun fcpeSelectedButNotDownloaded() {
        val p = pick(true, setOf(H, R))
        assertEquals(listOf(H, R), p.names)
        assertTrue(p.fcpeMissing)
    }

    @Test fun missingBaseFilesSkipped() {
        assertEquals(listOf(F), pick(true, setOf(F)).names)
        assertEquals(emptyList<String>(), pick(false, emptySet()).names)
    }

    /** AstraF0 与 FCPE 同一口径：HuBERT + AstraF0 + RMVPE；本机没有 AstraF0 时只打 HuBERT + RMVPE */
    @Test fun astraF0SameAsFcpe() {
        val A = "astraf0_fp32.onnx"
        val p = VoiceExportBase.pick(true, { it in setOf(H, R, A) }, H, R, A)
        assertEquals(listOf(H, A, R), p.names); assertFalse(p.fcpeMissing)
        val q = VoiceExportBase.pick(true, { it in setOf(H, R) }, H, R, A)
        assertEquals(listOf(H, R), q.names); assertTrue(q.fcpeMissing)
    }
}
