package com.taocrypt.micmask.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** round7：腾讯频道搜索 tag 按正在下的文件细化成基础 / 音色 */
class DownloadTopicTest {
    @Test fun blankItemKeepsEntry() {
        for (t in listOf(DownloadNetHint.TOPIC_MODEL, DownloadNetHint.TOPIC_TTS, DownloadNetHint.TOPIC_MV2))
            assertEquals(t, DownloadTopic.refine(t, ""))
    }

    @Test fun rvcBaseVsVoice() {
        assertEquals(DownloadNetHint.TOPIC_RVC_BASE, DownloadTopic.refine(DownloadNetHint.TOPIC_MODEL, "hubert_dyn8.onnx"))
        assertEquals(DownloadNetHint.TOPIC_RVC_BASE, DownloadTopic.refine(DownloadNetHint.TOPIC_MODEL, "rmvpe_q8.onnx"))
        assertEquals(DownloadNetHint.TOPIC_RVC_VOICE, DownloadTopic.refine(DownloadNetHint.TOPIC_MODEL, "myvoice_stream_b50_qdq.onnx"))
        assertEquals(DownloadNetHint.TOPIC_RVC_VOICE, DownloadTopic.refine(DownloadNetHint.TOPIC_MODEL, "myvoice_stream_index.bin"))
        assertTrue(DownloadTopic.isRvcBase("fcpe_q8.onnx"))
        assertTrue(DownloadTopic.isRvcBase("astraf0_fp32.onnx"))
        assertFalse(DownloadTopic.isRvcBase("myvoice.index.bin"))
    }

    @Test fun ttsBaseVsVoice() {
        assertEquals(DownloadNetHint.TOPIC_TTS_VOICE, DownloadTopic.refine(DownloadNetHint.TOPIC_TTS, "ref/zh_female.refbin"))
        assertEquals(DownloadNetHint.TOPIC_TTS_BASE, DownloadTopic.refine(DownloadNetHint.TOPIC_TTS, "t2s_decoder.onnx"))
    }

    @Test fun otherEntriesUnchanged() {
        assertEquals(DownloadNetHint.TOPIC_MV2, DownloadTopic.refine(DownloadNetHint.TOPIC_MV2, "speaker.int8.onnx"))
        assertEquals(DownloadNetHint.TOPIC_FCPE, DownloadTopic.refine(DownloadNetHint.TOPIC_FCPE, "fcpe_q8.onnx"))
        assertEquals(DownloadNetHint.TOPIC_ASTRAF0, DownloadTopic.refine(DownloadNetHint.TOPIC_ASTRAF0, "astraf0_fp32.onnx"))
        assertEquals(DownloadNetHint.TOPIC_GENERIC, DownloadTopic.refine(DownloadNetHint.TOPIC_GENERIC, "x.onnx"))
    }
}
