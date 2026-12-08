package micmask.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 固定长度的混合基数复数 FFT（Stockham 自动排序，基数 4/2/3/5），供 [FormantEnvShifter] 用。
 *
 * 为什么不直接用 [Fft]：那个只支持 2 的幂，旋转因子缓存在全局 HashMap（多线程同时首次取不同长度不安全），
 * 每次还要现算位反转。共振峰移相器在合成线程里每 10 ms 要做四十多次变换，长度是 48k 下的 960 / 480
 * （n_fft = 1920 = 4 × 10 ms，正好让帧移等于 RVC 的 480 样本、块长是帧移整数倍，不多一个帧移的缓冲延迟），
 * 所以这里按实例预计算每一级的旋转因子，计算时不分配内存。实例不是线程安全的：一个线程一个实例。
 *
 * 约定：正变换 X[k] = Σ x[j]·e^{-2πijk/n}，不做归一化。
 */
class MixedFft(val n: Int) {
    private val radices: IntArray
    /** 每一级的旋转因子：下标 j*(p-1)+(k-1) 处为 e^{-2πi·j·k/len}，len 为该级子序列长度 */
    private val twRe: Array<DoubleArray>
    private val twIm: Array<DoubleArray>
    private val bRe = DoubleArray(n)
    private val bIm = DoubleArray(n)

    init {
        require(n >= 1) { "FFT 长度必须 ≥ 1" }
        val f = ArrayList<Int>()
        var r = n
        while (r % 4 == 0) { f += 4; r /= 4 }
        while (r % 2 == 0) { f += 2; r /= 2 }
        while (r % 3 == 0) { f += 3; r /= 3 }
        while (r % 5 == 0) { f += 5; r /= 5 }
        require(r == 1) { "FFT 长度 $n 只能含因子 2/3/5" }
        radices = f.toIntArray()
        var len = n
        twRe = Array(radices.size) { DoubleArray(0) }
        twIm = Array(radices.size) { DoubleArray(0) }
        for (s in radices.indices) {
            val p = radices[s]; val m = len / p
            val tr = DoubleArray(m * (p - 1)); val ti = DoubleArray(m * (p - 1))
            for (j in 0 until m) for (k in 1 until p) {
                val a = -2.0 * PI * j * k / len
                tr[j * (p - 1) + k - 1] = cos(a); ti[j * (p - 1) + k - 1] = sin(a)
            }
            twRe[s] = tr; twIm[s] = ti
            len = m
        }
    }

