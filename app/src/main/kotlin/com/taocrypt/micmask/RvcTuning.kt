package com.taocrypt.micmask

import micmask.core.CpuPolicy
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

data class RvcProfile @JvmOverloads constructor(
    val model: String,
    val blockMs: Int,
    val backend: String,
    val featThreads: Int,
    val synThreads: Int,
    val serial: Boolean,
    val placement: CpuPolicy,
    val startupHoldMs: Int? = null,
) {
    init {
        require(model.matches(Regex("[A-Za-z0-9_-]+\\.onnx")))
        require(blockMs in listOf(250, 300, 500) && backend in listOf("ORT", "NEON"))
        require(featThreads in 1..8 && synThreads in 1..8)
        require(startupHoldMs == null || (startupHoldMs in 20 until blockMs && startupHoldMs % 10 == 0))
    }

    fun label() = "$model ${blockMs}ms $backend ${featThreads}/$synThreads ${if (serial) "serial" else "parallel"} $placement"

    internal fun encode() = listOfNotNull(model, blockMs, backend, featThreads, synThreads, serial, placement.name, startupHoldMs).joinToString("|")
}

data class RvcQuick(val featMs: Long, val synMs: Long) {
    init { require(featMs > 0 && synMs > 0) }

    fun load(profile: RvcProfile): Double {
        val work = if (profile.serial) featMs.toDouble() + synMs else maxOf(featMs, synMs).toDouble()
        return work / profile.blockMs
    }
}

/** Provisional graph screen, before any saved paced-replay profile exists. */
internal data class RvcGraphScreen(val name: String, val ortMs: Long, val blockMs: Int, val neonMs: Long? = null,
                                   val preparedBackend: String? = null) {
    fun synthMs(forceNeon: Boolean): Long = neonMs?.takeIf { forceNeon || it * 100 < ortMs * 95 } ?: ortMs

    private fun load(featMs: Long, serial: Boolean, forceNeon: Boolean): Double {
        val synth = synthMs(forceNeon)
        return (if (serial) featMs + synth else maxOf(featMs, synth)).toDouble() / blockMs
    }

    companion object {
        fun cacheVersion(mediaTek: Boolean, pr3: Boolean, pinnedCores: List<Int>) =
            if (mediaTek) "v5-mtk/${if (pr3) "pr3" else "a27"}/pin=${pinnedCores.sorted().joinToString(",")}" else "v4"

        fun modelIdentity(graphs: List<String>, mediaTek: Boolean, fcpeRequested: Boolean, file: (String) -> File?): String {
            val names = graphs + listOf(ModelStore.HUBERT, ModelStore.RMVPE, ModelStore.LIVE_INDEX)
            val used = if (mediaTek && fcpeRequested) names + ModelStore.FCPE else names
            return used.joinToString(",") { n ->
                "$n:" + (file(n)?.let { "${it.absolutePath}/${it.length()}@${it.lastModified()}" } ?: "-")
            }
        }

        fun fromCache(name: String, timing: String, hopMs: Int): RvcGraphScreen? {
            val ortMs = timing.substringBefore('|').toLongOrNull()?.takeIf { it in 1..60_000 } ?: return null
            val backend = timing.substringAfter('|', "").takeIf { it in setOf("ORT", "NEON", "NPU") }
            return RvcGraphScreen(name, ortMs, hopMs, preparedBackend = backend)
        }

        fun liveBackend(requested: Int, cached: RvcGraphScreen?, actualHop: Int): String = when (requested) {
            2 -> "NEON"
            3 -> "NPU"
            0 -> cached?.takeIf { it.blockMs == actualHop }?.preparedBackend ?: "ORT"
            else -> "ORT"
        }

        fun shorterGraphQualifies(pool: List<RvcGraphScreen>, blockMs: Int, featMs: Long, serial: Boolean): Boolean =
            featMs > 0 && pool.any { it.blockMs in 1 until blockMs && it.load(featMs, serial, false) <= 0.8 }

        fun choose(pool: List<RvcGraphScreen>, featMs: Long, serial: Boolean, autoTier: Boolean, forceNeon: Boolean): RvcGraphScreen? {
            fun load(c: RvcGraphScreen) = c.load(featMs, serial, forceNeon)
            if (autoTier) pool.filter { load(it) <= 0.8 }.minWithOrNull(
                compareBy<RvcGraphScreen> { it.blockMs }.thenBy { it.synthMs(forceNeon) }
            )?.let { return it }
            return pool.minByOrNull(::load)
        }
    }
}

