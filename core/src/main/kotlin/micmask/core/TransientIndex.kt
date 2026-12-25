package micmask.core

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 检索按瞬态自适应（「辅音少用检索」）：字头、擦音、频谱突变处临时降低 index_rate，元音段照常。
 *
 * 快读时辅音占比高，而 faiss 检索按 k=8 近邻加权平均，会把短促辅音的特征往训练集里常见的元音特征上拉，字音发糊。
 * 这里按 HuBERT 行（20 ms）算一个 0..1 的瞬态权重 w，检索比例取 indexRate · (1 − depth · w)。
 *
 * 擦音强度沿用 RVC Studio（Mavic-png/rvc-ui-，MIT，见 NOTICE.md）rvc_engine.py 的 _fricative_weight：
 * 10 ms 帧内一阶差分能量 / 全带能量（brightness），叠加轻声气流项，并扣除过去 250 ms 持续存在的高频底噪（扣底多留 0.2 余量，见下）；
 * 起音项是本项目加的：10 ms 电平 30 ms 内上升 6 dB 起计、18 dB 满额。只读调用方给的 16 kHz 窗口，不引入额外延迟。
 */
object TransientIndex {
    private const val FRAME = 160          // 10 ms
    private const val HUB_HOP = 320        // HuBERT 行步长 20 ms
    private const val HUB_RF = 400         // HuBERT 一行的感受野 25 ms
    private const val HISTORY = 24         // 250 ms 底噪回看（含本帧 25 帧）
    /** 默认压低幅度：满瞬态时检索比例降到原来的 25% */
    const val DEPTH = 0.75f
    private const val FLOOR_MARGIN = 0.2

    private fun unit(v: Double) = if (v <= 0.0) 0.0 else if (v >= 1.0) 1.0 else v

    /** 每 10 ms 一帧的瞬态权重 0..1（擦音 / 气流 / 起音取最大），长度 = x.size / 160 */
    fun frameWeights(x: FloatArray): FloatArray {
        val (f, levelDb) = fricative(x)
        val n = f.size
        val out = FloatArray(n)
        for (j in 0 until n) {
            // 起音：比 30 ms 前（取 1–3 帧前的最低电平）升高 6 dB 起计，且本帧不能太轻
            var prev = levelDb[j]
            for (h in maxOf(0, j - 3) until j) if (levelDb[h] < prev) prev = levelDb[h]
            val onset = unit((levelDb[j] - prev - 6.0) / 12.0) * unit((levelDb[j] + 60.0) / 10.0)
            out[j] = maxOf(f[j], onset).toFloat()
        }
        return out
    }

    /**
     * 每 10 ms 一帧的擦音强度 0..1（不含起音项），长度 = x.size / 160：
     * brightness（一阶差分能量 / 能量）+ 轻声气流项，扣除过去 250 ms 稳态高频底噪，3 帧居中平滑。
     * [frameWeights] 与清辅音保护增强（[Protect.fricativeWeights]）共用同一实现。
     */
    fun fricativeWeights(x: FloatArray): FloatArray {
        val f = fricative(x).first
        return FloatArray(f.size) { f[it].toFloat() }
    }

    /** 平滑后的擦音强度与逐帧电平（dB） */
    private fun fricative(x: FloatArray): Pair<DoubleArray, DoubleArray> {
        val n = x.size / FRAME
        if (n == 0) return DoubleArray(0) to DoubleArray(0)
        val fric = DoubleArray(n)
        val levelDb = DoubleArray(n)
        for (j in 0 until n) {
            val o = j * FRAME
            var p = 0.0; var dp = 0.0
            for (i in 0 until FRAME) {
                val v = x[o + i].toDouble(); p += v * v
                if (i > 0) { val d = v - x[o + i - 1]; dp += d * d }
            }
            p /= FRAME; dp /= (FRAME - 1)
            val bright = dp / (p + 1e-8)
            val rms = sqrt(p)
            var w = unit((bright - 0.55) / 1.05) * unit((rms - 0.002) / 0.005)
            val air = unit((bright - 0.30) / 0.92) * unit((rms - 0.0004) / 0.0014)
            if (0.80 * air > w) w = 0.80 * air
            fric[j] = w
            levelDb[j] = 10.0 * log10(p + 1e-11)
        }
        // 扣除过去 250 ms 的稳态高频底噪（历史不足 250 ms 的帧不扣，避免误扣长辅音）
        val sub = DoubleArray(n)
        for (j in 0 until n) {
            if (j < HISTORY) { sub[j] = fric[j]; continue }
            var floor = fric[j]
            for (h in j - HISTORY until j) if (fric[h] < floor) floor = fric[h]
            // 与原实现不同：多留 0.2 的余量再拉回 0..1。白噪声的 brightness 逐帧抖动，饱和段里偶有一帧掉到 0.8，
            // 按原实现会让之后 250 ms 都残留 0.2；本项是按帧改检索比例，宁可漏掉弱擦音，也不在底噪里来回抖
            val v = (fric[j] - floor - FLOOR_MARGIN) / (1.0 - FLOOR_MARGIN)
            sub[j] = if (v < 0.001) 0.0 else v
        }
        // 3 帧居中平滑（avg_pool1d(3, padding=1, count_include_pad=False)）
        val sm = DoubleArray(n)
        for (j in 0 until n) {
            val lo = maxOf(0, j - 1); val hi = minOf(n - 1, j + 1)
            var s = 0.0; for (h in lo..hi) s += sub[h]
            sm[j] = s / (hi - lo + 1)
        }
        return sm to levelDb
    }

    /** HuBERT 第 k 行（样本 [320k, 320k+400)）的权重 = 覆盖的 10 ms 帧里最大的，长度 [rows] */
    fun hubertRowWeights(x: FloatArray, rows: Int): FloatArray {
        val fw = frameWeights(x)
        if (fw.isEmpty()) return FloatArray(rows)
        return FloatArray(rows) { k ->
            val a = minOf(fw.size - 1, k * HUB_HOP / FRAME)
            val b = minOf(fw.size - 1, (k * HUB_HOP + HUB_RF - 1) / FRAME)
            var m = 0f; for (j in a..b) if (fw[j] > m) m = fw[j]
            m
        }
    }

    /** 逐行检索比例：indexRate · (1 − depth · w) */
    fun rates(weights: FloatArray, indexRate: Float, depth: Float = DEPTH): FloatArray {
        val d = depth.coerceIn(0f, 1f)
        return FloatArray(weights.size) { indexRate * (1f - d * weights[it].coerceIn(0f, 1f)) }
    }
}
