package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 B6 / S2：固定帧长 dec 分块（两侧上下文 + 交叉淡化）拼回整段 */
class SvcDecChunksTest {
    /** 一个「局部」的假 dec：每帧输出只看前后各 1 帧的 z、本帧 cond 和本帧的 har（感受野 ≤ 上下文，分块结果应和整段一样） */
    private fun fake(cz: Int, c0: Int, upp: Int, len: Int) = { z: FloatArray, h: FloatArray, c: FloatArray? ->
        FloatArray(len * upp) { j ->
            val i = j / upp
            var s = h[j] * 0.5f
            for (q in 0 until cz) for (d in -1..1) { val k = i + d; if (k in 0 until len) s += z[q * len + k] * (0.1f * (q + 1) + d * 0.03f) }
            if (c != null) for (q in 0 until c0) s += c[q * len + i] * 0.2f
            s
        }
    }

    @Test fun chunkedEqualsWhole() {
        val t = 1003; val cz = 3; val c0 = 2; val upp = 4
        val r = java.util.Random(3)
        val z = FloatArray(cz * t) { r.nextFloat() - 0.5f }
        val har = FloatArray(t * upp) { r.nextFloat() - 0.5f }
        val cond = FloatArray(c0 * t) { r.nextFloat() }
        val whole = fake(cz, c0, upp, t)(z, har, cond)
        for ((win, ctx, xf) in listOf(Triple(64, 4, 4), Triple(256, 8, 8), Triple(40, 2, 0))) {
            var calls = 0
            val y = SvcDecChunks.run(z, cz, har, cond, c0, t, upp, win, ctx, xf, { a, b, c -> calls++; assertEquals(cz * win, a.size); fake(cz, c0, upp, win)(a, b, c) })
            assertEquals(SvcDecChunks.count(t, win, ctx, xf), calls)
            var worst = 0f
            for (i in whole.indices) worst = maxOf(worst, kotlin.math.abs(whole[i] - y[i]))
            assertTrue("win=$win 最大误差 $worst", worst < 1e-5f)
        }
    }

    @Test fun counts() {
        assertEquals(1, SvcDecChunks.count(10, 256, 8, 8))
        assertEquals(5, SvcDecChunks.count(1022, 256, 8, 8))   // 有效 232 帧一块
        assertEquals(0, SvcDecChunks.count(0, 256, 8, 8))
        assertTrue(runCatching { SvcDecChunks.count(10, 20, 8, 8) }.isFailure)
    }

    @Test fun noCond() {
        val t = 300; val upp = 2
        val z = FloatArray(t) { it * 0.01f }; val har = FloatArray(t * upp) { 0.1f }
        val y = SvcDecChunks.run(z, 1, har, null, 0, t, upp, 64, 4, 4, { a, b, c -> fake(1, 0, upp, 64)(a, b, c) })
        val w = fake(1, 0, upp, t)(z, har, null)
        for (i in w.indices) assertEquals(w[i], y[i], 1e-5f)
    }
}
