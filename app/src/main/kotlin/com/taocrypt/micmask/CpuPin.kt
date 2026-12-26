package com.taocrypt.micmask

import android.os.Process
import micmask.core.AffinityScope
import micmask.core.CpuPolicy
import micmask.core.CpuTopology
import micmask.core.isMediaTekPlatform
import micmask.core.parseCpus
import micmask.core.readCpuTopology
import micmask.core.taskStartTick
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A live native call still owns its resources when its waiter is interrupted. Only retry the wait. */
internal inline fun <T> awaitNativeWork(wait: () -> T): T {
    var interrupted = false
    try {
        while (true) try { return wait() } catch (_: InterruptedException) { interrupted = true }
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/** One per engine. The process, its Binder threads and the capture/playout threads keep their own masks. */
class CpuPin(private val taskDir: File = processTasks) {
    companion object {
        private val processTasks = File("/proc/self/task")
        private val sequence = AtomicInteger()
        @JvmStatic private external fun nGet(): IntArray?
        @JvmStatic private external fun nSet(ids: IntArray): Boolean

        private fun read(file: File): String? = runCatching { file.readText().trim() }.getOrNull()
        private fun children(dir: File) = runCatching { dir.listFiles() }.getOrNull().orEmpty()
        private fun born(dir: File) = taskStartTick(read(File(dir, "stat")))
        private fun mask(dir: File, tid: Int): Set<Int>? = runCatching {
            File(dir, "$tid/status").useLines { lines ->
                parseCpus(lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }?.substringAfter(':'))
            }
        }.getOrNull()

        fun topology(): CpuTopology {
            val root = File("/sys/devices/system/cpu")
            val policies = children(File(root, "cpufreq")).map { it.name }
            return readCpuTopology(mask(processTasks, Process.myTid()), policies, { read(File(root, it)) }) {
                if (NeonVocoder.available()) runCatching { nGet()?.toSet() }.getOrNull() else null
            }
        }

        // A slower Cortex-A7xx cluster can still contain performance cores. Use the upstream
        // CPU-part signal for the default thread budget; FAST remains a separately measured candidate.
        private val littleParts = setOf(0xd03, 0xd04, 0xd05, 0xd46, 0xd80, 0xd01, 0x801, 0x803, 0x805)

        val mediaTek: Boolean by lazy {
            val vendor = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MANUFACTURER else null
            val soc = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else null
            isMediaTekPlatform(vendor, soc, android.os.Build.HARDWARE, android.os.Build.BOARD)
        }

        val qualcomm: Boolean by lazy {
            val vendor = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MANUFACTURER else null
            val soc = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else null
            !mediaTek && (vendor.equals("Qualcomm", ignoreCase = true) ||
                soc.orEmpty().matches(Regex("(?i)(SM|SDM|MSM)\\d{4}([A-Z]|-.*)?")) ||
                android.os.Build.HARDWARE.equals("qcom", ignoreCase = true))
        }

        fun bigCores(layout: CpuTopology = topology()): List<Int> {
            if (layout.allowed.isEmpty()) return emptyList()
            val parts = runCatching {
                val byId = mutableMapOf<Int, Int>()
                var id: Int? = null
                File("/proc/cpuinfo").forEachLine { line ->
                    val value = line.substringAfter(':', "").trim()
                    when (line.substringBefore(':').trim()) {
                        "processor" -> id = value.toIntOrNull()
                        "CPU part" -> value.removePrefix("0x").toIntOrNull(16)?.let { part ->
                            id?.let { byId[it] = part }
                        }
                    }
                }
                byId
            }.getOrNull()
            if (parts == null || !parts.keys.containsAll(layout.allowed)) return layout.fast
            return layout.allowed.filter { parts[it] !in littleParts }.takeIf { it.size >= 2 && it.size < layout.allowed.size }.orEmpty()
        }

        /** 中核：非小核里去掉最高频的那一档（超大核）；只剩一档时就用这一档。GTCRN 所在的录音 / MeanVC2 线程开着 AI 降噪时绑这里 */
        fun midCores(layout: CpuTopology = topology()): List<Int> = runCatching {
            val big = bigCores(layout).ifEmpty { return@runCatching emptyList<Int>() }
            val f = big.associateWith { read(File("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq"))?.toLongOrNull() ?: 0L }
            val top = f.values.maxOrNull() ?: 0L
            big.filter { f[it] != top }.takeIf { it.isNotEmpty() } ?: big
        }.getOrDefault(emptyList())
        /** 本线程当前允许的核心（读 /proc） */
        fun currentMask(): Set<Int>? = mask(processTasks, Process.myTid())
        /** 把本线程绑到 [cores]；需要原生库在，失败返回 false */
        fun pinCurrent(cores: Collection<Int>): Boolean = cores.isNotEmpty() && NeonVocoder.available() &&
            runCatching { nSet(cores.toIntArray()) }.getOrDefault(false)
        /** 本线程最近一次跑在哪个核上（/proc/self/task/<tid>/stat 第 39 项），读不到 -1 */
        fun currentCpu(): Int = runCatching {
            val s = File(processTasks, "${Process.myTid()}/stat").readText()
            s.substring(s.lastIndexOf(')') + 2).split(' ')[36].toInt()
        }.getOrDefault(-1)

        /**
         * fb-0612-timbre：性能测试用的大核（线程候选上限）。与 [legacyBigCores] 同一判定（[RvcDefaultPin.legacyBig]），但按硬件全部核心算：
         * 不按当前线程掩码 / 在线核过滤（天玑 cpu7 常被暂停，按掩码只数到 3 个大核 → 线程候选只剩 1/2），频率读 cpufreq 策略（离线核的策略目录还在），
         * 离线核在 /proc/cpuinfo 里缺 CPU part 时借同一策略里其它核的（[RvcDefaultPin.fillParts]）
         */
        fun legacyBigCoresHw(): List<Int> = runCatching {
            val root = File("/sys/devices/system/cpu")
            val cpuDirs = children(root).filter { it.name.matches(Regex("cpu\\d+")) }.map { it.name.removePrefix("cpu").toInt() }.toSet()
            val possible = parseCpus(read(File(root, "possible"))) ?: cpuDirs
            val freqs = mutableMapOf<Int, Long>(); val group = mutableMapOf<Int, String>()
            for (p in children(File(root, "cpufreq")).filter { it.name.matches(Regex("policy\\d+")) }) {
                val ids = parseCpus(read(File(p, "related_cpus"))) ?: parseCpus(read(File(p, "affected_cpus"))) ?: continue
                val f = read(File(p, "cpuinfo_max_freq"))?.toLongOrNull()?.takeIf { it > 0 } ?: continue
                ids.forEach { freqs[it] = f; group[it] = p.name }
            }
            for (id in possible) if (id !in freqs) read(File(root, "cpu$id/cpufreq/cpuinfo_max_freq"))?.toLongOrNull()?.takeIf { it > 0 }?.let { freqs[id] = it }
            val parts = mutableMapOf<Int, Int>()
            var id: Int? = null
            runCatching {
                File("/proc/cpuinfo").forEachLine { line ->
                    val value = line.substringAfter(':', "").trim()
                    when (line.substringBefore(':').trim()) {
                        "processor" -> id = value.toIntOrNull()
                        "CPU part" -> value.removePrefix("0x").toIntOrNull(16)?.let { part -> id?.let { parts[it] = part } }
                    }
                }
            }
            val ids = freqs.keys.filter { it in possible }
            RvcDefaultPin.legacyBig(freqs.filterKeys { it in possible }, RvcDefaultPin.fillParts(ids, parts, group).filterKeys { it in possible }, littleParts)
                .takeIf { it.size >= 2 }.orEmpty()
        }.getOrDefault(emptyList())

        /** 无测速配置时「推理绑大核」用的大核：沿用 alpha.27 的判定（[RvcDefaultPin.legacyBig]），只取本线程允许的核心 */
        fun legacyBigCores(layout: CpuTopology): List<Int> = runCatching {
            val freqs = children(File("/sys/devices/system/cpu")).filter { it.name.matches(Regex("cpu\\d+")) }.mapNotNull { d ->
                val f = read(File(d, "cpufreq/cpuinfo_max_freq"))?.toLongOrNull() ?: return@mapNotNull null
                d.name.removePrefix("cpu").toInt() to f
            }.toMap()
            val parts = mutableMapOf<Int, Int>()
            var id: Int? = null
            runCatching {
                File("/proc/cpuinfo").forEachLine { line ->
                    val value = line.substringAfter(':', "").trim()
                    when (line.substringBefore(':').trim()) {
                        "processor" -> id = value.toIntOrNull()
                        "CPU part" -> value.removePrefix("0x").toIntOrNull(16)?.let { part -> id?.let { parts[it] = part } }
                    }
                }
            }
            RvcDefaultPin.legacyBig(freqs, parts, littleParts).filter { it in layout.allowed }.takeIf { it.size >= 2 }.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun mask(tid: Int) = mask(taskDir, tid)
    /** [target] = 建池时创建线程实际绑上的核（目标核被暂停时是目标的子集，fb-0612-timbre）；[full] = 配置的目标核 */
    private data class Helper(val tag: String, val stage: String, val target: Set<Int>, val born: Long?, val owner: WeakReference<Any>, val full: Set<Int> = target)
    /** 辅助线程掩码在「实际绑上的核」与「配置的目标核」之间都算对（ORT 线程按配置的目标核自己设亲和性） */
    private fun fits(actual: Set<Int>?, applied: Set<Int>, full: Set<Int>) = actual == applied || actual == full ||
        (actual != null && full.containsAll(actual) && actual.containsAll(applied))
    private val helpers = ConcurrentHashMap<Int, Helper>()
    private val active = ConcurrentHashMap<Int, Pair<String, Set<Int>?>>()
    private val exited = Object()
    @Volatile var stageTids: List<Int> = emptyList()
        private set
    val layout by lazy { topology() }
    private var requested = CpuPolicy.SYSTEM
    private var effective = CpuPolicy.SYSTEM
    private var inspectSystemPools = false
    @Volatile private var partialSystemPools = false
    private var featureMask: Set<Int> = emptySet()
    private var synthMask: Set<Int> = emptySet()
    @Volatile private var started = false
    @Volatile private var issue: String? = null

    private fun fail(message: String) {
        if (issue == null) {
            issue = message
            L.w("RVC_AFFINITY rejected=$requested reason=$message")
        }
    }

    /** [cores] 只配 FAST：无测速配置时的默认「推理绑大核」（alpha.27 行为），两段及其辅助线程都限定在这些核上，而不是拓扑推出的 fast 层 */
    fun configure(policy: CpuPolicy, inspectSystem: Boolean = false, cores: List<Int>? = null): Boolean {
        check(!started || policy == requested) { "Release the existing RVC workers before changing CPU policy" }
        requested = policy
        inspectSystemPools = inspectSystem
        val big = cores?.takeIf { policy == CpuPolicy.FAST }?.sorted()
        val supported = if (big != null) big.size >= 2 && layout.allowed.containsAll(big) else layout.supports(policy)
        effective = if (policy == CpuPolicy.SYSTEM || supported && NeonVocoder.available()) policy else CpuPolicy.SYSTEM
        val (f, s) = if (big != null && effective == CpuPolicy.FAST) big to big else layout.pools(effective)
        featureMask = f.toSet()
        synthMask = s.toSet()
        if (effective != requested) fail("topology or affinity JNI unavailable")
        L.i("RVC_AFFINITY requested=$requested${if (big != null) "(default-big)" else ""} effective=$effective allowed=${layout.allowed} fast=${layout.fast} feature=$f synth=$s capacityBudget=${layout.capacityBudget}")
        return effective == requested
    }

    fun <T> featureWorker(work: () -> T): T = stage("feat", featureMask, true, work)
    fun <T> synthWorker(work: () -> T): T = stage("syn", synthMask, true, work)

    private fun <T> stage(name: String, target: Set<Int>, persistent: Boolean, work: () -> T): T {
        started = true
        val tid = Process.myTid()
        fun observe(actual: Set<Int>?) {
            if (persistent) synchronized(exited) {
                active[tid] = name to actual
                stageTids = active.keys.filter { it > 0 }.sorted()
            }
            L.i("RVC_AFFINITY stage=$name persistent=$persistent tid=$tid mask=$actual")
        }
        try {
            if (effective == CpuPolicy.SYSTEM) {
                observe(mask(tid))
                return work()
            }
            return AffinityScope.run(target, { runCatching { nGet()?.toSet() }.getOrNull() },
                { runCatching { nSet(it.toIntArray()) }.getOrDefault(false) }, ::observe, ::fail, work) { original, actual ->
                    L.i("RVC_AFFINITY restore stage=$name tid=$tid expected=$original actual=$actual")
                }
        } finally {
            if (persistent) synchronized(exited) {
                active.remove(tid)
                stageTids = active.keys.filter { it > 0 }.sorted()
                exited.notifyAll()
            }
        }
    }

    fun <T : Any> featurePool(threads: Int, create: () -> T): T = pool("feat", featureMask, threads, create)
    fun <T : Any> synthPool(threads: Int, create: () -> T): T = pool("syn", synthMask, threads, create)
    fun ortWorkers(feature: Boolean, threads: Int) =
        micmask.core.ortWorkerAffinity(effective, if (feature) featureMask else synthMask, threads)

    // A new pthread inherits its creator's affinity and Linux comm. The unique short comm
    // identifies only this constructor's children. A library that renames them cannot pass
    // the pinned trial without independent proof; the unrestricted SYSTEM route always works.
    private fun <T : Any> pool(name: String, target: Set<Int>, threads: Int, create: () -> T): T {
        started = true
        if (effective == CpuPolicy.SYSTEM && !inspectSystemPools) return create()
        val tag = "mm-${sequence.incrementAndGet().toUInt().toString(36)}-$name"
        return isolated(tag) {
            stage(name, target, false) {
                val result = create()
                val owner = WeakReference<Any>(result)
                val own = Process.myTid()
                // fb-0612-timbre：目标核有被暂停的，AffinityScope 只绑了交集 → 辅助线程继承的是交集
                val applied = if (effective == CpuPolicy.SYSTEM) target else mask(own)?.takeIf { it.isNotEmpty() && target.containsAll(it) } ?: target
                val children = children(taskDir).mapNotNull { dir ->
                    val tid = dir.name.toIntOrNull() ?: return@mapNotNull null
                    if (tid == own || read(File(dir, "comm")) != tag) return@mapNotNull null
                    helpers[tid] = Helper(tag, name, applied, born(dir), owner, target)
                    tid to mask(tid)
                }
                L.i("RVC_AFFINITY pool=$name tag=$tag expectedHelpers=${threads - 1} observed=$children")
                if (effective == CpuPolicy.SYSTEM) {
                    if (children.size < threads - 1 || children.any { it.second == null }) partialSystemPools = true
                } else if (children.size < threads - 1 || children.any { !fits(it.second, applied, target) }) {
                    fail("pool $name expected ${threads - 1} inherited helpers at $applied, observed $children")
                }
                result
            }
        }
    }

    private fun <T> isolated(tag: String, work: () -> T): T {
        val task = FutureTask(work)
        Thread(task, tag).start()
        return awaitNativeWork { task.get() }
    }

    private fun liveHelpers(): Map<Int, Helper> {
        val unknown = mutableSetOf<Int>()
        for ((tid, helper) in helpers) {
            val task = File(taskDir, tid.toString())
            val start = born(task)
            if (runCatching { task.exists() }.getOrNull() == false || start != null && helper.born != null && start != helper.born) {
                // The original worker exited. The kernel may have reused its numeric TID.
                helpers.remove(tid, helper)
            } else if (read(File(task, "comm")) != helper.tag && (start == null || helper.born == null)) {
                // Do not report retirement of a surviving TID whose identity we can no longer inspect.
                unknown += tid
                if (effective == CpuPolicy.SYSTEM) partialSystemPools = true
                else fail("pool ${helper.stage} tid=$tid no longer identifiable")
            }
        }
        return if (unknown.isEmpty()) helpers else helpers.filterKeys { it !in unknown }
    }

    /** Control thread only. Other candidates and the idle full-graph fallback can be alive at the same time. */
    fun helperTids(vararg pools: Any?): List<Int> = liveHelpers().filterValues { helper ->
        val owner = helper.owner.get()
        owner != null && pools.any { it === owner }
    }.keys.sorted()

    /** This check runs on the control thread, outside the real-time audio path. */
    fun verified(): Boolean {
        if (effective == CpuPolicy.SYSTEM) return issue == null
        for ((tid, helper) in liveHelpers()) {
            val actual = mask(tid)
            if (!fits(actual, helper.target, helper.full)) fail("pool ${helper.stage} tid=$tid mask=$actual expected=${helper.target}")
        }
        for ((tid, observed) in active) {
            val actual = mask(tid)
            if (actual != observed.second) fail("stage ${observed.first} tid=$tid mask=$actual expected=${observed.second}")
        }
        return issue == null
    }

    fun report(): String {
        val ok = verified()
        val workers = liveHelpers().entries.sortedBy { it.key }.joinToString("/") { (tid, owner) ->
            "${owner.stage}@$tid=${mask(tid)}"
        }
        val stages = active.entries.sortedBy { it.key }.joinToString("/") { (tid, worker) ->
            "${worker.first}@$tid=${mask(tid)}"
        }
        val native = when {
            effective != CpuPolicy.SYSTEM -> "[$workers]"
            !inspectSystemPools -> "untracked(system)"
            partialSystemPools -> "partial(system)[$workers]"
            else -> "observed(system)[$workers]"
        }
        return "policy=$requested effective=$effective verified=$ok activeStages=[$stages] helpers=$native issue=${issue ?: "none"}"
    }

    /** Called after both executors exit and ORT / NEON sessions have been closed. */
    fun verifyReleased(): Boolean {
        // The executor signals termination just before its enclosing thread's finally restores the mask.
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        awaitNativeWork { synchronized(exited) {
            while (active.isNotEmpty()) {
                val left = end - System.nanoTime()
                if (left <= 0) break
                TimeUnit.NANOSECONDS.timedWait(exited, left)
            }
        } }
        liveHelpers()
        val left = helpers.keys.toList()
        val ok = left.isEmpty() && active.isEmpty()
        L.i("RVC_AFFINITY released=$ok helpersLeft=$left active=${active.keys} issue=${issue ?: "none"}")
        return ok
    }
}
