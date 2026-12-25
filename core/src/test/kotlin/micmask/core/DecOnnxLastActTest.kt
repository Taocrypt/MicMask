package micmask.core

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 阶段 B9：SVC dec 图 g3（conv_post 前 LeakyRelu(0.01) 写成 Max(x, 0.01·x)）与分级诊断图。
 * 需要 MICMASK_DEC_DUMP = B8 导出的目录（dec.mmvoc、dec.onnx（T=120、cond 按帧）、s0_z/s0_har/s0_cond.f32）；CI 跳过。
 */
class DecOnnxLastActTest {
    private val env = OrtEnvironment.getEnvironment()

    @Test fun stageStats() {
        val a = FloatArray(1000) { kotlin.math.sin(it / 7.0).toFloat() }
        val b = FloatArray(1000) { 1.35f * a[it] + 0.02f }
        val s = DecDiag.stage("x", a, b)
        assertEquals(1.35, s.gain, 0.01); assertEquals(0.02, s.meanDiff, 0.005); assertTrue(s.bad)
        assertTrue(!DecDiag.stage("y", a, a).bad)
        assertEquals("x", DecDiag.firstBad(listOf(DecDiag.stage("y", a, a), s))?.label)
    }

    private fun f32(f: File) = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }

    @Test fun lastMaxSameAsLeakyRelu() {
        val d = System.getenv("MICMASK_DEC_DUMP")?.let { File(it) }
        assumeTrue("未设 MICMASK_DEC_DUMP", d?.isDirectory == true)
        val t = 120
        val sp = DecOnnx.parse(File(d, "dec.mmvoc"))
        val tmp = kotlin.io.path.createTempDirectory("b9dec").toFile()
        try {
            // 1. lastMax=false、taps=false 与 B8 写出的图逐字节相同（实时 RVC 的图不变）
            val g1 = File(tmp, "g1.onnx"); DecOnnx.writeGraph(sp, t, true, g1, condFrames = true)
            assertArrayEquals(File(d, "dec.onnx").readBytes(), g1.readBytes())
            val g3 = File(tmp, "g3.onnx"); DecOnnx.writeGraph(sp, t, true, g3, condFrames = true, lastMax = true)
            val gt = File(tmp, "gt.onnx"); DecOnnx.writeGraph(sp, t, true, gt, condFrames = true, lastMax = true, taps = true)
            val z = f32(File(d, "s0_z.f32")); val har = f32(File(d, "s0_har.f32")); val cond = f32(File(d, "s0_cond.f32"))
            val sps = DecOnnx.parse(File(d, "dec.mmvoc"), weights = false)
            fun run(f: File) = OrtSession.SessionOptions().use { so -> so.setIntraOpNumThreads(2); DecOnnx.Runner(env, env.createSession(f.path, so), sps, t, true, true).use { it.run(z, har, cond) } }
            val y1 = run(g1); val y3 = run(g3)
            val snr = DecDiag.snr(y1, y3)
            println("B9 g3 对 g2 SNR %.1f dB".format(snr))
            assertTrue("g3 与原图不一致 $snr", snr > 100)
            // 2. 分级诊断图：y 不变，输出齐全，post.act 与并行的 post.lrelu 一致
            val all = OrtSession.SessionOptions().use { so -> so.setIntraOpNumThreads(2); DecOnnx.Runner(env, env.createSession(gt.path, so), sps, t, true, true).use { it.runAll(z, har, cond) } }
            val names = DecOnnx.tapNames(sp, true, true)
            assertEquals(names.size + 1, all.size)
            for (n in names) assertTrue("缺 $n", all.containsKey("tap_$n"))
            assertTrue(DecDiag.snr(y3, all["y"]!!) > 100)
            assertTrue(DecDiag.snr(all["tap_post.lrelu"]!!, all["tap_post.act"]!!) > 100)
            println("B9 分级诊断图 ${names.size} 级：" + names.joinToString(" "))
        } finally { tmp.deleteRecursively() }
    }
}
