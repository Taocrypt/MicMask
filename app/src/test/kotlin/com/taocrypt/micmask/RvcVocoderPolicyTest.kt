package com.taocrypt.micmask

import org.junit.Assert.*
import org.junit.Test

class RvcVocoderPolicyTest {
    @Test fun invalidateMeasuredProfilesOnlyWhenTheirCpuGraphsChange() {
        val qualified=listOf("hubert_dyn8.onnx","atri48_stream_qdq.onnx")
        assertTrue(RvcVocoderPolicy.keySuffix(true,qualified).contains(RvcVocoderPolicy.ID))
        assertEquals("",RvcVocoderPolicy.keySuffix(false,qualified))
        assertEquals("",RvcVocoderPolicy.keySuffix(true,listOf("atri48_stream_compat.onnx")))
    }
    @Test fun onlyQualifiedCpuQdqSlotsUseTheNewPolicy() {
        for (name in listOf("atri48_stream_qdq.onnx", "atri48_stream_b50_qdq.onnx")) {
            assertEquals(RvcVocoderPolicy.ID, RvcVocoderPolicy.forModel(true,name))
            assertEquals("", RvcVocoderPolicy.forModel(false,name))
        }
    }

    @Test fun featuresSplitModelsAndUnqualifiedVocoderFormatsKeepLegacyPolicy() {
        for (name in listOf("hubert_dyn8.onnx", "fcpe_q8.onnx", "rmvpe_q8.onnx",
            "atri48_stream_fp32.onnx", "atri48_stream_d8.onnx", "atri48_stream_compat.onnx", "pre.onnx", "decoder.onnx")) {
            assertEquals("",RvcVocoderPolicy.forModel(true,name))
        }
    }
}
