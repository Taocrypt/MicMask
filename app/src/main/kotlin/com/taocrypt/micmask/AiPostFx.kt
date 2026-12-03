package com.taocrypt.micmask

import com.taocrypt.micmask.inject.FxChain

/**
 * after-211：AI 实时变声的「后期效果」——AI 输出之后再套一层效果链（注入线程 ext → fxBuf → FxChain）。
 * 不另设参数：直接借用普通变声的音色参数（st.fx，只取 FxChain，不含音调 / PitchShifter）或虚拟声卡的机架参数（st.fxCard）。
 * 纯函数，无 Android 依赖，便于单测。
 */
object AiPostFx {
    const val NONE = 0
    /** 普通变声的音色（FxChain 部分，不含音调） */
    const val NORMAL = 1
    /** 虚拟声卡 */
    const val CARD = 2

    const val KEY = "ai_postfx"
    /** 悬浮窗「后期」开关打开时回到的来源（上次选的非「无」来源） */
    const val KEY_LAST = "ai_postfx_last"

    fun sanitize(v: Int): Int = if (v in NONE..CARD) v else NONE
    fun sanitizeLast(v: Int): Int = if (v == NORMAL || v == CARD) v else NORMAL

    /**
     * AI 模式下送给注入线程的效果参数。
     * - 无：中性效果链，P_OUT = AI 音量增益（与改动前完全一致）
     * - 普通音色：st.fx 的全部 FxChain 参数，P_OUT = 预设输出 + AI 音量增益（不叠普通变声的音量增益 pitchGain：
     *   那个是普通变声页按原声 + PitchShifter 输出调的音量，AI 输出的响度由 AI 页自己的音量增益管，叠两份会重复补偿）
     * - 声卡：st.fxCard，P_OUT = 机架输出 + AI 音量增益
     * 数组长度不对（理论上不会）时按「无」处理。FxChain 内部会把 P_OUT 夹到 ±24 dB。
     */
    fun compose(src: Int, aiGain: Float, fx: FloatArray, fxCard: FloatArray): FloatArray {
        val base = when (src) {
            NORMAL -> fx
            CARD -> fxCard
            else -> null
        }
        if (base == null || base.size != FxChain.N) return FxChain.neutral().also { it[FxChain.P_OUT] = aiGain }
        return base.copyOf().also { it[FxChain.P_OUT] += aiGain }
    }

    /** 普通变声 / 声卡页改参数（editedMode = 1 / 2）时，正在跑的 AI 变声是否要跟着即时 setFx */
    fun follows(liveOn: Boolean, liveMode: Int, src: Int, editedMode: Int): Boolean =
        liveOn && liveMode == 0 && src != NONE && src == editedMode

    /** 所选来源的噪声门是否开着（与 FxChain 一致：阈值 > -79 dB 才算开，-80 = 关）；「无」返回 null */
    fun gateDb(src: Int, fx: FloatArray, fxCard: FloatArray): Float? {
        val p = when (src) { NORMAL -> fx; CARD -> fxCard; else -> return null }
        if (p.size != FxChain.N) return null
        val g = p[FxChain.P_GATE]
        return if (g > -79f) g else null
    }

    /** 悬浮窗开关：开着 → 关；关着 → 上次选的来源。返回 (新来源, 新的 last) */
    fun toggle(cur: Int, last: Int): Pair<Int, Int> =
        if (sanitize(cur) != NONE) NONE to sanitizeLast(cur) else sanitizeLast(last) to sanitizeLast(last)

    /** 悬浮窗按钮：无 → 普通变声 → 虚拟声卡 → 无 循环 */
    fun cycle(cur: Int): Int = when (sanitize(cur)) { NONE -> NORMAL; NORMAL -> CARD; else -> NONE }

    /** 选中某来源后的 last：选了非「无」就记住它，选「无」保持原 last */
    fun nextLast(src: Int, last: Int): Int = if (src == NORMAL || src == CARD) src else sanitizeLast(last)

    /** 日志用标签（不翻译，日志统一中文） */
    fun logLabel(src: Int): String = when (src) { NORMAL -> "普通音色"; CARD -> "声卡"; NONE -> "无"; else -> "—" }
}
