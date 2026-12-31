package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** GSV dec NPU 窗口切分（[GsvDecWindows]）与沙箱 /workspace/work/mtknpu/gsv_eval.py `windows(F, 96, 16)` 逐项一致 */
class GsvDecWindowsTest {
    private fun w(vararg x: Int) = x.toList().chunked(3).map { GsvDecWindows.Win(it[0], it[1], it[2]) }

    @Test fun planMatchesPython() {
        val exp = mapOf(
            95 to w(0, 0, 95), 96 to w(0, 0, 96),
            97 to w(0, 0, 80, 1, 80, 97), 100 to w(0, 0, 80, 4, 80, 100), 112 to w(0, 0, 80, 16, 80, 112),
            144 to w(0, 0, 80, 48, 80, 144), 160 to w(0, 0, 80, 64, 80, 160),
            161 to w(0, 0, 80, 64, 80, 144, 65, 144, 161),
            166 to w(0, 0, 80, 64, 80, 144, 70, 144, 166),
            246 to w(0, 0, 80, 64, 80, 144, 128, 144, 208, 150, 208, 246),
            526 to w(0, 0, 80, 64, 80, 144, 128, 144, 208, 192, 208, 272, 256, 272, 336, 320, 336, 400, 384, 400, 464, 430, 464, 526),
            1000 to w(0, 0, 80, 64, 80, 144, 128, 144, 208, 192, 208, 272, 256, 272, 336, 320, 336, 400, 384, 400, 464, 448, 464, 528,
                512, 528, 592, 576, 592, 656, 640, 656, 720, 704, 720, 784, 768, 784, 848, 832, 848, 912, 896, 912, 976, 904, 976, 1000),
        )
        for ((f, e) in exp) assertEquals("F=$f", e, GsvDecWindows.plan(f))
    }

    @Test fun planInvariants() {
        for (f in 97..700) {
            val p = GsvDecWindows.plan(f)
            assertEquals(0, p.first().lo); assertEquals(f, p.last().hi)
            for (i in 1 until p.size) assertEquals(p[i - 1].hi, p[i].lo)
            for (x in p) {
                assertTrue(x.start >= 0 && x.start + 96 <= f)
                // 每个核心区两侧至少 K 帧上下文（贴边处除外）
                assertTrue(x.lo == 0 || x.lo - x.start >= 16)
                assertTrue(x.hi == f || x.start + 96 - x.hi >= 16)
            }
        }
    }

    /** 拼接：假 dec 的输出只取决于窗内相对位置之外的内容时（这里 = 每帧值 × 1 + 窗内位置无关），拼出来与整段一致 */
    @Test fun decodeStitchesLocalDecoder() {
        val ch = 3; val f = 300
        val z = FloatArray(ch * f) { (it % f) * 0.01f + (it / f) }
        // 「因果感受野 ≤ K」的假 dec：样本 = 当前帧 + 前一帧（窗首帧前一帧看不到，用 0）
        fun fake(zw: FloatArray, w: Int): FloatArray = FloatArray(w * GsvDecWindows.HOP) { i -> val t = i / GsvDecWindows.HOP
            zw[t] + (if (t > 0) zw[t - 1] else 0f) }
        val y = GsvDecWindows.decode(z, ch, f) { zw -> fake(zw, 96) }
        val full = FloatArray(f * GsvDecWindows.HOP) { i -> val t = i / GsvDecWindows.HOP; z[t] + (if (t > 0) z[t - 1] else 0f) }
        assertTrue(y.contentEquals(full))
    }

    @Test fun snr() {
        val a = FloatArray(100) { Math.sin(it * 0.3).toFloat() }
        assertTrue(GsvDecWindows.snr(a, a) > 250)
        val b = FloatArray(100) { a[it] * 1.1f }
        assertEquals(20.0, GsvDecWindows.snr(a, b), 1e-3)
    }
}
