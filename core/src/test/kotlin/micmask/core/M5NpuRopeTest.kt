package micmask.core

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * M5 NPU codec 的 CPU 侧输入（[M5NpuRope]）与 Python 参照逐项一致。期望值由 tools/m5npu_cmp.py `rope_inputs(off)`
 * （/workspace/work/venv129，numpy float64 → float32）生成：每个偏移取 7 个 (帧, 维) 位置的 cos / sin、全块 cos / sin 之和、
 * 掩码每行可见数与可见区间。
 */
class M5NpuRopeTest {
    private val idx = listOf(0 to 0, 0 to 1, 1 to 5, 2 to 31, 3 to 32, 3 to 63, 1 to 40)

    private class Fx(val off: Long, val cos: FloatArray, val sin: FloatArray, val cosSum: Double, val sinSum: Double,
                     val visible: IntArray, val first: IntArray, val last: IntArray)

    private val fx = listOf(
        Fx(0, floatArrayOf(1.0f, 1.0f, 0.9720144271850586f, 0.9999999403953552f, -0.9899924993515015f, 0.9999999403953552f, 0.9950041770935059f),
            floatArrayOf(0.0f, 0.0f, 0.23492108285427094f, 0.00026670427178032696f, 0.14112000167369843f, 0.00040005642222240567f, 0.0998334139585495f),
            233.61544407904148, 32.305470224877354, intArrayOf(1, 2, 3, 4), intArrayOf(71, 71, 71, 71), intArrayOf(71, 72, 73, 74)),
        Fx(8, floatArrayOf(-0.1455000340938568f, 0.9599334597587585f, -0.5340976119041443f, 0.9999991059303284f, 0.004425697959959507f, 0.999998927116394f, 0.6216099858283997f),
            floatArrayOf(0.9893582463264465f, -0.28022801876068115f, 0.8454228043556213f, 0.0013335209805518389f, -0.9999902248382568f, 0.0014668731018900871f, 0.7833269238471985f),
            172.23863130249083, 43.82211576635018, intArrayOf(9, 10, 11, 12), intArrayOf(63, 63, 63, 63), intArrayOf(71, 72, 73, 74)),
        Fx(72, floatArrayOf(-0.9672505855560303f, -0.833541989326477f, 0.032262858003377914f, 0.9999513030052185f, 0.9217512607574463f, 0.9999499917030334f, 0.5260775089263916f),
            floatArrayOf(0.2538233697414398f, -0.5524560809135437f, -0.9994794130325317f, 0.009867898188531399f, -0.38778164982795715f, 0.010001244023442268f, 0.8504366278648376f),
            118.73453079909086, 16.65307215973735, intArrayOf(72, 72, 72, 72), intArrayOf(0, 1, 2, 3), intArrayOf(71, 72, 73, 74)),
        Fx(396, floatArrayOf(0.9873344898223877f, -0.07752326875925064f, 0.9945715665817261f, 0.9985918998718262f, -0.9998427629470825f, 0.9985848069190979f, -0.41695427894592285f),
            floatArrayOf(0.1586524248123169f, 0.9969905614852905f, -0.10405480116605759f, 0.0530492402613163f, -0.01773206517100334f, 0.05318240448832512f, 0.9089274406433105f),
            52.03101044509094, 40.197168909944594, intArrayOf(72, 72, 72, 72), intArrayOf(0, 1, 2, 3), intArrayOf(71, 72, 73, 74)),
        Fx(1996, floatArrayOf(-0.4636686146259308f, 0.17908625304698944f, -0.6842936873435974f, 0.9647150039672852f, 0.5840620398521423f, 0.9646798968315125f, 0.20735116302967072f),
            floatArrayOf(-0.8860086798667908f, 0.983833372592926f, 0.7292065024375916f, 0.2632963955402374f, 0.8117090463638306f, 0.2634250521659851f, -0.9782665967941284f),
            4.076356410980225, 36.71919071301818, intArrayOf(72, 72, 72, 72), intArrayOf(0, 1, 2, 3), intArrayOf(71, 72, 73, 74)),
    )

