package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 阶段 B12：SincResampler 多相表快速路径与逐点查表（B11 原实现，这里照抄）结果一致；数组版与接口版一致 */
class SincPolyTest {
    private fun ref(src: Int, dst: Int, x: FloatArray): FloatArray {
        val zeros = 16; val res = 512
        val ratio = dst.toDouble() / src; val cutoff = min(1.0, ratio); val half = zeros / cutoff
        fun i0(v: Double): Double { var s = 1.0; var t = 1.0; var k = 1; while (k < 64) { t *= (v / (2.0 * k)) * (v / (2.0 * k)); s += t; if (t < 1e-16 * s) break; k++ }; return s }
        val beta = 0.1102 * (80.0 - 8.7)
        val tab = FloatArray(zeros * res + 2) { k -> val u = k.toDouble() / res
            if (u >= zeros) 0f else { val s = if (u < 1e-9) 1.0 else kotlin.math.sin(PI * u) / (PI * u); val t = u / zeros; (s * i0(beta * sqrt(max(0.0, 1 - t * t))) / i0(beta)).toFloat() } }
        val n = (x.size.toLong() * dst / src).toInt(); val inv = src.toDouble() / dst; val scale = res * cutoff
        return FloatArray(n) { o ->
            val c = o * inv
            val j0 = kotlin.math.ceil(c - half).toLong().coerceAtLeast(0); val j1 = kotlin.math.floor(c + half).toLong().coerceAtMost(x.size - 1L)
            var acc = 0.0; var ws = 0.0; var j = j0
            while (j <= j1) { val p = abs(c - j) * scale; val ip = p.toInt(); val w = if (ip + 1 >= tab.size) 0.0 else { val f = p - ip; tab[ip] + (tab[ip + 1] - tab[ip]) * f }; acc += x[j.toInt()] * w; ws += w; j++ }
            if (ws > 1e-12) (acc / ws).toFloat() else 0f
        }
    }

    @Test fun matchesReference() {
        val r = java.util.Random(3)
        for ((s, d) in listOf(44100 to 16000, 48000 to 44100, 16000 to 44100, 22050 to 44100, 44100 to 44100 / 2)) {
            val x = FloatArray(20000) { (r.nextGaussian() * 0.3).toFloat() }
            val want = ref(s, d, x)
            val rs = SincResampler(s, d)
            val got = FloatArray(want.size); rs.process({ i -> x[i.toInt()] }, x.size.toLong(), 0, got.size, got)
            val arr = FloatArray(want.size)
            // 分块 + 只给每块需要的那段输入
            var o0 = 0
            while (o0 < arr.size) {
                val c = minOf(3000, arr.size - o0)
                val rg = rs.inRange(o0.toLong(), c, x.size.toLong())
                rs.processArr(x.copyOfRange(rg.first.toInt(), rg.last.toInt() + 1), rg.first, x.size.toLong(), o0.toLong(), c, arr, o0)
                o0 += c
            }
            for (i in want.indices) {
                assertEquals("$s->$d @$i", want[i], got[i], 2e-5f)
                assertEquals("$s->$d arr @$i", want[i], arr[i], 2e-5f)
            }
        }
    }
}
