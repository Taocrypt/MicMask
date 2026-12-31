package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 历史音源存储：收录、同内容去重、原话、按条数 / 大小淘汰、删除、索引坏了不崩 */
class VoiceSourceStoreTest {
    private val tmp: File = Files.createTempDirectory("vsrc").toFile()
    private var clock = 1_000L
    private fun store(max: Int = 30, maxBytes: Long = Long.MAX_VALUE) = VoiceSourceStore(File(tmp, "store"), max, maxBytes) { clock++ }
    private fun clip(name: String, size: Int, fill: Int) = File(tmp, name).apply { writeBytes(ByteArray(size) { (fill + it % 7).toByte() }) }

    @Test fun addListAndText() {
        val s = store()
        val a = s.add(clip("a.wav", 100, 1), 3.5f, recorded = true, name = "录音 12-31 18:00")
        val b = s.add(clip("b.wav", 100, 2), 6f, recorded = false, name = "采访片段")
        assertEquals(listOf(b.id, a.id), s.list().map { it.id })   // 新的在前
        assertTrue(a.file.isFile && a.file.parentFile == File(tmp, "store"))
        assertEquals(100L, a.file.length())
        val e = s.list().first { it.id == a.id }
        assertEquals("录音 12-31 18:00", e.name); assertEquals(3.5f, e.seconds); assertTrue(e.recorded); assertEquals("", e.text)
        s.setText(a.id, "你好，\n今天天气不错。")
        assertEquals("你好，\n今天天气不错。", s.get(a.id)!!.text)
        assertEquals("你好， 今天天气不错。", s.get(a.id)!!.preview)
        // 原文件删掉，存的是副本
        File(tmp, "a.wav").delete()
        assertTrue(s.get(a.id)!!.file.isFile)
    }

    @Test fun sameContentIsNotStoredTwice() {
        val s = store()
        val a = s.add(clip("a.wav", 64, 5), 3f, true, "x")
        s.setText(a.id, "原话")
        val again = s.add(clip("a2.wav", 64, 5), 3f, false, "y")
        assertEquals(a.id, again.id)
        assertEquals(1, s.list().size)
        assertEquals("原话", s.get(a.id)!!.text)        // 原话保留
        assertTrue(again.created > a.created)            // 时间刷新，排到最前
    }

    @Test fun evictsOldestByCountAndBytes() {
        val s = store(max = 3)
        val ids = (1..5).map { s.add(clip("c$it.wav", 10, it), 1f, true, "c$it").id }
        assertEquals(ids.takeLast(3).reversed(), s.list().map { it.id })
        assertFalse(File(tmp, "store/${ids[0]}.wav").exists())
        val t = VoiceSourceStore(File(tmp, "s2"), 30, 250) { clock++ }
        val big = (1..4).map { t.add(clip("d$it.wav", 100, 10 + it), 1f, true, "d$it").id }
        assertEquals(big.takeLast(2).reversed(), t.list().map { it.id })
        // 单条超过上限也留最新一条
        val u = VoiceSourceStore(File(tmp, "s3"), 30, 10) { clock++ }
        u.add(clip("e1.wav", 100, 21), 1f, true, "e1"); val last = u.add(clip("e2.wav", 100, 22), 1f, true, "e2")
        assertEquals(listOf(last.id), u.list().map { it.id })
    }

    @Test fun deleteAndBrokenFiles() {
        val s = store()
        val a = s.add(clip("a.wav", 10, 1), 1f, true, "a")
        val b = s.add(clip("b.wav", 10, 2), 1f, true, "b")
        s.delete(a.id)
        assertNull(s.get(a.id)); assertEquals(listOf(b.id), s.list().map { it.id })
        // wav 丢了的条目不列出；乱写的元数据不崩
        b.file.delete()
        assertTrue(s.list().isEmpty())
        File(tmp, "store/junk.properties").writeText("created=abc\n")
        File(tmp, "store/junk.wav").writeBytes(ByteArray(4))
        assertTrue(s.list().isEmpty())
        assertNotNull(s.add(clip("c.wav", 10, 3), 1f, false, ""))  // 空名字用 id
        assertTrue(s.list().single().name.startsWith("src_"))
    }
}
