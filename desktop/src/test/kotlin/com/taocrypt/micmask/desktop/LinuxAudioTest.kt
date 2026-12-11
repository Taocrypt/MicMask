package com.taocrypt.micmask.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LinuxAudioTest {
    @Test
    fun missingClientToolsTakePrecedenceOverServiceStatus() {
        assertEquals(LinuxAudio.BackendStatus.MISSING_CLIENT_TOOLS, LinuxAudio.classifyBackendStatus(listOf("pactl"), serviceConnected = false))
        assertEquals(LinuxAudio.BackendStatus.SERVICE_UNAVAILABLE, LinuxAudio.classifyBackendStatus(emptyList(), serviceConnected = false))
        assertEquals(LinuxAudio.BackendStatus.READY, LinuxAudio.classifyBackendStatus(emptyList(), serviceConnected = true))

        val missingMessage = LinuxAudio.statusMessageFor(listOf("pactl", "parec"), serviceConnected = false)
        assertTrue("pactl, parec" in missingMessage)
        assertTrue("pulseaudio-utils" in missingMessage)
        assertFalse("无法连接当前用户" in missingMessage)
        assertTrue("Cannot connect" in LinuxAudio.statusMessageFor(emptyList(), serviceConnected = false))
    }

    @Test
    fun executableLookupUsesResolvedPathAndReportsOnlyMissingCommands() {
        val dir = java.nio.file.Files.createTempDirectory("micmask-audio-tools").toFile()
        try {
            val pactl = dir.resolve("pactl").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
            assertEquals(pactl.absolutePath, LinuxAudio.findExecutable("pactl", pathEnv = dir.absolutePath, systemDirs = emptyList()))
            assertNull(LinuxAudio.findExecutable("parec", pathEnv = dir.absolutePath, systemDirs = emptyList()))
            assertEquals(listOf("parec"), LinuxAudio.missingUtilities(listOf("pactl", "parec"), pathEnv = dir.absolutePath, systemDirs = emptyList()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesPulseEndpointsAndMarksTheSelectedDefault() {
        val json = """
            [
              {"name":"micmask_virtual_sink","description":"MicMask Virtual Mic Playback"},
              {"name":"usb-output","description":"USB headset"},
              {"name":"generic-output","description":""},
              {"description":"missing name is ignored"},
              17
            ]
        """.trimIndent()

        val devices = LinuxAudio.parseEndpoints(json, defaultName = "usb-output")

        assertEquals(3, devices.size)
        val virtual = devices[0]
        assertEquals("micmask_virtual_sink", virtual.pulseName)
        assertEquals("MicMask Virtual Mic Playback", virtual.name)
        assertEquals(AudioIO.Kind.VIRTUAL, virtual.kind)
        assertFalse(virtual.isDefault)

        val usb = devices[1]
        assertEquals("usb-output", usb.pulseName)
        assertEquals(AudioIO.Kind.USB, usb.kind)
        assertTrue(usb.isDefault)

        val fallback = devices[2]
        assertEquals("generic-output", fallback.name)
        assertEquals("generic-output", fallback.pulseName)
        assertEquals(AudioIO.Kind.OTHER, fallback.kind)
        assertFalse(fallback.isDefault)
    }

    @Test
    fun endpointLabelsFallBackFromDescriptionToPropertiesToNameWithoutNull() {
        val devices = LinuxAudio.parseEndpoints("""
            [
              {"name":"alsa_output.desc","description":"Studio Speakers","properties":{"device.description":"Property Label"}},
              {"name":"alsa_input.props","description":null,"properties":{"device.description":"USB Microphone"}},
              {"name":"alsa_output.name","description":"null","properties":{"device.description":"(null)","node.nick":"  "}},
              {"name":"alsa_input.empty","description":"","properties":{}},
              {"name":"null","description":"must be ignored"}
            ]
        """.trimIndent(), defaultName = "")

        assertEquals(
            listOf("Studio Speakers", "USB Microphone", "alsa_output.name", "alsa_input.empty"),
            devices.map { it.name },
        )
        assertTrue(devices.none { it.name.contains("null", ignoreCase = true) && it.name != "alsa_output.name" })
    }

    @Test
    fun virtualMicControlUsesOneButtonForStartAndOwnedStop() {
        assertEquals(LinuxAudio.VirtualMicButtonAction.START, LinuxAudio.virtualMicButtonAction(ready = false, owned = false, busy = false))
        assertEquals(LinuxAudio.VirtualMicButtonAction.STOP, LinuxAudio.virtualMicButtonAction(ready = true, owned = true, busy = false))
        assertEquals(LinuxAudio.VirtualMicButtonAction.CLEANUP_LEFTOVER, LinuxAudio.virtualMicButtonAction(ready = true, owned = false, busy = false))
        assertEquals(LinuxAudio.VirtualMicButtonAction.NONE, LinuxAudio.virtualMicButtonAction(ready = false, owned = false, busy = true))
    }

    @Test
    fun staleCleanupRecognizesOnlyExactMicMaskModuleSignatures() {
        val modules = LinuxAudio.identifyVirtualMicModules(
            "174\tmodule-null-sink\tsink_name=micmask_virtual_sink rate=48000 channels=2 sink_properties=device.description=MicMask-Virtual-Mic-Playback\n" +
                "175\tmodule-remap-source\tmaster=micmask_virtual_sink.monitor source_name=micmask_virtual_mic channels=2 rate=48000 source_properties=device.description=MicMask-Virtual-Microphone\n" +
                "180\tmodule-null-sink\tsink_name=micmask_vc_return_sink rate=48000 channels=2 sink_properties=device.description=MicMask-Voice-Changer-Return-Playback\n" +
                "181\tmodule-remap-source\tmaster=micmask_vc_return_sink.monitor source_name=micmask_vc_return channels=2 rate=48000 source_properties=device.description=MicMask-Processed-Voice-Return\n" +
                "176\tmodule-null-sink\tsink_name=micmask_virtual_sink rate=44100 channels=2 sink_properties=device.description=Other\n" +
                "177\tmodule-loopback\tsource=alsa_input.test sink=alsa_output.test\n",
        )

        assertEquals(listOf("174"), modules.sinkIds)
        assertEquals(listOf("175"), modules.sourceIds)
        assertEquals(listOf("180"), modules.returnSinkIds)
        assertEquals(listOf("181"), modules.returnSourceIds)
        assertEquals(listOf("174", "175", "180", "181"), modules.allIds)
        assertFalse(modules.isEmpty)
        assertTrue(LinuxAudio.identifyVirtualMicModules("178\tmodule-null-sink\tsink_name=micmask_virtual_sink\n").isEmpty)
    }

    @Test
    fun parsesBomPrefixedPactlJsonAndInfo() {
        val devices = LinuxAudio.parseEndpoints("\uFEFF \r\n [{\"name\":\"alsa_output.usb\",\"description\":\"USB headset\"}]", "alsa_output.usb")
        val defaults = LinuxAudio.parseDefaultDevices("\uFEFFServer Name: PulseAudio\nDefault Sink: alsa_output.usb\nDefault Source: alsa_input.usb\n")

        assertEquals(1, devices.size)
        assertEquals("alsa_output.usb", devices.single().pulseName)
        assertTrue(devices.single().isDefault)
        assertEquals(LinuxAudio.PulseDefaults("alsa_output.usb", "alsa_input.usb"), defaults)
    }

    @Test
    fun pactlListShortFallbackParsesBothKindsAndMarksDefaults() {
        val sinks = LinuxAudio.parseShortEndpoints(
            "0\talsa_output.pci-speakers\tmodule-alsa-card.c\ts16le 2ch 48000Hz\tRUNNING\n1\talsa_output.usb-headset\tmodule-alsa-card.c\ts16le 2ch 48000Hz\tIDLE\n",
            "alsa_output.usb-headset",
        )
        val sources = LinuxAudio.parseShortEndpoints(
            "2\talsa_input.usb-mic\tmodule-alsa-card.c\ts16le 1ch 48000Hz\tRUNNING\n",
            "alsa_input.usb-mic",
        )

        assertEquals(listOf("alsa_output.pci-speakers", "alsa_output.usb-headset"), sinks.map { it.pulseName })
        assertFalse(sinks[0].isDefault)
        assertTrue(sinks[1].isDefault)
        assertEquals("alsa_input.usb-mic", sources.single().pulseName)
        assertTrue(sources.single().isDefault)
    }

    @Test
    fun commandStderrDoesNotCorruptJsonStdout() {
        if (!System.getProperty("os.name").lowercase().contains("linux")) return
        val json = "[{\"name\":\"alsa_output.usb\",\"description\":\"USB headset\"}]"
        val result = LinuxAudio.commandForTest(
            listOf("/bin/sh", "-c", "printf '%s' '$json'; printf '%s' 'pactl diagnostic warning' >&2"),
        )

        assertEquals(0, result.code)
        assertEquals(json, result.output)
        assertEquals("pactl diagnostic warning", result.stderr)
        assertEquals("alsa_output.usb", LinuxAudio.parseEndpoints(result.output, "alsa_output.usb").single().pulseName)
    }

    @Test
    fun successfulJsonListingSuppressesOnlyTheKnownNonFatalPactlWarning() {
        val args = listOf("pactl", "-f", "json", "list", "sinks")
        val result = LinuxAudio.CommandResult(
            0,
            "[{\"name\":\"micmask_virtual_sink\"}]",
            "Invalid non-ASCII character: 0xffffffe6 Invalid non-ASCII character: 0xffffffe8",
        )
        assertEquals("", LinuxAudio.diagnosticStderrForTest(args, result))

        val withRealError = result.copy(stderr = "Invalid non-ASCII character: 0xffffffe6\npermission denied")
        assertEquals("permission denied", LinuxAudio.diagnosticStderrForTest(args, withRealError))
        assertTrue(LinuxAudio.diagnosticStderrForTest(args, result.copy(code = 1)).contains("Invalid non-ASCII"))
        assertTrue(LinuxAudio.diagnosticStderrForTest(args, result.copy(output = "not-json")).contains("Invalid non-ASCII"))
    }

    @Test
    fun parsesPulseDefaultsAndRejectsIncompleteInfo() {
        val defaults = LinuxAudio.parseDefaultDevices("""
            Server Name: PulseAudio (on PipeWire)
            Default Sink: speakers.main
            Default Source: headset.mic
        """.trimIndent())
        assertEquals(LinuxAudio.PulseDefaults("speakers.main", "headset.mic"), defaults)
        assertNull(LinuxAudio.parseDefaultDevices("Default Sink: speakers.main"))
    }

    @Test
    fun onlyRequestsRestorationForDefaultsThatChanged() {
        val original = LinuxAudio.PulseDefaults("speakers.main", "headset.mic")
        assertEquals(
            listOf("source" to "headset.mic"),
            LinuxAudio.defaultsToRestore(LinuxAudio.PulseDefaults("speakers.main", "micmask_virtual_mic"), original),
        )
        assertTrue(LinuxAudio.defaultsToRestore(original, original).isEmpty())
    }

    @Test
    fun leftoverCleanupRestoresOnlyDefaultsPointingAtTheRemovedMicMaskEndpoints() {
        val previous = LinuxAudio.PulseDefaults("speakers.main", "headset.mic")
        assertEquals(
            listOf("sink" to "speakers.main"),
            LinuxAudio.leftoverDefaultsToRestore(LinuxAudio.PulseDefaults(LinuxAudio.VIRTUAL_SINK_NAME, "new-user-mic"), previous),
        )
        assertTrue(
            LinuxAudio.leftoverDefaultsToRestore(LinuxAudio.PulseDefaults("new-user-speakers", "new-user-mic"), previous).isEmpty(),
        )
    }

    @Test
    fun exitRestoresOnlyDefaultsStillPointingToSessionOwnedMicMaskEndpoints() {
        val previous = LinuxAudio.PulseDefaults("speakers.main", "headset.mic")
        assertEquals(
            listOf("source" to previous.source),
            LinuxAudio.ownedDefaultsToRestore(
                LinuxAudio.PulseDefaults("user-changed-speakers", LinuxAudio.VC_RETURN_SOURCE_NAME), previous,
                ownedSinks = setOf(LinuxAudio.VIRTUAL_SINK_NAME, LinuxAudio.VC_RETURN_SINK_NAME),
                ownedSources = setOf(LinuxAudio.VIRTUAL_SOURCE_NAME, LinuxAudio.VC_RETURN_SOURCE_NAME, "${LinuxAudio.VIRTUAL_SINK_NAME}.monitor"),
            ),
        )
        assertTrue(LinuxAudio.ownedDefaultsToRestore(
            LinuxAudio.PulseDefaults("new-speakers", "new-microphone"), previous,
            ownedSinks = setOf(LinuxAudio.VIRTUAL_SINK_NAME), ownedSources = setOf(LinuxAudio.VIRTUAL_SOURCE_NAME),
        ).isEmpty(), "a user-selected non-MicMask device must never be overwritten on exit")
    }

    @Test
    fun duplicateDescriptionsResolveByStablePulseEndpointName() {
        val first = AudioIO.Dev("USB Headset", null, AudioIO.Kind.USB, pulseName = "alsa_input.usb-A")
        val second = AudioIO.Dev("USB Headset", null, AudioIO.Kind.USB, pulseName = "alsa_input.usb-B")
        val inputKey = AudioIO.inputSelectionKey(second)
        val outputKey = AudioIO.outputSelectionKey(second)

        assertEquals("pulse:alsa_input.usb-B", inputKey)
        assertEquals(inputKey, outputKey)
        assertSame(second, DeskLink.resolveInput(inputKey, listOf(first, second)))
        assertSame(second, DeskLink.resolveOutput(listOf(first, second), outputKey))
    }

    @Test
    fun explicitSystemDefaultDiffersFromUnspecifiedVirtualSinkPreference() {
        val systemDefault = AudioIO.Dev("", null, isDefault = true)
        val physical = AudioIO.Dev("Speakers", null, AudioIO.Kind.BUILTIN, isDefault = true, pulseName = "alsa_output.speakers")
        val virtual = AudioIO.Dev("MicMask Virtual Mic Playback", null, AudioIO.Kind.VIRTUAL, pulseName = LinuxAudio.VIRTUAL_SINK_NAME)
        val endpoints = listOf(systemDefault, physical, virtual)

        assertEquals(DeskLink.SYSTEM_DEFAULT_OUTPUT, AudioIO.outputSelectionKey(systemDefault))
        assertSame(systemDefault, DeskLink.resolveOutput(endpoints, DeskLink.SYSTEM_DEFAULT_OUTPUT))
        assertSame(virtual, DeskLink.resolveOutput(endpoints, ""))
        assertSame(physical, DeskLink.resolveOutput(endpoints, "pulse:alsa_output.speakers"))
    }

    @Test
    fun missingExplicitPulseEndpointIsRejectedInsteadOfUsingDefault() {
        val input = AudioIO.Dev("USB microphone", null, pulseName = "alsa_input.usb-mic")
        val output = AudioIO.Dev("Speakers", null, pulseName = "alsa_output.speakers")

        assertEquals("alsa_input.usb-mic", LinuxAudio.validateSelectedEndpoint("alsa_input.usb-mic", listOf(input), "录音"))
        assertEquals("alsa_output.speakers", LinuxAudio.validateSelectedEndpoint("alsa_output.speakers", listOf(output), "播放"))
        assertNull(LinuxAudio.validateSelectedEndpoint(null, listOf(input), "录音"))
        assertNull(LinuxAudio.validateSelectedEndpoint("", listOf(output), "播放"))
        assertFailsWith<IllegalArgumentException> {
            LinuxAudio.validateSelectedEndpoint("removed-mic", listOf(input), "录音")
        }
        assertFailsWith<IllegalArgumentException> {
            LinuxAudio.validateSelectedEndpoint("removed-speaker", listOf(output), "播放")
        }
    }

    @Test
    fun ownedPulseModulesUnloadOnlyTrackedIdsInReverseDependencyOrder() {
        val unloaded = mutableListOf<String>()
        val modules = LinuxAudio.OwnedPulseModules { id -> unloaded += id; true }
        modules.trackSink("101")
        modules.trackSource("202")
        modules.trackSink("303")
        modules.trackSource("404")

        assertTrue(modules.ownsAny())
        assertTrue(modules.stop().isEmpty())
        assertEquals(listOf("404", "202", "303", "101"), unloaded)
        assertFalse(modules.ownsAny())
    }

    @Test
    fun failedSourceUnloadRetainsIdsAndDoesNotUnloadItsSink() {
        val unloaded = mutableListOf<String>()
        var failSource = true
        val modules = LinuxAudio.OwnedPulseModules { id ->
            unloaded += id
            if (id == "202" && failSource) false else true
        }
        modules.trackSink("101")
        modules.trackSource("202")

        assertEquals(listOf("202"), modules.stop())
        assertEquals(listOf("202"), unloaded)
        assertTrue(modules.ownsAny())

        failSource = false
        assertTrue(modules.stop().isEmpty())
        assertEquals(listOf("202", "202", "101"), unloaded)
        assertFalse(modules.ownsAny())
    }

    @Test
    fun exitModuleCleanupRetriesTransientFailuresButRemainsBounded() {
        val attempts = mutableListOf<String>()
        val waits = mutableListOf<Int>()
        val modules = LinuxAudio.OwnedPulseModules { id -> attempts += id; attempts.size >= 3 }
        modules.trackSink("301")

        assertTrue(modules.stopWithRetries(maxAttempts = 4, betweenAttempts = waits::add).isEmpty())
        assertEquals(listOf("301", "301", "301"), attempts)
        assertEquals(listOf(1, 2), waits)
        assertFalse(modules.ownsAny())

        val permanentlyFailing = LinuxAudio.OwnedPulseModules { attempts += it; false }
        permanentlyFailing.trackSink("302")
        val failed = permanentlyFailing.stopWithRetries(maxAttempts = 3)
        assertEquals(listOf("302"), failed)
        assertTrue(permanentlyFailing.ownsAny())
        assertEquals(6, attempts.size, "cleanup must not retry forever")
    }

    @Test
    fun pcmStartGateRejectsNewChildrenAfterShutdownBegins() {
        val gate = LinuxAudio.PcmStartGate()
        assertTrue(gate.canStart())

        gate.beginShutdown()
        assertFalse(gate.canStart())
        gate.beginShutdown()
        assertFalse(gate.canStart())
    }

    @Test
    fun parsesPulseModuleIdsAndShortModuleRows() {
        assertEquals("174", LinuxAudio.parsePulseModuleId("\n174\n"))
        assertNull(LinuxAudio.parsePulseModuleId("module id unavailable"))
        val modules = LinuxAudio.parsePulseModules(
            "174\tmodule-null-sink\tsink_name=micmask_virtual_sink rate=48000\n" +
                "175\tmodule-remap-source\tmaster=micmask_virtual_sink.monitor source_name=micmask_virtual_mic\n",
        )
        assertEquals(setOf("174", "175"), modules.map { it.id }.toSet())
        assertEquals("module-remap-source", modules.last().name)
        assertTrue("source_name=micmask_virtual_mic" in modules.last().arguments)
    }

    @Test
    fun processedReturnSourceHasAnUnambiguousVirtualDeviceLabel() {
        val source = LinuxAudio.parseEndpoints(
            """[{"name":"micmask_vc_return","description":"MicMask Processed Voice Return"}]""",
            defaultName = "",
        ).single()
        assertEquals(LinuxAudio.VC_RETURN_SOURCE_NAME, source.pulseName)
        assertEquals(LinuxAudio.VC_RETURN_SOURCE_LABEL, source.name)
        assertEquals(AudioIO.Kind.VIRTUAL, source.kind)
    }

    @Test
    fun linuxNeverSupportsWindowsReleaseUpdates() {
        assertFalse(Updater.supportedOn("Linux"))
        assertFalse(Updater.supportedOn("Mac OS X"))
        assertTrue(Updater.supportedOn("Windows 11"))
    }

    @Test
    fun linuxCannotSelectOrPresentAWindowsOnlyRelease() {
        val windowsRelease = Updater.Release(
            "win-v0.1.0-alpha.8", "0.1.0-alpha.8", true, "", "https://example.invalid/release",
            listOf(
                Updater.Asset("MicMask-0.1.0-alpha.8-windows-x64.msi", "https://example.invalid/app.msi", 10),
                Updater.Asset("MicMask-0.1.0-alpha.8-windows-x64-setup.exe", "https://example.invalid/app.exe", 10),
            ),
        )

        assertNull(Updater.pickBestForPlatform("Linux", listOf(windowsRelease), includePre = true))
        assertFalse(Updater.canPresentUpdate("Linux", windowsRelease))
        assertSame(windowsRelease, Updater.pickBestForPlatform("Windows 11", listOf(windowsRelease), includePre = true))

        val linuxAssetWithoutLinuxUpdater = windowsRelease.copy(assets = listOf(
            Updater.Asset("MicMask-0.1.0-alpha.8-x86_64.AppImage", "https://example.invalid/app.AppImage", 10),
        ))
        assertNull(Updater.pickBestForPlatform("Linux", listOf(linuxAssetWithoutLinuxUpdater), includePre = true))
    }

    @Test
    fun unsupportedPlatformClearsStaleWindowsUpdatePrompt() {
        val oldFound = AutoUpdate.found
        val oldPrompt = AutoUpdate.prompt
        val oldManual = AutoUpdate.promptManual
        val oldStatus = AutoUpdate.status
        val release = Updater.Release("win-v9.9.9", "9.9.9", false, "", "", listOf(
            Updater.Asset("MicMask-9.9.9-windows-x64.msi", "https://example.invalid/app.msi", 10),
        ))
        try {
            AutoUpdate.testState(release, release, manual = true, statusValue = "stale Windows update")
            assertFalse(AutoUpdate.enforcePlatformSupport("Linux"))
            assertNull(AutoUpdate.found)
            assertNull(AutoUpdate.prompt)
            assertFalse(AutoUpdate.promptManual)
            assertEquals(Updater.unsupportedMessage, AutoUpdate.status)
        } finally {
            AutoUpdate.testState(oldFound, oldPrompt, oldManual, oldStatus)
        }
    }

    @Test
    fun pactlInfoDiagnosticSummaryKeepsAudioFactsAndDropsCookieAndSocketPath() {
        val summary = LinuxAudio.safePactlInfoSummary("""
            Server String: /run/user/1000/pulse/native
            Server Name: PulseAudio (on PipeWire)
            Server Version: 15.0.0
            Default Sink: alsa_output.usb_headset
            Default Source: alsa_input.usb_headset
            Cookie: sensitive-cookie-value
        """.trimIndent())

        assertTrue("PulseAudio (on PipeWire)" in summary)
        assertTrue("alsa_output.usb_headset" in summary)
        assertTrue("alsa_input.usb_headset" in summary)
        assertFalse("sensitive-cookie-value" in summary)
        assertFalse("/run/user/1000" in summary)
    }

    @Test
    fun linuxCaptureRestartsAfterInjectedEofAndContinuesEmittingPcm() {
        val opens = AtomicInteger()
        val recoveredFrame = CountDownLatch(1)
        val streams = CopyOnWriteArrayList<InjectedCapture>()
        val logs = CopyOnWriteArrayList<Pair<Char, String>>()
        val source = AudioIO.Capturer(
            dev = null,
            onFrame = { if (opens.get() >= 2) recoveredFrame.countDown() },
            captureFactory = { _, _ ->
                val number = opens.incrementAndGet()
                InjectedCapture(number.toLong(), framesBeforeExit = if (number == 1) 1 else Int.MAX_VALUE).also(streams::add)
            },
            retryDelaysMs = listOf(5L, 10L, 20L),
            recoveryLogger = { level, message -> logs += level to message },
            forceLinuxCapture = true,
        ).start()

        try {
            assertTrue(recoveredFrame.await(3, TimeUnit.SECONDS), "capture should emit PCM after the first stream reaches EOF")
            Thread.sleep(30)
            assertEquals(2, opens.get(), "a healthy replacement stream must not trigger another restart")
            assertFalse(source.lost)
            assertTrue(logs.any { it.first == 'I' && "恢复" in it.second }, "successful recovery should be logged")
        } finally {
            assertTrue(source.stopAndWait(2000), "capture worker should stop and release its current stream")
        }
        assertEquals(2, streams.size)
        assertTrue(streams.all { it.closed }, "both the failed and replacement streams should be closed")
    }

    @Test
    fun linuxCaptureStopsAfterThreeInjectedRestartFailures() {
        val opens = AtomicInteger()
        val streams = CopyOnWriteArrayList<InjectedCapture>()
        val logs = CopyOnWriteArrayList<Pair<Char, String>>()
        val source = AudioIO.Capturer(
            dev = null,
            onFrame = {},
            captureFactory = { _, _ ->
                val number = opens.incrementAndGet()
                InjectedCapture(number.toLong(), framesBeforeExit = 0).also(streams::add)
            },
            retryDelaysMs = listOf(1L, 1L, 1L),
            recoveryLogger = { level, message -> logs += level to message },
            forceLinuxCapture = true,
        ).start()

        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!source.lost && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(source.lost, "capture should report lost after exhausting its retry budget")
            assertTrue(source.error.orEmpty().contains("retries exhausted"))
            assertEquals(4, opens.get(), "one initial open plus exactly three restarts are allowed")
            assertEquals(3, logs.count { it.first == 'W' && "后重启" in it.second })
            assertEquals(1, logs.count { it.first == 'E' && "retries exhausted" in it.second })
            Thread.sleep(30)
            assertEquals(4, opens.get(), "exhaustion must not leave an unbounded restart loop")
        } finally {
            assertTrue(source.stopAndWait(2000), "exhausted capture worker should terminate")
        }
        assertEquals(4, streams.size)
        assertTrue(streams.all { it.closed }, "all failed streams should be closed")
    }

    @Test
    fun linuxCaptureDoesNotRetryWhenARequiredClientUtilityIsMissing() {
        val opens = AtomicInteger()
        val source = AudioIO.Capturer(
            dev = null,
            onFrame = {},
            captureFactory = { _, _ ->
                opens.incrementAndGet()
                throw LinuxAudio.MissingLinuxAudioUtilityException(listOf("parec"))
            },
            retryDelaysMs = listOf(1L, 1L, 1L),
            forceLinuxCapture = true,
        ).start()

        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!source.lost && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(source.lost, "missing utility should immediately stop capture")
            assertFalse(source.retryable, "missing utility is not a transient device failure")
            assertTrue(source.error.orEmpty().contains("parec"))
            Thread.sleep(40)
            assertEquals(1, opens.get(), "missing client tools must not enter the restart loop")
        } finally {
            assertTrue(source.stopAndWait(2000), "capture worker should terminate after dependency failure")
        }
    }

    @Test
    fun malformedOrNonArrayJsonProducesNoEndpoints() {
        assertTrue(LinuxAudio.parseEndpoints("not-json", defaultName = "").isEmpty())
        assertTrue(LinuxAudio.parseEndpoints("{\"name\":\"not-an-array\"}", defaultName = "").isEmpty())
    }

    private class InjectedCapture(override val processId: Long, private val framesBeforeExit: Int) : LinuxAudio.CaptureStream {
        override val channels = 1
        @Volatile private var running = true
        @Volatile var closed = false
            private set
        private var frames = 0

        override fun alive() = running
        override fun availableBytes() = 0
        override fun readFully(bytes: ByteArray): Int {
            if (!running || frames >= framesBeforeExit) { running = false; return -1 }
            Thread.sleep(1)
            for (i in bytes.indices step 2) { bytes[i] = 0x40; bytes[i + 1] = 0x1f }
            frames++
            return bytes.size
        }
        override fun skipAligned(bytes: Int, alignment: Int) = 0
        override fun errorText() = ""
        override fun failureReason() = "injected parec exit (SIGKILL, code 137)"
        override fun close() { closed = true; running = false }
    }
}
