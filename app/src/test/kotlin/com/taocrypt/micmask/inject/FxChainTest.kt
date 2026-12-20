package com.taocrypt.micmask.inject

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** JVM 单测：效果链在各种参数下不出 NaN/Inf、峰值不超过 1。RNNoise 在 JVM 下加载不了原生库，available=false，降噪自动跳过。 */
class FxChainTest {
    private val sr = 48000

    private fun signal(n: Int, seed: Long = 1): FloatArray {
        val r = java.util.Random(seed)
        return FloatArray(n) { i -> (0.7 * sin(2 * PI * 220.0 * i / sr) + 0.2 * sin(2 * PI * 5200.0 * i / sr) + 0.15 * (r.nextFloat() * 2 - 1)).toFloat() }
    }

    /** 全部参数推到「最狠」的一端 */
    private fun allOn(): FloatArray = FxChain.neutral().also {
        it[FxChain.P_GATE] = -40f; it[FxChain.P_LOWCUT] = 200f; it[FxChain.P_LOW] = 12f; it[FxChain.P_MID] = 12f; it[FxChain.P_HIGH] = 12f
        it[FxChain.P_DRIVE] = 1f; it[FxChain.P_COMP] = 1f; it[FxChain.P_CHORUS] = 1f; it[FxChain.P_ECHO] = 1f; it[FxChain.P_ECHO_MS] = 600f
        it[FxChain.P_ECHO_FB] = 0.85f; it[FxChain.P_REVERB] = 1f; it[FxChain.P_ROOM] = 1f; it[FxChain.P_OUT] = 24f; it[FxChain.P_DUCK] = 1f
        it[FxChain.P_CRUSH] = 1f; it[FxChain.P_PREAMP] = 36f; it[FxChain.P_DENOISE] = 1f; it[FxChain.P_HUM] = 1f; it[FxChain.P_TUBE] = 1f
        it[FxChain.P_BASS] = 1f; it[FxChain.P_LIM_TH] = -0.5f; it[FxChain.P_LIM_REL] = 10f
        extra(it)
    }

    /** 第二步新增参数 */
    private fun extra(a: FloatArray) {
    }

    private fun run(params: FloatArray, blocks: IntArray) {
        val fx = FxChain(sr); fx.set(params)
        val x = signal(sr * 3); var off = 0; var bi = 0; var peak = 0f
        while (off < x.size) {
            val n = minOf(blocks[bi++ % blocks.size], x.size - off)
            val buf = x.copyOfRange(off, off + n); fx.process(buf, n)
            for (v in buf) { assertFalse("NaN/Inf", v.isNaN() || v.isInfinite()); peak = maxOf(peak, abs(v)) }
            off += n
        }
        assertTrue("peak=$peak", peak <= 1f)
    }

    @Test fun allOnFixedBlocks() = run(allOn(), intArrayOf(480))
    @Test fun allOnOddBlocks() = run(allOn(), intArrayOf(97, 480, 1, 256, 1023))
    @Test fun neutralPassThrough() {
        val fx = FxChain(sr); val x = signal(4800); val y = x.copyOf(); fx.process(y, y.size)
        for (i in x.indices) assertTrue(abs(x[i] - y[i]) < 1e-6f)
    }
    @Test fun switchBackToNeutralNoBlowup() {
        val fx = FxChain(sr); fx.set(allOn())
        val x = signal(sr); fx.process(x, x.size)
        fx.set(FxChain.neutral()); val y = signal(sr, 2); fx.process(y, y.size)
        for (v in y) assertFalse(v.isNaN() || abs(v) > 1f)
    }
    @Test fun padOld17() { val a = FxChain.pad(FloatArray(17) { 0f }.also { it[0] = -80f; it[1] = 20f }); assertTrue(a.size == FxChain.N) }
    @Test fun rnNoiseUnavailableOnJvm() { assertFalse(RnNoise.available) }
}
