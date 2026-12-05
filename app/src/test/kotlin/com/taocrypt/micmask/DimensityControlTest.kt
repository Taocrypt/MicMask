package com.taocrypt.micmask

import micmask.core.CpuPolicy
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class DimensityControlTest {
    private val short = "voice_stream_qdq.onnx"
    private val wide = "voice_stream_b50_qdq.onnx"

    @Test fun unpinnedReferenceMatchesTheLiveTopologyBudget() {
        assertEquals(3 to 4, RvcTuning.systemThreads(8, 0))
        assertEquals(3 to 4, RvcTuning.systemThreads(8, 8))
        assertEquals(2 to 3, RvcTuning.systemThreads(8, 4))
        assertEquals(3 to 3, RvcTuning.systemThreads(6, 0))
        assertEquals(1 to 2, RvcTuning.systemThreads(3, 2))
        assertEquals(1 to 1, RvcTuning.systemThreads(1, 0))
    }

    @Test fun pacedControlCanWinOrLoseIndependentlyOfItsIsolatedTime() {
        val anchors = RvcTuning.anchors(listOf(short, wide), true, 8)
        val reference = RvcProfile(short, 300, "ORT", 3, 4, false, CpuPolicy.SYSTEM)
        val neon = reference.copy(backend = "NEON")
        fun run(models: List<RvcProfile>, threads: Pair<Int, Int>?, failLoad: Boolean = false, drops: Int = 0,
                failedAnchors: Boolean = false, failedNeonReplay: Boolean = false): RvcTuning.Measurements {
            val seen = mutableSetOf<RvcProfile>()
            return RvcTuning.run(models, 8, 0, null,
                quickTrial = { p ->
                    if (p == reference && failLoad) error("unavailable control")
                    if (failedAnchors && p.model == short && p != reference) error("thread-pool creation failed")
                    if (p == reference) RvcQuick(340, 120) else RvcQuick(100, 130)
                },
                replayTrial = { p ->
                    check(seen.add(p)) { "duplicated paced replay" }
                    if (p == neon && failedNeonReplay) error("actual backend failed")
                    val lost = if (p == reference) drops else 0
                    RvcReplay(24, 24 - lost, 24L * p.blockMs, 100, 180, 40, lost, 0, "simulated",
                        23L * p.blockMs, pendingAtMixerP95Ms = if (p == reference) 600L else 1100L)
                },
                cancelled = { false }, log = {}, standardOrtThreads = threads)
        }
        val controls = run(anchors, 3 to 4)
        assertTrue(reference in controls.replay)
        assertEquals(reference, RvcTuning.winner(controls.replay))
        val failed = run(anchors, 3 to 4, drops = 1)
        assertTrue(reference in failed.replay)
        assertNotEquals(reference, RvcTuning.winner(failed.replay))
        assertFalse(reference in run(anchors, 3 to 4, failLoad = true).replay)
        val existing = run(anchors, null)
        assertFalse(reference in existing.replay)
        assertEquals(existing.replay.keys + reference + neon, controls.replay.keys)
        val fallback = run(anchors, 3 to 4, failedNeonReplay = true)
        assertTrue(reference in fallback.replay && neon !in fallback.replay)
        assertEquals(reference, RvcTuning.winner(fallback.replay))
        assertEquals(reference, RvcTuning.winner(run(anchors, 3 to 4, failedAnchors = true).replay))
        assertTrue(run(RvcTuning.anchors(listOf(wide), true, 8), 3 to 4).replay.keys.all { it.blockMs == 500 })
    }

    @Test fun pairedBackendsAlwaysReplayAdjacentFreshSpeechTrials() {
        val source = RvcProfile(short, 300, "ORT", 3, 4, false, CpuPolicy.SYSTEM)
        val neon = source.copy(backend = "NEON")
        val controls = setOf(source, neon)
        val dir = Files.createTempDirectory("dimensity-pair").toFile()
        val path = dir.resolve("trial.properties")
        fun measured(p: RvcProfile, pending: Long) = RvcReplay(24, 24, 24L * p.blockMs, 100, 180, 40, 0, 0,
            "simulated", 23L * p.blockMs, pendingAtMixerP95Ms = pending)
        try {
            val progress = RvcTrialProgress(path, 0f) {}
            for (p in controls) progress.save(p, measured(p, 999))
            val observed = mutableListOf<RvcProfile>()
            val log = mutableListOf<String>()
            val result = RvcTuning.run(RvcTuning.anchors(listOf(short), true, 8), 8, 0, null,
                quickTrial = { RvcQuick(140, 160) },
                replayTrial = { p -> observed += p; measured(p, 750) }, cancelled = { false }, log = { log += it },
                progress = progress, standardOrtThreads = 3 to 4)
            assertEquals(controls, observed.takeLast(2).toSet())
            assertEquals(2, observed.count { it in controls })
            assertTrue(controls.all { result.replay.getValue(it).pendingAtMixerP95Ms == 750L })
            assertTrue(log.any { it.startsWith("RVC-CAL standard-pair end measured=true") })
        } finally {
            path.delete()
            dir.delete()
        }
    }

    @Test fun measuredNativeHopOverridesImportedFilename() {
        val anchors = RvcTuning.anchors(listOf(short, wide), true, 8)
        val observed = mutableListOf<RvcProfile>()
        val result = RvcTuning.run(anchors, 8, 0, null, quickTrial = { p ->
            observed += p
            val nativeHop = if (p.model == short) 500 else 300
            if (p.blockMs != nativeHop && !(p.blockMs == 250 && nativeHop == 300)) throw RvcBlockMismatch(nativeHop)
            RvcQuick(150, 160)
        }, replayTrial = { p ->
            RvcReplay(24, 24, 24L * p.blockMs, 100, 180, 40, 0, 0, "simulated",
                23L * p.blockMs, pendingAtMixerP95Ms = 1000)
        }, cancelled = { false }, log = {}, standardOrtThreads = 3 to 4)
        assertTrue(RvcProfile(wide, 300, "ORT", 3, 4, false, CpuPolicy.SYSTEM) in result.replay)
        assertFalse(RvcProfile(short, 300, "ORT", 3, 4, false, CpuPolicy.SYSTEM) in observed)
    }

    @Test fun provisionalCacheSeparatesPolicyAndPacedRecordsSeparatePlacements() {
        val pr3 = RvcGraphScreen.cacheVersion(true, true, emptyList())
        val a27 = RvcGraphScreen.cacheVersion(true, false, emptyList())
        val pinned = RvcGraphScreen.cacheVersion(true, false, listOf(6, 3))
        assertEquals(4, setOf("v4", pr3, a27, pinned).size)
        assertEquals(pinned, RvcGraphScreen.cacheVersion(true, false, listOf(3, 6)))
        assertNotEquals(pinned, RvcGraphScreen.cacheVersion(true, false, listOf(5, 6)))
        assertEquals("v4", RvcGraphScreen.cacheVersion(false, true, emptyList()))
        assertEquals("v4", RvcGraphScreen.cacheVersion(false, false, listOf(3, 6)))

        val dir = Files.createTempDirectory("dimensity-progress").toFile()
        val path = dir.resolve("trial.properties")
        try {
            val progress = RvcTrialProgress(path, 0f) {}
            val sys = RvcProfile(short, 300, "ORT", 3, 4, false, CpuPolicy.SYSTEM)
            val observation = RvcQuick(100, 140)
            progress.save(sys, observation)
            assertEquals(observation, progress.quick(sys))
            assertNull(progress.quick(sys.copy(placement = CpuPolicy.STAGED)))
            assertNull(progress.quick(sys.copy(backend = "NEON")))
        } finally {
            path.delete()
            dir.delete()
        }
    }

    @Test fun rememberedDownshiftOnlyResumesWhereItWasMeasured() {
        val pr3 = RvcGraphScreen.cacheVersion(true, true, emptyList())
        val a27 = RvcGraphScreen.cacheVersion(true, false, emptyList())
        for ((before, after) in listOf(pr3 to a27, a27 to pr3)) {
            val kept = RvcSessionTier(short, wide, 500, before)
            assertTrue(kept.applies(short, 0, false, false, true, before))
            assertFalse(kept.applies(short, 0, false, false, true, after))
            assertFalse(kept.applies(short, 0, false, false, false, before))
            assertFalse(kept.applies(short, 0, true, false, true, before))
            assertFalse(kept.applies(wide, 0, false, false, true, before))
        }
        val unscoped = RvcSessionTier(short, wide, 500)
        assertTrue(unscoped.applies(short, 0, false, false, true))
        assertFalse(unscoped.applies(short, 0, false, false, true, pr3))
    }

    @Test fun requestedFcpeTracksMissingInstalledAndReplacedModelOnlyOnMediaTek() {
        val dir = Files.createTempDirectory("dimensity-pitch").toFile()
        val fcpe = dir.resolve(ModelStore.FCPE)
        fun key(mediaTek: Boolean, requested: Boolean) = RvcGraphScreen.modelIdentity(listOf(short), mediaTek, requested) {
            dir.resolve(it).takeIf { f -> f.isFile }
        }
        try {
            val legacy = listOf(short, ModelStore.HUBERT, ModelStore.RMVPE, ModelStore.LIVE_INDEX).joinToString(",") { "$it:-" }
            val missing = key(true, true)
            assertEquals("$legacy,${ModelStore.FCPE}:-", missing)
            fcpe.writeBytes(byteArrayOf(1, 2))
            Files.setLastModifiedTime(fcpe.toPath(), java.nio.file.attribute.FileTime.fromMillis(1_600_000_000_000L))
            val installed = key(true, true)
            assertNotEquals(missing, installed)
            fcpe.writeBytes(byteArrayOf(2, 1))
            Files.setLastModifiedTime(fcpe.toPath(), java.nio.file.attribute.FileTime.fromMillis(1_600_000_010_000L))
            assertNotEquals(installed, key(true, true))
            assertEquals(legacy, key(false, true))
            assertEquals(legacy, key(true, false))
            assertEquals(legacy, key(false, false))
        } finally {
            fcpe.delete()
            dir.delete()
        }
    }

    @Test fun retainedTierChecksLoadedFeatureWeightsAndRetrievalWork() {
        val dir = Files.createTempDirectory("dimensity-voice").toFile()
        val features = listOf(ModelStore.HUBERT, ModelStore.RMVPE, ModelStore.FCPE).map { dir.resolve(it) }
        fun identity() = RvcGraphScreen.modelIdentity(listOf(short), true, true) { dir.resolve(it).takeIf { f -> f.isFile } }
        fun scope(snapshot: String, index: Float) = RvcSessionTier.settingsFor(snapshot, "pr3", index)
        try {
            for (f in features) f.writeBytes(byteArrayOf(1))
            for (f in features) {
                val original = identity()
                val kept = RvcSessionTier(short, wide, 500, scope(original, .3f))
                f.appendBytes(byteArrayOf(2))
                assertTrue(kept.applies(short, 0, false, false, true, scope(original, .5f)))
                assertFalse(kept.applies(short, 0, false, false, true, scope(original, 0f)))
                assertFalse(kept.applies(short, 0, false, false, true, scope(identity(), .3f)))
            }
        } finally {
            features.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun oldTrialCannotPublishAResultForPendingNewSettings() {
        val models = "voice-A|features-A"
        var backend = "auto"
        var index = .3f
        fun current(loaded: String) = RvcSessionTier.settingsFor(loaded, backend, index)
        var active = RvcSessionTier.Loaded(models, current(models))
        val published = mutableListOf<RvcSessionTier>()
        fun finishOldTrial() { active.remember(short, wide, 500, ::current)?.let(published::add) }
        finishOldTrial()
        backend = "ORT"
        val preparing = RvcSessionTier.Loaded(models, current(models))
        finishOldTrial()
        assertEquals(1, published.size)
        assertFalse(published.single().applies(short, 0, false, false, true, preparing.settings))
        active = preparing
        finishOldTrial()
        assertEquals(2, published.size)
        assertTrue(published.last().applies(short, 0, false, false, true, preparing.settings))
        index = 0f
        finishOldTrial()
        assertEquals(2, published.size)
    }

    @Test fun nativePairSurvivesTheMultiGraphAnchorLimit() {
        val d8 = "voice_stream_d8.onnx"
        val models = listOf(short, wide, "voice_stream_fp32.onnx", d8, "voice_stream_compat.onnx")
        val anchors = RvcTuning.anchors(models, true, 8)
        assertEquals(10, anchors.size)
        assertTrue(anchors.any { it.model == d8 && it.blockMs == 300 && it.backend == "ORT" })
        assertFalse(anchors.any { it.model == d8 && it.backend == "NEON" })
        val result = RvcTuning.run(anchors, 8, 0, null, quickTrial = { p ->
            if (p.model == d8 && p.blockMs == 300) RvcQuick(90, 100) else RvcQuick(520, 580)
        }, replayTrial = { p ->
            RvcReplay(24, 24, 24L * p.blockMs, 100, 180, 40, 0, 0, "simulated",
                23L * p.blockMs, pendingAtMixerP95Ms = 800)
        }, cancelled = { false }, log = {}, standardOrtThreads = 3 to 4)
        val ort = RvcProfile(d8, 300, "ORT", 3, 4, false, CpuPolicy.SYSTEM)
        assertTrue(result.replay.keys.containsAll(listOf(ort, ort.copy(backend = "NEON"))))
    }
}
