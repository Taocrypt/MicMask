package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 B6 / S2：图外 NSF 正弦源。
 * 参考值由 work/svc-npu/nsf_src.py（numpy float64，so-vits-svc 4.1 SineGen onnx 分支 + l_linear + tanh）在 rand=False 下算出。
 */
class SvcNsfSourceTest {
    private val f0 = floatArrayOf(0.00f,0.00f,110.00f,147.00f,184.00f,221.00f,258.00f,295.00f,332.00f,369.00f,406.00f,443.00f,0.00f,0.00f,0.00f,
        220.50f,231.50f,242.50f,253.50f,264.50f,275.50f,286.50f,297.50f,308.50f)
    private val w = floatArrayOf(0.31f, -0.12f, 0.08f, 0.05f, -0.04f, 0.03f, 0.02f, -0.015f, 0.01f)
    private val idx = intArrayOf(0,613,1226,1839,2452,3065,3678,4291,4904,5517,6130,6743,7356,7969,8582,9195,9808,10421,11034,11647,12260,12287)
    private val ref = floatArrayOf(1.9997334e-02f,1.9997334e-02f,1.7775215e-02f,4.8499841e-02f,-2.5702285e-02f,-3.0241733e-02f,6.1356742e-02f,-3.5872834e-03f,
        3.5264470e-02f,5.3702956e-03f,1.0245605e-02f,1.9997334e-02f,1.9997334e-02f,5.3353077e-03f,-6.5964842e-03f,3.4094851e-02f,-8.9500425e-03f,
        6.0879048e-02f,3.7059989e-02f,5.0113156e-02f,5.6357402e-03f,6.2571774e-04f)

    @Test fun matchesNumpyReferenceWithoutRandom() {
        val h = SvcNsfSource.har(f0, w, 0.02f, 44100, 512, seed = 1, rand = false)
        assertEquals(f0.size * 512, h.size)
        assertArrayEquals(ref, FloatArray(idx.size) { h[idx[it]] }, 2e-6f)
    }

    @Test fun seededAndReproducible() {
        val a = SvcNsfSource.har(f0, w, 0.02f, 44100, 512, seed = 7)
        val b = SvcNsfSource.har(f0, w, 0.02f, 44100, 512, seed = 7)
        val c = SvcNsfSource.har(f0, w, 0.02f, 44100, 512, seed = 8)
        assertArrayEquals(a, b, 0f)
        assertTrue(a.indices.any { a[it] != c[it] })
        assertTrue(a.all { it.isFinite() && it > -1f && it < 1f })
        // 无声帧只有噪声：幅度 sineAmp/3 ≈ 0.033 的高斯 × 权重，离偏置不远
        val un = (0 until 512).map { a[it] }
        assertTrue(un.all { kotlin.math.abs(it - 0.02f) < 0.1f })
    }

    /** 阶段 B10：Lcg 与 java.util.Random 序列完全相同 */
    @Test fun lcgMatchesJavaRandom() {
        for (seed in longArrayOf(0L, 7L, -123456789L, 0x5eedL xor 99L)) {
            val a = java.util.Random(seed); val b = SvcNsfSource.Lcg(seed)
            repeat(8) { assertEquals(a.nextDouble(), b.nextDouble(), 0.0) }
            repeat(20000) { assertEquals(a.nextGaussian(), b.nextGaussian(), 0.0) }
        }
    }

    /** 阶段 B10：提速版对原实现（逐点 sin，[ref]）SNR ≥ 60 dB；长音频、有声无声交替、带随机和不带随机、1 线程和多线程 */
    @Test fun fastMatchesOriginal() {
        val t = 2600   // ≈ 30 s @ 44.1k / 512
        val r = java.util.Random(3)
        val ff = FloatArray(t) { i -> if ((i / 150) % 4 == 3) 0f else (90 + 250 * (0.5 + 0.5 * kotlin.math.sin(i / 40.0)) + r.nextGaussian() * 3).toFloat() }
        for (rand in listOf(false, true)) for (th in listOf(1, 3)) {
            val a = ref(ff, w, 0.02f, 44100, 512, 11L, rand)
            val b = SvcNsfSource.har(ff, w, 0.02f, 44100, 512, 11L, rand, threads = th)
            val snr = snr(a, b)
            println("B10NSF rand=$rand threads=$th SNR=${"%.1f".format(snr)} dB")
            assertTrue("rand=$rand th=$th SNR $snr", snr >= 60.0)
        }
    }

