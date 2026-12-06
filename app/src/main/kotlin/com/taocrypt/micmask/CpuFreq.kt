package com.taocrypt.micmask

import java.io.File

/**
 * 每 20 块汇总用的大核频率（rt-overload）：大核当前 / 上限 MHz（scaling_cur_freq / scaling_max_freq），
 * 相同取值的相邻核心合并成一段，如「cpu3-6 1612/1612 cpu7 2304/2304」。与 10 s 一次的后台诊断行同一来源；读不到写 ?
 */
internal object CpuFreq {
    private val cores: List<Int> by lazy {
        val big = runCatching { CpuPin.bigCores() }.getOrDefault(emptyList())
        (if (big.isEmpty()) (0 until Runtime.getRuntime().availableProcessors()).toList() else big).sorted()
    }

    private fun rd(path: String) = runCatching { File(path).readText().trim().toLongOrNull()?.div(1000) }.getOrNull()

    fun bigLine(): String = runCatching {
        val vals = cores.map { c ->
            c to ((rd("/sys/devices/system/cpu/cpu$c/cpufreq/scaling_cur_freq")?.toString() ?: "?") + "/" +
                (rd("/sys/devices/system/cpu/cpu$c/cpufreq/scaling_max_freq")?.toString() ?: "?"))
        }
        group(vals)
    }.getOrDefault("?")

    /**
     * 2.1.4-alpha.2：大核当前频率（各大核里最高的 scaling_cur_freq，MHz）与它 ÷ 该核 cpuinfo_max_freq；读不到为 null。
     * 目标窗口小结每秒采样一次，用来判断「前台应用被系统限频」
     */
    fun bigNow(): Pair<Int, Float>? = runCatching {
        var best: Pair<Int, Float>? = null
        for (c in cores) {
            val cur = rd("/sys/devices/system/cpu/cpu$c/cpufreq/scaling_cur_freq") ?: continue
            val hw = rd("/sys/devices/system/cpu/cpu$c/cpufreq/cpuinfo_max_freq") ?: continue
            if (hw <= 0) continue
            if (best == null || cur > best.first) best = cur.toInt() to cur.toFloat() / hw
        }
        best
    }.getOrNull()

    /** 相邻核心、相同取值合并成一段 */
    internal fun group(vals: List<Pair<Int, String>>): String {
        if (vals.isEmpty()) return "?"
        val out = ArrayList<String>()
        var i = 0
        while (i < vals.size) {
            var j = i
            while (j + 1 < vals.size && vals[j + 1].second == vals[i].second && vals[j + 1].first == vals[j].first + 1) j++
            out += (if (i == j) "cpu${vals[i].first}" else "cpu${vals[i].first}-${vals[j].first}") + " " + vals[i].second
            i = j + 1
        }
        return out.joinToString(" ")
    }
}
