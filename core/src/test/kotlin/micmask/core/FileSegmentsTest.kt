package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sin

/** 文件变声分段（feat/file-vc）：切点、上下文、交叉淡化拼接的连续性，以及内存回退判断 */
class FileSegmentsTest {
    private val sr = 16000

    /** 说话 4 s + 静音 0.6 s 交替（静音段在 4.0–4.6、8.6–9.2 …） */
    private fun speechWithGaps(sec: Int): FloatArray {
        val r = Random(3)
        val x = FloatArray(sec * sr)
        for (i in x.indices) {
            val t = (i % (sr * 46 / 10)).toFloat() / sr
            x[i] = if (t < 4f) (r.nextFloat() - 0.5f) * 0.6f else 0f
        }
        return x
    }

    @Test fun shortAudioIsOneSegment() {
        val x = speechWithGaps(20)
        assertEquals(0, FileSegments.cuts(x, sr, 30f).size)
        val segs = FileSegments.plan(x.size, IntArray(0), sr)
        assertEquals(1, segs.size)
        assertEquals(0, segs[0].ctxA); assertEquals(x.size, segs[0].ctxB)
    }

    @Test fun cutsRespectMaxLengthAndLandInSilence() {
        val x = speechWithGaps(125)
        val maxSec = 30f
        val cuts = FileSegments.cuts(x, sr, maxSec, 0.8f)
        assertTrue(cuts.size >= 4)
        var last = 0
        for (c in cuts) {
            assertTrue("段长 ${(c - last) / sr.toFloat()} 超过上限", c - last <= (maxSec * sr).toInt())
            assertTrue("段太短", c - last >= 2 * (0.8f * sr).toInt())
            // 切点 ±10 ms 内全是静音
            for (i in c - sr / 100 until c + sr / 100) assertEquals("切点 ${c / sr.toFloat()} 不在静音里", 0f, x[i], 0f)
            last = c
        }
        assertTrue("最后一段超过上限", x.size - last <= (maxSec * sr).toInt())
    }

    @Test fun cutsStayInRangeWithoutSilence() {
        val r = Random(9)
        val x = FloatArray(95 * sr) { (r.nextFloat() - 0.5f) }
        val cuts = FileSegments.cuts(x, sr, 10f, 1f)
        var last = 0
        for (c in cuts) { assertTrue(c - last in (2 * sr)..(10 * sr)); last = c }
        assertTrue(x.size - last in 1..(10 * sr))
    }

    @Test fun planAddsClampedContext() {
        val n = 100 * sr
        val segs = FileSegments.plan(n, intArrayOf(30 * sr, 60 * sr), sr)
        assertEquals(3, segs.size)
        assertEquals(0, segs[0].ctxA); assertEquals(31 * sr, segs[0].ctxB)
        assertEquals(29 * sr, segs[1].ctxA); assertEquals(61 * sr, segs[1].ctxB)
        assertEquals(59 * sr, segs[2].ctxA); assertEquals(n, segs[2].ctxB)
        for (k in 1 until segs.size) assertEquals(segs[k - 1].b, segs[k].a)
    }

    @Test fun fadeWeightsSumToOne() {
        for (len in listOf(1, 7, 24000, 48000)) for (i in 0 until len step maxOf(1, len / 97)) {
            assertEquals(1f, FileSegments.fadeIn(i, len) + FileSegments.fadeIn(len - 1 - i, len), 1e-6f)
        }
    }

    /** 每段输出都是同一条连续信号（模拟「模型对重叠区给出一致结果」）：拼出来必须与原信号逐点一致，长度正好 */
    private fun stitchIdentity(inSr: Int, outSr: Int, sec: Int, maxSec: Float, ov: Float) {
        val x = speechWithGaps(sec)
        val f = { p: Long -> (0.4 * sin(p * 0.0137) + 0.1 * sin(p * 0.00071)).toFloat() }
        val cuts = FileSegments.cuts(x, inSr, maxSec, ov)
        val ovS = (ov * inSr).toInt()
        val segs = FileSegments.plan(x.size, cuts, ovS)
        val total = FileSegments.mapPos(x.size.toLong(), inSr, outSr)
        val fade = FileSegments.mapPos(ovS.toLong(), inSr, outSr).toInt()
        val out = ArrayList<Float>()
        val st = FileSegments.Stitcher(total, fade) { b, o, n -> for (i in o until o + n) out += b[i] }
        for (s in segs) {
            val start = FileSegments.mapPos(s.ctxA.toLong(), inSr, outSr)
            val end = FileSegments.mapPos(s.ctxB.toLong(), inSr, outSr)
            val y = FloatArray((end - start).toInt()) { f(start + it) }
            st.push(y, start, if (s.index == 0) -1 else FileSegments.mapPos(s.a.toLong(), inSr, outSr),
                if (s.index == segs.size - 1) -1 else FileSegments.mapPos(s.b.toLong(), inSr, outSr))
        }
        st.finish()
        assertEquals(total, out.size.toLong())
        for (i in out.indices) assertEquals("位置 $i", f(i.toLong()), out[i], 1e-5f)
    }

    @Test fun stitchIsContinuousSameRate() = stitchIdentity(16000, 16000, 100, 20f, 0.8f)

    @Test fun stitchIsContinuousAt48k() = stitchIdentity(16000, 48000, 95, 30f, 0.5f)