    /** 沙箱测速（不断言）：MICMASK_NSF_BENCH=1 时跑，30 s 音频原实现 vs 提速版 */
    @Test fun bench() {
        if (System.getenv("MICMASK_NSF_BENCH") == null) return
        val t = 2550
        val ff = FloatArray(t) { i -> if ((i / 150) % 4 == 3) 0f else (120 + 100 * kotlin.math.sin(i / 50.0)).toFloat() }
        fun time(f: () -> Unit): Long { f(); val a = System.nanoTime(); f(); f(); return (System.nanoTime() - a) / 2_000_000 }
        val old = time { ref(ff, w, 0.02f, 44100, 512, 5L, true) }
        for (th in listOf(1, 2, 4)) {
            val nw = time { SvcNsfSource.har(ff, w, 0.02f, 44100, 512, 5L, true, threads = th) }
            println("B10NSF bench frames=$t threads=$th 原实现=${old}ms 提速版=${nw}ms 倍数=${"%.1f".format(old.toDouble() / nw)}")
        }
        val r0 = run { val a = System.nanoTime(); repeat(3) { val g = SvcNsfSource.Lcg(1); repeat(t * 512 * 9) { g.nextGaussian() } }; (System.nanoTime() - a) / 3_000_000 }
        val r1 = run { val a = System.nanoTime(); repeat(3) { val g = java.util.Random(1); repeat(t * 512 * 9) { g.nextGaussian() } }; (System.nanoTime() - a) / 3_000_000 }
        println("B10NSF bench 高斯 ${t * 512 * 9} 个 Lcg=${r0}ms java.util.Random=${r1}ms")
    }

    private fun snr(a: FloatArray, b: FloatArray): Double {
        var s = 0.0; var e = 0.0
        for (i in a.indices) { s += a[i].toDouble() * a[i]; val d = a[i].toDouble() - b[i]; e += d * d }
        return 10 * kotlin.math.log10(s / maxOf(e, 1e-300))
    }

    /** B6–B9 的原实现（逐采样点 sin、插值算 shift），只做参照 */
    private fun ref(f0: FloatArray, w: FloatArray, b: Float, sr: Int, upp: Int, seed: Long, rand: Boolean): FloatArray {
        val harmonics = 8; val sineAmp = 0.1; val noiseStd = 0.003
        val t = f0.size; val nh = harmonics + 1
        fun frac(x: Double) = x - kotlin.math.floor(x)
        val rnd = java.util.Random(seed)
        val rad = Array(t) { i -> DoubleArray(nh) { k -> frac(f0[i].toDouble() * (k + 1) / sr) } }
        if (rand) for (k in 1 until nh) rad[0][k] += rnd.nextDouble()
        val cs = Array(t) { DoubleArray(nh) }
        val acc = DoubleArray(nh)
        for (i in 0 until t) for (k in 0 until nh) { acc[k] += rad[i][k]; cs[i][k] = acc[k] * upp }
        val n = t * upp
        val out = FloatArray(n)
        val phase = DoubleArray(nh)
        val prevTmp = DoubleArray(nh)
        val den = (n - 1).coerceAtLeast(1).toDouble()
        val twoPi = 2 * Math.PI
        for (j in 0 until n) {
            val pos = j.toDouble() * (t - 1) / den
            val i0 = kotlin.math.floor(pos).toInt().coerceIn(0, t - 1); val i1 = minOf(i0 + 1, t - 1); val wt = pos - i0
            val fr = j / upp
            val voiced = f0[fr] > 0f
            var s = b.toDouble()
            for (k in 0 until nh) {
                val tmp = frac(cs[i0][k] * (1 - wt) + cs[i1][k] * wt)
                val shift = if (j > 0 && tmp - prevTmp[k] < 0) -1.0 else 0.0
                prevTmp[k] = tmp
                phase[k] += rad[fr][k] + shift
                var v = if (voiced) kotlin.math.sin(phase[k] * twoPi) * sineAmp else 0.0
                if (rand) v += (if (voiced) noiseStd else sineAmp / 3) * rnd.nextGaussian()
                s += v * w[k]
            }
            out[j] = kotlin.math.tanh(s).toFloat()
        }
        return out
    }

    @Test fun emptyAndWeightCount() {
        assertEquals(0, SvcNsfSource.har(FloatArray(0), w, 0f, 44100, 512, 0).size)
        val e = runCatching { SvcNsfSource.har(f0, FloatArray(3), 0f, 44100, 512, 0) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }
}
