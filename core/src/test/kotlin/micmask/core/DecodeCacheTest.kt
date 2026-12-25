package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 阶段 B14：选文件的解码结果缓存（[DecodeCache]，用户 12-23 17:16） */
class DecodeCacheTest {
    private fun tmpDir(): File = Files.createTempDirectory("dc").toFile()

    private fun song(dir: File, name: String, size: Int, seed: Int): File =
        File(dir, name).also { f -> f.writeBytes(ByteArray(size) { ((it * 31 + seed) xor (it shr 7)).toByte() }) }

    /** 模拟一次解码并存进缓存，返回指纹 */
    private fun put(c: DecodeCache, src: File, n16: Int = 1600, frames: Long = 4410, protect: Set<String> = emptySet()): String {
        val fp = DecodeCache.fingerprint(src)
        val tmp = c.begin(fp)
        try {
            DecodeCache.writeF32(File(tmp, DecodeCache.M16), FloatArray(n16) { it / n16.toFloat() })
            File(tmp, DecodeCache.RAW).writeBytes(ByteArray((frames * 8).toInt()))
            assertNotNull(c.commit(tmp, fp, n16, 44100, frames, 44100, protect))
        } finally { c.end(tmp) }
        return fp
    }

    @Test fun hitAfterPut() {
        val d = tmpDir(); val c = DecodeCache(File(d, "cache"))
        val a = song(d, "心照.mp3", 3_500_000, 1)
        val fp = put(c, a)
        val h = c.find(DecodeCache.fingerprint(a))
        assertNotNull(h)
        assertEquals(1600, h!!.n16)
        assertArrayEquals(FloatArray(1600) { it / 1600f }, DecodeCache.readF32(h.m16, h.n16), 0f)
        // 快速预判：同一 URI + 大小 + 修改时间直接给指纹
        c.addHint(fp, "content://a/1", a.length(), 1234L)
        assertEquals(fp, c.hint("content://a/1", a.length(), 1234L))
        assertNull(c.hint("content://a/1", a.length(), 0L))   // 修改时间读不到时不预判
    }

    @Test fun hitWhenPathChanges() {
        val d = tmpDir(); val c = DecodeCache(File(d, "cache"))
        val a = song(d, "心照.mp3", 2_000_000, 7)
        put(c, a)
        // 同样内容换个路径 / 名字：指纹一样，命中
        val b = File(d, "sub/另一个名字.mp3").also { it.parentFile.mkdirs(); a.copyTo(it) }
        assertNull(c.hint("content://b/2", b.length(), 999L))
        assertNotNull(c.find(DecodeCache.fingerprint(b)))
    }

    @Test fun missAfterFileChanged() {
        val d = tmpDir(); val c = DecodeCache(File(d, "cache"))
        val a = song(d, "a.mp3", 3_500_000, 3)
        val fp0 = put(c, a)
        // 中间改一个字节（大小不变）：中段哈希变，不命中
        val bytes = a.readBytes(); bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte(); a.writeBytes(bytes)
        assertNotEquals(fp0, DecodeCache.fingerprint(a))
        assertNull(c.find(DecodeCache.fingerprint(a)))
        // 追加内容（大小变）：不命中
        a.appendBytes(ByteArray(10))
        assertNull(c.find(DecodeCache.fingerprint(a)))
    }

    @Test fun lengthMismatchIsMiss() {
        val d = tmpDir(); val c = DecodeCache(File(d, "cache"))
        val a = song(d, "a.mp3", 500_000, 5)
        val fp = put(c, a)
        File(File(c.root, fp), DecodeCache.RAW).appendBytes(ByteArray(3))   // 长度不对
        assertNull(c.find(fp))
        assertTrue("长度不对的那份应删掉", !File(c.root, fp).exists())
    }

    @Test fun pruneKeepsTwoAndSparesWritingAndProtected() {
        val d = tmpDir(); val c = DecodeCache(File(d, "cache"), keep = 2)
        val s1 = song(d, "1.mp3", 300_000, 11); val s2 = song(d, "2.mp3", 300_000, 12); val s3 = song(d, "3.mp3", 300_000, 13)
        // 第 4 个正在写（两次解码重叠：另一边已经开始写了）
        val s4 = song(d, "4.mp3", 300_000, 14)
        val f4 = DecodeCache.fingerprint(s4)
        val writing = c.begin(f4)
        File(writing, DecodeCache.RAW).writeBytes(ByteArray(80))
        val f1 = put(c, s1); Thread.sleep(15)
        val f2 = put(c, s2); Thread.sleep(15)
        // 存第 3 份时保护第 1 份（当前待转换的那份）：留 1 和 3，淘汰 2
        val f3 = put(c, s3, protect = setOf(f1))
        assertNotNull(c.find(f1)); assertNotNull(c.find(f3)); assertNull(c.find(f2))
        // 正在写的临时目录没被删，写完照常提交
        assertTrue(writing.isDirectory && File(writing, DecodeCache.RAW).length() == 80L)
        assertTrue(writing in c.writingNow())
        DecodeCache.writeF32(File(writing, DecodeCache.M16), FloatArray(10))
        assertNotNull(c.commit(writing, f4, 10, 44100, 10, 44100))
        c.end(writing)
        assertNotNull(c.find(f4))
        // 只剩最近的 2 份
        assertEquals(2, c.root.listFiles()!!.count { it.isDirectory })
        // 不在写的临时目录会被淘汰
        val stray = File(c.root, "x.tmp1").also { it.mkdirs() }
        c.prune()
        assertTrue(!stray.exists())
    }
}
