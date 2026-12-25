package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

/** 人声分离 V1：STFT/iSTFT 往返、窗拼接、混合防削波、sha 校验、模板 + .pte 与 Python 参考对比（本机有文件时才跑） */
class VocalSepTest {
    private fun snr(ref: FloatArray, got: FloatArray, n: Int = ref.size): Double {
        var s = 0.0; var e = 0.0
        for (i in 0 until n) { s += ref[i].toDouble() * ref[i]; val d = ref[i] - got[i]; e += d.toDouble() * d }
        return 10 * log10(s / maxOf(e, 1e-30))
    }

    /** 整首跑一遍（输入交错立体声），返回拼好的输出 */
    private fun sepAll(x: FloatArray, n: Int, sep: VocalSep.Separator, infer: (FloatArray) -> FloatArray): FloatArray {
        val out = FloatArray(2 * n); var pos = 0
        sep.run({ s, c, dst -> val m = minOf(c, n - s); System.arraycopy(x, 2 * s, dst, 0, 2 * m) }, infer,
            { buf, m -> System.arraycopy(buf, 0, out, 2 * pos, 2 * m); pos += m })
        assertEquals(n, pos)
        return out
    }

    @Test fun stftRoundTripFullSize() {
        // 正式尺寸（4096 / 1024 / 2048 bin / 256 帧）：去掉 Nyquist 只损失极少能量；输入先低通，往返应 > 100 dB
        val c = VocalSep.Codec()
        val n = c.win
        val x = FloatArray(2 * n) { i -> (0.4 * sin(i / 2 * 0.05) + 0.2 * sin(i / 2 * 0.31 + (i % 2))).toFloat() }
        val spec = FloatArray(VocalSep.SPEC)
        val g = VocalSep.gain(x)
        c.analyze(x, g, spec)
        val y = FloatArray(2 * n)
        c.synthesize(spec, 1f / g, y)
        val s = snr(x, y)
        assertTrue("往返 SNR $s", s > 100)
    }

    @Test fun startsMatchUpstream() {
        // 与 nvs/infer.py overlap_add 一致：range(0, n - chunk, step) + [n - chunk]
        val win = VocalSep.WIN; val step = VocalSep.step()
        assertEquals(245452, step)
        assertArrayEquals(intArrayOf(0), VocalSep.starts(1000))
        assertArrayEquals(intArrayOf(0), VocalSep.starts(win))
        assertArrayEquals(intArrayOf(0, 1), VocalSep.starts(win + 1))
        val n = 44100 * 30
        val st = VocalSep.starts(n)
        assertEquals(0, st.first()); assertEquals(n - win, st.last())
        for (i in 1 until st.size - 1) assertEquals(step, st[i] - st[i - 1])
        assertEquals(6, st.size)
    }

    @Test fun stitchIdentityIsExact() {
        // 小号编解码器；假模型 = 原样返回谱：拼接后应等于输入（短于一窗、正好一窗、多窗、最后一窗不规则）
        val codec = VocalSep.Codec(nFft = 64, hop = 16, bins = 32, frames = 40)
        for (n in listOf(100, codec.win, codec.win + 1, 3 * codec.win + 37, 7 * codec.win)) {
            // 只含低频、两端平滑归零（尾部补零处不出现宽带跳变，Nyquist bin 被丢掉也不影响）
            val x = FloatArray(2 * n) { i -> val t = i / 2
                (kotlin.math.sin(kotlin.math.PI * t / n) * (0.4 * sin(t * 0.11 + i % 2) + 0.2 * sin(t * 0.47))).toFloat() }
            val sep = VocalSep.Separator(n, codec, 0.25)
            val y = sepAll(x, n, sep) { it }
            val s = snr(x, y)
            assertTrue("n=$n SNR $s", s > 60)
        }
    }

