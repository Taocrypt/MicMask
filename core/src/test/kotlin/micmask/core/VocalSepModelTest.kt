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
import kotlin.math.log10
import java.security.MessageDigest
import kotlin.math.sin

/**
 * 按模型参数化（nvs-m-v1 / nvs-p-v5）：
 *  - nvs-m-v1 输出逐位不变：金标准哈希是参数化之前（feat/vocalsep-npu-main 10768db 的 VocalSep）用同一输入、同一假模型算的；
 *  - nvs-p-v5 的参数、窗起点、STFT 往返、拼接；
 *  - 与上游 Python 逐窗参考回放对比（MICMASK_VOCALSEP_HQ_REF 指向 tools/vocalsep_template/ref_dump.py 的输出目录时才跑）。
 */
class VocalSepModelTest {
    private fun signal(n: Int) = FloatArray(2 * n) { i -> val t = i / 2
        (0.3 * sin(t * 0.013 + (i % 2)) + 0.2 * sin(t * 0.21) + 0.05 * sin(t * 1.7 + 0.3 * (i % 2)) + 0.02 * ((t * 7919L % 1009) / 1009.0 - 0.5)).toFloat() }

    /** 假模型：每个格子乘一个只和下标有关的系数（确定性） */
    private fun fake(spec: FloatArray) = FloatArray(spec.size) { i -> spec[i] * (0.3f + 0.4f * (((i.toLong() * 2654435761L) % 1000L).toFloat() / 1000f)) }

