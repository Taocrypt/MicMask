package com.taocrypt.micmask

import micmask.core.AffinityScope
import micmask.core.CpuCore
import micmask.core.CpuPolicy
import micmask.core.CpuTopology
import micmask.core.parseCpus
import micmask.core.readCpuTopology
import micmask.core.taskStartTick

private fun sysfsChecks() {
    val online = setOf(1, 2, 3, 4, 67, 70)
    val allowed = setOf(1, 3, 4, 67, 90)
    val files = mutableMapOf(
        "online" to "1-4,67,70",
        "cpufreq/policy12/affected_cpus" to "1 2 67",
        "cpufreq/policy12/scaling_available_frequencies" to "800 1700 1300",
        "cpufreq/policy73/related_cpus" to "3 4 70",
        "cpufreq/policy73/cpuinfo_max_freq" to "3100",
        "cpufreq/policy73/scaling_available_frequencies" to "800 1300",
        "cpufreq/boost/affected_cpus" to "1-4,67,70")
    for (id in online) files["cpu$id/topology/cluster_cpus_list"] = "1-4,67,70"
    fun probe(proc: Set<Int>? = allowed, active: () -> Set<Int>? = { error("unexpected affinity fallback") }) =
        readCpuTopology(proc, listOf("policy73", "boost", "policy12"), files::get, active)
    val clocks = probe()
    check(clocks.allowed == listOf(1, 3, 4, 67) && clocks.fast == listOf(3, 4) && clocks.capacityBudget == null)

    // Only the policy representatives publish capacity. Neither may be scheduled by this process.
    files["cpu2/cpu_capacity"] = "950"
    files["cpu70/cpu_capacity"] = "500"
    val peers = probe()
    check(peers.fast == listOf(1, 67) && peers.capacityBudget == 3)
    check(peers.pools(CpuPolicy.STAGED).let { (f, s) -> (f + s).toSet() == peers.allowed.toSet() })
    files["cpu1/cpu_capacity"] = "700" // This contradicts the other readable member of the same policy.
    val conflict = probe()
    check(conflict.fast == clocks.fast && conflict.capacityBudget == null)
    files.remove("cpu1/cpu_capacity")
    files["online"] = "1,3,4,67"
    check(probe().fast == clocks.fast && probe().capacityBudget == null) // offline donors are ignored
    files.remove("online")
    val restricted = probe { setOf(1, 3, 4, 70) }
    check(restricted.allowed == listOf(1, 3, 4) && restricted.fast == listOf(3, 4))
    check(probe(null) { setOf(3, 4) }.allowed == listOf(3, 4))
    check(!probe { null }.supports(CpuPolicy.STAGED))
    files["online"] = "1-4,67,70"
    check(probe(null) { setOf(3, 4, 99) }.allowed == listOf(3, 4))
    check(probe(null) { null }.allowed.isEmpty())
    files.remove("cpu2/cpu_capacity")
    files.remove("cpu70/cpu_capacity")
    files["cpufreq/policy12/scaling_available_frequencies"] = "a 1500"
    files["cpufreq/policy12/scaling_max_freq"] = "1500"
    check(!probe().supports(CpuPolicy.STAGED)) // current governor limits cannot stand in for hardware data
}