    @Test fun stitchCrossfadeWeights() {
        // 假模型把整窗乘一个只和窗号有关的常数：交叉淡化区是两窗的线性加权，其余区等于各自常数
        val codec = VocalSep.Codec(nFft = 64, hop = 16, bins = 32, frames = 40)
        val n = 4 * codec.win
        val x = FloatArray(2 * n) { 0.5f }   // 直流：除了 Nyquist 无关，往返精确
        val sep = VocalSep.Separator(n, codec, 0.25)
        var k = 0
        val y = sepAll(x, n, sep) { spec -> k++; FloatArray(spec.size) { spec[it] * k } }
        // 第一窗无淡化区里 = 0.5·1，第二窗中段 = 0.5·2
        assertEquals(0.5f, y[2 * 10], 1e-3f)
        val mid2 = sep.starts[1] + sep.win / 2
        assertEquals(1.0f, y[2 * mid2], 1e-3f)
        // 淡化区中点：两窗权重相等，(1 + 2) / 2 · 0.5
        val fm = sep.starts[1] + sep.fade / 2
        val w = (sep.fade / 2 + 1f) / (sep.fade + 1f)
        assertEquals(0.5f * ((1 - w) * 1 + w * 2) / 1f, y[2 * fm], 2e-3f)
    }

    @Test fun mixAntiClip() {
        val n = 1000
        val x = FloatArray(2 * n) { i -> if (i % 2 == 0) 0.9f else -0.9f }
        val v = FloatArray(2 * n) { 0.2f }
        val vc = FloatArray(n) { 0.8f }
        val y = FloatArray(2 * n); val inst = FloatArray(2 * n)
        val pk = VocalSep.mixBlock(x, v, vc, n, 1.5f, 1f, 1f, y, inst)
        assertTrue(pk > 0.98f)
        val k = VocalSep.clipScale(pk)
        var mx = 0f
        for (i in 0 until 2 * n) {
            mx = maxOf(mx, abs(y[i] * k))
            // 三条按同一系数缩小后，人声 + 伴奏 = 合并
            assertEquals(y[i] * k, (1.5f * vc[i / 2] + inst[i]) * k, 1e-5f)
        }
        assertTrue(mx <= 0.98f + 1e-6f)
        assertEquals(1f, VocalSep.clipScale(0.5f))
        // 响度匹配限制在 ±12 dB
        val g = VocalSep.matchGain(FloatArray(2 * n) { 0.5f }, FloatArray(n) { 0.001f }, n)
        assertEquals(3.981f, g, 1e-3f)
        val g2 = VocalSep.matchGain(FloatArray(2 * n) { 0.1f }, FloatArray(n) { 0.2f }, n)
        assertEquals(0.5f, g2, 1e-4f)
    }

    @Test fun shaCheck() {
        assertNull(VocalSep.checkModel(VocalSep.MODEL_SIZE, VocalSep.MODEL_SHA256.uppercase()))
        assertEquals("size", VocalSep.checkModel(123, VocalSep.MODEL_SHA256))
        assertEquals("sha", VocalSep.checkModel(VocalSep.MODEL_SIZE, "0".repeat(64)))
        val f = File.createTempFile("vocalsep", ".bin"); f.writeText("abc")
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", VocalSep.sha256(f)); f.delete()
        pte()?.let { assertNull(VocalSep.checkModel(it.length(), VocalSep.sha256(it))) }
    }

    @Test fun resamplerChunksMatchWhole() {
        val x = FloatArray(5000) { i -> (sin(i * 0.05) + 0.3 * sin(i * 0.9)).toFloat() }
        for ((a, b) in listOf(48000 to 44100, 44100 to 16000, 16000 to 44100, 40000 to 44100)) {
            val r = SincResampler(a, b)
            val whole = r.convert(x)
            val part = FloatArray(whole.size)
            var o = 0
            while (o < whole.size) { val c = minOf(777, whole.size - o); r.process({ i -> x[i.toInt()] }, x.size.toLong(), o.toLong(), c, part, o); o += c }
            assertArrayEquals(whole, part, 0f)
            // 低频正弦重采样后和解析值一致（避开两端）
            val ref = FloatArray(whole.size) { i -> sin(i * a.toDouble() / b * 0.05).toFloat() }
            val lo = SincResampler(a, b).convert(FloatArray(5000) { i -> sin(i * 0.05).toFloat() })
            val e = (200 until whole.size - 200).maxOf { abs(lo[it] - ref[it]) }
            assertTrue("$a→$b 误差 $e", e < 2e-3)
        }
    }

