package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 阶段 B12：文件变声 NPU HuBERT 整段图（[QnnHubLong]）。
 * - pad：补帧和两个掩码；
 * - 写图：设了环境变量 MM_HUBERT（hubert_dyn8.onnx 路径）和 MM_HUBERT_OUT（输出目录）时，把 CPU 前端和 T 帧编码器写出来，
 *   沙箱再用 Python ORT CPU 跑「补到 T 帧 + 掩码」对 hubert_dyn8 整段逐帧比余弦（work/b12/hub/eval_long.py）。没设就跳过。
 */
class QnnHubLongTest {
    @Test fun padMasks() {
        val h = FloatArray(3 * 512) { it.toFloat() }
        val (hh, fm, kb) = QnnHubLong.pad(h, 3, 5)
        assertEquals(5 * 512, hh.size)
        assertEquals(h.last(), hh[3 * 512 - 1], 0f)
        assertEquals(0f, hh[3 * 512], 0f)
        assertEquals(listOf(1f, 1f, 1f, 0f, 0f), fm.toList())
        assertEquals(listOf(0f, 0f, 0f, QnnHubLong.MASK, QnnHubLong.MASK), kb.toList())
    }

    @Test fun lengthCoversLongestSegment() {
        // 段长上限 30 s + 重叠 0.8 s + 两端各 0.5 s 静音
        val n = ((30 + 0.8 + 1.0) * 16000).toInt()
        assertTrue(micmask.core.SvcFilePipeline.hubFrames(n) <= QnnHubLong.T)
    }

    @Test fun writeGraphs() {
        val src = System.getenv("MM_HUBERT")?.let(::File)
        val out = System.getenv("MM_HUBERT_OUT")?.let(::File)
        assumeTrue(src != null && src.isFile && out != null)
        out!!.mkdirs()
        val nf = QnnHubLong.writeFront(src!!, File(out, "front.onnx"), File(out, "front.onnx.data"))
        val ne = QnnHubLong.writeEnc(src, false, File(out, "enc.onnx"), File(out, "enc.onnx.data"))
        val n9 = QnnHubLong.writeEnc(src, true, File(out, "enc9.onnx"), File(out, "enc9.onnx.data"))
        println("front $nf nodes, enc $ne nodes, enc9 $n9 nodes")
        assertTrue(nf > 20 && ne > 300 && n9 > 200)
    }
}
