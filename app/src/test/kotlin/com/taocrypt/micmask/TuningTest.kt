package com.taocrypt.micmask

import micmask.core.CpuPolicy
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CancellationException

class TuningTest {
    @org.junit.Test fun skipsOnlyLongerSplitsThatCannotWin() {
        val short = RvcGraphScreen("short", 162, 300, 166)
        val wide = RvcGraphScreen("wide", 233, 500)
        check(RvcGraphScreen.shorterGraphQualifies(listOf(short), 500, 187, serial = false))
        check(RvcGraphScreen.choose(listOf(short, wide.copy(neonMs = 1)), 187, false, true, false) == short)
        check(!RvcGraphScreen.shorterGraphQualifies(listOf(short), 300, 187, serial = false))
        check(!RvcGraphScreen.shorterGraphQualifies(listOf(short), 500, 187, serial = true))
        check(!RvcGraphScreen.shorterGraphQualifies(listOf(short), 500, 241, serial = false))
        check(!RvcGraphScreen.shorterGraphQualifies(listOf(short), 500, 0, serial = false))
        check(RvcGraphScreen.shorterGraphQualifies(listOf(short.copy(ortMs = 340, neonMs = 220)), 500, 187, serial = false))
    }

    @org.junit.Test fun verifiesTuning() {
        val normal = "atri48_stream_qdq.onnx"
        val long = "atri48_stream_b50_qdq.onnx"
        val models = listOf(normal, long, "atri48_stream_fp32.onnx", "atri48_stream_compat.onnx")
        val anchors = RvcTuning.anchors(models, true, 8)
        check(anchors.size <= 10)
        for (ms in listOf(250, 300, 500))
            check(anchors.filter { it.blockMs == ms }.map { it.backend }.toSet() == setOf("ORT", "NEON"))
        check(anchors.all { it.placement == CpuPolicy.SYSTEM })
        check(RvcTuning.anchors(listOf(normal), false, 1).all { it.featThreads == 1 && it.synThreads == 1 && it.backend == "ORT" })
        check(RvcTuning.anchors(listOf("voice_compat.onnx"), true, 6).all { it.backend == "ORT" })
        val base = anchors.first { it.backend == "ORT" && it.blockMs == 300 }
        // The longer full graph wins the ORT-only screen, while the shorter split graph meets its own budget.
        val shortGraph = RvcGraphScreen(normal, 350, 300)
        val longGraph = RvcGraphScreen(long, 375, 500, 290)
        fun picked(short: RvcGraphScreen, serial: Boolean = false) =
            RvcGraphScreen.choose(listOf(short, longGraph), 120L, serial, autoTier = true, forceNeon = false)
        check(picked(shortGraph) == longGraph)
        val shortSplit = shortGraph.copy(neonMs = 220)
        check(picked(shortSplit) == shortSplit && picked(shortSplit, serial = true) == longGraph)
        check(shortGraph.copy(neonMs = 345).synthMs(false) == 350L)
        check(shortGraph.copy(neonMs = 345).synthMs(true) == 345L)
        // Reuse a confirmed backend only at the block length that was measured.
        val ortPick = RvcGraphScreen.fromCache(normal, "135|ORT", 300)
        val neonPick = RvcGraphScreen.fromCache(normal, "180|NEON", 300)
        check(RvcGraphScreen.liveBackend(0, ortPick, 300) == "ORT")
        check(RvcGraphScreen.liveBackend(0, neonPick, 300) == "NEON")
        check(RvcGraphScreen.liveBackend(0, neonPick, 500) == "ORT")
        for (raw in listOf("135", "135|broken", "invalid")) {
            val legacy = RvcGraphScreen.fromCache(normal, raw, 300)
            check(RvcGraphScreen.liveBackend(0, legacy, 300) == "ORT")
            check(RvcGraphScreen.liveBackend(2, legacy, 300) == "NEON")
        }
        val quick = RvcQuick(120, 180)
        check(quick.load(base) == 0.6 && quick.load(base.copy(serial = true)) == 1.0)
        val probes = anchors.associateWith { quick }
        val withCapacity = RvcTuning.alternatives(probes, 8, 4, 3 to 5, capacityBudget = 6)
        check(withCapacity.size <= 10 && withCapacity.distinct().size == withCapacity.size)
        check(withCapacity.any { it.blockMs == 300 && it.featThreads == 2 && it.synThreads == 4 && it.placement == CpuPolicy.SYSTEM && !it.serial })
        check(RvcTuning.alternatives(probes, 8, 4, 3 to 5, 8) == RvcTuning.alternatives(probes, 8, 4, 3 to 5))
        val restricted = RvcTuning.alternatives(probes, 3, 0, null)
        check(restricted.all { it.placement == CpuPolicy.SYSTEM && it.featThreads <= 3 && it.synThreads <= 3 })
        val extra = RvcTuning.alternatives(probes, 8, 4, 3 to 5)
        check(extra.size <= 10 && extra.any { it.serial } && extra.any { it.placement == CpuPolicy.FAST })
        check(extra.filter { it.placement == CpuPolicy.STAGED }.all { it.featThreads == 3 && it.synThreads == 5 })
        val compact = extra.filter { it.placement == CpuPolicy.SYSTEM && !it.serial }.map { it.featThreads to it.synThreads }
        check(2 to 3 in compact && 3 to 2 in compact)
        for ((sample, expected) in listOf(RvcQuick(400, 100) to (4 to 1), RvcQuick(100, 400) to (1 to 4))) {
            val skewed = RvcTuning.alternatives(anchors.associateWith { sample }, 8, 4, 3 to 5)
            check(skewed.size <= 10 && skewed.any { it.placement == CpuPolicy.SYSTEM && !it.serial && it.featThreads to it.synThreads == expected })
        }
        val finalists = RvcTuning.finalists(probes + extra.associateWith { RvcQuick(210, 220) }, 8)
        check(finalists.size == 5 && finalists.toSet().size == 5)
        check(finalists.any { it.backend == "ORT" && it.placement == CpuPolicy.SYSTEM && !it.serial })
        check(finalists.map { it.backend }.distinct().size == 2)
        check(finalists.any { it.blockMs == 250 } && finalists.any { it.blockMs == 500 })
        check(finalists.any { it.placement == CpuPolicy.SYSTEM && !it.serial && it.featThreads + it.synThreads == 5 })
        // Synthetic timings keep both a short-block option and a compact long-block option in the replay.
        val phone = RvcTuning.anchors(listOf(normal, long), true, 8).associateWith { p ->
            when (p.blockMs to p.backend) {
                250 to "ORT" -> RvcQuick(105, 100)
                250 to "NEON" -> RvcQuick(105, 140)
                300 to "ORT" -> RvcQuick(140, 100)
                300 to "NEON" -> RvcQuick(115, 135)
                500 to "ORT" -> RvcQuick(115, 160)
                500 to "NEON" -> RvcQuick(110, 215)
                else -> error("unexpected phone candidate")
            }
        }
        val phoneExtras = RvcTuning.alternatives(phone, 8, 4, 4 to 4)
        val phoneOrt = phoneExtras.filter { it.placement == CpuPolicy.SYSTEM && !it.serial && it.backend == "ORT" }
        check(phoneOrt.filter { it.blockMs == 250 }.map { it.featThreads to it.synThreads }.toSet() == setOf(3 to 2, 2 to 3))
        val widestCompact = phoneOrt.single { it.blockMs == 500 }
        check(widestCompact.featThreads to widestCompact.synThreads == 2 to 3)
        val phoneReplay = RvcTuning.finalists(phone + phoneExtras.associateWith { RvcQuick(220, 250) }, 8)
        check(widestCompact in phoneReplay && phoneReplay.any { it.blockMs == 250 && it in phoneOrt })
        check(phoneReplay.any { it.blockMs == 300 && it.backend == "NEON" })
        check(RvcTuning.finalists(phone, 8).map { it.blockMs }.containsAll(listOf(250, 500)))
        val longFirst = RvcTuning.finalists(probes.mapValues { (p, _) -> if (p.blockMs == 500) quick else RvcQuick(410, 400) }, 8)
        check(longFirst.first().blockMs == 500 && longFirst.any { it.blockMs == 300 && it.backend == "NEON" })
        val placements = listOf(base, base.copy(featThreads = 2), base.copy(placement = CpuPolicy.STAGED),
            base.copy(placement = CpuPolicy.FAST), base.copy(serial = true), base.copy(serial = true, placement = CpuPolicy.FAST))
        val varied = RvcTuning.finalists(placements.associateWith { RvcQuick(90, 100) }, 8)
        check(varied.map { it.placement }.toSet() == CpuPolicy.values().toSet() && varied.any { it.serial })

        fun good(p: RvcProfile, lag: Long = 90) = RvcReplay(24, 24, 24L * p.blockMs, lag / 2, lag, 40, 0, 0, "simulated",
            23L * p.blockMs, pendingAtMixerP95Ms = p.blockMs + lag + 40)
        val staged = varied.first { it.placement == CpuPolicy.STAGED }
        val fastIsolated = finalists.first { it.placement == CpuPolicy.SYSTEM }
        check(RvcTuning.winner(mapOf(staged to good(staged), fastIsolated to good(fastIsolated, 5).copy(underruns = 1))) == staged)
        val r = good(base)
        check(r.throughput(base.blockMs) == 1.0)
        for (bad in listOf(r.copy(outputBlocks = 23), r.copy(drops = 1), r.copy(underruns = 1),
                r.copy(elapsedMs = 10_000), r.copy(elapsedMs = 3_000, outputSpanMs = 2_900),
                r.copy(elapsedMs = 7_400, outputSpanMs = 7_300), r.copy(blocks = 2, outputBlocks = 2)))
            check(RvcTuning.winner(mapOf(base to bad)) == null)
        check(runCatching { r.copy(lagP50Ms = 150) }.isFailure && runCatching { RvcQuick(0, 5) }.isFailure)
        val slowTail = base.copy(synThreads = 2)
        check(RvcTuning.winner(mapOf(base to good(base, 250), slowTail to good(slowTail, 100))) == slowTail)
        val underTarget = r.copy(lagP95Ms = 800, queueP95Ms = 800, pendingAtMixerP95Ms = 1499)
        val atTarget = r.copy(lagP95Ms = 100, queueP95Ms = 50, pendingAtMixerP95Ms = 1500)
        val aboveTarget = r.copy(pendingAtMixerP95Ms = 1550)
        check(underTarget.meetsMixerTarget() && !atTarget.meetsMixerTarget() && !aboveTarget.meetsMixerTarget())
        // The paired clock measurement wins even when adding the unrelated stage percentiles reverses the order.
        check(RvcTuning.winner(mapOf(base to atTarget, slowTail to underTarget)) == slowTail)
        check(RvcTuning.winner(mapOf(base to atTarget, slowTail to aboveTarget)) == base)
        check(RvcTuning.winner(mapOf(base to atTarget, slowTail to underTarget.copy(underruns = 1))) == base)
        check(RvcTuning.winner(mapOf(base to r.copy(pendingAtMixerP95Ms = null))) == null)
        check(runCatching { r.copy(pendingAtMixerP95Ms = 0) }.isFailure)
        check(RvcTuning.winner(mapOf(base to r.copy(pendingAtMixerP95Ms = r.blocks.toLong() * base.blockMs + 1))) == null)

        val log = mutableListOf<String>()
        val measured = RvcTuning.run(RvcTuning.anchors(listOf(normal), true, 4), 4, 0, null,
            quickTrial = { p ->
                if (p.blockMs != 500) throw RvcBlockMismatch(500) // Imported as standard, actually a 500 ms graph.
                if (p.backend == "NEON") throw UnsatisfiedLinkError("mock unsupported")
                RvcQuick(70, 110)
            },
            replayTrial = { p -> if (p.serial) error("mock synthesis failure") else good(p) }, cancelled = { false }, log = { log += it })
        check(RvcTuning.winner(measured.replay)?.let { it.blockMs == 500 && it.backend == "ORT" } == true)
        check(log.any { "UnsatisfiedLinkError" in it } && log.any { "mock synthesis failure" in it })
        val noReplay = RvcTuning.run(anchors, 8, 4, 3 to 5,
            quickTrial = { quick }, replayTrial = { error("invalid output") }, cancelled = { false }, log = {})
        check(noReplay.quickCount > 0 && RvcTuning.winner(noReplay.replay) == null)
        var started = 0
        check(runCatching {
            RvcTuning.run(anchors, 8, 0, null, quickTrial = { started++; quick }, replayTrial = { error("cancelled before replay") },
                cancelled = { started > 0 }, log = {})
        }.exceptionOrNull() is CancellationException && started == 1)
        started = 0
        check(runCatching {
            RvcTuning.run(anchors, 8, 0, null, quickTrial = { started++; throw CancellationException("mock cleanup failure") },
                replayTrial = { error("aborted before replay") }, cancelled = { false }, log = {})
        }.exceptionOrNull() is CancellationException && started == 1)

        val dir = Files.createTempDirectory("micmask-tuning-check").toFile()
        val model = dir.resolve("voice.onnx")
        model.writeText("fixture")
        val files = mapOf(normal to model)
        val env = listOf("os1", "apk1", "ort1", "fp16", "cores1")
        val key = RvcProfileCache.key(env, files, "fx1")
        for (i in env.indices) {
            val changed = env.toMutableList().also { it[i] += "-new" }
            check(RvcProfileCache.key(changed, files, "fx1") != key)
        }
        check(RvcProfileCache.key(env, files, "fx2") != key)
        model.appendText("v2")
        check(RvcProfileCache.key(env, files, "fx1") != key)
        check(RvcProfileCache.read(dir, key) == null)
        val secondKey = RvcProfileCache.key(env, files, "fx2")
        fun progress(pitch: Float = 0f) = RvcProfileCache.progress(dir, key, pitch) { log += it }
        val firstQuick = mutableListOf<RvcProfile>()
        check(runCatching {
            RvcTuning.run(anchors, 8, 4, 3 to 5, quickTrial = { firstQuick += it; quick }, replayTrial = { error("early replay") },
                cancelled = { firstQuick.size == 3 }, log = {}, progress = progress())
        }.exceptionOrNull() is CancellationException)
        check(RvcProfileCache.read(dir, key) == null && progress().quick(firstQuick[0]) == quick)
        check(progress().quick(firstQuick.last()) == null) // The session changed during the final measurement.
        check(progress(pitch = 0.5f).quick(firstQuick[0]) == null && RvcProfileCache.progress(dir, secondKey, 0f) {}.quick(firstQuick[0]) == null)
        var firstReplay: RvcProfile? = null
        val nextQuick = mutableListOf<RvcProfile>()
        check(runCatching {
            RvcTuning.run(anchors, 8, 4, 3 to 5, quickTrial = { nextQuick += it; quick },
                replayTrial = { p ->
                    if (firstReplay != null) throw CancellationException("process interrupted")
                    firstReplay = p
                    good(p, 20)
                }, cancelled = { false }, log = {}, progress = progress())
        }.exceptionOrNull() is CancellationException)
        check(firstQuick.last() in nextQuick && nextQuick.none { it in firstQuick.dropLast(1) } && RvcProfileCache.read(dir, key) == null)
        val freshReplays = mutableListOf<RvcProfile>()
        val resumed = RvcTuning.run(anchors, 8, 4, 3 to 5, quickTrial = { throw AssertionError("remeasured a saved quick trial") },
            replayTrial = { p -> freshReplays += p; if (p == firstReplay) good(p, 20).copy(underruns = 1) else good(p, 400) },
            cancelled = { false }, log = { log += it }, progress = progress())
        check(firstReplay == freshReplays.last() && freshReplays.count { it == firstReplay } == 1)
        check(RvcTuning.winner(resumed.replay)?.let { it != firstReplay } == true)
        check(log.any { "resume replay" in it } && log.any { "RVC-CAL confirm" in it })
        check(RvcProfileCache.read(dir, key) == null)
        val pending = dir.resolve("rvc-profiles").resolve("$key.pending")
        val props = Properties().apply { pending.inputStream().use { load(it) } }
        val recorded = checkNotNull(firstReplay)
        check(progress().replay(recorded)?.pendingAtMixerP95Ms == good(recorded, 20).pendingAtMixerP95Ms)
        val legacyKey = "r ${recorded.encode()}"
        props.setProperty(legacyKey, props.getProperty(legacyKey).substringBeforeLast(','))
        pending.outputStream().use { props.store(it, null) }
        check(progress().replay(recorded) == null && progress().quick(firstQuick[0]) == quick)
        props.setProperty("created", "0")
        pending.outputStream().use { props.store(it, null) }
        check(progress().quick(firstQuick[0]) == null)
        pending.writeText("broken partial checkpoint")
        check(progress().replay(checkNotNull(firstReplay)) == null)
        progress().finish()
        check(!pending.exists())
        // A read-only/unavailable checkpoint directory must not discard freshly measured data.
        val blocked = RvcProfileCache.progress(model, key, 0f) { log += it }
        val plain = RvcTuning.run(listOf(base), 1, 0, null, quickTrial = { quick }, replayTrial = ::good,
            cancelled = { false }, log = {}, progress = blocked)
        check(RvcTuning.winner(plain.replay) != null && log.any { "checkpoint write failed" in it })
        RvcProfileCache.write(dir, key, base)
        check(RvcProfileCache.read(dir, key) == base)
        RvcProfileCache.write(dir, key, staged)
        check(RvcProfileCache.read(dir, key) == staged)
        val measuredStart = staged.copy(startupHoldMs = 40)
        RvcProfileCache.write(dir, key, measuredStart)
        check(RvcProfileCache.read(dir, key) == measuredStart)
        val cache = dir.resolve("rvc-profiles").resolve("$key.txt")
        for (badHold in listOf("0", "31", staged.blockMs.toString(), "broken")) {
            cache.writeText("${staged.encode()}|$badHold")
            check(RvcProfileCache.read(dir, key) == staged)
        }
        listOf("old format", "../voice.onnx|300|ORT|2|2|true|SYSTEM", "voice.onnx|300|ORT|0|2|false|FAST",
            "voice.onnx|300|other|2|2|false|FAST", "voice.onnx|250|ORT|2|2|broken|FAST", "bad".repeat(100)).forEach {
            cache.writeText(it)
            check(RvcProfileCache.read(dir, key) == null)
        }
        RvcProfileCache.forget(dir, key)
        check(RvcProfileCache.read(dir, key) == null && !cache.exists())
        progress().save(base, quick)
        RvcProfileCache.forget(dir, key)
        check(!pending.exists())
        model.delete(); cache.parentFile?.delete(); dir.delete()
        println("Tuning checks passed: joint screen, wide-hop finalist, replay ranking, faults, interruption/resume, fresh winner confirmation, cache invalidation/corruption.")
    }
}