    @Test fun stitchIsContinuousAt40kLongOverlap() = stitchIdentity(16000, 40000, 70, 15f, 1.0f)

    /** 两段在重叠区给出不同的值（常数 1 与 −1）：淡化区里单调从上一段过渡到下一段，淡化区外各取各的 */
    @Test fun crossfadeBlendsMonotonically() {
        val n = 40 * sr
        val segs = FileSegments.plan(n, intArrayOf(20 * sr), sr)
        val fade = sr
        val out = FloatArray(n); var w = 0
        val st = FileSegments.Stitcher(n.toLong(), fade) { b, o, k -> System.arraycopy(b, o, out, w, k); w += k }
        for (s in segs) {
            val v = if (s.index == 0) 1f else -1f
            st.push(FloatArray(s.ctxLen) { v }, s.ctxA.toLong(), if (s.index == 0) -1 else s.a.toLong(), if (s.index == 1) -1 else s.b.toLong())
        }
        st.finish()
        assertEquals(n, w)
        val c = 20 * sr; val h = fade / 2
        for (i in 0 until c - h) assertEquals(1f, out[i], 0f)
        for (i in c + h until n) assertEquals(-1f, out[i], 0f)
        for (i in c - h + 1 until c + h) assertTrue(out[i] <= out[i - 1] + 1e-7f)
        assertEquals(0f, out[c], 2.0f / fade)
        // 相邻样本最大跳变远小于 2（没有硬切）
        var jump = 0f; for (i in 1 until n) jump = maxOf(jump, abs(out[i] - out[i - 1]))
        assertTrue("最大跳变 $jump", jump < 0.001f)
    }

    @Test fun fitPadsAndTrims() {
        assertArrayEquals(floatArrayOf(1f, 2f), FileSegments.fit(floatArrayOf(1f, 2f, 3f), 2), 0f)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f), FileSegments.fit(floatArrayOf(1f), 3), 0f)
    }

    @Test fun clampSettings() {
        assertEquals(10f, FileSegments.clampMaxSec(3f), 0f)
        assertEquals(60f, FileSegments.clampMaxSec(600f), 0f)
        assertEquals(0.5f, FileSegments.clampOverlap(0.1f), 0f)
        assertEquals(1.0f, FileSegments.clampOverlap(5f), 0f)
        assertEquals(FileSegments.OVERLAP_DEFAULT, FileSegments.clampOverlap(Float.NaN), 0f)
    }

    // ------------------------------------------------------------------ 内存回退判断

    private val mb = 1L shl 20

    @Test fun memDecision() {
        val fp32 = 110 * mb
        val need = FileVcMem.fp32Need(fp32, 34f, 768, 48000)
        assertEquals(FileVcMem.Why.SWITCH_OFF, FileVcMem.decide(false, true, false, fp32, 8000 * mb, 34f, 768, 48000))
        assertEquals(FileVcMem.Why.NO_FP32_FILE, FileVcMem.decide(true, false, false, 0, 8000 * mb, 34f, 768, 48000))
        assertEquals(FileVcMem.Why.LOW_RAM_DEVICE, FileVcMem.decide(true, true, true, fp32, 8000 * mb, 34f, 768, 48000))
        assertEquals(FileVcMem.Why.NOT_ENOUGH_MEMORY, FileVcMem.decide(true, true, false, fp32, need + FileVcMem.HEADROOM - 1, 34f, 768, 48000))
        assertEquals(FileVcMem.Why.OK, FileVcMem.decide(true, true, false, fp32, need + FileVcMem.HEADROOM, 34f, 768, 48000))
        // 段越长需要越多
        assertTrue(FileVcMem.fp32Need(fp32, 64f, 768, 48000) > FileVcMem.fp32Need(fp32, 14f, 768, 48000))
        assertTrue(need > fp32)
    }

    @Test fun oomDetection() {
        assertTrue(FileVcMem.isOom(OutOfMemoryError("Java heap space")))
        assertTrue(FileVcMem.isOom(RuntimeException("Error code - ORT_RUNTIME_EXCEPTION - message: Failed to allocate memory for requested buffer of size 123")))
        assertTrue(FileVcMem.isOom(IllegalStateException("wrap", RuntimeException("std::bad_alloc"))))
        assertFalse(FileVcMem.isOom(IllegalStateException("缺模型 rmvpe_q8.onnx")))
        assertFalse(FileVcMem.isOom(null))
    }

    // ------------------------------------------------------------------ 窗口化音高（NPU 固定帧数图）拼接对齐

    @Test fun windowedF0KeepsFrameAlignment() {
        // 每个样本的值 = 所在帧号 + 1；「音高模型」输出窗口里每帧第一个样本的值 → 拼回来应当正好是帧号 + 1
        val n = 7 * sr + 123
        val x = FloatArray(n) { (it / 160 + 1).toFloat() }
        val win = 16320
        val f0 = RvcFilePipeline.windowedF0(x, win, 12) { w -> FloatArray(win / 160 + 1) { j -> if (j * 160 < w.size) w[j * 160] else 0f } }
        assertEquals(n / 160 + 1, f0.size)
        for (g in 0 until n / 160) assertEquals("帧 $g", (g + 1).toFloat(), f0[g], 0f)
    }
}
