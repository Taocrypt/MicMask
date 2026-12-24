package com.taocrypt.micmask

import com.taocrypt.micmask.inject.FxChain

/**
 * test19：调音台「回荡」= 人声回音（延迟回声），不是混响（test17 映射成混响量是理解错了，已撤回，混响不再动）。
 * 复用效果链里已有的回声：[FxChain.P_ECHO]（湿声 0..1）、[FxChain.P_ECHO_MS]（60..600 ms）、[FxChain.P_ECHO_FB]（反馈 0..0.85）。
 * 「回荡程度」0..1（界面 0–100 %，Prefs cm_echo_amt，默认 [DEFAULT] 适中）同时映射湿声与反馈；开着时延迟限在 [MS_MIN]..[MS_MAX]
 * （用户在效果页调过且在范围内就保留，否则用 [MS_DEFAULT]）。关 = 回声湿声置 0（反馈 / 时间不动）。
 * 纯规则，不碰 Android API、不调 tr()（JVM 单测 ConsoleEchoTest）。
 */
object ConsoleEcho {
    const val AMT_KEY = "cm_echo_amt"
    const val DEFAULT = 0.5f
    const val MS_MIN = 120f
    const val MS_MAX = 250f
    const val MS_DEFAULT = 180f
    const val WET_MIN = 0.08f
    const val WET_MAX = 0.6f
    const val FB_MIN = 0.1f
    const val FB_MAX = 0.65f
    /** 湿声低于这个算关 */
    const val ON_EPS = 0.005f

    fun amt(raw: Float): Float = if (raw.isNaN()) DEFAULT else raw.coerceIn(0f, 1f)
    /** 程度 → 湿声（程度 0 时仍留一点点，开着就听得出；关才是 0） */
    fun wet(a: Float): Float = WET_MIN + (WET_MAX - WET_MIN) * amt(a)
    fun fb(a: Float): Float = (FB_MIN + (FB_MAX - FB_MIN) * amt(a)).coerceAtMost(0.85f)
    fun ms(cur: Float): Float = if (cur in MS_MIN..MS_MAX) cur else MS_DEFAULT
    fun on(fx: List<Float>): Boolean = (fx.getOrNull(FxChain.P_ECHO) ?: 0f) > ON_EPS
    fun pct(a: Float): Int = Math.round(amt(a) * 100f)
    /** − / + 每次 5 % */
    fun step(a: Float, k: Int): Float = amt(Math.round(amt(a) * 20f + k) / 20f)

    /** 要写的效果参数（索引 → 值）：开 = 湿声 / 反馈 / 时间三项；关 = 只把湿声置 0 */
    fun params(on: Boolean, a: Float, fx: List<Float>): List<Pair<Int, Float>> =
        if (!on) listOf(FxChain.P_ECHO to 0f)
        else listOf(FxChain.P_ECHO to wet(a), FxChain.P_ECHO_FB to fb(a), FxChain.P_ECHO_MS to ms(fx.getOrNull(FxChain.P_ECHO_MS) ?: MS_DEFAULT))
}
