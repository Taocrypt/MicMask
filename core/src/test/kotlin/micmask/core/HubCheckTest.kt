package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 B12：NPU HuBERT 校验统计（最低帧位置、分块平均） */
class HubCheckTest {
    @Test fun stats() {
        val ref = Array(120) { i -> FloatArray(4) { j -> (i + j + 1).toFloat() } }
        val got = Array(120) { i -> if (i == 77) FloatArray(4) { j -> -(i + j + 1).toFloat() } else ref[i].copyOf() }
        val c = HubCheck.of(ref, got)
        assertEquals(77, c.minIdx)
        assertEquals(-1.0, c.min, 1e-9)
        assertEquals(1, c.below)
        assertEquals(3, c.blocks.size)
        assertEquals(1.0, c.blocks[0], 1e-9)
        assertEquals((49 - 1) / 50.0, c.blocks[1], 1e-9)
        assertEquals((118.0 / 120), c.mean, 1e-9)
        assertTrue(c.desc().contains("第 77 帧"))
    }

    /** 阶段 B15：最差 3 帧（帧号、余弦、时间、响度），只进日志 */
    @Test fun worstThree() {
        val each = DoubleArray(349) { 0.99 }.also { it[143] = -0.0443; it[54] = 0.9849; it[325] = 0.9874 }
        val c = HubCheck(each)
        assertEquals(listOf(143, 54, 325), c.worst())
        val x = FloatArray(349 * 320 + 400).also { for (i in 54 * 320 until 54 * 320 + 400) it[i] = 0.1f }
        c.x = x; c.padSec = 0.5
        val d = c.worstDesc()
        assertTrue(d, d.startsWith("第143帧 -0.0443 @2.86s（人声 2.36s）"))
        assertTrue(d, d.contains("第54帧 0.9849 @1.08s（人声 0.58s） -20.0dB"))
        assertTrue(c.desc().contains("最差3帧 第143帧"))
        assertEquals(c.mean, HubCheck(each).mean, 0.0)   // 不影响判定用的平均值
    }
}