    private fun pte(): File? = (System.getenv("MICMASK_VOCALSEP_PTE")?.let { File(it) }
        ?: File("../../../../files/test/vocalsep/nvs-m-v1/nvs-m-v1.pte")).takeIf { it.isFile }

    private fun readF32(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    /**
     * 模板加载 + 与 Python 参考（ExecuTorch 跑原版 .pte，nvs Separator，6% 重叠）整首对比。
     * 需要：.pte（MICMASK_VOCALSEP_PTE 或项目 files/test/vocalsep/），参考目录 MICMASK_VOCALSEP_REF（work/vocalsep/ref_sep.py 生成的 x.f32 / v_et.f32）。
     * 没有 .pte 时跳过；只有 .pte 没有参考时只核对模板能加载、单窗能跑。
     */
    @Test fun templateWithPte() {
        val pte = pte(); assumeTrue("本机没有 nvs-m-v1.pte", pte != null)
        val tpl = File("../app/src/main/assets/vocalsep/${VocalSep.TEMPLATE_FILE}")
        assumeTrue("找不到模板", tpl.isFile)
        val dir = File(System.getProperty("java.io.tmpdir"), "vocalsep_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            // ORT 不认指向模板目录外的软链接：模板和 .pte 都放同一目录的真文件
            tpl.copyTo(File(dir, VocalSep.TEMPLATE_FILE))
            pte!!.copyTo(File(dir, VocalSep.MODEL_FILE))
            val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
            val so = ai.onnxruntime.OrtSession.SessionOptions().apply { setIntraOpNumThreads(2); FileVcOrt.applyFileMode(this) }
            val t0 = System.nanoTime()
            env.createSession(File(dir, VocalSep.TEMPLATE_FILE).absolutePath, so).use { s ->
                val loadMs = (System.nanoTime() - t0) / 1_000_000
                val shape = longArrayOf(1, 4, VocalSep.BINS.toLong(), VocalSep.FRAMES.toLong())
                val infer: (FloatArray) -> FloatArray = { spec ->
                    ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(spec), shape).use { t ->
                        s.run(mapOf(s.inputNames.first() to t)).use { r ->
                            val o = r.get(0) as ai.onnxruntime.OnnxTensor
                            FloatArray(VocalSep.SPEC).also { o.floatBuffer.get(it) }
                        }
                    }
                }
                val ref = System.getenv("MICMASK_VOCALSEP_REF")?.let { File(it) }?.takeIf { File(it, "v_et.f32").isFile }
                if (ref == null) {
                    val y = infer(FloatArray(VocalSep.SPEC) { (it % 97) * 1e-3f })
                    assertTrue(y.all { it.isFinite() })
                    println("VOCALSEP 模板加载 ${loadMs}ms，单窗可跑（没有参考目录，未做整首对比）")
                    return
                }
                val x = readF32(File(ref, "x.f32")); val vEt = readF32(File(ref, "v_et.f32"))
                val n = x.size / 2
                val sep = VocalSep.Separator(n)
                val t1 = System.nanoTime()
                val v = sepAll(x, n, sep, infer)
                val ms = (System.nanoTime() - t1) / 1_000_000
                val s1 = snr(vEt, v)
                val line = "VOCALSEP_TEST 模板加载=${loadMs}ms 输入=${"%.1f".format(n / 44100.0)}s 窗数=${sep.windows} 耗时=${ms}ms RTF=${"%.3f".format(ms / 1000.0 / (n / 44100.0))} " +
                    "推理=${sep.inferMs}ms STFT+iSTFT=${sep.dspMs}ms 人声对ExecuTorch参考 SNR=${"%.1f".format(s1)}dB"
                println(line)
                File(ref, "kotlin_result.txt").writeText(line + "\n")
                assertTrue("SNR $s1", s1 >= 60)
            }
        } finally { dir.deleteRecursively() }
    }
}