class RvcBlockMismatch(val actualMs: Int) : IllegalArgumentException("实际输出块长为 ${actualMs}ms")

data class RvcReplay(
    val blocks: Int, val outputBlocks: Int, val elapsedMs: Long,
    val lagP50Ms: Long, val lagP95Ms: Long, val queueP95Ms: Long,
    val drops: Int, val underruns: Int, val detail: String, val outputSpanMs: Long,
    val startupExperiment: String = "",
    val pendingAtMixerP95Ms: Long? = null,
    val acceptedStartupHoldMs: Int? = null,
) {
    init {
        require(blocks >= 1 && outputBlocks in 0..blocks && elapsedMs > 0)
        require(lagP50Ms >= 0 && lagP95Ms in lagP50Ms..elapsedMs && queueP95Ms in 0..elapsedMs)
        require(outputSpanMs in 0..elapsedMs && (outputBlocks < 2 || outputSpanMs > 0))
        require(drops >= 0 && underruns >= 0 && (pendingAtMixerP95Ms == null || pendingAtMixerP95Ms > 0))
    }

    fun throughput(blockMs: Int) =
        if (outputBlocks < 2 || outputSpanMs == 0L) 0.0 else (outputBlocks - 1) * blockMs.toDouble() / outputSpanMs

    fun meetsMixerTarget() = pendingAtMixerP95Ms?.let { it < RvcTuning.MIXER_TARGET_MS } == true

    // First available to last emitted excludes one source hop and includes the last inference.
    fun continuous(blockMs: Int) = blocks >= 8 && outputBlocks == blocks && drops == 0 && underruns == 0 &&
        lagP50Ms > 0 && elapsedMs in (blocks - 2L) * blockMs..(blocks + 1L) * blockMs &&
        outputSpanMs in (blocks - 2L) * blockMs..blocks.toLong() * blockMs
}

/** Bounded screen and paced replay selection. The first pass can only nominate profiles. */
object RvcTuning {
    const val MIXER_TARGET_MS = 1500L

    /** The live engine's default, unpinned thread pair, also used for its paced ORT control. */
    internal fun systemThreads(cores: Int, performanceCores: Int): Pair<Int, Int> {
        val budget = if (performanceCores in 2 until cores) performanceCores + 1 else cores
        if (budget >= LiveRvc.FEAT_THREADS + LiveRvc.SYN_THREADS) return LiveRvc.FEAT_THREADS to LiveRvc.SYN_THREADS
        val total = budget.coerceAtLeast(2)
        return total / 2 to total - total / 2
    }

    private fun balanced(n: Int): Pair<Int, Int> {
        val f = (n / 2).coerceIn(1, 8)
        return f to (n - f).coerceIn(1, 8)
    }

    private fun compactBudget(cores: Int) = (cores / 2 + 1).coerceIn(2, 16)

    fun anchors(models: List<String>, neon: Boolean, cores: Int): List<RvcProfile> {
        val (f, s) = balanced(cores)
        val all = buildList {
            for (model in models) {
                val compat = model.endsWith("_compat.onnx")
                val blocks = when {
                    compat -> listOf(300, 500, 250)
                    "_b50_" in model -> listOf(500)
                    else -> listOf(300, 250)
                }
                for (block in blocks) {
                    add(RvcProfile(model, block, "ORT", f, s, false, CpuPolicy.SYSTEM))
                    if (neon && !compat) add(RvcProfile(model, block, "NEON", f, s, false, CpuPolicy.SYSTEM))
                }
            }
        }
        // Keep each supported backend/hop in the first round, even if a voice has many graph variants.
        val byShape = all.groupBy { it.blockMs to it.backend }.values
        return (byShape.map { it.first() } + byShape.flatMap { it.drop(1) }).distinct().take(10)
    }

