package com.taocrypt.micmask

import com.taocrypt.micmask.repo.VoicePreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** after-211：模型仓库音色试听的纯逻辑（url 解析、字段校验、镜像合并、缓存路径、缓存命中与下载校验） */
class VoicePreviewTest {
    private val ms = "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/models.json"
    private val cnb = "https://cnb.cool/Taocrypt/MicMask/-/git/raw/main/models.json"
    private fun hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private val sha = "75a3dc8e903cc4fd29eba635b1db7c8f36bd249bbd055435b65e842284d6fce2"
    private fun tmpDir(): File = Files.createTempDirectory("vp").toFile().also { it.deleteOnExit() }

    @Test fun resolveRelativeLikeOtherRepoFiles() {
        assertEquals("https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/previews/chuchu/male.m4a",
            VoicePreview.resolve(ms, "previews/chuchu/male.m4a"))
        assertEquals("https://cnb.cool/Taocrypt/MicMask/-/git/raw/main/previews/source/female.m4a",
            VoicePreview.resolve(cnb, "previews/source/female.m4a"))
        // 绝对地址原样；"/…" 按清单所在站点
        assertEquals("https://example.com/a.m4a", VoicePreview.resolve(ms, "https://example.com/a.m4a"))
        assertEquals("https://cnb.cool/x/y.m4a", VoicePreview.resolve(cnb, "/x/y.m4a"))
    }

    @Test fun clipOfValidatesFields() {
        val c = VoicePreview.clipOf(ms, "previews/chuchu/male.m4a", sha.uppercase(), 86501, 10.181, 12)
        assertNotNull(c); c!!
        assertEquals(sha, c.sha256)               // 统一小写
        assertEquals(86501L, c.size); assertEquals(12, c.pitch); assertEquals(10.181, c.duration, 1e-9)
        assertTrue(c.url.endsWith("/previews/chuchu/male.m4a"))
        // 缺 url / sha 不合法 / size 不合法 → 忽略
        assertNull(VoicePreview.clipOf(ms, "", sha, 1, 0.0, 0))
        assertNull(VoicePreview.clipOf(ms, null, sha, 1, 0.0, 0))
        assertNull(VoicePreview.clipOf(ms, "a.m4a", "", 1, 0.0, 0))
        assertNull(VoicePreview.clipOf(ms, "a.m4a", "abc", 1, 0.0, 0))
        assertNull(VoicePreview.clipOf(ms, "a.m4a", sha, 0, 0.0, 0))
        // 时长异常归 0，不影响可用
        assertEquals(0.0, VoicePreview.clipOf(ms, "a.m4a", sha, 5, Double.NaN, -12)!!.duration, 0.0)
    }

    @Test fun mirrorsOnlySameShaAndSize() {
        val a = VoicePreview.clipOf(ms, "previews/kn/female.m4a", sha, 100, 10.0, -12)!!
        val b = VoicePreview.clipOf(cnb, "previews/kn/female.m4a", sha, 100, 10.0, -12)!!
        val diffSha = VoicePreview.clipOf("https://mine.example/models.json", "p/kn.m4a", "0".repeat(64), 100, 10.0, -12)!!
        val diffSize = VoicePreview.clipOf("https://mine2.example/models.json", "p/kn.m4a", sha, 101, 10.0, -12)!!
        val m = VoicePreview.withMirrors(a, listOf(a, b, diffSha, diffSize, b))
        assertEquals(listOf(b.url), m.mirrors)
        assertEquals(listOf(a.url, b.url), m.sources)
        assertEquals(a.url, m.url)
        // 单仓库：没有镜像
        assertTrue(VoicePreview.withMirrors(a, listOf(a)).mirrors.isEmpty())
    }

