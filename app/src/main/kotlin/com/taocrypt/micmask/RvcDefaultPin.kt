package com.taocrypt.micmask

import kotlin.math.roundToInt

/**
 * 无测速配置时的「推理绑大核」（ai_pin，默认开）：恢复 alpha.27 的效果。
 *
 * alpha.27 在注入进程（uid 2000）每次加载 / 热切换后用 `taskset -ap` 把整个进程绑到大核；alpha.28（PR #3）起
 * 没有测速配置时一律系统调度，骁龙等机型的默认行为因此变了。这里只恢复非天玑、无测速配置这条路径，
 * 并改用 [CpuPin] 的逐线程亲和性：只绑特征 / 合成两段线程和它们建出的 ORT / NEON 辅助线程，
 * 采集、播放、Binder 线程保持原样（PR #3 的约定），引擎释放时恢复。
 * 天玑仍走系统调度 + 运行时自适应；有测速配置时以配置里的核心分配为准。纯逻辑，便于单测。
 */
object RvcDefaultPin {
    data class Plan(val cores: List<Int>, val reason: String) {
        val pinned get() = cores.isNotEmpty()
    }

    fun plan(mediaTek: Boolean, measured: Boolean, pinBig: Boolean, shell: Boolean,
             affinityJni: Boolean, bigCores: () -> List<Int>): Plan {
        if (measured) return Plan(emptyList(), "测速配置自带核心分配")
        if (mediaTek) return Plan(emptyList(), "天玑机型交系统调度")
        if (!pinBig) return Plan(emptyList(), "开关已关，交系统调度")
        // alpha.27 的 pinSelf 只在 shell（uid 2000）里生效；App 进程（含进程内注入、文件变声）不绑
        if (!shell) return Plan(emptyList(), "不在 shell 注入进程")
        if (!affinityJni) return Plan(emptyList(), "线程亲和性接口不可用")
        val big = bigCores().distinct().sorted()
        if (big.size < 2) return Plan(emptyList(), "无法区分大小核或全是性能核")
        return Plan(big, "绑大核")
    }

    /**
     * alpha.27 CpuPin.bigCores：先按 CPU 微架构排除小核；读不全微架构时，频率 ≥ 1.8 GHz 或 ≥ 最高频 70% 的算大核。
     * 全是性能核、或只剩 1 个时返回空（= 不绑）。按最高频降序。
     */
    fun legacyBig(maxKhz: Map<Int, Long>, parts: Map<Int, Int>, littleParts: Set<Int>): List<Int> {
        if (maxKhz.isEmpty()) return emptyList()
        val top = maxKhz.values.max()
        val pick = if (parts.isNotEmpty() && maxKhz.keys.all { parts.containsKey(it) }) {
            maxKhz.filterKeys { parts[it] !in littleParts }
        } else {
            if (maxKhz.values.distinct().size < 2) return emptyList()
            maxKhz.filterValues { it >= 1_800_000L || it * 10 >= top * 7 }
        }
        if (pick.size == maxKhz.size || pick.size < 2) return emptyList()
        return pick.entries.sortedByDescending { it.value }.map { it.key }
    }

    data class Threads(val feat: Int, val syn: Int, val serial: Boolean)

    /**
     * alpha.27 绑大核时的线程数（n = 大核数）：
     * - 默认 3/4：合计 ≤ n+1 照用并行；超过则串行，特征 / 合成各用 n 线程；
     * - 手动设置：合计 > n+1 时按比例降到合计 n+1 仍并行，否则照用。
     */
    fun threads(feat: Int, syn: Int, defaultFeat: Int, defaultSyn: Int, big: Int): Threads {
        if (feat != defaultFeat || syn != defaultSyn) {
            if (big >= 2 && feat + syn > big + 1) {
                val total = big + 1
                val f = (total * feat.toFloat() / (feat + syn)).roundToInt().coerceIn(1, total - 1)
                return Threads(f, total - f, false)
            }
            return Threads(feat, syn, false)
        }
        if (big < 2 || feat + syn <= big + 1) return Threads(feat, syn, false)
        return Threads(big, big, true)
    }

    /**
     * 测速（「CPU／NEON 实验测速」/ 天玑联合测速）里的「默认绑大核」基线：无测速配置时实际会跑的那套
     * （[plan] 绑大核 + [threads] 的线程 / 串行规则）。只有基线的大核恰好等于测速能表达的 FAST 核心组时才能精确复现，
     * 否则返回 null（日志写明跳过）。天玑、开关关、不在 shell、分不出大小核时 [plan] 本来就不绑 → 没有基线（系统调度已是候选）。
     */
    fun calBaseline(plan: Plan, fast: List<Int>, feat: Int, syn: Int, defaultFeat: Int, defaultSyn: Int): Threads? {
        if (!plan.pinned || plan.cores.toSet() != fast.toSet()) return null
        val t = threads(feat, syn, defaultFeat, defaultSyn, plan.cores.size)
        return Threads(t.feat.coerceIn(1, 8), t.syn.coerceIn(1, 8), t.serial)
    }

    /**
     * 旧性能测试（非天玑「性能测试」）比较线程组合的每块耗时：并行 = 两段较慢者，串行 = 两段之和。
     * 默认 3/4 在大核少时按 alpha.27 规则串行（[threads]），以前一律按并行算会把串行基线算得过快。
     */
    fun benchCost(featMs: Int, synMs: Int, serial: Boolean): Int = if (serial) featMs + synMs else maxOf(featMs, synMs)

    /**
     * fb-0612-timbre：离线 / 被暂停的核不在 /proc/cpuinfo 里，读不到 CPU part；同一频率策略（related_cpus）里的核微架构相同，
     * 缺的从同组其它核借。借不到的保持缺失（[legacyBig] 会改用频率规则）
     */
    fun fillParts(ids: Collection<Int>, parts: Map<Int, Int>, group: Map<Int, String>): Map<Int, Int> {
        val out = parts.toMutableMap()
        for (id in ids) {
            if (id in out) continue
            val g = group[id] ?: continue
            group.entries.firstOrNull { it.value == g && it.key != id && parts.containsKey(it.key) }?.let { out[id] = parts.getValue(it.key) }
        }
        return out
    }

    /**
     * fb-0612-timbre：性能测试的线程上限要与引擎实际跑的一致，不受核暂停影响。用户手动线程超过上限时，
     * 引擎按 [threads] 降成的线程才是基线（以前直接记 99999 ms，任何候选都会胜出）
     */
    fun benchBaseThreads(feat: Int, syn: Int, defaultFeat: Int, defaultSyn: Int, big: Int, cores: Int): Threads =
        if (big >= 2) threads(feat, syn, defaultFeat, defaultSyn, big)
        else if (feat + syn > cores && cores >= 2) {
            val f = (cores * feat.toFloat() / (feat + syn)).roundToInt().coerceIn(1, cores - 1)
            Threads(f, cores - f, false)
        } else Threads(feat, syn, false)

    /** 候选比当前最好的明显更快（每块快 5 ms 以上），或相差 5 ms 内但两段合计省 5 ms 以上 */
    fun benchBetter(cost: Int, sum: Int, bestCost: Int, bestSum: Int): Boolean =
        cost < bestCost - 5 || (cost <= bestCost + 5 && sum < bestSum - 5)
}
