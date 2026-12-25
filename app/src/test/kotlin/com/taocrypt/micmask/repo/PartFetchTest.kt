package com.taocrypt.micmask.repo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * 阶段 B13（真机 ph-1610：人声分离模型从 CNB 下到第 10 秒 connection closed，弹了「模型下载失败（非网络）」）：
 * 分段重试 / 续传 / 校验过的段不重下，以及网络错误的分类。
 */
class PartFetchTest {

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun lfs(b: ByteArray, i: Int) = "https://cnb.build/taocrypt/MicMask/-/lfs/${sha(b)}?name=vocalsep__nvs-m-v1.pte.p00$i"

    /** 读到 [cutAt] 字节后抛 EOFException("connection closed")（模拟服务器断开） */
    private class Cut(private val data: ByteArray, private val cutAt: Int) : InputStream() {
        private var p = 0
        override fun read(): Int { if (p >= cutAt) throw java.io.EOFException("connection closed"); return if (p < data.size) data[p++].toInt() and 0xff else -1 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (p >= data.size) return -1
            if (p >= cutAt) throw java.io.EOFException("connection closed")
            val n = minOf(len, data.size - p, cutAt - p); System.arraycopy(data, p, b, off, n); p += n; return n
        }
    }

    private class Srv(val parts: Map<String, ByteArray>) : PartFetch.Http {
        val calls = ArrayList<Pair<String, Long>>()
        /** 每个地址前几次请求在第几个字节断开（用完就正常） */
        val cuts = HashMap<String, ArrayDeque<Int>>()
        var rangeOk = true
        var corruptOnce = HashSet<String>()
        override fun open(url: String, from: Long): PartFetch.Resp {
            calls += url to from
            val full = parts.getValue(url)
            val body = if (url in corruptOnce) { corruptOnce -= url; full.copyOf().also { it[0] = (it[0] + 1).toByte() } } else full
            val (code, data) = if (from > 0 && rangeOk) 206 to body.copyOfRange(from.toInt(), body.size) else 200 to body
            val cut = cuts[url]?.removeFirstOrNull()
            val ins: InputStream = if (cut != null) Cut(data, cut) else ByteArrayInputStream(data)
            return PartFetch.Resp(code, ins, data.size.toLong())
        }
    }

    private fun setup(): Triple<List<ByteArray>, List<String>, ByteArray> {
        val r = java.util.Random(3)
        val ps = listOf(300_000, 300_000, 123_457).map { n -> ByteArray(n).also { r.nextBytes(it) } }
        val urls = ps.mapIndexed { i, b -> lfs(b, i) }
        return Triple(ps, urls, ps.fold(ByteArray(0)) { a, b -> a + b })
    }

    @Test fun resumesBrokenSegmentWithRange() {
        val (ps, urls, all) = setup()
        val srv = Srv(urls.zip(ps).toMap())
        srv.cuts[urls[1]] = ArrayDeque(listOf(100_000, 50_000))          // 第 2 段断两次
        val dir = File.createTempFile("pfetch", "").also { it.delete() }; val dst = File(dir.parentFile, dir.name + ".bin")
        val logs = ArrayList<String>(); val sleeps = ArrayList<Long>()
        PartFetch(srv, log = { logs += it }, sleep = { sleeps += it }).fetch("人声分离", urls, dir, dst, all.size.toLong(), sha(all)) {}
        assertArrayEquals(all, dst.readBytes())
        // 第 2 段：0 → 断在 100000 → 从 100000 续 → 又断 50000 → 从 150000 续
        assertEquals(listOf(0L, 100_000L, 150_000L), srv.calls.filter { it.first == urls[1] }.map { it.second })
        assertEquals(listOf(1000L, 3000L), sleeps)                       // 退避
        assertTrue(logs.any { it.contains("第 2/3 段第 1/3 次重试") && it.contains("EOFException") })
        assertTrue(logs.any { it.contains("第 2/3 段第 2/3 次重试") })
        assertTrue(logs.any { it.contains("第 2/3 段完成") && it.contains("重试 2 次后成功") })
        assertFalse(dir.exists())                                         // 完成后分段目录删掉
        dst.delete()
    }

    @Test fun giveUpAfterThreeRetriesThenKeepVerifiedSegments() {
        val (ps, urls, all) = setup()
        val srv = Srv(urls.zip(ps).toMap())
        srv.cuts[urls[2]] = ArrayDeque(listOf(10, 10, 10, 10))           // 第 3 段 1 + 3 次都断
        val dir = File.createTempFile("pfetch", "").also { it.delete() }; val dst = File(dir.parentFile, dir.name + ".bin")
        val logs = ArrayList<String>()
        try {
            PartFetch(srv, log = { logs += it }, sleep = {}).fetch("人声分离", urls, dir, dst, all.size.toLong(), sha(all)) {}
            fail("应该失败")
        } catch (e: java.io.IOException) {
            assertTrue(DownloadNetRules.isNetwork(e))                     // 网络问题，弹「下载慢或中断？」
        }
        assertEquals(4, srv.calls.count { it.first == urls[2] })
        assertTrue(logs.any { it.contains("第 3/3 段重试 3 次仍失败") })
        // 再下一次：前两段已校验，不重下；第 3 段从断点续
        srv.calls.clear()
        PartFetch(srv, log = { logs += it }, sleep = {}).fetch("人声分离", urls, dir, dst, all.size.toLong(), sha(all)) {}
        assertArrayEquals(all, dst.readBytes())
        assertEquals(listOf(urls[2] to 40L), srv.calls)                  // 4 次各收 10 字节
        assertTrue(logs.any { it.contains("第 1/3 段已下完并校验过") })
        dst.delete()
    }

