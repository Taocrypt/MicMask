package com.taocrypt.micmask.kx

import kotlin.math.log10

/**
 * batch32 A（fb-1415）：kX 机架把声音整条压没的运行时判定。纯逻辑，JVM 单测 KxMuteTest。
 *
 * KxStage 每 5 s 诊断窗口里只统计「有声块」（本块 kX 输入峰值 > [IN_MIN] = −60 dBFS）的输入 / 输出峰值；
 * 一个窗口里有声块 ≥ [MIN_BLOCKS]（10 ms 块 → 约 0.2 s）才算有效窗口。
 * - 有效窗口里输出峰值 < [OUT_MAX]（−90 dBFS）记一次，连续 2 个有效窗口 → 提示（带这个窗口的输入 / 输出峰值，整数 dB）；
 * - 有效窗口输出 ≥ −90 dBFS → 立即撤（输出恢复）；没有有效窗口（不说话、输入也低）保持原状，所以门型机架在静音段把输出关成 0 不会被算进来；
 * - kX 关 / 卸载 / 被旁路 / 换机架 → 撤（[reset]）。
 * 只提示，不自动旁路（误判时不让用户莫名其妙失去效果）；界面给「暂时关闭 kX」按钮。
 */
class KxMute {
    companion object {
        const val IN_MIN = 0.001f            // −60 dBFS
        const val OUT_MAX = 3.1622776e-5f    // −90 dBFS
        const val MIN_BLOCKS = 20
        /** 本块输入峰值是否算有声块 */
        fun voiced(pkIn: Float): Boolean = pkIn > IN_MIN
        /** 峰值换整数 dB；数字静音（≤ 0）记 [NO_OUT] */
        const val NO_OUT = -999
        fun idb(pk: Float): Int = if (pk <= 0f) NO_OUT else Math.round(20.0 * log10(pk.toDouble())).toInt()
        /** status 值：提示中为「输入/输出」整数 dB（例 -14/-122），否则空 */
        fun parse(v: String?): Pair<Int, Int>? {
            val p = v?.split('/') ?: return null
            if (p.size != 2) return null
            val a = p[0].toIntOrNull() ?: return null; val b = p[1].toIntOrNull() ?: return null
            return a to b
        }
    }

    var on = false; private set
    var inDb = 0; private set
    var outDb = 0; private set
    private var run = 0
    /** 最近一个窗口是否有效（日志用） */
    var lastValid = false; private set

    /** 每个诊断窗口调一次；返回提示是否变化 */
    fun feed(voiceBlocks: Int, pkIn: Float, pkOut: Float): Boolean {
        if (voiceBlocks < MIN_BLOCKS || pkIn <= IN_MIN) { lastValid = false; return false }
        lastValid = true
        val old = Triple(on, inDb, outDb)
        if (pkOut < OUT_MAX) {
            if (++run >= 2) { on = true; inDb = idb(pkIn); outDb = idb(pkOut) }
        } else { run = 0; on = false; inDb = 0; outDb = 0 }
        return Triple(on, inDb, outDb) != old
    }

    fun status(): String = if (on) "$inDb/$outDb" else ""

    fun reset(): Boolean { val ch = on; on = false; run = 0; inDb = 0; outDb = 0; lastValid = false; return ch }
}
