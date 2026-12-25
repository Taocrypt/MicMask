package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 阶段 B10：NPU HuBERT 开窗拼接（[SvcFilePipeline.windowedFeat]）。
 * 用一个只看局部采样的假模型（每帧 = 该帧 400 个采样的加权和），开窗拼接的结果必须和整段逐帧完全一致：
 * 验证窗口起点、保留区间、帧数和补零都对齐（真 HuBERT 的注意力跨帧，开窗后的差别由真机首次校验的余弦把关）。
 */
class SvcHubWindowTest {
    private fun local(x: FloatArray, frames: Int, dim: Int, off: Int = 0): FloatArray {
        val o = FloatArray(frames * dim)
        for (f in 0 until frames) for (d in 0 until dim) {
            var s = 0.0
            for (i in 0 until 400) { val j = (off + f) * 320 + i; if (j in x.indices) s += x[j] * (1.0 + 0.01 * ((i + d) % 7)) }
            o[f * dim + d] = s.toFloat()
        }
        return o
    }

    @Test fun framesMatchConvChain() {
        assertEquals(50, SvcFilePipeline.hubFrames(16320))
        assertEquals(49, SvcFilePipeline.hubFrames(16000))
        for (n in listOf(16000, 16320, 48000, 160000, 473_600)) assertEquals((n - 400) / 320 + 1, SvcFilePipeline.hubFrames(n))
    }

    @Test fun windowedEqualsWholeForLocalModel() {
        val dim = 3
        for (n in listOf(5000, 16320, 40000, 123_457)) {
            val r = java.util.Random(n.toLong())
            val x = FloatArray(n) { r.nextFloat() - 0.5f }
            val total = SvcFilePipeline.hubFrames(n)
            val whole = local(x, total, dim)
            var calls = 0
            val got = SvcFilePipeline.windowedFeat(x, dim, SvcFilePipeline.HUB_MARGIN) { w -> calls++; local(w, SvcFilePipeline.HUB_FRAMES, dim) }
            assertEquals(total, got.size)
            for (f in 0 until total) for (d in 0 until dim) assertEquals("n=$n f=$f", whole[f * dim + d], got[f][d], 1e-4f)
            val keep = SvcFilePipeline.HUB_FRAMES - 2 * SvcFilePipeline.HUB_MARGIN
            assertEquals((total + keep - 1) / keep, calls)
        }
    }
}
