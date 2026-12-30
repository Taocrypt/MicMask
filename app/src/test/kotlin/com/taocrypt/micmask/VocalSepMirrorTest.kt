package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** test4：高质量档最后备选（GitHub 原文件）经镜像下载：地址拼接、按计划顺序试、失败切换、网页识别 */
class VocalSepMirrorTest {
    private val gh = VocalSepStore.HQ_URL

    @Test fun urlJoin() {
        assertEquals(gh, com.taocrypt.micmask.update.Updater.mirrorUrl(null, gh))
        assertEquals("https://gh.example.com/$gh", com.taocrypt.micmask.update.Updater.mirrorUrl("https://gh.example.com/", gh))
        assertEquals("https://m.example.org/p/$gh", com.taocrypt.micmask.update.Updater.mirrorUrl("https://m.example.org/p", gh))
    }

    @Test fun orderAndSwitch() {
        val tried = ArrayList<String>(); val logs = ArrayList<String>()
        val r = VocalSepMirror.tryBases(listOf("https://a.example.com", null, "https://b.example.com"), gh, log = { logs += it }) { url ->
            tried += url
            if (!url.startsWith("https://b.")) throw java.io.IOException("SSL 断开") else "ok"
        }
        assertEquals("ok", r)
        assertEquals(listOf("https://a.example.com/$gh", gh, "https://b.example.com/$gh"), tried)
        assertTrue(logs[0].contains("a.example.com") && logs[0].contains("失败") && logs[0].contains("换下一个"))
        assertTrue(logs[1].contains("GitHub 直连"))
        assertTrue(logs[2].contains("b.example.com") && logs[2].contains("成功"))
    }

    @Test fun firstWinsStops() {
        val tried = ArrayList<String>()
        VocalSepMirror.tryBases(listOf(null, "https://a.example.com"), gh, log = {}) { tried += it }
        assertEquals(listOf(gh), tried)
    }

    @Test fun allFailCombined() {
        try {
            VocalSepMirror.tryBases(listOf("https://a.example.com", null), gh, log = {}) { throw VocalSepMirror.HtmlPage("a.example.com") }
            fail()
        } catch (e: java.io.IOException) { assertTrue(e.message!!.isNotEmpty()) }
    }

    @Test fun cancelNotSwallowed() {
        var n = 0
        try {
            VocalSepMirror.tryBases(listOf("https://a.example.com", null), gh, log = {}) { n++; throw java.util.concurrent.CancellationException("已取消") }
            fail()
        } catch (_: java.util.concurrent.CancellationException) {}
        assertEquals(1, n)
    }

    @Test fun htmlAndNames() {
        assertTrue(VocalSepMirror.isHtml("text/html; charset=utf-8"))
        assertTrue(VocalSepMirror.isHtml(" Text/HTML"))
        assertFalse(VocalSepMirror.isHtml("application/octet-stream"))
        assertFalse(VocalSepMirror.isHtml(null))
        assertEquals("GitHub 直连", VocalSepMirror.name(null))
        assertEquals("gh.example.com", VocalSepMirror.name("https://gh.example.com/"))
    }
}