    @Test fun serverIgnoringRangeAndCorruptSegment() {
        val (ps, urls, all) = setup()
        val srv = Srv(urls.zip(ps).toMap()); srv.rangeOk = false
        srv.cuts[urls[0]] = ArrayDeque(listOf(7))
        srv.corruptOnce += urls[1]                                       // 第 2 段第一次内容不对：按 LFS oid 校验出来，重下
        val dir = File.createTempFile("pfetch", "").also { it.delete() }; val dst = File(dir.parentFile, dir.name + ".bin")
        val logs = ArrayList<String>()
        PartFetch(srv, log = { logs += it }, sleep = {}).fetch("人声分离", urls, dir, dst, all.size.toLong(), sha(all)) {}
        assertArrayEquals(all, dst.readBytes())                         // 回 200 时从头写，不会拼错
        assertTrue(logs.any { it.contains("第 2/3 段第 1/3 次重试") && it.contains("SHA-256 不符") })
        dst.delete()
    }

    @Test fun cancelIsNotRetried() {
        val (ps, urls, all) = setup()
        val srv = Srv(urls.zip(ps).toMap())
        val dir = File.createTempFile("pfetch", "").also { it.delete() }; val dst = File(dir.parentFile, dir.name + ".bin")
        try {
            PartFetch(srv, sleep = {}).fetch("人声分离", urls, dir, dst, all.size.toLong(), sha(all)) { if (it > 200_000) throw java.util.concurrent.CancellationException("已取消") }
            fail()
        } catch (_: java.util.concurrent.CancellationException) { }
        assertEquals(1, srv.calls.size)
        dir.deleteRecursively()
    }

    @Test fun oidFromCnbUrl() {
        val u = "https://cnb.build/taocrypt/MicMask/-/lfs/6aa95d9686bd5e1368da15359e2d13e2956351edcacda7b19aaba0f492e4e645?name=vocalsep__nvs-m-v1.pte.p000"
        assertEquals("6aa95d9686bd5e1368da15359e2d13e2956351edcacda7b19aaba0f492e4e645", PartFetch.oid(u))
        assertEquals(null, PartFetch.oid("https://modelscope.ai/models/x/resolve/master/vocalsep/a.p000"))
        assertEquals(16, PartFetch.key("https://example.com/a").length)
    }

    // ---------------------------------------------------------------- 分类（真机 ph-1610 的几种报错）

    private fun sslClosed() = javax.net.ssl.SSLHandshakeException("connection closed").apply { initCause(java.io.EOFException("connection closed")) }

    @Test fun classification() {
        val eof = java.io.EOFException("connection closed")
        val noModel = java.io.IOException("仓库里还没有人声分离模型")
        val mismatch = java.io.IOException("仓库里的人声分离模型和本版本要求的不一致（大小或 SHA-256 不同），不下载")
        assertTrue(DownloadNetRules.isNetwork(eof))
        assertTrue(DownloadNetRules.isNetwork(sslClosed()))
        // B12 的写法：包一层只带文字的 IOException，类名丢了 → 以前判成非网络
        assertTrue(DownloadNetRules.isNetwork(java.io.IOException("cnb.build/taocrypt/MicMask：connection closed")))
        assertFalse(DownloadNetRules.isNetwork(noModel))
        assertFalse(DownloadNetRules.isNetwork(mismatch))
        // 多个仓库：有一个是网络问题 → 网络问题；全是「没有」→ 非网络
        assertTrue(DownloadNetRules.isNetwork(RepoFailures.combine(listOf("modelscope.ai" to noModel, "cnb.build" to eof))))
        assertTrue(DownloadNetRules.isNetwork(RepoFailures.combine(listOf("www.modelscope.ai" to sslClosed()))))
        assertFalse(DownloadNetRules.isNetwork(RepoFailures.combine(listOf("voice.lsma.top/models.json" to noModel))))
        assertFalse(DownloadNetRules.isNetwork(RepoFailures.combine(listOf("www.modelscope.ai/models/Taocrypt/MicMas" to noModel, "x" to mismatch))))
        assertEquals("a：仓库里还没有人声分离模型；b：connection closed", RepoFailures.combine(listOf("a" to noModel, "b" to eof)).message)
        // 可重试：网络类、单段校验不对；「没有」、取消不重试
        assertTrue(PartFetch.retryable(eof)); assertTrue(PartFetch.retryable(sslClosed()))
        assertTrue(PartFetch.retryable(PartFetch.BadPart("x")))
        assertFalse(PartFetch.retryable(noModel))
        assertFalse(PartFetch.retryable(java.util.concurrent.CancellationException()))
    }
}
