package com.taocrypt.micmask.kx

import kotlin.math.log10

/**
 * batch31 D（fb-1239）：kX 机架在静音段把底噪抬高的判定。纯逻辑，JVM 单测 KxNoiseLiftTest。
 *
 * KxStage 每 5 s 诊断窗口里只统计「静音块」（本块输入峰值 < −40 dBFS 且 > −100 dBFS）的输入 / 输出峰值；
 * 一个窗口里静音块 ≥ [MIN_BLOCKS]（10 ms 块 → 约 0.5 s）才算有效。抬高量 = 20·log10(out 峰值 / in 峰值)。
 * - 有效窗口抬高 ≥ [ON_DB]（10 dB）→ 提示（取这个窗口的抬高量，整数 dB）；
 * - 已在提示时，连续 2 个有效窗口 < [OFF_DB]（7 dB）才撤；没有静音段的窗口保持原状；
 * - kX 关 / 卸载 / 被旁路 → 撤（[reset]）。
 */
class KxNoiseLift {
    companion object {
        const val MIN_BLOCKS = 50
        const val SIL_MAX = 0.01f        // −40 dBFS
        const val SIL_MIN = 1e-5f        // −100 dBFS（数字静音不算）
        const val ON_DB = 10f
        const val OFF_DB = 7f
        fun liftDb(pkIn: Float, pkOut: Float): Float =
            if (pkIn <= 0f) 0f else if (pkOut <= 0f) -120f else (20.0 * log10((pkOut / pkIn).toDouble())).toFloat()
        /** 本块输入峰值是否算静音块 */
        fun silent(pkIn: Float): Boolean = pkIn > SIL_MIN && pkIn < SIL_MAX
    }

    /** 当前提示的抬高量（dB，整数）；0 = 不提示 */
    var hintDb = 0; private set
    private var lowRun = 0
    /** 最近一个有效窗口的抬高量（日志用；没有有效窗口为 null） */
    var lastLift: Float? = null; private set

    /** 每个诊断窗口调一次；返回提示是否变化 */
    fun feed(silBlocks: Int, silPkIn: Float, silPkOut: Float): Boolean {
        if (silBlocks < MIN_BLOCKS || silPkIn <= 0f) { lastLift = null; return false }
        val l = liftDb(silPkIn, silPkOut); lastLift = l
        val old = hintDb
        if (l >= ON_DB) { hintDb = Math.round(l); lowRun = 0 }
        else if (hintDb != 0) {
            if (l < OFF_DB) { if (++lowRun >= 2) { hintDb = 0; lowRun = 0 } } else lowRun = 0
        }
        return hintDb != old
    }

    fun reset(): Boolean { val ch = hintDb != 0; hintDb = 0; lowRun = 0; lastLift = null; return ch }
}
