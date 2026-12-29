package micmask.core

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** GSV 段内语义 token 流式（[GsvStreamDecoder]，移植自 gpt-sovits-onnx-rs token_stream.rs）。 */
class GsvStreamTest {

    @Test fun prefixAudioCrossfadesAndKeepsTimeline() {
        val ov = 4
        val pa = GsvPrefixAudio(ov)
        // 整句是常数 1：无论怎么分块、怎么淡化，拼出来都应是常数 1、总长不变
        val total = 40
        val a1 = FloatArray(16) { 1f }               // 渲染 [0,16)，末尾 6 个是前瞻
        val c1 = pa.append(a1, 0, 6)
        assertEquals(10, c1.size); assertEquals(10, pa.emitted)
        val a2 = FloatArray(total - 6) { 1f }         // 从样本 6 开始渲染（光晕）直到结尾，final
        val c2 = pa.append(a2, 6, 0)
        assertEquals(total - 10, c2.size)
        for (x in c1 + c2) assertEquals(1f, x, 1e-6f)
    }

    @Test fun prefixAudioOverlapComesFromPreviousLookahead() {
        val pa = GsvPrefixAudio(2)
        pa.append(floatArrayOf(0f, 0f, 0f, 0f, 9f, 9f, 9f), 0, 3)   // 送出 4 个，重叠 = 两个 9
        val c = pa.append(floatArrayOf(5f, 5f, 5f, 5f, 5f), 3, 0)   // 从 3 开始：丢掉 1 个已送出的
        assertEquals(4, c.size)
        assertEquals(9f, c[0], 1e-6f)          // 淡化第 0 个全取旧
        assertEquals(5f, c[1], 1e-6f)          // 第 1 个（k-1）全取新
        assertEquals(5f, c[3], 1e-6f)
    }

    @Test fun playbackGrowsWhileFirstRenderInFlight() {
        var now = 0L
        val pb = GsvPlayback { now }
        // 首块还没出声且已提交 == 上一块：直接给最大（1.5 倍）
        assertEquals(12, pb.nextBlock(8, 8, 8, 128))
        // 出声后：余量 = 播放尾 − 现在；每 token 成本 0.04 s
        pb.observe(0L, 32000, 32000, 25, false)       // 1 s 音频，渲染 0→0：成本 0
        now = 100_000_000L                           // 0.1 s 后
        pb.observe(0L, 32000, 32000, 25, false)       // 间隔 0.1 s / 25 = 4 ms/token
        val nb = pb.nextBlock(8, 12, 50, 128)
        assertTrue("应在 [8, 18]：$nb", nb in 8..18)
    }

    @Test fun shortSentenceRule() {
        val c = GsvStreamConfig()
        assertTrue(c.streamSentence(24, false))
        assertTrue(!c.streamSentence(20, false))
        assertTrue(c.streamSentence(12, true))
        assertTrue(!GsvStreamConfig(block = 15).streamSentence(12, true))
    }

    private fun i64(f: File) = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().let { b -> LongArray(b.remaining()).also { b.get(it) } }
    private fun f32(f: File) = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }
    private fun dump(f: File, a: FloatArray) { val bb = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN); bb.asFloatBuffer().put(a); f.writeBytes(bb.array()) }

    /**
     * 真模型：GSV_STREAM_DIR 下放 vits_stream.onnx + codes.i64 / text.i64 / refer.f32 / sv.f32（沙盒由 python 导出）。
     * 串行、固定 ×1.5 增长（不自适应，结果可复现），把流式输出与整段（start=0）输出写出来给 python 对拍。
     */
    @Test fun realModelStreamVsFull() {
        val dir = System.getenv("GSV_STREAM_DIR")?.let(::File)
        assumeTrue("未设 GSV_STREAM_DIR，跳过", dir != null && File(dir, "vits_stream.onnx").exists())
        val env = OrtEnvironment.getEnvironment()
        val o = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        env.createSession(File(dir, "vits_stream.onnx").absolutePath, o).use { vs ->
            val codes = i64(File(dir!!, "codes.i64")).map { it.toInt() }
            val text = i64(File(dir, "text.i64")); val refer = f32(File(dir, "refer.f32")); val sv = f32(File(dir, "sv.f32"))
            for (par in listOf(false, true)) {
                val cfg = GsvStreamConfig(block = 8, adaptive = false, grow = 1.5f, parallel = par)
                val got = ArrayList<FloatArray>()
                val dec = GsvStreamDecoder(env, vs, cfg, text, refer, sv, 1234L, true, { got += it })
                val t0 = System.nanoTime()
                for (k in 1..codes.size) dec.offer(codes.subList(0, k))
                val all = dec.finish(codes)
                val ms = (System.nanoTime() - t0) / 1_000_000
                assertEquals(codes.size * 1280, all.size)
                assertArrayEquals(all, got.reduce { a, b -> a + b }, 0f)
                println("GsvStream par=$par: ${dec.chunks} 块，首块 ${dec.firstAudioMs} ms，渲染 ${dec.renderMs} ms / ${dec.renderTokens} token，合计 $ms ms")
                dump(File(dir, "stream_kt_par$par.f32"), all)
            }
            // 同一种子的逐帧噪声（与解码器相同的 Box-Muller 序列），给 python 用
            val rng = java.util.Random(1234L)
            fun gauss(): Double { var u: Double; var v: Double; var s: Double
                do { u = rng.nextDouble() * 2 - 1; v = rng.nextDouble() * 2 - 1; s = u * u + v * v } while (s >= 1.0 || s == 0.0)
                return u * Math.sqrt(-2.0 * Math.log(s) / s) }
            dump(File(dir, "noise_fm.f32"), FloatArray(codes.size * 2 * 192) { (gauss() * 0.5).toFloat() })
        }
    }
}
