package com.taocrypt.micmask

import com.taocrypt.micmask.repo.DownloadNetRules
import com.taocrypt.micmask.repo.SlowDownloadDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadNetTest {
    @Test fun slowFiresOnceAfterWindow() {
        val d = SlowDownloadDetector()
        var fires = 0
        // 50 KB/s，每 200 ms 10 KB
        var t = 0L
        while (t <= 40_000L) { if (d.add(t, 10L * 1024)) fires++; t += 200 }
        assertEquals(1, fires)
        assertTrue(d.fired)
    }

    @Test fun slowNotBeforeWindow() {
        val d = SlowDownloadDetector()
        var t = 0L; var fired = false
        while (t < DownloadNetRules.SLOW_WINDOW_MS - 500) { fired = fired || d.add(t, 100); t += 200 }
        assertFalse(fired)
    }

    @Test fun fastNeverFires() {
        val d = SlowDownloadDetector()
        var t = 0L; var fired = false
        while (t <= 60_000L) { fired = fired || d.add(t, 100L * 1024); t += 200 }   // 500 KB/s
        assertFalse(fired)
    }

    @Test fun fastThenSlowFires() {
        val d = SlowDownloadDetector()
        var t = 0L; var fired = false
        while (t <= 20_000L) { fired = fired || d.add(t, 100L * 1024); t += 200 }
        assertFalse(fired)
        while (t <= 45_000L) { fired = fired || d.add(t, 2L * 1024); t += 200 }       // 10 KB/s
        assertTrue(fired)
    }

    @Test fun networkErrorClassification() {
        assertTrue(DownloadNetRules.isNetwork(java.net.SocketTimeoutException("Read timed out")))
        assertTrue(DownloadNetRules.isNetwork(java.net.UnknownHostException("Unable to resolve host \"x\"")))
        assertTrue(DownloadNetRules.isNetwork(java.io.EOFException("模型分片提前结束")))
        assertTrue(DownloadNetRules.isNetwork(java.io.IOException("cnb.cool：SocketTimeoutException；modelscope.cn：timeout")))
        assertTrue(DownloadNetRules.isNetwork(RuntimeException("wrap", java.net.SocketException("Connection reset"))))
        assertTrue(DownloadNetRules.isNetwork(IllegalStateException("HTTP 503")))
        assertFalse(DownloadNetRules.isNetwork(java.io.IOException("a.onnx 校验失败（sha256 不符）")))
        assertFalse(DownloadNetRules.isNetwork(java.io.IOException("a.onnx 下到的是 LFS 指针，仓库里这个对象还没上传")))
        assertFalse(DownloadNetRules.isNetwork(InterruptedException("已取消")))
        assertFalse(DownloadNetRules.isNetwork(null))
    }

    /** 阶段 B14（ph-1706）：魔搭 SSLHandshakeException 被 RepoFailures 包成 IOException 后，日志写真正的网络异常类名和入口名 */
    @Test fun netCauseAndTopicNameForLog() {
        val ssl = javax.net.ssl.SSLHandshakeException("connection closed").apply { initCause(java.io.EOFException("connection closed")) }
        val wrapped = com.taocrypt.micmask.repo.RepoFailures.combine(listOf("www.modelscope.ai/models/Taocrypt/MicMask" to ssl))
        assertTrue(DownloadNetRules.isNetwork(wrapped))
        assertEquals("SSLHandshakeException", DownloadNetRules.netCauseName(wrapped))
        assertEquals("UnknownHostException", DownloadNetRules.netCauseName(java.io.IOException("x", java.net.UnknownHostException("modelscope.ai"))))
        assertEquals(null, DownloadNetRules.netCauseName(java.io.IOException("a.onnx 校验不一致")))
        assertEquals("人声分离", DownloadNetRules.topicName(11))
        assertEquals("AstraF0", DownloadNetRules.topicName(12))
        assertEquals("高质量人声分离", DownloadNetRules.topicName(13))
        for (t in listOf(0, 1, 2, 3, 5, 6, 7, 8, 9, 10, 11, 12, 13)) assertTrue("topic $t 应有名字", DownloadNetRules.topicName(t) != "未知")
    }
}
