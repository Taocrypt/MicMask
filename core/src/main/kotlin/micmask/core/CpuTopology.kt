package micmask.core

import kotlin.math.roundToInt

enum class CpuPolicy { SYSTEM, FAST, STAGED }

/** ORT uses one-based CPU ids and one group per auxiliary intra-op worker. */
fun ortWorkerAffinity(policy: CpuPolicy, mask: Set<Int>, threads: Int): String? {
    if (policy == CpuPolicy.SYSTEM || threads <= 1 || mask.isEmpty() || mask.any { it !in 0..1023 }) return null
    val group = mask.sorted().joinToString(",") { (it + 1).toString() }
    return List(threads - 1) { group }.joinToString(";")
}

data class CpuCore(val id: Int, val capacity: Long?, val maxKhz: Long?, val cluster: String?)

/** Kernel cpulist (ranges or individual ids), also accepts the space-separated cpufreq policy lists. */
fun parseCpus(value: String?): Set<Int>? {
    if (value.isNullOrBlank()) return null
    val ids = sortedSetOf<Int>()
    for (piece in value.trim().split(Regex("\\s*,\\s*|\\s+"))) {
        val ends = piece.split('-')
        val first = ends.first().toIntOrNull() ?: return null
        val last = ends.last().toIntOrNull() ?: return null
        // cpu_set_t in the arm64 Bionic ABI has 1024 bits.
        if (ends.size > 2 || first !in 0..1023 || last !in first..1023) return null
        ids.addAll(first..last)
    }
    return ids
}

/** Field 22 in /proc/.../stat. Linux thread names in parentheses can contain spaces and ')'. */
fun taskStartTick(stat: String?): Long? =
    stat?.substringAfterLast(") ", "")?.split(' ', limit = 21)?.getOrNull(19)?.toLongOrNull()

/** All paths are relative to /sys/devices/system/cpu. sched_getaffinity returns active, permitted CPUs. */
fun readCpuTopology(procAllowed: Set<Int>?, policyNames: List<String>, read: (String) -> String?,
                    activeAffinity: () -> Set<Int>?): CpuTopology {
    val sysOnline = parseCpus(read("online"))
    val active = if (sysOnline == null || procAllowed == null) activeAffinity()?.takeIf { it.isNotEmpty() } else null
    val online = sysOnline ?: active
    val allowed = if (active != null && procAllowed != null) procAllowed intersect active else procAllowed ?: active
    if (online.isNullOrEmpty() || allowed.isNullOrEmpty()) return CpuTopology(online, allowed, emptyList())

    fun members(path: String) = parseCpus(read("$path/related_cpus")) ?: parseCpus(read("$path/affected_cpus"))
    fun maxKhz(path: String): Long? {
        read("$path/cpuinfo_max_freq")?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
        val table = read("$path/scaling_available_frequencies") ?: return null
        return table.trim().split(Regex("\\s+")).map { it.toLongOrNull()?.takeIf { khz -> khz > 0 } ?: return null }.maxOrNull()
    }
    val policyByCpu = policyNames.filter { it.matches(Regex("policy\\d+")) }.flatMap { name ->
        val path = "cpufreq/$name"
        val ids = members(path) ?: return@flatMap emptyList()
        val policy = name to maxKhz(path)
        ids.map { it to policy }
    }.groupBy({ it.first }, { it.second })

    fun core(id: Int): CpuCore {
        val path = "cpu$id"
        val policy = policyByCpu[id]?.singleOrNull()
        val clockGroup = policy?.first ?: members("$path/cpufreq")?.takeIf { id in it }?.sorted()?.joinToString(",")
        val cluster = parseCpus(read("$path/topology/cluster_cpus_list"))?.takeIf { id in it }?.sorted()?.joinToString(",") ?: run {
            val pkg = read("$path/topology/physical_package_id")?.toIntOrNull()
            val index = read("$path/topology/cluster_id")?.toIntOrNull()
            if (pkg != null && pkg >= 0 && index != null && index >= 0) "$pkg/$index" else null
        }
        // A physical cluster may span multiple frequency policies. Borrow data only within both observed groups.
        val group = listOfNotNull(cluster, clockGroup).joinToString("@").ifEmpty { null }
        return CpuCore(id, read("$path/cpu_capacity")?.toLongOrNull()?.takeIf { it > 0 },
            policy?.second ?: maxKhz("$path/cpufreq"), group)
    }
    val cores = (online intersect allowed).map(::core).toMutableList()
    if (cores.any { it.cluster != null && (it.capacity == null || it.maxKhz == null) }) {
        (online - allowed).mapTo(cores, ::core)
    }
    return CpuTopology(online, allowed, cores)
}

/** Only a candidate layout. Comparing it to SYSTEM needs the actual feature + synthesis pipeline. */
class CpuTopology(online: Set<Int>?, allowedByKernel: Set<Int>?, cores: List<CpuCore>) {
    val allowed = allowedByKernel.orEmpty().filter { online == null || it in online }.sorted()
    private val cpu = cores.filter { it.id in allowed }.sortedBy { it.id }
    private val complete = online != null && allowed.isNotEmpty() && cpu.map { it.id } == allowed
    private val byCluster = cores.filter { it.cluster != null && online != null && it.id in online }.groupBy { it.cluster }

    // A partial cluster reading is usable only if the kernel identifies the same cluster and
    // its readable values agree. Never substitute a frequency for one missing capacity.
    private fun values(select: (CpuCore) -> Long?): Map<Int, Long>? {
        val result = mutableMapOf<Int, Long>()
        for (core in cpu) {
            val value = select(core)?.takeIf { it > 0 } ?: byCluster[core.cluster].orEmpty()
                .mapNotNull(select).filter { it > 0 }.distinct().singleOrNull() ?: return null
            result[core.id] = value
        }
        return result
    }

