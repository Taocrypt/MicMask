package micmask.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random
import org.junit.Assume
import org.junit.Test

/**
 * 夹具由 astraf0 0.1.0（PyPI，MIT）生成：合成谐波滑音 + 静音 + 噪声段 0.9 s（91 帧），
 * mel = astraf0.mel.MelFrontend，prob = PitchNetwork + sigmoid，f0 = AstraF0._decode（阈值 0.06）。
 */
class AstraF0Test {
    private fun f32(name: String): FloatArray {
        val b = (javaClass.getResource("/astraf0/$name") ?: error("缺夹具 $name")).readBytes()
        val fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }

    @Test fun melMatchesAstraf0Package() {
        val x = f32("audio.f32"); val ref = f32("mel.f32")
        val t = AstraMel.frames(x.size)
        check(t == 91 && ref.size == 128 * t)
        val mel = AstraMel.logMel(x)
        var d = 0f; for (i in ref.indices) d = maxOf(d, abs(mel[i] - ref[i]))
        check(d < 2e-4f) { "mel 最大绝对误差 $d" }
    }

    @Test fun shortInputPadsLikePackage() {
        val x = f32("audio.f32").copyOf(300); val ref = f32("mel_short300.f32")
        val mel = AstraMel.logMel(x)
        check(mel.size == ref.size && mel.size == 128 * AstraMel.frames(300))
        var d = 0f; for (i in ref.indices) d = maxOf(d, abs(mel[i] - ref[i]))
        check(d < 2e-3f) { "短输入 mel 误差 $d" }
    }

    @Test fun decodeMatchesAstraf0Package() {
        val prob = f32("prob.f32"); val ref = f32("f0.f32")
        val t = ref.size
        val conf = FloatArray(t)
        val f0 = AstraF0.decode(prob, t, conf = conf)
        var voiced = 0
        for (i in 0 until t) {
            check((f0[i] > 0f) == (ref[i] > 0f)) { "帧 $i 清浊不一致 ${f0[i]} vs ${ref[i]}" }
            if (ref[i] > 0f) {
                voiced++
                val cents = 1200.0 * abs(ln(f0[i].toDouble() / ref[i])) / ln(2.0)
                check(cents < 0.5) { "帧 $i 音分差 $cents" }
            }
            check(conf[i] in 0f..1f)
        }
        check(voiced > 40) { "夹具浊音帧太少：$voiced" }
        // 跨步（ORT 输出行宽 ≥ 360）与紧凑同结果
        val wide = FloatArray(t * 400); for (i in 0 until t) prob.copyInto(wide, i * 400, i * 360, i * 360 + 360)
        check(AstraF0.decode(wide, t, stride = 400).contentEquals(f0))
    }

    @Test fun slidingMatchesWholeWindowsAcrossGaps() {
        val random = Random(511)
        val signal = FloatArray(100_000) { random.nextFloat() - .5f }
        val sliding = AstraMel.Sliding()
        var offset = 0
        for (advance in listOf(0, 4800, 9600, 14400, 19200, 4801, 4800, 4800)) {
            offset += advance
            val window = signal.copyOfRange(offset, offset + 16320)
            if (advance == 4801) window[123] += .1f
            check(AstraMel.logMel(window).contentEquals(sliding.borrowLogMel(window, advance))) { "advance=$advance" }
        }
        sliding.reset()
        val window = signal.copyOfRange(0, 16320)
        check(AstraMel.logMel(window).contentEquals(sliding.borrowLogMel(window, 0)))
        check(AstraMel.frames(16320) == 103)
    }

    /** 可选端到端：环境变量 ASTRAF0_ONNX 指向 astraf0_fp32.onnx 时跑一遍 ORT（CI 不带模型，跳过） */
    @Test fun endToEndWithOnnxIfAvailable() {
        val path = System.getenv("ASTRAF0_ONNX")
        Assume.assumeTrue(path != null && File(path).isFile)
        val x = f32("audio.f32"); val ref = f32("f0.f32")
        val t = AstraMel.frames(x.size)
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        env.createSession(path, ai.onnxruntime.OrtSession.SessionOptions()).use { s ->
            val mel = AstraMel.logMel(x)
            ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(mel), longArrayOf(1, 128, t.toLong())).use { inp ->
                s.run(mapOf(AstraF0.INPUT to inp)).use { r ->
                    val out = (r[0] as ai.onnxruntime.OnnxTensor).floatBuffer
                    val prob = FloatArray(out.remaining()).also { out.get(it) }
                    check(prob.size == t * 360)
                    val f0 = AstraF0.decode(prob, t)
                    for (i in 0 until t) {
                        check((f0[i] > 0f) == (ref[i] > 0f)) { "端到端帧 $i 清浊不一致" }
                        if (ref[i] > 0f) check(1200.0 * abs(ln(f0[i].toDouble() / ref[i])) / ln(2.0) < 2.0)
                    }
                }
            }
        }
    }

    /** 文件变声整段（分块）路径：短段只有一块，应与包一致；同样只在有 ASTRAF0_ONNX 时跑 */
    @Test fun fileChunkedWithOnnxIfAvailable() {
        val path = System.getenv("ASTRAF0_ONNX")
        Assume.assumeTrue(path != null && File(path).isFile)
        val x = f32("audio.f32"); val ref = f32("f0.f32")
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        env.createSession(path, ai.onnxruntime.OrtSession.SessionOptions()).use { s ->
            val f0 = AstraF0File.f0(env, s, x)
            check(f0.size == ref.size)
            for (i in f0.indices) check((f0[i] > 0f) == (ref[i] > 0f)) { "整段帧 $i 清浊不一致" }
            // 长于一块（1600 帧）：重复拼接后各帧都有值、长度对
            val long = FloatArray(x.size * 20) { x[it % x.size] }
            val fl = AstraF0File.f0(env, s, long)
            check(fl.size == AstraMel.frames(long.size) && fl.count { it > 0f } > 20 * 40)
        }
    }
}
