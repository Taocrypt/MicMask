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
}
