package micmask.core

/**
 * GSV SoVITS 声码器 dec 的固定窗口切分（NPU 静态图用，2026-12-31，未真机验证）。
 *
 * 口径与沙箱评估 /workspace/work/mtknpu/gsv_eval.py `windows()` 逐项一致（单测 GsvDecWindowsTest 的期望值由它生成）：
 * 窗长 W，两侧各 K 帧上下文，窗口贴边不越界——第一个窗从 0 开始只用后面的 K，最后一个窗贴着 F 结尾、往前多取上下文。
 * 每个窗 (start, lo, hi)：图输入 z[start, start+W)，取输出里 [lo, hi) 帧对应的样本（每帧 [HOP] 个）。
 * F ≤ W 只有一个窗 (0, 0, F)（调用方：F < W 时走 CPU 整图；F = W 时一个窗正好）。
 * 对动态原图：K=16、W=96 逐位一致（沙箱 332–337 dB，notes/gsv-vits-npu.md），因为 dec 的感受野 < K 帧。
 */
object GsvDecWindows {
    const val HOP = 640
    const val W = 96
    const val K = 16
    const val CH = 192

    data class Win(val start: Int, val lo: Int, val hi: Int)

    fun plan(f: Int, w: Int = W, k: Int = K): List<Win> {
        require(f > 0 && w > 2 * k && k >= 0) { "窗口参数不对：F=$f W=$w K=$k" }
        if (f <= w) return listOf(Win(0, 0, f))
        val out = ArrayList<Win>()
        val c = w - 2 * k
        out += Win(0, 0, w - k)
        var cov = w - k
        while (cov < f) {
            if (cov + c + k >= f) { out += Win(f - w, cov, f); break }
            out += Win(cov - k, cov, cov + c)
            cov += c
        }
        return out
    }

    /**
     * 按 [plan] 逐窗解码并拼接。[z] 通道优先 [ch][f]；[dec] 收 [ch][w]（通道优先）返回 w·[HOP] 个样本。
     * F < W 时把 z 尾部补 0 到 W（只给测试 / 兜底用；正式路线 F < W 走 CPU 整图）。[onWin] 每窗回调（序号, 窗, 耗时 ms）。
     */
    fun decode(z: FloatArray, ch: Int, f: Int, w: Int = W, k: Int = K, onWin: ((Int, Win, Long) -> Unit)? = null,
               dec: (FloatArray) -> FloatArray): FloatArray {
        require(z.size == ch * f) { "z 长度 ${z.size} ≠ $ch×$f" }
        val y = FloatArray(f * HOP)
        val zw = FloatArray(ch * w)
        for ((i, win) in plan(f, w, k).withIndex()) {
            val n = minOf(w, f - win.start)
            java.util.Arrays.fill(zw, 0f)
            for (c in 0 until ch) System.arraycopy(z, c * f + win.start, zw, c * w, n)
            val t0 = System.nanoTime()
            val a = dec(zw)
            val ms = (System.nanoTime() - t0) / 1_000_000
            require(a.size >= w * HOP) { "dec 输出 ${a.size} < ${w * HOP}" }
            System.arraycopy(a, (win.lo - win.start) * HOP, y, win.lo * HOP, (win.hi - win.lo) * HOP)
            onWin?.invoke(i, win, ms)
        }
        return y
    }

    /** 波形 SNR（dB），[ref] 为参照 */
    fun snr(ref: FloatArray, x: FloatArray): Double {
        val n = minOf(ref.size, x.size)
        var s = 0.0; var e = 0.0
        for (i in 0 until n) { val r = ref[i].toDouble(); s += r * r; val d = r - x[i]; e += d * d }
        return 10 * Math.log10(s / maxOf(e, 1e-30))
    }
}