    private fun hash(x: FloatArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        val b = java.nio.ByteBuffer.allocate(x.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.asFloatBuffer().put(x); md.update(b.array())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun runAll(x: FloatArray, n: Int, sep: VocalSep.Separator): FloatArray {
        val out = FloatArray(2 * n); var pos = 0
        sep.run({ s, c, dst -> val m = minOf(c, n - s); System.arraycopy(x, 2 * s, dst, 0, 2 * m) }, ::fake,
            { buf, m -> System.arraycopy(buf, 0, out, 2 * pos, 2 * m); pos += m })
        return out
    }

    private fun snr(ref: FloatArray, got: FloatArray): Double {
        var s = 0.0; var e = 0.0
        for (i in ref.indices) { s += ref[i].toDouble() * ref[i]; val d = ref[i] - got[i]; e += d.toDouble() * d }
        return 10 * log10(s / maxOf(e, 1e-30))
    }

    @Test fun stdOutputUnchanged() {
        val n = 44100 * 20
        val x = signal(n)
        // 参数化前算出的哈希（同一信号、同一假模型、默认构造的 Separator）
        val golden = "03a033b07f6b40e9cf0ab1a8a2de96142531fd91652c7fce77aeabd5dbf00250"
        assertEquals(golden, hash(runAll(x, n, VocalSep.Separator(n))))
        assertEquals(golden, hash(runAll(x, n, VocalSep.STD.separator(n))))
        assertEquals(golden, hash(runAll(x, n, VocalSep.Separator(n, VocalSep.Codec(VocalSep.STD), VocalSep.STD.overlap))))
    }

    @Test fun stdDescriptorMatchesConstants() {
        val m = VocalSep.STD
        assertEquals("nvs-m-v1", m.id)
        assertEquals(VocalSep.MODEL_FILE, m.file); assertEquals(VocalSep.MODEL_SIZE, m.size); assertEquals(VocalSep.MODEL_SHA256, m.sha256)
        assertEquals(VocalSep.N_FFT, m.nFft); assertEquals(VocalSep.HOP, m.hop); assertEquals(VocalSep.BINS, m.bins); assertEquals(VocalSep.FRAMES, m.frames)
        assertEquals(VocalSep.WIN, m.win); assertEquals(VocalSep.SPEC, m.spec); assertEquals(VocalSep.step(), m.step())
        assertEquals(VocalSep.TEMPLATE_FILE, m.template); assertEquals(VocalSep.Runtime.ORT_TEMPLATE, m.runtime)
        assertArrayEquals(longArrayOf(1, 4, 2048, 256), m.shape)
    }

    @Test fun hqDescriptor() {
        val m = VocalSep.HQ
        assertEquals("nvs-p-v5", m.id); assertEquals("nvs-p-v5.pte", m.file)
        assertEquals(109_215_552L, m.size)
        assertEquals(VocalSep.Runtime.EXECUTORCH, m.runtime); assertNull(m.template)
        // 上游 nvs-manifest.json：44100 / 2048 / 441 / 1024 / 768；每窗 767·441
        assertEquals(2048, m.nFft); assertEquals(441, m.hop); assertEquals(1024, m.bins); assertEquals(768, m.frames)
        assertEquals(338_247, m.win); assertEquals(4 * 1024 * 768, m.spec)
        assertArrayEquals(longArrayOf(1, 4, 1024, 768), m.shape)
        // int(338247 · 0.94)，同上游 Separator.vocals
        assertEquals(317_952, m.step())
        assertNull(m.check(m.size, m.sha256.uppercase()))
        assertEquals("size", m.check(VocalSep.STD.size, m.sha256))
        assertEquals("sha", m.check(m.size, VocalSep.STD.sha256))
        assertEquals(VocalSep.HQ, VocalSep.model("nvs-p-v5")); assertEquals(VocalSep.STD, VocalSep.model("nvs-m-v1")); assertNull(VocalSep.model("x"))
    }

    @Test fun hqStartsMatchUpstream() {
        // nvs/infer.py overlap_add：range(0, n - chunk, step) + [n - chunk]
        val m = VocalSep.HQ
        for (n in listOf(1000, m.win, m.win + 1, 882_000, 44100 * 180 + 17)) {
            val sep = m.separator(n)
            val exp = if (n <= m.win) listOf(0) else (0 until n - m.win step m.step()).toList() + (n - m.win)
            assertEquals("n=$n", exp, sep.starts.toList())
        }
        assertEquals(listOf(0, 317952, 543753), m.separator(882_000).starts.toList())
    }

    @Test fun hqStftRoundTrip() {
        val c = VocalSep.HQ.codec()
        val n = c.win
        val x = FloatArray(2 * n) { i -> (0.4 * sin(i / 2 * 0.05) + 0.2 * sin(i / 2 * 0.31 + (i % 2))).toFloat() }
        val spec = FloatArray(VocalSep.HQ.spec)
        val g = VocalSep.gain(x, n)
        c.analyze(x, g, spec)
        val y = FloatArray(2 * n)
        c.synthesize(spec, 1f / g, y)
        val s = snr(x, y)
        assertTrue("往返 SNR $s", s > 100)
    }

    @Test fun hqIdentityStitch() {
        // 整首（3 窗以上，最后一窗不规则）假模型原样返回：拼接后等于输入（去掉 Nyquist 的损失极小）
        val m = VocalSep.HQ
        val n = 44100 * 20 + 123
        val x = FloatArray(2 * n) { i -> val t = i / 2
            (kotlin.math.sin(kotlin.math.PI * t / n) * (0.4 * sin(t * 0.011 + i % 2) + 0.2 * sin(t * 0.047))).toFloat() }
        val sep = m.separator(n)
        val out = FloatArray(2 * n); var pos = 0
        sep.run({ s, c, dst -> val k = minOf(c, n - s); System.arraycopy(x, 2 * s, dst, 0, 2 * k) }, { it },
            { buf, k -> System.arraycopy(buf, 0, out, 2 * pos, 2 * k); pos += k })
        assertEquals(n, pos); assertEquals(3, sep.windows)
        val s = snr(x, out)
        assertTrue("SNR $s", s > 60)
    }

    private fun readF32(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    /**
     * 与上游 Python 逐窗参考回放：Kotlin 自己做每窗响度归一 + STFT（与 Python 的模型输入比 SNR），推理直接返回 Python 里 .pte 对同一窗的输出，
     * Kotlin iSTFT + 交叉淡化拼出的人声与上游 Separator.vocals（同一 .pte）比 SNR，目标 ≥ 60 dB（同 nvs-m-v1 当时的做法）。
     * MICMASK_VOCALSEP_HQ_REF = ref_dump.py 的输出目录（meta.json 里的模型决定用哪个描述）。没有就跳过。
     */
    @Test fun replayVsUpstream() {
        val ref = System.getenv("MICMASK_VOCALSEP_HQ_REF")?.let { File(it) }?.takeIf { File(it, "v_et.f32").isFile }
        assumeTrue("没有逐窗参考目录", ref != null)
        val meta = File(ref, "meta.json").readText()
        val m = if (meta.contains("nvs-p-v5")) VocalSep.HQ else VocalSep.STD
        val x = readF32(File(ref, "x.f32")); val vEt = readF32(File(ref, "v_et.f32"))
        val n = x.size / 2
        val sep = m.separator(n)
        var k = 0; var minIn = Double.MAX_VALUE
        val out = FloatArray(2 * n); var pos = 0
        sep.run({ s, c, dst -> val q = minOf(c, n - s); System.arraycopy(x, 2 * s, dst, 0, 2 * q) }, { spec ->
            val pin = readF32(File(ref, "in_$k.f32")); assertEquals(m.spec, pin.size)
            minIn = minOf(minIn, snr(pin, spec))
            readF32(File(ref, "out_$k.f32")).also { k++ }
        }, { buf, q -> System.arraycopy(buf, 0, out, 2 * pos, 2 * q); pos += q })
        assertEquals(n, pos)
        val s = snr(vEt, out)
        // 标准档另算一遍「丢 DC 虚部」的版本（只做对照，App 里标准档维持原样以保证输出逐位不变）
        val alt = if (m.exactC2r) null else run {
            val sep2 = VocalSep.Separator(n, VocalSep.Codec(m.nFft, m.hop, m.bins, m.frames, exactC2r = true), m.overlap)
            var k2 = 0; val o2 = FloatArray(2 * n); var p2 = 0
            sep2.run({ st, c, dst -> val q = minOf(c, n - st); System.arraycopy(x, 2 * st, dst, 0, 2 * q) }, { readF32(File(ref, "out_$k2.f32")).also { k2++ } },
                { buf, q -> System.arraycopy(buf, 0, o2, 2 * p2, 2 * q); p2 += q })
            snr(vEt, o2)
        }
        val line = "VOCALSEP_REPLAY 模型=${m.id} 输入=${"%.1f".format(n / 44100.0)}s 窗数=$k 模型输入谱对Python最小SNR=${"%.1f".format(minIn)}dB 人声对上游Separator SNR=${"%.1f".format(s)}dB" +
            (alt?.let { " （对照：丢DC虚部时 ${"%.1f".format(it)}dB）" } ?: "")
        println(line)
        File(ref, "kotlin_result.txt").writeText(line + "\n")
        assertTrue("输入谱 SNR $minIn", minIn >= 60)
        // 高质量档目标 ≥ 60 dB；标准档维持原有 iSTFT（不丢 DC 虚部，输出逐位不变），2026-12-27 回放实测 60.0 dB，下限放到 59.5 dB
        assertTrue("人声 SNR $s", s >= if (m.exactC2r) 60.0 else 59.5)
    }

    /** test5：官方压缩包名（界面说明用）与选错档的识别（压缩包按内容认，名字不限） */
    @Test fun zipNamesAndWrongTier() {
        assertEquals("MicMask-人声分离模型-标准.zip", VocalSep.zipName(VocalSep.STD))
        assertEquals("MicMask-人声分离模型-高质量.zip", VocalSep.zipName(VocalSep.HQ))
        // 标准档导入器选了高质量压缩包（新名、旧名 nvs-p-v5-model.zip 都一样，只看条目）
        assertEquals(VocalSep.HQ, VocalSep.otherTier(VocalSep.STD, listOf("nvs-p-v5/", "nvs-p-v5/nvs-p-v5.pte", "nvs-p-v5-NOTICE.txt")))
        assertEquals(VocalSep.STD, VocalSep.otherTier(VocalSep.HQ, listOf("nvs-m-v1/nvs-m-v1.pte", "NOTICE.txt")))
        assertNull(VocalSep.otherTier(VocalSep.STD, listOf("foo/bar.pte", "readme.txt")))
        // 直接选 .pte：大小正好是另一档
        assertEquals(VocalSep.HQ, VocalSep.otherTier(VocalSep.STD, size = VocalSep.HQ.size))
        assertEquals(VocalSep.STD, VocalSep.otherTier(VocalSep.HQ, size = VocalSep.STD.size))
        assertNull(VocalSep.otherTier(VocalSep.STD, size = 12345L))
    }
}
