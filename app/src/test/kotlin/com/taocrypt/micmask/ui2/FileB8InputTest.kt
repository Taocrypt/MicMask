package com.taocrypt.micmask.ui2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 阶段 B8：文件变声页数字滑块的手动输入（夹取、步长、非法输入）和波形条的峰值包络 */
class FileB8InputTest {
    @Test fun clampAndStep() {
        assertEquals(60f, clampSnap(99f, 10f, 60f, 5f), 0f)       // 分段上限：超出夹到最大
        assertEquals(10f, clampSnap(-3f, 10f, 60f, 5f), 0f)
        assertEquals(25f, clampSnap(23f, 10f, 60f, 5f), 0f)       // 5 秒一档
        assertEquals(0.7f, clampSnap(0.66f, 0.5f, 1f, 0.1f), 1e-6f) // 重叠 0.1 一档
        assertEquals(0.33f, clampSnap(0.3333f, 0f, 0.5f, 0.01f), 1e-6f)
        assertEquals(0.5f, clampSnap(2f, 0f, 0.5f, 0.01f), 0f)    // 无声段保护上限 0.5
        assertEquals(3f, clampSnap(3.4f, 0f, 8f, 1f), 0f)         // 推理线程整数
        assertEquals(-12.3f, clampSnap(-12.34f, -24f, 24f, 0.1f), 1e-6f) // 变调（原行为不变）
    }

    @Test fun parse() {
        assertEquals(0.4f, parseNum(" 0,4 ")!!, 1e-6f)
        assertEquals(0.4f, parseNum("0，4")!!, 1e-6f)
        assertEquals(3f, parseNum("+3")!!, 0f)
        assertNull(parseNum("abc")); assertNull(parseNum("")); assertNull(parseNum("NaN")); assertNull(parseNum("Infinity"))
        assertEquals("30", fmtPlain(30f, 0)); assertEquals("0.80", fmtPlain(0.8f, 2))
    }

    private fun wav(f: File, samples: ShortArray, ch: Int = 1, extraChunk: Boolean = false) {
        val data = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN).also { b -> samples.forEach { b.putShort(it) } }.array()
        val extra = if (extraChunk) 8 + 4 else 0
        val b = java.nio.ByteBuffer.allocate(44 + extra + data.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt(36 + extra + data.size); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(ch.toShort()); b.putInt(16000); b.putInt(16000 * 2 * ch); b.putShort((2 * ch).toShort()); b.putShort(16)
        if (extraChunk) { b.put("LIST".toByteArray()); b.putInt(4); b.put("INFO".toByteArray()) }
        b.put("data".toByteArray()); b.putInt(data.size); b.put(data)
        f.writeBytes(b.array())
    }

    @Test fun peaks() {
        val f = File.createTempFile("b8wave", ".wav")
        try {
            // 前半安静、后半大声
            val s = ShortArray(16000) { i -> if (i < 8000) (if (i % 2 == 0) 1000 else -1000).toShort() else (if (i % 2 == 0) 20000 else -20000).toShort() }
            wav(f, s, extraChunk = true)
            val p = wavPeaks(f, 10)!!
            assertEquals(10, p.size)
            assertEquals(1f, p.max(), 1e-6f)
            assertEquals(0.05f, p[0], 1e-3f); assertEquals(1f, p[9], 1e-6f)
            // 立体声取第一声道
            wav(f, ShortArray(200) { i -> if (i % 2 == 0) 100 else 30000.toShort() }, ch = 2)
            val q = wavPeaks(f, 4)!!
            assertTrue(q.all { it == 1f })
            f.writeText("not a wav file at all......")
            assertNull(wavPeaks(f, 4))
        } finally { f.delete() }
    }
}