class CpuTopologyTest {
    @org.junit.Test fun verifiesCpuTopology() {
        check(micmask.core.isMediaTekPlatform(null, "MT6991", null))
        check(micmask.core.isMediaTekPlatform("MediaTek Inc.", null))
        check(!micmask.core.isMediaTekPlatform("Qualcomm", "", null))
        val mask = setOf(7, 0, 65)
        check(micmask.core.ortWorkerAffinity(micmask.core.CpuPolicy.FAST, mask, 3) == "1,8,66;1,8,66")
        check(micmask.core.ortWorkerAffinity(micmask.core.CpuPolicy.STAGED, setOf(3), 2) == "4")
        check(micmask.core.ortWorkerAffinity(micmask.core.CpuPolicy.SYSTEM, mask, 3) == null)
        check(micmask.core.ortWorkerAffinity(micmask.core.CpuPolicy.FAST, mask, 1) == null)
        check(micmask.core.ortWorkerAffinity(micmask.core.CpuPolicy.FAST, emptySet(), 2) == null)
        sysfsChecks()
        check(parseCpus("0-2,4,67-68\n") == setOf(0, 1, 2, 4, 67, 68))
        check(parseCpus("1  3 5") == setOf(1, 3, 5))
        for (bad in listOf("", "0-", "-1", "3-1", "1-2-3", "3,y", "1,,2", "1024", "0-999999")) check(parseCpus(bad) == null)
        val stat = "134 (odd ) name) S " + List(18) { "0" }.joinToString(" ") + " 81357 11 0"
        check(taskStartTick(stat) == 81357L && taskStartTick("incomplete") == null)

        // Synthetic all-performance-tier arrangement, deliberately noncontiguous CPU ids.
        val mixed = listOf(CpuCore(1, 520, 4100, "a"), CpuCore(2, 520, 4100, "a"),
            CpuCore(4, 800, 2600, "b"), CpuCore(5, 800, 2600, "b"), CpuCore(70, 1010, 3200, "c"))
        val ids = mixed.map { it.id }.toSet()
        val all = CpuTopology(ids, ids, mixed)
        check(all.fast == listOf(70, 4, 5)) // capacity preferred to misleading clock data
        check(all.pools(CpuPolicy.SYSTEM) == ids.sorted() to ids.sorted())
        check(all.pools(CpuPolicy.FAST) == all.fast to all.fast)
        var topologies = 0
        for (allowBits in 0 until (1 shl mixed.size)) for (onlineBits in 0 until (1 shl mixed.size)) {
            fun subset(bits: Int) = mixed.indices.filter { bits and (1 shl it) != 0 }.map { mixed[it].id }.toSet()
            val usable = subset(allowBits) intersect subset(onlineBits)
            val topo = CpuTopology(subset(onlineBits), subset(allowBits), mixed)
            check(topo.allowed == usable.sorted())
            check(topo.fast.all { it in usable })
            check(topo.supports(CpuPolicy.STAGED) == (usable.size >= 2))
            if (topo.supports(CpuPolicy.STAGED)) {
                val (f, s) = topo.pools(CpuPolicy.STAGED)
                check(f.isNotEmpty() && s.isNotEmpty() && f.intersect(s.toSet()).isEmpty())
                check(f.toSet() + s == usable)
            }
            ++topologies
        }
        val clockOnly = mixed.map { it.copy(capacity = null) }
        check(CpuTopology(ids, ids, clockOnly).fast == listOf(1, 2))
        val same = mixed.map { it.copy(capacity = 512, maxKhz = null) }
        check(!CpuTopology(ids, ids, same).supports(CpuPolicy.FAST))
        check(CpuTopology(ids, ids, same).supports(CpuPolicy.STAGED))
        check(CpuTopology(ids, ids, same).capacityBudget == ids.size)
        val incomplete = mixed.map { it.copy(maxKhz = null, capacity = if (it.id == 4) null else it.capacity) }
        check(CpuTopology(ids, ids, incomplete).fast == all.fast) // same kernel-reported cluster
        for (topo in listOf(CpuTopology(null, ids, mixed), CpuTopology(ids, null, mixed),
            CpuTopology(ids, ids, incomplete.map { it.copy(cluster = null) }), CpuTopology(ids, ids, mixed.drop(1)))) {
            check(topo.supports(CpuPolicy.SYSTEM))
            check(!topo.supports(CpuPolicy.FAST) && !topo.supports(CpuPolicy.STAGED))
        }
        check(all.key != CpuTopology(ids - 70, ids, mixed).key)
        check(all.key != CpuTopology(ids, ids - 70, mixed).key)
        check(all.key != CpuTopology(ids, ids, mixed.map { it.copy(maxKhz = 3700) }).key)
        // Capacity estimates can fluctuate on cold starts with identical frequency policies.
        fun sampled(low: Long, mid: Long): CpuTopology {
            val cores = (0..7).map { id ->
                when (id) {
                    in 0..3 -> CpuCore(id, low, 2_400_000, "0,1,2,3")
                    in 4..6 -> CpuCore(id, mid, 3_300_000, "4,5,6")
                    else -> CpuCore(id, 1024, 3_730_000, "7")
                }
            }
            return CpuTopology((0..7).toSet(), (0..7).toSet(), cores)
        }
        check(sampled(500, 880).key == sampled(480, 870).key)
        check(sampled(500, 880).capacityBudget == 6 && sampled(480, 870).capacityBudget == 5)
        check(all.key != CpuTopology(ids, ids, mixed.map { it.copy(capacity = 300) }).key)
        check(all.key == CpuTopology(ids, ids, mixed.reversed()).key)

        val original = setOf(1, 2, 4, 5, 70)
        val target = setOf(4, 5)
        var actual: Set<Int>? = original
        val errors = mutableListOf<String>()
        val writes = mutableListOf<Set<Int>>()
        var observed: Set<Int>? = null
        var restored: Pair<Set<Int>, Set<Int>?>? = null
        var set: (Set<Int>) -> Boolean = { actual = it; true }
        fun <T> run(request: Set<Int>, action: () -> T): T = AffinityScope.run(request, { actual },
            { writes += it; set(it) }, { observed = it }, { errors += it }, action) { before, after -> restored = before to after }
        check(run(target) { check(actual == target && observed == target); 7 } == 7)
        check(actual == original && writes == listOf(target, original) && errors.isEmpty())
        check(restored == original to original)
        check(runCatching { run(target) { error("probe") } }.exceptionOrNull()?.message == "probe")
        check(actual == original && errors.isEmpty())
        writes.clear()
        run(original) { check(actual == original) }
        run(setOf(99)) { check(actual == original) }
        actual = null
        run(target) { check(actual == null) }
        check(writes.isEmpty() && errors.size == 2)
        actual = original
        errors.clear()
        set = { cpus -> actual = if (cpus == target) setOf(4) else cpus; true }
        run(target) { check(actual == original && observed == setOf(4)) }
        check(actual == original && errors.single().startsWith("set "))
        errors.clear()
        writes.clear()
        set = { false }
        run(target) { check(actual == original) }
        check(errors.size == 1 && writes == listOf(target))
        errors.clear()
        set = { cpus -> if (cpus == target) { actual = cpus; true } else false }
        run(target) { check(actual == target) }
        check(errors.single().startsWith("restore ") && actual == target)
        check(restored == original to target)
        println("CPU topology and affinity checks passed ($topologies online/allowed combinations, simulated affinity syscalls).")
        println("Sysfs policy tables, read-only sibling evidence, native mask fallback and capacity-based candidate budgets passed.")
    }
}