    @Test fun cosSinMatchPython() {
        val c = FloatArray(4 * 64); val s = FloatArray(4 * 64)
        for (f in fx) {
            M5NpuRope.cosSin(f.off, c, s)
            for ((k, p) in idx.withIndex()) {
                assertEquals("cos off=${f.off} $p", f.cos[k], c[p.first * 64 + p.second], 2e-7f)
                assertEquals("sin off=${f.off} $p", f.sin[k], s[p.first * 64 + p.second], 2e-7f)
            }
            assertEquals("cos 和 off=${f.off}", f.cosSum, c.sumOf { it.toDouble() }, 1e-5)
            assertEquals("sin 和 off=${f.off}", f.sinSum, s.sumOf { it.toDouble() }, 1e-5)
            // 后 32 维重复前 32 维
            for (t in 0 until 4) for (i in 0 until 32) { assertEquals(c[t * 64 + i], c[t * 64 + 32 + i], 0f); assertEquals(s[t * 64 + i], s[t * 64 + 32 + i], 0f) }
        }
    }

    @Test fun maskMatchesPython() {
        val m = FloatArray(4 * 75)
        for (f in fx) {
            M5NpuRope.mask(f.off, m)
            for (r in 0 until 4) {
                val row = (0 until 75).map { m[r * 75 + it] }
                assertTrue(row.all { it == 0f || it == -1e4f })
                assertEquals("可见数 off=${f.off} 行 $r", f.visible[r], row.count { it == 0f })
                assertEquals("首个可见 off=${f.off} 行 $r", f.first[r], row.indexOfFirst { it == 0f })
                assertEquals("末个可见 off=${f.off} 行 $r", f.last[r], row.indexOfLast { it == 0f })
            }
        }
    }

    /**
     * M5NPU_DIR=<含 codec_npu4_fp16sim.onnx(+.data) 与 kt_fixture_npu4.bin 的目录>（沙盒：/workspace/work/m5npu）：
     * 用 fp16 舍入仿真图（与 NPU 图同 I/O，ORT CPU 能跑）把 zh_long 前 6 块走一遍 [M5CodecNpu]，与 tools/m5npu_cmp.py 的输出（npu4_fp16sim.npz）比；
     * 第 6 块只送 2 帧（最后一块不足 4 帧的路径），前 2 帧的样本应与送满 4 帧时一致（codec 因果）。没设时跳过。
     */
    @Test fun npuRunnerMatchesPythonOnSimGraph() {
        val d = System.getenv("M5NPU_DIR")?.let(::File)
        assumeTrue(d != null && File(d, "codec_npu4_fp16sim.onnx").isFile && File(d, "kt_fixture_npu4.bin").isFile)
        val bb = ByteBuffer.wrap(File(d!!, "kt_fixture_npu4.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val blocks = bb.getInt()
        val codes = IntArray(blocks * 4 * 16) { bb.getInt() }
        val ref = Array(blocks) { FloatArray(7680) { bb.getFloat() } }
        val env = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { so ->
            so.setIntraOpNumThreads(2)
            M5CodecNpu(env, env.createSession(File(d, "codec_npu4_fp16sim.onnx").absolutePath, so)).use { npu ->
                npu.newRun().use { run ->
                    for (b in 0 until blocks) {
                        val last = b == blocks - 1
                        val n = if (last) 2 else 4
                        val y = run.run(codes, b * 4, n, last)
                        assertEquals(n * 1920, y.size)
                        var sig = 0.0; var err = 0.0
                        for (i in y.indices) { val e = (y[i] - ref[b][i]).toDouble(); sig += ref[b][i].toDouble() * ref[b][i]; err += e * e }
                        val snr = 10 * Math.log10(sig / maxOf(err, 1e-30))
                        println("块 $b n=$n SNR ${"%.1f".format(snr)} dB")
                        assertTrue("块 $b SNR $snr", snr > 60 || sig < 1e-6)
                    }
                }
            }
        }
    }
}
