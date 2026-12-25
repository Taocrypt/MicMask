package micmask.core

/**
 * HuBERT 特征 50 Hz → 100 Hz 上采样。
 *
 * 官方 RVC 用最近邻（F.interpolate(scale_factor=2)，见 [Rmvpe.nearestUp2]），每行复制两次，音节边界上是 10 ms 的台阶；
 * 线性模式等价 F.interpolate(scale_factor=2, mode="linear", align_corners=False)：
 *   第 2r 帧 = 0.25·行(r−1) + 0.75·行(r)，第 2r+1 帧 = 0.75·行(r) + 0.25·行(r+1)，两端按边缘复制。
 * 快读时音节短，台阶占比高；线性插值让相邻音素之间平滑过渡，几乎不增加耗时。默认仍是最近邻（与官方一致）。
 */
object PhoneUpsample {

    /** 输出第 [p] 帧（100 Hz）对应的两行与第二行权重：值 = 行 a · (1 − w) + 行 b · w */
    private inline fun <T> weights(p: Int, rows: Int, f: (a: Int, b: Int, w: Float) -> T): T {
        val r = p / 2
        return if (p % 2 == 0) {
            if (r == 0) f(0, 0, 0f) else f(r - 1, minOf(r, rows - 1), 0.75f)
        } else {
            val a = minOf(r, rows - 1)
            f(a, minOf(r + 1, rows - 1), 0.25f)
        }
    }

    /** 文件变声：(T, d) → (2T, d) 线性插值 */
    fun linearUp2(x: Array<FloatArray>): Array<FloatArray> {
        val t = x.size
        if (t == 0) return x
        return Array(t * 2) { p ->
            weights(p, t) { a, b, w ->
                val ra = x[a]; val rb = x[b]
                FloatArray(ra.size) { j -> ra[j] * (1f - w) + rb[j] * w }
            }
        }
    }

    /**
     * 实时：[flat]（rows × channels）上采样 ×2 后取最后 [frames] 帧，每帧补 / 截到 [width] 维；
     * [retrieved] 非空时用检索混合后的行（rows 个，每个 ≥ width 或按实际长度）代替原行。
     * [linear] = false 时与 MicMask 原来的 packHubertPhone 逐位一致。
     */
    fun pack(flat: FloatArray, channels: Int, frames: Int, width: Int,
             retrieved: Array<FloatArray>? = null, linear: Boolean = false): FloatArray {
        require(channels > 0 && flat.isNotEmpty() && flat.size % channels == 0)
        val rows = flat.size / channels
        require(retrieved == null || retrieved.size == rows)
        val phone = FloatArray(frames * width)
        val start = maxOf(0, 2 * rows - frames)
        for (i in 0 until frames) {
            val p = start + i
            if (!linear) {
                val row = minOf(p / 2, rows - 1)
                if (retrieved == null) System.arraycopy(flat, row * channels, phone, i * width, minOf(channels, width))
                else { val m = retrieved[row]; System.arraycopy(m, 0, phone, i * width, minOf(m.size, width)) }
                continue
            }
            // 超出 2·rows 的尾帧（frames > 2·rows 时）按最后一行
            val pp = minOf(p, 2 * rows - 1)
            weights(pp, rows) { a, b, w ->
                val o = i * width
                if (retrieved == null) {
                    val n = minOf(channels, width); val oa = a * channels; val ob = b * channels
                    for (j in 0 until n) phone[o + j] = flat[oa + j] * (1f - w) + flat[ob + j] * w
                } else {
                    val ra = retrieved[a]; val rb = retrieved[b]
                    val n = minOf(ra.size, rb.size, width)
                    for (j in 0 until n) phone[o + j] = ra[j] * (1f - w) + rb[j] * w
                }
            }
        }
        return phone
    }
}
