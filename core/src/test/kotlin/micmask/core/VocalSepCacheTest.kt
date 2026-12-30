package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 阶段 B12：分离结果复用。四种情况：换音色后命中、换路径后命中、文件被改后不命中、文件被删后不命中；
 * 另外：内部缓存只留 2 份、Music 文件不受清理影响、索引写盘后重新读出。
 */
class VocalSepCacheTest {
    private val model = VocalSep.MODEL_SHA256

    /** 变声参数（引擎、音色、变调、音量）—— 指纹算法根本不接收它们，这里只是模拟两次不同的变声 */
    private data class VcParams(val engine: String, val voice: String, val pitch: Float, val volV: Float)

    private fun dir() = Files.createTempDirectory("vsepcache").toFile()
    private fun song(f: File, seed: Long, size: Int = 3_500_000) { val r = java.util.Random(seed); f.writeBytes(ByteArray(size).also { r.nextBytes(it) }) }

    private fun putInternal(c: VocalSepCache, fp: String, n: Int = 10) {
        val t = c.begin(fp)
        File(t, "v.f32").writeBytes(ByteArray(n * 8)); File(t, "a.f32").writeBytes(ByteArray(n * 8)); File(t, "v16.f32").writeBytes(ByteArray(16))
        assertNotNull(c.commit(t, fp, mapOf("n" to n, "srcRate" to 44100)))
    }

    private val fileStore = object : VocalSepCache.Store {
        override fun open(uri: String) = File(uri).takeIf { it.isFile }?.inputStream()
    }

    private fun ext(f: File) = f.inputStream().use { VocalSepCache.sizeSha(it) }.let { (n, h) -> VocalSepCache.Ext(f.path, f.name, n, h) }

    @Test fun voiceChangeHits() {
        val d = dir()
        try {
            val f = File(d, "心照.mp3"); song(f, 1)
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val run1 = VcParams("svc", "Tim_Cook", 0f, 1f)
            val fp1 = VocalSepCache.fingerprint(f, model)
            assertNull(c.findInternal(fp1))           // 第一次没有，分离后存
            putInternal(c, fp1)
            val run2 = VcParams("rvc", "亚托莉", 5f, 1.5f)
            assertNotEquals(run1, run2)
            val fp2 = VocalSepCache.fingerprint(f, model)
            assertEquals(fp1, fp2)
            assertNotNull(c.findInternal(fp2))        // 换音色、引擎、变调、音量都命中
            assertNotEquals(fp1, VocalSepCache.fingerprint(f, "0".repeat(64)))   // 换分离模型不命中
        } finally { d.deleteRecursively() }
    }

    @Test fun pathChangeHits() {
        val d = dir()
        try {
            val f = File(d, "a/心照.mp3").also { it.parentFile.mkdirs() }; song(f, 2)
            val g = File(d, "b/副本.mp3").also { it.parentFile.mkdirs() }; f.copyTo(g)
            g.setLastModified(f.lastModified() + 60_000)
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val fp = VocalSepCache.fingerprint(f, model)
            putInternal(c, fp)
            c.addHint(fp, "content://a/1", f.length(), f.lastModified())
            assertEquals(fp, c.hint("content://a/1", f.length(), f.lastModified()))   // 快速预判
            assertNull(c.hint("content://b/2", g.length(), g.lastModified()))          // 新路径预判不到，算指纹
            assertEquals(fp, VocalSepCache.fingerprint(g, model))
            assertNotNull(c.findInternal(VocalSepCache.fingerprint(g, model)))
            // Music 里的另存同样按指纹找，和输入路径无关
            val o = File(d, "Music/x_vocal_orig.wav").also { it.parentFile.mkdirs(); it.writeBytes(ByteArray(1000) { 1 }) }
            val i = File(d, "Music/x_inst.wav").also { it.writeBytes(ByteArray(1000) { 2 }) }
            c.recordMusic(fp, ext(o), ext(i))
            val c2 = VocalSepCache(File(d, "c"), File(d, "idx.json"))                 // 重新读索引
            assertNotNull(c2.findMusic(VocalSepCache.fingerprint(g, model), fileStore))
        } finally { d.deleteRecursively() }
    }