    private val capacity = if (complete) values { it.capacity } else null
    /** Nominate a thread budget for replay. Clock rates alone cannot be added across microarchitectures. */
    val capacityBudget: Int? = capacity?.values?.let { values ->
        (values.sumOf { it.toDouble() } / values.max()).roundToInt().coerceIn(1, allowed.size)
    }
    private val weights: Map<Int, Long> = when {
        !complete -> emptyMap()
        capacity != null && capacity.values.distinct().size > 1 -> capacity
        else -> values { it.maxKhz } ?: capacity.orEmpty()
    }
    private val ranked = weights.keys.sortedWith(compareByDescending<Int> { weights.getValue(it) }.thenBy { it })

    // Choose a boundary between observed tiers with at least two faster CPUs. The biggest
    // relative gap is specific to this topology; SYSTEM and STAGED still offer all allowed CPUs.
    val fast: List<Int> = (2 until ranked.size)
        .filter { weights.getValue(ranked[it - 1]) > weights.getValue(ranked[it]) }
        .maxByOrNull { weights.getValue(ranked[it - 1]).toDouble() / weights.getValue(ranked[it]) }
        ?.let { ranked.take(it) }.orEmpty()

    private val staged: Pair<List<Int>, List<Int>> = run {
        val feature = mutableListOf<Int>()
        val synth = mutableListOf<Int>()
        var featureWeight = 0.0
        var synthWeight = 0.0
        for (id in ranked) {
            if (featureWeight < synthWeight) {
                feature += id
                featureWeight += weights.getValue(id)
            } else {
                synth += id
                synthWeight += weights.getValue(id)
            }
        }
        feature to synth
    }

    // Some kernels update cpu_capacity with thermal pressure. Cache the hardware layout
    // and the actual candidate masks, so a changed placement still requires a fresh trial.
    val key = "on=${online?.sorted()};allowed=$allowed;cpu=" +
        cpu.joinToString("/") { "${it.id}:${it.maxKhz}:${it.cluster}" } +
        ";fast=${fast.sorted()};staged=${staged.first.sorted()}/${staged.second.sorted()}"

    fun supports(policy: CpuPolicy): Boolean = when (policy) {
        CpuPolicy.SYSTEM -> true
        CpuPolicy.FAST -> fast.isNotEmpty()
        CpuPolicy.STAGED -> staged.first.isNotEmpty() && staged.second.isNotEmpty()
    }

    /** Feature CPUs followed by synthesis CPUs. An unsupported policy resolves to system scheduling. */
    fun pools(policy: CpuPolicy): Pair<List<Int>, List<Int>> = when {
        !supports(policy) || policy == CpuPolicy.SYSTEM -> allowed to allowed
        policy == CpuPolicy.FAST -> fast to fast
        else -> staged
    }
}

/** A scoped, current-thread affinity change. A failed verification invalidates the trial. */
object AffinityScope {
    /**
     * fb-0612-timbre：sched_getaffinity 读回的是「写入掩码 ∩ 当前活动核」。核被系统暂停（天玑 cpu7）时，
     * 写入成功、读回是写入值的非空子集也算生效（[min] = 至少几个核）。
     */
    fun accepted(wanted: Set<Int>, wrote: Boolean, actual: Set<Int>?, min: Int): Boolean =
        actual == wanted || (wrote && actual != null && actual.size >= min && wanted.containsAll(actual))

    /**
     * 实际要绑的核：当前掩码含全部目标核 → 目标本身；否则（有目标核被暂停 / 不在掩码里）取交集，≥ 2 核照绑；不够返回 null。
     * 例：当前 [0–6]、目标 [4–7] → [4,5,6]
     */
    fun effectiveTarget(target: Set<Int>, original: Set<Int>?): Set<Int>? {
        if (original == null || target.isEmpty()) return null
        if (original.containsAll(target)) return target
        return (target intersect original).takeIf { it.size >= 2 }
    }

    fun <T> run(
        target: Set<Int>, read: () -> Set<Int>?, write: (Set<Int>) -> Boolean,
        observed: (Set<Int>?) -> Unit, failure: (String) -> Unit, work: () -> T,
        restored: (Set<Int>, Set<Int>?) -> Unit = { _, _ -> }
    ): T {
        val original = read()
        val eff = effectiveTarget(target, original)
        if (original == null || eff == null) {
            observed(original)
            failure("target $target unavailable in $original")
            return work()
        }
        if (original == eff) {
            observed(original)
            return work()
        }
        fun restore(report: Boolean) {
            var actual = read()
            var wrote = false
            if (actual != original) {
                wrote = write(original)
                actual = read()
            }
            if (report) restored(original, actual)
            // 恢复读回 = 原掩码 ∩ 当前活动核（期间有核被暂停）也算恢复成功
            if (!(actual == original || accepted(original, wrote, actual, 1))) {
                // Only an owned thread enters this scope. Retire its pool if the OS refuses
                // the original mask; its executor must still run its stop/cleanup tasks.
                failure("restore expected $original, read $actual")
            }
        }
        try {
            val ok = write(eff)
            val actual = read()
            observed(actual)
            if (!ok || !accepted(eff, ok, actual, minOf(2, eff.size))) {
                failure("set $eff, read $actual")
                restore(false)
            }
            return work()
        } finally {
            restore(true)
        }
    }
}

/** Vendor and platform IDs can be unavailable, especially before Android 12. */
fun isMediaTekPlatform(vararg ids: String?): Boolean = ids.filterNotNull().any {
    val id = it.trim().lowercase()
    id.startsWith("mediatek") || id.startsWith("dimensity") || id.matches(Regex("mt[0-9]{4}([a-z0-9_.-]*)"))
}