    /** 原地正变换（re/im 长度必须为 n） */
    fun forward(re: DoubleArray, im: DoubleArray) {
        require(re.size >= n && im.size >= n)
        if (n == 1) return
        var xr = re; var xi = im; var yr = bRe; var yi = bIm
        var len = n; var s = 1
        for (st in radices.indices) {
            val p = radices[st]; val m = len / p
            val tr = twRe[st]; val ti = twIm[st]
            when (p) {
                4 -> for (j in 0 until m) {
                    val w1r = tr[j * 3]; val w1i = ti[j * 3]
                    val w2r = tr[j * 3 + 1]; val w2i = ti[j * 3 + 1]
                    val w3r = tr[j * 3 + 2]; val w3i = ti[j * 3 + 2]
                    for (q in 0 until s) {
                        val i0 = q + s * j; val i1 = i0 + s * m; val i2 = i1 + s * m; val i3 = i2 + s * m
                        val a0r = xr[i0]; val a0i = xi[i0]; val a1r = xr[i1]; val a1i = xi[i1]
                        val a2r = xr[i2]; val a2i = xi[i2]; val a3r = xr[i3]; val a3i = xi[i3]
                        val t0r = a0r + a2r; val t0i = a0i + a2i
                        val t1r = a0r - a2r; val t1i = a0i - a2i
                        val t2r = a1r + a3r; val t2i = a1i + a3i
                        // -i·(a1 - a3)
                        val t3r = a1i - a3i; val t3i = -(a1r - a3r)
                        val o = q + s * (4 * j)
                        yr[o] = t0r + t2r; yi[o] = t0i + t2i
                        var vr = t1r + t3r; var vi = t1i + t3i
                        yr[o + s] = vr * w1r - vi * w1i; yi[o + s] = vr * w1i + vi * w1r
                        vr = t0r - t2r; vi = t0i - t2i
                        yr[o + 2 * s] = vr * w2r - vi * w2i; yi[o + 2 * s] = vr * w2i + vi * w2r
                        vr = t1r - t3r; vi = t1i - t3i
                        yr[o + 3 * s] = vr * w3r - vi * w3i; yi[o + 3 * s] = vr * w3i + vi * w3r
                    }
                }
                2 -> for (j in 0 until m) {
                    val wr = tr[j]; val wi = ti[j]
                    for (q in 0 until s) {
                        val i0 = q + s * j; val i1 = i0 + s * m
                        val ar = xr[i0]; val ai = xi[i0]; val br = xr[i1]; val bi = xi[i1]
                        val o = q + s * (2 * j)
                        yr[o] = ar + br; yi[o] = ai + bi
                        val vr = ar - br; val vi = ai - bi
                        yr[o + s] = vr * wr - vi * wi; yi[o + s] = vr * wi + vi * wr
                    }
                }
                3 -> {
                    val c3 = -0.5; val s3 = 0.8660254037844386
                    for (j in 0 until m) {
                        val w1r = tr[j * 2]; val w1i = ti[j * 2]; val w2r = tr[j * 2 + 1]; val w2i = ti[j * 2 + 1]
                        for (q in 0 until s) {
                            val i0 = q + s * j; val i1 = i0 + s * m; val i2 = i1 + s * m
                            val a0r = xr[i0]; val a0i = xi[i0]
                            val tr1 = xr[i1] + xr[i2]; val ti1 = xi[i1] + xi[i2]
                            val dr = xr[i1] - xr[i2]; val di = xi[i1] - xi[i2]
                            val mr = a0r + c3 * tr1; val mi = a0i + c3 * ti1
                            // -i·s3·(a1 - a2)
                            val nr = s3 * di; val ni = -s3 * dr
                            val o = q + s * (3 * j)
                            yr[o] = a0r + tr1; yi[o] = a0i + ti1
                            var vr = mr + nr; var vi = mi + ni
                            yr[o + s] = vr * w1r - vi * w1i; yi[o + s] = vr * w1i + vi * w1r
                            vr = mr - nr; vi = mi - ni
                            yr[o + 2 * s] = vr * w2r - vi * w2i; yi[o + 2 * s] = vr * w2i + vi * w2r
                        }
                    }
                }
                else -> { // 5：直接做 5 点 DFT（只有一级，开销可忽略）
                    for (j in 0 until m) for (q in 0 until s) {
                        val o = q + s * (p * j)
                        for (k in 0 until p) {
                            var sr = 0.0; var si = 0.0
                            for (r in 0 until p) {
                                val idx = q + s * (j + r * m)
                                val e = (r * k) % p
                                val c = C5[e]; val sn = S5[e]
                                sr += xr[idx] * c + xi[idx] * sn
                                si += xi[idx] * c - xr[idx] * sn
                            }
                            if (k == 0) { yr[o] = sr; yi[o] = si }
                            else {
                                val wr = tr[j * (p - 1) + k - 1]; val wi = ti[j * (p - 1) + k - 1]
                                yr[o + k * s] = sr * wr - si * wi; yi[o + k * s] = sr * wi + si * wr
                            }
                        }
                    }
                }
            }
            val t1 = xr; xr = yr; yr = t1
            val t2 = xi; xi = yi; yi = t2
            len = m; s *= p
        }
        if (xr !== re) { System.arraycopy(xr, 0, re, 0, n); System.arraycopy(xi, 0, im, 0, n) }
    }

    private companion object {
        val C5 = DoubleArray(5) { cos(2.0 * PI * it / 5) }
        val S5 = DoubleArray(5) { sin(2.0 * PI * it / 5) }
    }
}

/**
 * 实信号 FFT（长度 n 偶数，内部用 n/2 点复数 FFT + 拆分）。正变换输出 n/2+1 个 bin；
 * [inverse] 是归一化逆变换（inverse(forward(x)) = x）。
 */