    private fun quickOrder(measured: Map<RvcProfile, RvcQuick>): List<RvcProfile> {
        fun load(p: RvcProfile) = measured.getValue(p).load(p)
        return measured.keys.sortedWith(compareBy<RvcProfile> { load(it) > 0.85 }
            .thenBy { if (load(it) <= 0.85) it.blockMs.toDouble() else load(it) }
            .thenBy { load(it) })
    }

    // Prefer the shorter graph's native hop to the optional 250 ms crop of that same graph.
    private fun shortNeon(order: List<RvcProfile>, widest: Int): List<RvcProfile> {
        val smaller = order.filter { it.backend == "NEON" && it.blockMs < widest }
        return smaller.filter { it.blockMs == 300 }.ifEmpty { smaller }
    }

    fun alternatives(
        measured: Map<RvcProfile, RvcQuick>, cores: Int, fast: Int, staged: Pair<Int, Int>?, capacityBudget: Int? = null,
    ): List<RvcProfile> {
        val order = quickOrder(measured)
        val best = order.firstOrNull() ?: return emptyList()
        val widest = order.maxOf { it.blockMs }
        val smallerNeon = shortNeon(order, widest)
        val second = smallerNeon.firstOrNull()?.takeIf { best !in smallerNeon }
            ?: order.firstOrNull { it.backend != best.backend } ?: order.firstOrNull { it.blockMs != best.blockMs }
        return buildList {
            val budget = compactBudget(cores)
            fun reducedThreads(p: RvcProfile, total: Int = budget): RvcProfile {
                val q = measured.getValue(p)
                val share = q.featMs / (q.featMs.toDouble() + q.synMs)
                val f = (total * share).roundToInt().coerceIn(maxOf(1, total - 8), minOf(8, total - 1))
                return p.copy(featThreads = f, synThreads = total - f)
            }
            // The widest graph can still contend with full-width pools, even when shorter graphs win the isolated screen.
            order.firstOrNull { it.blockMs == widest && it.backend == "ORT" }?.let { add(reducedThreads(it)) }
            // Measure backend cost at the same native short hop and thread split, even when the wide ORT wins the screen.
            smallerNeon.firstOrNull { it.copy(backend = "ORT") in measured }?.let {
                val reduced = reducedThreads(it)
                add(reduced)
                add(reduced.copy(backend = "ORT"))
            }
            // An odd parallel budget gives the extra worker to synthesis in every anchor.
            // Test the opposite split on the strongest eligible graph without adding workers.
            order.firstOrNull { !it.serial && it.placement == CpuPolicy.SYSTEM && it.featThreads != it.synThreads &&
                it.featThreads + it.synThreads <= cores }?.let { add(it.copy(featThreads = it.synThreads, synThreads = it.featThreads)) }
            if (capacityBudget != null && capacityBudget in 2 until cores) {
                val system = order.filter { !it.serial && it.placement == CpuPolicy.SYSTEM }
                (system.firstOrNull { it.blockMs == 300 } ?: system.firstOrNull())?.let { add(reducedThreads(it, capacityBudget.coerceAtMost(16))) }
            }
            for ((rank, p) in listOfNotNull(best, second).withIndex()) {
                val full = cores.coerceIn(1, 8)
                add(p.copy(featThreads = full, synThreads = full, serial = true))
                // Stage timings nominate a split. Replay tests it under actual contention.
                val reduced = reducedThreads(p)
                add(reduced)
                val (bf, bs) = balanced(budget)
                val alternate = if (reduced.featThreads != bf) bf else bs
                if (alternate != reduced.featThreads) add(p.copy(featThreads = alternate, synThreads = budget - alternate))
                if (fast > 0) {
                    val (ff, fs) = balanced(fast)
                    if (rank == 0 || alternate == reduced.featThreads)
                        add(p.copy(placement = CpuPolicy.FAST, featThreads = ff, synThreads = fs))
                    val n = fast.coerceAtMost(8)
                    if (rank > 0 || alternate == reduced.featThreads)
                        add(p.copy(placement = CpuPolicy.FAST, featThreads = n, synThreads = n, serial = true))
                }
                if (staged != null && staged.first > 0 && staged.second > 0)
                    add(p.copy(placement = CpuPolicy.STAGED,
                        featThreads = staged.first.coerceAtMost(8), synThreads = staged.second.coerceAtMost(8)))
            }
        }.distinct().filterNot { it in measured }.take(10)
    }