    @Test fun cachePathsAreSafe() {
        val root = File("/c/previews")
        assertEquals(File("/c/previews/chuchu/male.m4a"), VoicePreview.cacheFile(root, "chuchu", "male"))
        assertEquals(File("/c/previews/.source/female.m4a"), VoicePreview.cacheFile(root, null, "female"))
        assertEquals("_", VoicePreview.safeId(".."))
        assertEquals("source", VoicePreview.safeId(".source"))
        assertEquals("a_b_c", VoicePreview.safeId("a/b\\c"))
        assertEquals("___", VoicePreview.safeId("初初音"))
        try { VoicePreview.cacheFile(root, "x", "../evil"); fail() } catch (_: IllegalArgumentException) { }
        assertEquals("chuchu/male", VoicePreview.token("chuchu", "male"))
        assertEquals(".source/male", VoicePreview.token(null, "male"))
    }

    @Test fun ensureHitsCacheAndVerifiesDownload() {
        val data = ByteArray(3000) { (it * 7).toByte() }
        val c = VoicePreview.Clip("https://a/x.m4a", hex(data), data.size.toLong(), mirrors = listOf("https://b/x.m4a"))
        val dst = File(tmpDir(), "v/male.m4a")
        var calls = 0
        var seen: List<String> = emptyList()
        // 首次：下载
        assertFalse(VoicePreview.ensure(dst, c) { src, f -> calls++; seen = src; f.writeBytes(data) })
        assertEquals(1, calls); assertEquals(listOf("https://a/x.m4a", "https://b/x.m4a"), seen)
        assertTrue(VoicePreview.cacheHit(dst, c))
        // 再次：命中缓存，不下载
        assertTrue(VoicePreview.ensure(dst, c) { _, _ -> calls++ })
        assertEquals(1, calls)
        // 缓存被改坏（同长度不同内容）：删掉重下
        dst.writeBytes(ByteArray(3000))
        assertFalse(VoicePreview.cacheHit(dst, c))
        assertFalse(VoicePreview.ensure(dst, c) { _, f -> calls++; f.writeBytes(data) })
        assertEquals(2, calls)
        // 仓库更新了试听（sha 变）：旧缓存不算命中
        val c2 = c.copy(sha256 = hex(data + 1), size = data.size + 1L)
        assertFalse(VoicePreview.cacheHit(dst, c2))
    }

    @Test fun ensureDeletesOnBadDownload() {
        val data = ByteArray(100) { it.toByte() }
        val c = VoicePreview.Clip("https://a/x.m4a", hex(data), 100)
        val dst = File(tmpDir(), "v/female.m4a")
        // 下到的内容不符 → 抛异常并删文件
        try { VoicePreview.ensure(dst, c) { _, f -> f.writeBytes(ByteArray(100)) }; fail() } catch (_: java.io.IOException) { }
        assertFalse(dst.exists())
        // 下载本身失败 → 异常原样抛出，不留文件
        try { VoicePreview.ensure(dst, c) { _, f -> f.writeBytes(data.copyOf(50)); throw java.io.IOException("HTTP 404") }; fail() }
        catch (e: java.io.IOException) { assertEquals("HTTP 404", e.message) }
        assertFalse(dst.exists())
    }

    @Test fun pickKeyRemembersChoice() {
        val both = setOf("male", "female")
        assertEquals("female", VoicePreview.pickKey("female", both))
        assertEquals("male", VoicePreview.pickKey("male", both))
        assertEquals("male", VoicePreview.pickKey(null, both))
        assertEquals("female", VoicePreview.pickKey("male", setOf("female")))   // 所选那段缺了就用另一段
        assertEquals("male", VoicePreview.pickKey("female", setOf("male")))
        assertNull(VoicePreview.pickKey("male", emptySet()))                   // 无试听
    }

    @Test fun pitchAndProgressText() {
        assertEquals("+12", VoicePreview.pitchText(12))
        assertEquals("-12", VoicePreview.pitchText(-12))
        assertEquals("0", VoicePreview.pitchText(0))
        assertEquals(0.5f, VoicePreview.progress(5000, 10000), 1e-6f)
        assertEquals(0f, VoicePreview.progress(10, 0), 0f)
        assertEquals(1f, VoicePreview.progress(12000, 10000), 0f)
    }
}
