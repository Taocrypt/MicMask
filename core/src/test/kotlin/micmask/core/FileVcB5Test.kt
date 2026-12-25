package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections

/** 阶段 B5：文件变声引擎 / 音色选择、旧设置迁移、句级模型清理、声纹音色离线分段与并发交付 */
class FileVcB5Test {
    private val P = FileVcPick

    @Test fun migrateOldEngine() {
        assertEquals(P.SVC, P.migrate(null, oldSvc = true, oldUseVoice = true))
        assertEquals(P.RVC, P.migrate(null, oldSvc = false, oldUseVoice = true))     // 跟随当前音色
        assertEquals(P.RVC, P.migrate(null, oldSvc = false, oldUseVoice = false))    // 亚托莉句级（已移除）
        assertEquals(P.VOICEPRINT, P.migrate("voiceprint", oldSvc = true, oldUseVoice = false))   // 已有新设置不动
        assertEquals(P.RVC, P.migrate("sentence", oldSvc = false, oldUseVoice = false))           // 不认识的值按旧键迁移
        assertNull(P.parse("sentence"))
        assertEquals(listOf("rvc", "voiceprint", "svc"), P.ENGINES)
    }

    @Test fun pickVoice() {
        val rvc = listOf("atri48", "yueyue")
        assertEquals("yueyue", P.voice("yueyue", "atri48", rvc))      // 单独选的优先
        assertEquals("atri48", P.voice(null, "atri48", rvc))          // 默认当前音色
        assertEquals("atri48", P.voice("deleted", "atri48", rvc))     // 选的被删了回到当前音色
        assertNull(P.voice(null, "mv2voice", rvc))                    // 阶段 B13：当前是声纹音色时不再取第一个（见 FileVcPickTest）
        assertNull(P.voice(null, "atri48", emptyList()))
        assertTrue(P.stale("deleted", rvc)); assertFalse(P.stale(null, rvc)); assertFalse(P.stale("yueyue", rvc))
    }

    @Test fun cleanupSentenceModels() {
        val root = kotlin.io.path.createTempDirectory("b5clean").toFile()
        try {
            val ext = File(root, "ext").also { it.mkdirs() }; val inn = File(root, "int").also { it.mkdirs() }
            File(ext, SentenceCleanup.NET_G).writeBytes(ByteArray(2048))
            File(inn, SentenceCleanup.INDEX).writeBytes(ByteArray(1024))
            val keep = listOf(File(inn, "atri48_stream_index.bin"), File(inn, "hubert_dyn8.onnx"), File(ext, "x_stream_qdq.onnx"))
            keep.forEach { it.writeBytes(ByteArray(10)) }
            val seen = ArrayList<String>()
            val r = SentenceCleanup.run(listOf(ext, inn, ext)) { seen += it.name }
            assertEquals(2, r.size); assertTrue(r.all { it.deleted })
            assertEquals(listOf(SentenceCleanup.NET_G, SentenceCleanup.INDEX), seen)
            assertFalse(File(ext, SentenceCleanup.NET_G).exists()); assertFalse(File(inn, SentenceCleanup.INDEX).exists())
            assertTrue(keep.all { it.isFile })                                   // 音色自己的检索索引、基础模型不动
            assertTrue(SentenceCleanup.describe(r).contains("已删除"))
            assertTrue(SentenceCleanup.run(listOf(ext, inn)).isEmpty())          // 再跑一次没东西
            assertTrue(SentenceCleanup.describe(emptyList()).contains("无需清理"))
        } finally { root.deleteRecursively() }
    }

    /** 假的流式模型：输出 = 输入延迟 D 个样本（流式首出前不出），模拟 MeanVC2 的突发输出 */
    private class FakeStream(val delay: Int) {
        private var fed = 0L; private var out = 0L; private val buf = ArrayList<Float>()
        fun reset() { fed = 0; out = 0; buf.clear() }
        fun process(x: FloatArray): FloatArray {
            assertTrue("一次最多喂 160 ms", x.size <= Mv2File.CHUNK)
            x.forEach { buf += it }; fed += x.size
            val ready = (fed - delay).coerceAtLeast(0)
            val n = ((ready - out) / 1920 * 1920).toInt()   // 按 120 ms 一批突发
            if (n <= 0) return FloatArray(0)
            val y = FloatArray(n) { buf[(out + it).toInt()] }; out += n
            return y
        }
    }

    @Test fun convertAlignsAndFlushes() {
        val x = FloatArray(16000 * 3 + 777) { kotlin.math.sin(it * 0.01).toFloat() }
        val s = FakeStream(5600)
        var last = 0f
        val y = Mv2File.convert(x, { s.reset() }, { s.process(it) }, { last = it })
        assertEquals(x.size, y.size)
        assertArrayEquals(x, y, 0f)          // 流式输出与输入按样本对齐、末尾补静音冲出在途块
        assertEquals(1f, last, 1e-6f)
    }

    @Test fun planWorkers() {
        assertEquals(4 to 1, Mv2File.plan(8, 0, 10))
        assertEquals(2 to 1, Mv2File.plan(8, 0, 2))          // 不超过段数
        assertEquals(2 to 1, Mv2File.plan(2, 0, 5))          // 沙箱 2 核：两段各 1 线程
        assertEquals(1 to 1, Mv2File.plan(1, 0, 5))
        assertEquals(1 to 1, Mv2File.plan(8, 0, 1))
        assertEquals(4 to 2, Mv2File.plan(8, 8, 9))          // 手动 8 线程：4 段各 2
        assertEquals(2 to 1, Mv2File.plan(8, 2, 9))
        assertEquals(30f, Mv2File.maxSec(30f, 100f, 1), 0f)
        assertEquals(17f, Mv2File.maxSec(30f, 61.1f, 4), 0f)
        assertEquals(10f, Mv2File.maxSec(30f, 20f, 4), 0f)  // 不短于 10 s
        assertEquals(12f, Mv2File.maxSec(12f, 200f, 2), 0f) // 不长于用户设的
    }

    @Test fun orderedDeliversInOrder() {
        for (w in listOf(1, 2, 3)) {
            val got = Collections.synchronizedList(ArrayList<Int>())
            val workersSeen = Collections.synchronizedSet(HashSet<Int>())
            Mv2File.ordered(9, w, { i, k -> workersSeen += k; Thread.sleep(((9 - i) * 3).toLong()); i * 10 }) { i, r -> assertEquals(i * 10, r); got += i }
            assertEquals((0 until 9).toList(), got)
            assertTrue(workersSeen.all { it in 0 until w })
        }
    }

    @Test fun orderedPropagatesError() {
        val got = ArrayList<Int>()
        val e = runCatching { Mv2File.ordered(6, 2, { i, _ -> if (i == 3) throw IllegalStateException("boom"); i }) { i, _ -> got += i } }.exceptionOrNull()
        assertEquals("boom", e?.message)
        assertTrue(got.size <= 3 && got == (0 until got.size).toList())
    }
}