    /**
     * 「默认绑大核」基线候选：初筛最好的那组（同模型 / 块长 / 后端）改成无测速配置时实际会跑的核心分配与线程，
     * 让测出的配置至少和平时默认的一样好。[defaultPin] 为 null（天玑 / 不绑核 / 无法精确复现）时没有基线。
     */
    fun baseline(measured: Map<RvcProfile, RvcQuick>, defaultPin: RvcDefaultPin.Threads?): RvcProfile? {
        val t = defaultPin ?: return null
        val best = quickOrder(measured).firstOrNull() ?: return null
        return best.copy(placement = CpuPolicy.FAST, featThreads = t.feat, synThreads = t.syn, serial = t.serial, startupHoldMs = null)
    }

    fun finalists(measured: Map<RvcProfile, RvcQuick>, cores: Int, baseline: RvcProfile? = null): List<RvcProfile> =
        finalistsBase(measured, cores).let { l ->
            // 基线初筛通过（负载 ≤ 1）就保证进人声回放，和其他候选同条件比较；已在名单里就不重复
            if (baseline != null && baseline !in l && measured[baseline]?.let { it.load(baseline) <= 1.0 } == true) l + baseline else l
        }

    private fun finalistsBase(measured: Map<RvcProfile, RvcQuick>, cores: Int): List<RvcProfile> {
        val order = quickOrder(measured)
        val best = order.firstOrNull() ?: return emptyList()
        // Isolated stages can look fast at 250/300 ms and contend when run together.
        // Reserve the widest hop for replay, or a shorter challenger when the widest ranks first.
        val widest = order.maxOf { it.blockMs }
        val otherHop = if (best.blockMs != widest) widest else order.firstOrNull { it.blockMs < widest }?.blockMs
        val systemOrt = order.filter { it.backend == "ORT" && it.placement == CpuPolicy.SYSTEM && !it.serial }
        val chosen = linkedSetOf(best)
        val compactWide = systemOrt.firstOrNull { it.blockMs == widest && it.featThreads + it.synThreads <= compactBudget(cores) }
        (compactWide?.takeIf { otherHop == widest } ?: systemOrt.firstOrNull { it.blockMs == otherHop }
            ?: order.firstOrNull { it.blockMs == otherHop })?.let { chosen += it }
        if (chosen.none { it in systemOrt }) systemOrt.firstOrNull()?.let { chosen += it }
        val compact = order.filter { it.placement == CpuPolicy.SYSTEM && !it.serial && it.featThreads + it.synThreads <= compactBudget(cores) }
        val smallerNeon = shortNeon(order, widest)
        smallerNeon.firstOrNull { p ->
            val ort = p.copy(backend = "ORT")
            p in compact && measured.getValue(p).load(p) <= 1.0 && measured[ort]?.let { it.load(ort) <= 1.0 } == true
        }?.let { chosen += it; chosen += it.copy(backend = "ORT") }
        val compactBestHop = compact.firstOrNull { it.blockMs == best.blockMs }
        if (chosen.size < 5 && chosen.none { it in compact && it.blockMs == best.blockMs })
            (compactBestHop ?: compact.firstOrNull())?.let { chosen += it }
        while (chosen.size < minOf(5, order.size)) {
            val needShortNeon = smallerNeon.isNotEmpty() && chosen.none { it in smallerNeon }
            val remaining = if (needShortNeon) smallerNeon else order.filterNot { it in chosen }
            val withinBudget = remaining.filter { measured.getValue(it).load(it) <= 1.0 }
            // Spend the reserved backend comparison on its strongest candidate. A new placement alone
            // cannot justify a configuration already over deadline in the isolated screen.
            chosen += when {
                withinBudget.isEmpty() -> remaining.first()
                needShortNeon -> withinBudget.first()
                else -> withinBudget.maxWith(compareBy<RvcProfile> { p ->
                    chosen.none { it.backend == p.backend && it.blockMs == p.blockMs }
                }.thenBy { p ->
                    listOf(chosen.none { it.placement == p.placement }, chosen.none { it.backend == p.backend },
                        chosen.none { it.serial == p.serial }).count { it }
                }.thenByDescending { measured.getValue(it).load(it) })
            }
        }
        return chosen.toList()
    }

