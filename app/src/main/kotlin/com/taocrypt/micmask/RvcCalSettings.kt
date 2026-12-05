package com.taocrypt.micmask

/**
 * 测速配置的身份（纯逻辑，便于单测）：只含真正决定算力分配的项——档位（块长）、线程、绑核、
 * 声码器 / HuBERT NPU / 合并计算位、检索开或关。模型文件身份（路径 / 大小 / 修改时间）、系统指纹、ORT 版本、CPU 拓扑与
 * 测速口径（[RvcTuner.CAL_LOGIC]）另在 [RvcTuner.cacheKey] 里。
 *
 * 不含（sidefx 修正）：静音门限、检索比例、响度跟随、共振峰、相位锁定、降噪、声纹门限 / 声纹聚焦（含外放时聚焦临时改用声纹门限）、
 * AEC、录音源、自动增益（含外放时的增益上限），以及音高算法位（FCPE_FLAG）与无声段保护——这些变声中直接套到引擎或输入链，
 * 不作废已测配置、不重建引擎。
 *
 * s3（2026-12）：去掉 App 安装时间（lastUpdateTime）。它让每次升级 App 都作废全部测速配置，与 d01eb35「升级不再重测」的口径相反；
 * 需要作废时改 [RvcTuner] 的测速口径。
 */
object RvcCalSettings {
    internal fun indexMode(indexRate: Float) = if (indexRate > 0.01f) "idx" else "noidx"

    fun of(tier: Int, feat: Int, syn: Int, pin: Boolean, indexRate: Float, vocoder: Int): String =
        listOf("s3", tier, feat, syn, pin, indexMode(indexRate), vocoder and LiveRvc.FCPE_FLAG.inv()).joinToString("|")
}
