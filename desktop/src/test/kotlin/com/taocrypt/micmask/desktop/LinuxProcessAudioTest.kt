package com.taocrypt.micmask.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class LinuxProcessAudioTest {
    @Test
    fun parsesPulseSinkInputsWithApplicationProcessAndSinkNames() {
        val sinks = """[
          {"index":3,"name":"speakers.main"},
          {"index":9,"name":"headphones.usb"}
        ]"""
        val inputs = """[
          {"index":44,"sink":9,"corked":false,"properties":{"application.name":"Firefox","application.process.id":"1234","application.process.binary":"firefox"}},
          {"index":45,"sink":3,"corked":true,"properties":{"media.name":"Music","process.id":5678,"process.binary":"player"}},
          {"index":46,"sink":999,"properties":{"application.name":"missing sink"}},
          {"index":47,"sink":3,"properties":{"application.name":"PID-less client"}}
        ]"""

        val parsed = LinuxProcessAudio.parseSinkInputs(sinks, inputs)

        assertEquals(3, parsed.size)
        assertEquals(LinuxProcessAudio.SinkInput(44, 1234, "firefox", "Firefox", "headphones.usb", false), parsed[0])
        assertEquals(LinuxProcessAudio.SinkInput(45, 5678, "player", "Music", "speakers.main", true), parsed[1])
        assertEquals(null, parsed[2].pid)
    }

    @Test
    fun onlyCaptureSelectedProcessAndRestoreItsOriginalSinkOnClose() {
        val backend = FakeBackend(
            mutableListOf(
                row(101, 1234, "firefox", "speakers.main"),
                row(102, 5678, "player", "headphones.usb"),
            ),
        )
        val router = LinuxProcessAudio.Router(
            selectedPid = 1234, excludeSelected = false, backend = backend, ownPid = 99999,
            sinkName = "micmask_test_appcap", pollMs = 100,
        )
        router.start()
        try {
            assertTrue(await { backend.inputs.singleOrNull { it.id == 101 }?.sinkName == "micmask_test_appcap" })
            assertEquals("headphones.usb", backend.inputs.single { it.id == 102 }.sinkName)
            assertEquals(listOf("speakers.main"), backend.loopbackSinks.toList())
        } finally {
            router.close()
        }
        assertEquals("speakers.main", backend.inputs.single { it.id == 101 }.sinkName)
        assertEquals(listOf(101 to "micmask_test_appcap", 101 to "speakers.main"), backend.moves.toList())
        assertTrue(backend.removedModules.isNotEmpty())
        assertFalse(backend.removedModules.any { it == "unowned" })
    }

    @Test
    fun systemMixExcludesSelectedAndMicMaskStreamsButCapturesOtherApps() {
        val backend = FakeBackend(
            mutableListOf(
                row(201, 1234, "voice-chat", "speakers.main"),
                row(202, 5678, "browser", "headphones.usb"),
                row(203, 42, "micmask", "speakers.main", app = "MicMask-App-Capture"),
            ),
        )
        val router = LinuxProcessAudio.Router(
            selectedPid = 1234, excludeSelected = true, backend = backend, ownPid = 42,
            sinkName = "micmask_test_mixcap", pollMs = 100,
        )
        router.start()
        try {
            assertTrue(await { backend.inputs.single { it.id == 202 }.sinkName == "micmask_test_mixcap" })
            assertEquals("speakers.main", backend.inputs.single { it.id == 201 }.sinkName)
            assertEquals("speakers.main", backend.inputs.single { it.id == 203 }.sinkName)
            assertEquals(listOf("headphones.usb"), backend.loopbackSinks.toList())
        } finally {
            router.close()
        }
        assertEquals("headphones.usb", backend.inputs.single { it.id == 202 }.sinkName)
    }

    @Test
    fun closeDoesNotOverrideUserMovedStream() {
        val backend = FakeBackend(mutableListOf(row(301, 1234, "browser", "speakers.main")))
        val router = LinuxProcessAudio.Router(
            selectedPid = 1234, excludeSelected = false, backend = backend, ownPid = 99999,
            sinkName = "micmask_test_manualmove", pollMs = 100,
        )
        router.start()
        assertTrue(await { backend.inputs.single().sinkName == "micmask_test_manualmove" })
        backend.inputs[0] = backend.inputs[0].copy(sinkName = "user.selected.output")
        router.close()
        assertEquals("user.selected.output", backend.inputs.single().sinkName)
    }

    @Test
    fun identifiesOnlyDeadProcessMicMaskModulesAndOrdersLoopbacksBeforeTheirSink() {
        val raw = listOf(
            "101\tmodule-null-sink\tsink_name=micmask_appcap_4321_ab12 rate=48000 channels=2 sink_properties=device.description=MicMask-App-Capture",
            "102\tmodule-loopback\tsource=micmask_appcap_4321_ab12.monitor sink=alsa_output.main latency_msec=30 source_dont_move=true sink_dont_move=true source_output_properties=application.name=MicMask-App-Capture",
            "103\tmodule-null-sink\tsink_name=micmask_appcap_5678_cd34 rate=48000 channels=2 sink_properties=device.description=Other-App-Capture",
            "104\tmodule-null-sink\tsink_name=micmask_appcap_4321_ab12 rate=44100 channels=2 sink_properties=device.description=MicMask-App-Capture",
            "105\tmodule-loopback\tsource=micmask_appcap_9999_ef56.monitor sink=alsa_output.main latency_msec=30 source_dont_move=true sink_dont_move=true source_output_properties=application.name=MicMask-App-Capture",
        ).joinToString("\n")

        assertEquals(5, LinuxAudio.parsePulseModules(raw).size)
        assertEquals("sink_name=micmask_appcap_4321_ab12 rate=48000 channels=2 sink_properties=device.description=MicMask-App-Capture", LinuxAudio.parsePulseModules(raw).first().arguments)
        assertEquals(setOf("sink_name=micmask_appcap_4321_ab12", "rate=48000", "channels=2", "sink_properties=device.description=MicMask-App-Capture"), LinuxAudio.parsePulseModules(raw).first().arguments.split(Regex("\\s+")).filter(String::isNotBlank).toSet())
        assertEquals(listOf("101"), LinuxProcessAudio.identifyStaleModules(raw.lineSequence().first()) { false }.map { it.id })
        val stale = LinuxProcessAudio.identifyStaleModules(raw) { it != 4321L && it != 9999L }

        assertEquals(listOf("102", "101"), stale.map { it.id })
        assertEquals(listOf("module-loopback", "module-null-sink"), stale.map { it.name })
        assertEquals("micmask_appcap_4321_ab12", stale[0].sinkName)
        assertTrue(LinuxProcessAudio.identifyStaleModules(raw) { true }.isEmpty(), "live owning process must not be cleaned")
    }

    @Test
    fun failedLoopbackRemovalKeepsDependentNullSink() {
        val backend = FakeBackend(mutableListOf(row(401, 1234, "browser", "speakers.main")))
        val router = LinuxProcessAudio.Router(
            selectedPid = 1234, excludeSelected = false, backend = backend, ownPid = 99999,
            sinkName = "micmask_test_dependency", pollMs = 100,
        )
        router.start()
        assertTrue(await { backend.inputs.single().sinkName == "micmask_test_dependency" })
        backend.failRemoveIds += "2" // module 1 is null-sink; module 2 is its loopback.

        router.close()

        assertEquals(listOf("2"), backend.removalOrder.toList())
        assertTrue(router.failure().contains("保留其依赖 null sink"))
    }

    @Test
    fun missingOriginalOutputKeepsTemporaryRoutingModules() {
        val backend = FakeBackend(mutableListOf(row(501, 1234, "browser", "speakers.main")))
        val router = LinuxProcessAudio.Router(
            selectedPid = 1234, excludeSelected = false, backend = backend, ownPid = 99999,
            sinkName = "micmask_test_missing_output", pollMs = 100,
        )
        router.start()
        assertTrue(await { backend.inputs.single().sinkName == "micmask_test_missing_output" })
        backend.missingSinks += "speakers.main"

        router.close()

        assertTrue(backend.removalOrder.isEmpty())
        assertTrue(router.failure().contains("原输出 speakers.main 已不存在"))
    }

    @Test
    fun unavailableRouteEnumerationKeepsTemporaryRoutingModules() {
        val backend = FakeBackend(mutableListOf(row(601, 1234, "browser", "speakers.main")))
        val router = LinuxProcessAudio.Router(
            selectedPid = 1234, excludeSelected = false, backend = backend, ownPid = 99999,
            sinkName = "micmask_test_unknown_route", pollMs = 100,
        )
        router.start()
        assertTrue(await { backend.inputs.single().sinkName == "micmask_test_unknown_route" })
        backend.failEnumeration = true

        router.close()

        assertTrue(backend.removalOrder.isEmpty())
        assertTrue(router.failure().contains("无法核验捕获时的播放流路由"))
    }

    private fun row(id: Int, pid: Int, binary: String, sink: String, app: String = binary) =
        LinuxProcessAudio.SinkInput(id, pid, binary, app, sink, false)

    private fun await(predicate: () -> Boolean): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end) {
            if (predicate()) return true
            Thread.sleep(10)
        }
        return predicate()
    }

    private class FakeBackend(initialInputs: List<LinuxProcessAudio.SinkInput>) : LinuxProcessAudio.Backend {
        val inputs = CopyOnWriteArrayList(initialInputs)
        val loopbackSinks = CopyOnWriteArrayList<String>()
        val moves = CopyOnWriteArrayList<Pair<Int, String>>()
        val removedModules = CopyOnWriteArrayList<String>()
        val removalOrder = CopyOnWriteArrayList<String>()
        val failRemoveIds = CopyOnWriteArrayList<String>()
        val missingSinks = CopyOnWriteArrayList<String>()
        @Volatile var failEnumeration = false
        private var nextModule = 0
        override fun sinkInputs(): List<LinuxProcessAudio.SinkInput>? = if (failEnumeration) null else inputs.toList()
        override fun currentSink(inputId: Int) = inputs.singleOrNull { it.id == inputId }?.sinkName
        override fun sinkExists(sinkName: String) = sinkName !in missingSinks
        override fun createNullSink(sinkName: String) = "${++nextModule}"
        override fun createLoopback(sourceName: String, sinkName: String, clientName: String): String {
            loopbackSinks += sinkName
            return "${++nextModule}"
        }
        override fun move(inputId: Int, sinkName: String): Boolean {
            val i = inputs.indexOfFirst { it.id == inputId }
            if (i < 0) return false
            inputs[i] = inputs[i].copy(sinkName = sinkName)
            moves += inputId to sinkName
            return true
        }
        override fun removeOwnedModule(id: String, expectedTokens: Set<String>, expectedName: String): Boolean {
            assertNotNull(id)
            removalOrder += id
            if (id in failRemoveIds) return false
            removedModules += id
            return true
        }
    }
}