    fun winner(measured: Map<RvcProfile, RvcReplay>): RvcProfile? {
        val sound = measured.entries.filter { (p, r) ->
            val pending = r.pendingAtMixerP95Ms
            pending != null && pending <= r.blocks.toLong() * p.blockMs && r.continuous(p.blockMs)
        }
        return sound.minWithOrNull(compareBy<Map.Entry<RvcProfile, RvcReplay>> { it.value.pendingAtMixerP95Ms }
            .thenBy { it.value.lagP95Ms - it.value.lagP50Ms }
            .thenByDescending { it.value.throughput(it.key.blockMs) })?.key
    }

    data class Measurements(val quickCount: Int, val replay: Map<RvcProfile, RvcReplay>)

    fun run(
        anchors: List<RvcProfile>, cores: Int, fast: Int, staged: Pair<Int, Int>?,
        quickTrial: (RvcProfile) -> RvcQuick, replayTrial: (RvcProfile) -> RvcReplay,
        cancelled: () -> Boolean, log: (String) -> Unit, progress: RvcTrialProgress? = null,
        capacityBudget: Int? = null, defaultPin: RvcDefaultPin.Threads? = null,
        standardOrtThreads: Pair<Int, Int>? = null,
    ): Measurements {
        fun checkActive() { if (cancelled()) throw CancellationException("测速被新的操作终止") }
        fun <T> attempt(phase: String, p: RvcProfile, action: (RvcProfile) -> T): T? {
            checkActive()
            return try {
                action(p)
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("测速被中断")
            } catch (e: Exception) {
                log("RVC-CAL skip $phase ${p.label()} ${e.javaClass.simpleName}: ${e.message?.lineSequence()?.firstOrNull()}")
                null
            } catch (e: LinkageError) {
                log("RVC-CAL skip $phase ${p.label()} ${e.javaClass.simpleName}: ${e.message}")
                null
            }
        }
        val quick = linkedMapOf<RvcProfile, RvcQuick>()
        val attempted = mutableSetOf<RvcProfile>()
        val discovered = linkedSetOf<RvcProfile>()
        fun screen(candidates: List<RvcProfile>) {
            for (p in candidates) attempt("quick", p) {
                attempted += p
                try {
                    progress?.quick(p) ?: quickTrial(p).also { checkActive(); progress?.save(p, it) }
                } catch (e: RvcBlockMismatch) {
                    // Filenames seed the screen. Imported graphs can have a different measured hop.
                    when (e.actualMs) {
                        300 -> { discovered += p.copy(blockMs = 250); discovered += p.copy(blockMs = 300) }
                        500 -> discovered += p.copy(blockMs = 500)
                    }
                    throw e
                }
            }?.let { quick[p] = it }
        }
        screen(anchors)
        screen(discovered.filterNot { it in anchors }.take(4))
        // A short native ORT graph on the ordinary thread split can beat faster isolated trials during speech.
        val standardOrt = standardOrtThreads?.let { (feat, syn) ->
            val measured = quickOrder(quick)
            val wideOnly = discovered.filter { it.blockMs == 500 }.map { it.model }.toSet()
            // A failed wide-thread load does not rule out the same graph on the ordinary thread budget.
            (measured.filter { it.backend == "ORT" } + measured + discovered + anchors).firstOrNull {
                it.blockMs == 300 && !it.model.endsWith("_compat.onnx") && it.model !in wideOnly
            }?.copy(backend = "ORT", featThreads = feat, synThreads = syn, placement = CpuPolicy.SYSTEM, serial = false)
        }
        // 「默认绑大核」基线（非天玑、开关开、无测速配置时平时就这么跑）：先于其他备选初筛，保证不被 take(10) 挤掉
        val base = baseline(quick, defaultPin)
        if (base != null) {
            log("RVC-CAL baseline ${base.label()}（无测速配置时的默认绑大核）")
            if (base !in quick) screen(listOf(base))
        }
        screen(alternatives(quick, cores, fast, staged, capacityBudget))
        val nominated = finalists(quick, cores, base)
        if (standardOrt != null) {
            log("RVC-CAL standard-ort-control ${standardOrt.label()}")
            if (standardOrt !in attempted) screen(listOf(standardOrt))
        }
        val standardNeon = standardOrt?.takeIf { it in quick && anchors.any { p -> p.backend == "NEON" } }
            ?.copy(backend = "NEON")
        if (standardNeon != null && standardNeon !in attempted) screen(listOf(standardNeon))
        val controls = listOfNotNull(standardOrt, standardNeon).filter { it in quick }
        val paired = controls.size == 2
        // Each complete pair gets adjacent, fresh trials. Vary which backend runs first and record the order.
        val trials = if (paired) {
            val order = controls.shuffled()
            log("RVC-CAL standard-pair begin ${order.first().label()} order=${order.joinToString(",") { it.backend }}")
            nominated.filterNot { it in controls } + order
        } else (nominated + controls).distinct()
        val replay = linkedMapOf<RvcProfile, RvcReplay>()
        val restored = mutableSetOf<RvcProfile>()
        fun replayFresh(p: RvcProfile) = replayTrial(p).also { checkActive(); progress?.save(p, it) }
        for (p in trials) attempt("replay", p) {
            if (paired && p in controls) replayFresh(p)
            else progress?.replay(p)?.also { restored += p } ?: replayFresh(p)
        }?.let { replay[p] = it }
        if (paired) log("RVC-CAL standard-pair end measured=${controls.all { it in replay }} " +
            controls.joinToString(" ") { p -> "${p.backend}Continuous=${replay[p]?.continuous(p.blockMs) ?: "unmeasured"}" })
        // A restored replay can nominate a winner. Confirm it at the current device load before use.
        while (restored.isNotEmpty()) {
            val p = winner(replay)?.takeIf { restored.remove(it) } ?: break
            log("RVC-CAL confirm ${p.label()}")
            replay.remove(p)
            attempt("confirm", p, ::replayFresh)?.let { replay[p] = it }
        }
        checkActive()
        return Measurements(quick.size, replay)
    }
}