    @Test fun tiersDoNotShareResults() {
        // 高质量档（nvs-p-v5）与标准档的指纹不同；快速预判按档分开，互不覆盖，也不会拿另一档的结果复用
        val d = dir()
        try {
            val f = File(d, "歌.mp3"); song(f, 3)
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val fpStd = VocalSepCache.fingerprint(f, VocalSep.STD.sha256)
            val fpHq = VocalSepCache.fingerprint(f, VocalSep.HQ.sha256)
            assertNotEquals(fpStd, fpHq)
            putInternal(c, fpStd)
            c.addHint(fpStd, "content://a/1", f.length(), f.lastModified())
            assertNull(c.hint("content://a/1", f.length(), f.lastModified(), VocalSep.HQ.id))   // 高质量档预判不到标准档的
            assertNull(c.findInternal(fpHq))
            putInternal(c, fpHq)
            c.addHint(fpHq, "content://a/1", f.length(), f.lastModified(), VocalSep.HQ.id)
            val c2 = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            assertEquals(fpStd, c2.hint("content://a/1", f.length(), f.lastModified()))       // 标准档的键和以前一样，没被高质量档覆盖
            assertEquals(fpHq, c2.hint("content://a/1", f.length(), f.lastModified(), VocalSep.HQ.id))
            assertNotNull(c2.findInternal(fpStd)); assertNotNull(c2.findInternal(fpHq))
        } finally { d.deleteRecursively() }
    }

    @Test fun modifiedMisses() {
        val d = dir()
        try {
            val f = File(d, "song.mp3"); song(f, 3)
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val fp = VocalSepCache.fingerprint(f, model)
            putInternal(c, fp)
            // 输入文件被改（中段改一个字节）：指纹变了，不命中
            val b = f.readBytes(); b[b.size / 2] = (b[b.size / 2] + 1).toByte(); f.writeBytes(b)
            val fp2 = VocalSepCache.fingerprint(f, model)
            assertNotEquals(fp, fp2)
            assertNull(c.findInternal(fp2))
            // Music 里的另存被改：校验不过，不用，记录清掉
            val o = File(d, "m_vocal_orig.wav").also { it.writeBytes(ByteArray(2000) { 3 }) }
            val i = File(d, "m_inst.wav").also { it.writeBytes(ByteArray(2000) { 4 }) }
            c.recordMusic(fp2, ext(o), ext(i))
            assertNotNull(c.findMusic(fp2, fileStore))
            i.writeBytes(ByteArray(2000) { 5 })                      // 同样大小，内容变了
            assertNull(c.findMusic(fp2, fileStore))
            assertFalse(c.hasMusic(fp2))
            assertNull(c.findMusic(fp2, fileStore))
        } finally { d.deleteRecursively() }
    }

    @Test fun deletedMisses() {
        val d = dir()
        try {
            val f = File(d, "song.mp3"); song(f, 4)
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val fp = VocalSepCache.fingerprint(f, model)
            val o = File(d, "m_vocal_orig.wav").also { it.writeBytes(ByteArray(500) { 6 }) }
            val i = File(d, "m_inst.wav").also { it.writeBytes(ByteArray(500) { 7 }) }
            c.recordMusic(fp, ext(o), ext(i))
            assertTrue(c.hasMusic(fp))
            o.delete()
            assertNull(c.findMusic(fp, fileStore))
            assertFalse(c.hasMusic(fp))
            // 内部缓存目录被删（例如系统清理缓存）也不命中
            putInternal(c, fp)
            File(c.root, fp).deleteRecursively()
            assertNull(c.findInternal(fp))
        } finally { d.deleteRecursively() }
    }

    @Test fun keepsTwoAndLeavesMusic() {
        val d = dir()
        try {
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val o = File(d, "m_vocal_orig.wav").also { it.writeBytes(ByteArray(300) { 8 }) }
            val i = File(d, "m_inst.wav").also { it.writeBytes(ByteArray(300) { 9 }) }
            c.recordMusic("fp1", ext(o), ext(i))
            for (k in 1..3) { putInternal(c, "fp$k"); Thread.sleep(20) }
            assertNull(c.findInternal("fp1"))
            assertNotNull(c.findInternal("fp2")); assertNotNull(c.findInternal("fp3"))
            assertTrue(o.isFile && i.isFile)
            assertNotNull(c.findMusic("fp1", fileStore))           // 内部缓存清掉了，Music 那条还在
        } finally { d.deleteRecursively() }
    }

    @Test fun smallFileFingerprint() {
        val d = dir()
        try {
            val f = File(d, "short.wav"); song(f, 5, 1000)
            assertEquals(VocalSepCache.fingerprint(f, model), VocalSepCache.fingerprint(f, model))
        } finally { d.deleteRecursively() }
    }
}