class RealFft(val n: Int) {
    init { require(n >= 2 && n % 2 == 0) { "实 FFT 长度必须为偶数" } }
    private val h = n / 2
    private val fft = MixedFft(h)
    private val zr = DoubleArray(h)
    private val zi = DoubleArray(h)
    private val cw = DoubleArray(h + 1) { cos(2.0 * PI * it / n) }
    private val sw = DoubleArray(h + 1) { sin(2.0 * PI * it / n) }

    fun forward(x: DoubleArray, outRe: DoubleArray, outIm: DoubleArray) {
        for (j in 0 until h) { zr[j] = x[2 * j]; zi[j] = x[2 * j + 1] }
        fft.forward(zr, zi)
        for (k in 0..h) {
            val a = if (k == h) 0 else k; val b = if (k == 0) 0 else h - k
            val ar = zr[a]; val ai = zi[a]; val br = zr[b]; val bi = zi[b]
            val er = 0.5 * (ar + br); val ei = 0.5 * (ai - bi)
            val fr = 0.5 * (ai + bi); val fi = -0.5 * (ar - br)
            val c = cw[k]; val s = sw[k]
            outRe[k] = er + c * fr + s * fi
            outIm[k] = ei + c * fi - s * fr
        }
    }

    /** 由 n/2+1 个 bin 还原实信号（含 1/n 归一化） */
    fun inverse(re: DoubleArray, im: DoubleArray, out: DoubleArray) {
        for (k in 0 until h) {
            val xr = re[k]; val xi = im[k]; val yr = re[h - k]; val yi = -im[h - k]
            val er = 0.5 * (xr + yr); val ei = 0.5 * (xi + yi)
            val dr = 0.5 * (xr - yr); val di = 0.5 * (xi - yi)
            val c = cw[k]; val s = sw[k]
            // Fo = d · e^{+2πik/n}
            val fr = dr * c - di * s; val fi = dr * s + di * c
            // Z = Fe + i·Fo，再取共轭做正变换 = 逆变换
            zr[k] = er - fi; zi[k] = -(ei + fr)
        }
        fft.forward(zr, zi)
        val g = 1.0 / h
        for (j in 0 until h) { out[2 * j] = zr[j] * g; out[2 * j + 1] = -zi[j] * g }
    }
}

/**
 * DCT-I（长度 m+1，m 为偶数）：X[k] = ½(x[0] + (-1)^k x[m]) + Σ_{j=1}^{m-1} x[j]·cos(πjk/m)。
 * 用 m 点实 FFT（内部 m/2 点复数 FFT）算，比直接对 2m 点偶延拓做 FFT 省一半。
 * 两次 DCT-I = (m/2) × 原序列。对称实谱 ↔ 实倒谱的往返正好是它（见 [FormantEnvShifter]）。
 */
class Dct1(val m: Int) {
    init { require(m >= 4 && m % 2 == 0) }
    private val rf = RealFft(m)
    private val y = DoubleArray(m)
    private val yr = DoubleArray(m / 2 + 1)
    private val yi = DoubleArray(m / 2 + 1)
    private val sinT = DoubleArray(m) { sin(PI * it / m) }
    private val cosT = DoubleArray(m) { cos(PI * it / m) }

    /** x、out 长度 m+1；可以是同一个数组 */
    fun transform(x: DoubleArray, out: DoubleArray) {
        val x0 = x[0]; val xm = x[m]
        y[0] = 0.5 * (x0 + xm)
        var e = 0.0
        for (j in 1 until m) {
            val a = x[j]; val b = x[m - j]
            val d = a - b
            y[j] = 0.5 * (a + b) - sinT[j] * d
            e += d * cosT[j]
        }
        rf.forward(y, yr, yi)
        val half = 0.5 * (x0 - xm)
        val hm = m / 2
        for (k in 0..hm) out[2 * k] = yr[k]
        out[1] = half + 0.5 * e
        var k = 1
        while (2 * k + 1 < m) {
            e -= 2.0 * yi[k]
            out[2 * k + 1] = half + 0.5 * e
            k++
        }
    }
}