/** Only called by the calibration worker; the live engine reads completed profiles separately. */
class RvcTrialProgress internal constructor(private val file: File, pitch: Float, private val log: (String) -> Unit) {
    private val records = Properties()

    init {
        val now = System.currentTimeMillis()
        if (file.isFile && file.length() in 1..32_768) {
            runCatching { file.inputStream().use { records.load(it) } }.onFailure { records.clear() }
        }
        val created = records.getProperty("created")?.toLongOrNull()
        // Bound cross-session reuse; a clock change or different reference pitch starts a fresh screen.
        if (created == null || created !in now - 30 * 60_000L..now || records.getProperty("pitch") != pitch.toString()) {
            records.clear()
            records.setProperty("created", now.toString())
            records.setProperty("pitch", pitch.toString())
        }
    }

    internal fun quick(p: RvcProfile): RvcQuick? {
        val v = records.getProperty("q ${p.encode()}")?.split(',') ?: return null
        return runCatching { require(v.size == 2); RvcQuick(v[0].toLong(), v[1].toLong()) }.getOrNull()
            ?.also { log("RVC-CAL resume quick ${p.label()} featMs=${it.featMs} synMs=${it.synMs}") }
    }

    internal fun replay(p: RvcProfile): RvcReplay? {
        val v = records.getProperty("r ${p.encode()}")?.split(',') ?: return null
        return runCatching {
            require(v.size == 10)
            RvcReplay(v[0].toInt(), v[1].toInt(), v[2].toLong(), v[3].toLong(), v[4].toLong(),
                v[5].toLong(), v[6].toInt(), v[7].toInt(), "resumed", v[8].toLong(), pendingAtMixerP95Ms = v[9].toLong())
        }.getOrNull()?.also { log("RVC-CAL resume replay ${p.label()} lagP95Ms=${it.lagP95Ms} drops=${it.drops} underruns=${it.underruns}") }
    }

    internal fun save(p: RvcProfile, q: RvcQuick) = put("q ${p.encode()}", "${q.featMs},${q.synMs}")
    internal fun save(p: RvcProfile, r: RvcReplay) {
        val pending = r.pendingAtMixerP95Ms ?: return
        put("r ${p.encode()}", listOf(r.blocks, r.outputBlocks, r.elapsedMs, r.lagP50Ms, r.lagP95Ms,
            r.queueP95Ms, r.drops, r.underruns, r.outputSpanMs, pending).joinToString(","))
    }

