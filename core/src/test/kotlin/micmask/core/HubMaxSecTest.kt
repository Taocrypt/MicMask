package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 B15：NPU HuBERT 整段图（1600 帧）放得下的段长上限 */
class HubMaxSecTest {
    private val P = SvcFilePipeline
    private fun hubFramesOf(ctxLen: Int) = SvcFilePipeline.hubFrames(ctxLen + 2 * SvcFilePipeline.PAD16)

    /** 真机 ph-1754 第 6 段：推理 31.1 s + 两端 1 s 静音，确实超过 1600 帧（帧数算法本身没错，是原先的上限没算两边的重叠） */
    @Test fun reproducesDeviceSeg6() {
        val f = hubFramesOf((31.1f * 16000).toInt())
        assertTrue("31.1 s 推理应超过 1600 帧，实际 $f", f > 1600)
        assertEquals(1604, f)
        // 帧数 = (采样数 − 400) / 320 + 1（前端步长 320，感受野 400），没有额外补齐
        assertEquals(((31.1f * 16000).toInt() + 16000 - 400) / 320 + 1, f)
        // 旧上限 30 s：中间段最长推理 30 + 0.8 × 2 = 31.6 s，加静音 32.6 s
        assertTrue(hubFramesOf((31.6f * 16000).toInt()) > 1600)
    }

    @Test fun capValues() {
        assertEquals(29.4f, P.hubMaxSec(0.8f, 1600), 1e-4f)
        assertEquals(29.0f, P.hubMaxSec(1.0f, 1600), 1e-4f)
        assertEquals(30.0f, P.hubMaxSec(0.5f, 1600), 1e-4f)
        // 上限本身的最坏情况（两边都带重叠）正好放得下
        for (ov in listOf(0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f)) {
            val cap = P.hubMaxSec(ov, 1600)
            val worst = (cap * 16000).toInt() + 2 * (FileSegments.clampOverlap(ov) * 16000).toInt()
            assertTrue("重叠 $ov 上限 $cap", hubFramesOf(worst) <= 1600)
            assertTrue("重叠 $ov 上限 $cap 留得太多", hubFramesOf(worst + 1600 * 2) > 1600)
        }
    }

    /** 按上限切出来的每一段（含左右重叠）送进 HuBERT 都不超过 1600 帧 */
    @Test fun allPlannedSegmentsFit() {
        val r = java.util.Random(15)
        for (ov in listOf(0.5f, 0.8f, 1.0f)) for (secs in listOf(31, 45, 64, 100, 217, 400)) {
            val n = secs * 16000
            val x = FloatArray(n) { (r.nextGaussian() * (0.05 + 0.3 * kotlin.math.abs(kotlin.math.sin(it / 9000.0)))).toFloat() }
            val cap = P.hubMaxSec(ov, 1600)
            val cuts = FileSegments.cuts(x, 16000, cap, ov)
            val segs = FileSegments.plan(n, cuts, (FileSegments.clampOverlap(ov) * 16000).toInt())
            for (s in segs) assertTrue("ov=$ov ${secs}s 第${s.index}段 推理 ${s.ctxLen / 16000f}s 帧 ${hubFramesOf(s.ctxLen)}", hubFramesOf(s.ctxLen) <= 1600)
        }
    }
}
