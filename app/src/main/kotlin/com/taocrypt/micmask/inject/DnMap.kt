package com.taocrypt.micmask.inject

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * batch31（fb-1239）：清理卡「降噪」（RNNoise，FxChain.P_DENOISE 0..1）的强度映射。纯逻辑，JVM 单测 DnMapTest。
 *
 * 旧（dnV < 40）：干湿混合 x = wet·s + dry·(1−s)，静音段最多只压 −20·log10(1−s) dB（70% ≈ 10.5 dB），说话段也一直漏 (1−s) 的干声。
 * 新（dnV = 40）：s 表示「最大衰减量」——s ∈ (0,1) 时静音段最多压 40·s dB（下限幅度 floor = 10^(−2s)），s = 1 为全湿（不设下限）。
 * 做法是逐帧（480 样本 = 10 ms）的衰减下限：RNNoise 这一帧的增益 g = rms(wet)/rms(dry) 已不低于 floor 时原样用 wet（说话段不再漏干声）；
 * 低于 floor 时补回 (floor − g) 倍的干声（与 RNNoise 输出对齐的那一帧），把这一帧的衰减限制在约 floor（wet 与 dry 同相时正好 floor，
 * 不相关时最多再低约 3 dB）。补偿系数在帧内从上一帧的值线性过渡到这一帧的值，不出台阶。
 *
 * 旧值迁移（设置 / 自存预设 / 分享码，没有 dnV 标记的视为旧值）：按「静音段最大衰减相同」换算 s' = −20·log10(1−s) / 40，
 * 即 30% → 8%、50% → 15%、70% → 26%、90% → 50%，≥ 99.5% → 100%（全湿不变）。这样迁移后的听感和旧版相近，不会突然变狠；
 * 想压得更狠时把旋钮往上调（70% ≈ −28 dB，100% 全交给 RNNoise）。
 */
object DnMap {
    /** 参数语义版本（写进自存预设的 dnV 键 / 设置里的一次性迁移标记） */
    const val VERSION = 40
    /** s ∈ (0,1) 时的最大衰减量满刻度（dB） */
    const val MAX_DB = 40f

    /** 衰减下限（线性幅度）：s ≤ 0 → 1（不处理）；s ≥ 1 → 0（全湿）；其余 10^(−MAX_DB·s/20) */
    fun floorAmp(s: Float): Float = when {
        s <= 0f -> 1f
        s >= 1f -> 0f
        else -> 10f.pow(-MAX_DB * s / 20f)
    }

    /** 最大衰减量（dB，正数）；全湿返回 +∞，关返回 0 */
    fun maxAttDb(s: Float): Float = when {
        s <= 0f -> 0f
        s >= 1f -> Float.POSITIVE_INFINITY
        else -> MAX_DB * s
    }

    /**
     * 一帧要补回的干声系数：[eWet] / [eDry] 为这一帧 wet / dry 的能量和（Σx²），[floor] 见 [floorAmp]。
     * dry 几乎为零（数字静音）时不补。
     */
    fun extraDry(eWet: Float, eDry: Float, floor: Float): Float {
        if (floor <= 0f || eDry <= 1e-12f) return 0f
        val g = sqrt((eWet / eDry).coerceAtLeast(0f))
        return (floor - g).coerceAtLeast(0f)
    }

    /** 旧干湿混合值 → 新「最大衰减量」值（静音段最大衰减相同） */
    fun migrateOld(sOld: Float): Float = when {
        sOld.isNaN() || sOld <= 0f -> 0f
        sOld >= 0.995f -> 1f
        else -> (-20f * log10(1f - sOld) / MAX_DB).coerceIn(0.01f, 0.99f).let { Math.round(it * 100f) / 100f }
    }

    /** 一组 FxChain 参数（旧语义）里的降噪项迁移成新语义；长度不足（没有降噪项）原样返回 */
    fun migrateFx(fx: List<Float>): List<Float> =
        if (fx.size <= FxChain.P_DENOISE) fx else fx.toMutableList().also { it[FxChain.P_DENOISE] = migrateOld(it[FxChain.P_DENOISE]) }

    /** 清理卡关掉时记下的备份（prefs / 预设 modBak 的 fxmod_17，逗号分隔，第一个就是降噪）里的降噪项迁移 */
    const val MOD_KEY = "fxmod_" + FxChain.P_DENOISE
    fun migrateModBak(v: String): String {
        val a = v.split(',')
        val f = a.firstOrNull()?.toFloatOrNull() ?: return v
        return (listOf(migrateOld(f).toString()) + a.drop(1)).joinToString(",")
    }

    /** 日志 / 界面用：「关」「最多压 28 dB」「全湿」 */
    fun label(s: Float): String = when {
        s <= 0.005f -> "关"
        s >= 0.995f -> "全湿"
        else -> "最多压 ${Math.round(maxAttDb(s))} dB"
    }
}