    private fun put(key: String, value: String) {
        records.setProperty(key, value)
        runCatching { writeAtomic(file) { tmp -> tmp.outputStream().use { records.store(it, null) } } }
            .onFailure { log("RVC-CAL checkpoint write failed: ${it.message}") }
    }

    fun finish() {
        runCatching { Files.deleteIfExists(file.toPath()) }.onFailure { log("RVC-CAL checkpoint cleanup failed: ${it.message}") }
    }
}

private val atomicLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
private val sweptDirs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

/**
 * 原子写：先写同目录固定名「目标名.part」，写完改名覆盖目标（sidefx 修正：PR #3 原用随机名 profile-*.tmp，
 * 进程在写大模型时被杀会留下永远不清的随机名文件；固定名下次写同一目标时直接覆盖）。同一目标在进程内串行。
 */
internal fun writeAtomic(target: File, write: (File) -> Unit) {
    val path = target.absoluteFile.toPath()
    Files.createDirectories(path.parent)
    sweepAtomicLeftovers(path.parent.toFile())
    synchronized(atomicLocks.computeIfAbsent(path.toString()) { Any() }) {
        val tmp = path.resolveSibling(path.fileName.toString() + ".part")
        Files.deleteIfExists(tmp)
        Files.createFile(tmp)
        try {
            write(tmp.toFile())
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }
}

/**
 * 清掉 2.1.1-alpha.28 随机名原子写留下的 profile-*.tmp（[dir] 和其下 .ortcache），每个目录每进程只扫一次；
 * 只删 10 分钟以前的，避免碰到别的进程（App / 注入进程）正在写的旧版临时文件。返回删掉的个数。
 */
internal fun sweepAtomicLeftovers(dir: File): Int {
    if (!sweptDirs.add(dir.absolutePath)) return 0
    val old = System.currentTimeMillis() - 10 * 60_000L
    var n = 0
    for (d in listOf(dir, File(dir, ".ortcache"))) d.listFiles()?.forEach { f ->
        if (f.isFile && f.name.startsWith("profile-") && f.name.endsWith(".tmp") && f.lastModified() < old && f.delete()) n++
    }
    if (n > 0) runCatching { L.i("清理原子写遗留临时文件 $n 个（${dir.name}）") }
    return n
}

/** Keys hash small identity fields, never the model weights. Each replacement is same-filesystem atomic. */
object RvcProfileCache {
    fun key(environment: List<String>, models: Map<String, File>, settings: String): String {
        val parts = buildList {
            add("rvc-calibration-v3")
            addAll(environment)
            add(settings)
            for ((name, file) in models.toSortedMap())
                addAll(listOf(name, file.absolutePath, file.length().toString(), file.lastModified().toString()))
        }
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(':'.code.toByte())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun file(dir: File, key: String, suffix: String = "txt"): File {
        require(key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' })
        return File(File(dir, "rvc-profiles"), "$key.$suffix")
    }

    fun read(dir: File, key: String): RvcProfile? {
        val f = file(dir, key)
        return runCatching {
            if (!f.isFile || f.length() !in 1..256) return null
            val p = f.readText().split('|')
            if (p.size !in 7..8) return null
            val config = RvcProfile(p[0], p[1].toInt(), p[2], p[3].toInt(), p[4].toInt(),
                p[5].toBooleanStrict(), CpuPolicy.valueOf(p[6]))
            // A damaged optional startup measurement must not discard a valid, independently measured graph.
            val hold = p.getOrNull(7)?.toIntOrNull() ?: return config
            runCatching { config.copy(startupHoldMs = hold) }.getOrDefault(config)
        }.getOrNull()
    }

    fun progress(dir: File, key: String, pitch: Float, log: (String) -> Unit) =
        RvcTrialProgress(file(dir, key, "pending"), pitch, log)

    fun write(dir: File, key: String, p: RvcProfile) = writeAtomic(file(dir, key)) { it.writeText(p.encode()) }

    fun forget(dir: File, key: String) {
        Files.deleteIfExists(file(dir, key).toPath())
        Files.deleteIfExists(file(dir, key, "pending").toPath())
    }
}
