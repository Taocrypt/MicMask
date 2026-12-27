package com.taocrypt.micmask.inject

import kotlin.math.abs
import kotlin.math.tanh

/**
 * batch34：效果来源选 kX 机架时唯一保留的「输出过载保护」（不显示、不可调），接在 kX 机架之后（KxStage 自带的 ±1 钳位与 NaN 拦截之后）。
 *
 * 无记忆的软拐点削波：|x| ≤ [KNEE]（−0.3 dBFS）时样本原样不动（逐位直通，平时什么都不做）；
 * 超过时 y = KNEE + W·tanh((|x| − KNEE) / W)，W = 1 − KNEE —— 拐点处值与斜率都连续，渐近 0 dBFS，输入 1.0（满幅）时出约 −0.07 dBFS。
 * 不加延迟、没有包络（不会「呼吸」），只把贴着满幅的峰值圆一下，免得在下游（混音 / 编码）硬削波。
 */
object KxOutGuard {
    /** 拐点 −0.3 dBFS = 10^(−0.3/20) */
    const val KNEE = 0.96605087f
    const val KNEE_DB = -0.3f
    private const val W = 1f - KNEE

    /** 累计动作过的样本数（诊断用，音频线程写、5 s 诊断行读后清零；跨线程偶尔读到旧值无妨） */
    @Volatile var hits = 0L

    /** 一个样本 */
    @JvmStatic fun soft(v: Float): Float {
        val a = abs(v)
        if (!(a > KNEE)) return v
        val y = KNEE + W * tanh((a - KNEE) / W)
        return if (v < 0f) -y else y
    }

    /** 原地处理一块；返回本块动作的样本数 */
    fun process(x: FloatArray, n: Int): Int {
        var c = 0
        for (i in 0 until n) {
            val v = x[i]
            val a = abs(v)
            if (a > KNEE) { val y = KNEE + W * tanh((a - KNEE) / W); x[i] = if (v < 0f) -y else y; c++ }
        }
        if (c > 0) hits += c
        return c
    }

    /** 读出并清零动作计数（诊断） */
    fun takeHits(): Long { val h = hits; hits = 0L; return h }
}
