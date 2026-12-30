package com.taocrypt.micmask

import micmask.core.VocalSep

/**
 * 文件变声「分离质量」两档：标准（默认，nvs-m-v1，ORT）/ 高质量（nvs-p-v5，ExecuTorch CPU）。纯逻辑，单测 VocalSepTierTest。
 *
 * 内存门槛（用户 12-27 定）：总内存 < 8 GB 的机器高质量档灰掉；8–12 GB 能选但提示可能较慢；12 GB 及以上不提示。
 * 「总内存」按机器标称档位算（[memClassGb]）：ActivityManager.MemoryInfo.totalMem 比标称小（内核、显存预留），
 * 8 GB 的机器一般只报 7.2–7.6 GiB，直接和 8 GiB 比会把 8 GB 机器也灰掉，所以取「不小于 totalMem 的最小常见标称容量」。
 */
internal object VocalSepTier {
    const val PREF = "file_sep_quality"
    const val STD = "std"
    const val HQ = "hq"
    const val DEFAULT = STD

    const val HQ_MIN_GB = 8
    const val HQ_FAST_GB = 12

    /**
     * 高质量档开跑前要的可用内存（估计，inferred）：沙盒实测单窗模型 +629 MB（上游标称 315 MB），整曲管线比标准档峰值多 0.45–0.53 GB，
     * 再留余量；不够就不试、直接用标准档并提示。真机实测后再调。
     */
    const val MIN_AVAIL_HQ = 1200L shl 20

    private val SIZES = intArrayOf(1, 2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24, 32, 48, 64)

    /** 标称内存档位（GB）：不小于 [totalBytes] 的最小常见容量（按 GiB 比）；读不到（≤ 0）返回 0 */
    fun memClassGb(totalBytes: Long): Int {
        if (totalBytes <= 0) return 0
        val gib = 1L shl 30
        return SIZES.firstOrNull { it * gib >= totalBytes } ?: ((totalBytes + gib - 1) / gib).toInt()
    }

    fun hqAllowed(totalBytes: Long) = memClassGb(totalBytes) >= HQ_MIN_GB
    fun hqSlow(totalBytes: Long) = memClassGb(totalBytes).let { it >= HQ_MIN_GB && it < HQ_FAST_GB }

    fun parse(v: String?): String = if (v == HQ) HQ else STD

    /** 要了高质量档却用不成的原因 */
    enum class Miss { MEM, NOT_DOWNLOADED }

    /** 这次实际用的模型；[miss] = 要了高质量但这次用标准档的原因（没要或能用为 null） */
    class Pick(val model: VocalSep.Model, val miss: Miss?)

    fun pick(wantHq: Boolean, totalBytes: Long, hqReady: Boolean): Pick = when {
        !wantHq -> Pick(VocalSep.STD, null)
        !hqAllowed(totalBytes) -> Pick(VocalSep.STD, Miss.MEM)
        !hqReady -> Pick(VocalSep.STD, Miss.NOT_DOWNLOADED)
        else -> Pick(VocalSep.HQ, null)
    }

    /** 界面上「高质量」是否生效（选了且本机内存够）：生效时「分离用 NPU」灰掉 */
    fun hqEffective(wantHq: Boolean, totalBytes: Long) = wantHq && hqAllowed(totalBytes)

    /** 日志用的档名 */
    fun label(hq: Boolean) = if (hq) "高质量" else "标准"
}
