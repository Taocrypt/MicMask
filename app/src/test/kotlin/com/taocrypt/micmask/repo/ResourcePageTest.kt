package com.taocrypt.micmask.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** round8：下载提示入口 → 官网资源下载页锚点（不调 tr()） */
class ResourcePageTest {
    @Test fun urlWithAnchor() {
        assertEquals("https://micmask.taocrypt.com/resources/", ResourcePage.URL)
        assertEquals("https://micmask.taocrypt.com/resources/", ResourcePage.url(null))
        assertEquals("https://micmask.taocrypt.com/resources/?r=rvc-base#rvc-base", ResourcePage.url(ResourcePage.RVC_BASE))
        assertEquals(10, ResourcePage.ALL.toSet().size)
        assertTrue(ResourcePage.ALL.containsAll(listOf("rvc-base", "rvc-voice", "meanvc2-base", "meanvc2-voice", "gptsovits-base", "m5lite-base", "soundpack", "shizuku", "vocal-sep", "svc-voice")))
        // 阶段 B13：官网资源页 #vocal-sep / #svc-voice 两张卡片（页面同时认 ?r= 和 #，App 两个都带）
        assertEquals("https://micmask.taocrypt.com/resources/?r=vocal-sep#vocal-sep", ResourcePage.url(ResourcePage.VOCAL_SEP))
        assertEquals("https://micmask.taocrypt.com/resources/?r=svc-voice#svc-voice", ResourcePage.url(ResourcePage.SVC_VOICE))
    }

    @Test fun singleAnchorEntries() {
        assertEquals(listOf("meanvc2-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_MV2))
        assertEquals(listOf("soundpack"), ResourcePage.anchors(DownloadNetHint.TOPIC_SFX))
        assertEquals(listOf("rvc-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_RVC_BASE))
        assertEquals(listOf("rvc-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_FCPE))
        assertEquals(listOf("rvc-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_ASTRAF0))
        assertEquals(listOf("rvc-voice"), ResourcePage.anchors(DownloadNetHint.TOPIC_RVC_VOICE))
        assertEquals(listOf("gptsovits-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_TTS_BASE))
        assertEquals(listOf("gptsovits-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_TTS_VOICE))
        assertEquals(listOf("m5lite-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_M5))
        assertEquals(listOf("vocal-sep"), ResourcePage.anchors(DownloadNetHint.TOPIC_VOCALSEP))   // 分离模型下载失败弹窗
        assertEquals(listOf("vocal-sep"), ResourcePage.anchors(DownloadNetHint.TOPIC_VOCALSEP_HQ))   // test6：高质量档下载失败也去同一张卡片（两个压缩包同一链接）
        assertEquals(emptyList<String>(), ResourcePage.anchors(DownloadNetHint.TOPIC_GENERIC))
    }

    @Test fun ambiguousEntries() {
        for (t in listOf(DownloadNetHint.TOPIC_MODEL)) {
            assertEquals(listOf("rvc-voice"), ResourcePage.anchors(t, true))
            assertEquals(listOf("rvc-base", "rvc-voice"), ResourcePage.anchors(t, false))
            assertEquals(listOf("rvc-voice", "rvc-base"), ResourcePage.anchors(t, null))
        }
        assertEquals(listOf("gptsovits-base"), ResourcePage.anchors(DownloadNetHint.TOPIC_TTS))
    }

    @Test fun refinedThenAnchored() {
        // 下载中按正在下的文件细化后再选锚点（与弹窗同一路径：DownloadTopic.refine → ResourcePage.anchors）
        assertEquals(listOf("rvc-base"), ResourcePage.anchors(DownloadTopic.refine(DownloadNetHint.TOPIC_MODEL, "hubert_dyn8.onnx"), true))
        assertEquals(listOf("rvc-voice"), ResourcePage.anchors(DownloadTopic.refine(DownloadNetHint.TOPIC_MODEL, "myvoice_stream_b50_qdq.onnx"), false))
        assertEquals(listOf("gptsovits-base"), ResourcePage.anchors(DownloadTopic.refine(DownloadNetHint.TOPIC_TTS, "ref/zh_female.refbin")))
        assertEquals(listOf("gptsovits-base"), ResourcePage.anchors(DownloadTopic.refine(DownloadNetHint.TOPIC_TTS, "t2s_decoder.onnx")))
    }

    /** test13：虚拟声卡类目锚点与官网 site/resources 的 id 一致 */
    @Test fun vscAnchor() {
        assertEquals("vsc", ResourcePage.VSC)
        assertEquals("https://micmask.taocrypt.com/resources/?r=vsc#vsc", ResourcePage.url(ResourcePage.VSC))
    }
}
