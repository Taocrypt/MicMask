package com.taocrypt.micmask.desktop

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** PipeWire/PulseAudio compatibility backend. It never substitutes another device after an explicitly selected endpoint fails. */
object LinuxAudio {
    const val VIRTUAL_SINK_NAME = "micmask_virtual_sink"
    const val VIRTUAL_SOURCE_NAME = "micmask_virtual_mic"
    const val VIRTUAL_SINK_LABEL = "MicMask Virtual Mic Playback"
    const val VIRTUAL_SOURCE_LABEL = "MicMask Virtual Microphone"
    const val VC_RETURN_SINK_NAME = "micmask_vc_return_sink"
    const val VC_RETURN_SOURCE_NAME = "micmask_vc_return"
    const val VC_RETURN_SINK_LABEL = "MicMask Voice Changer Return Playback"
    const val VC_RETURN_SOURCE_LABEL = "MicMask Processed Voice Return"

    private data class Snapshot(
        val sinks: List<AudioIO.Dev>, val sources: List<AudioIO.Dev>,
        val defaultSink: String, val defaultSource: String, val defaultMonitor: String,
    )
    private data class EndpointEnumeration(val devices: List<AudioIO.Dev>, val method: String, val issue: String? = null, val defaultMonitor: String = "")
    internal data class CommandResult(val code: Int, val output: String, val stderr: String = "")
    internal data class PulseDefaults(val sink: String, val source: String)
    internal enum class BackendStatus { MISSING_CLIENT_TOOLS, SERVICE_UNAVAILABLE, READY }
    internal class MissingLinuxAudioUtilityException(val missing: List<String>) : IllegalStateException(utilityInstallMessage(missing))

    internal fun classifyBackendStatus(missing: List<String>, serviceConnected: Boolean): BackendStatus = when {
        missing.isNotEmpty() -> BackendStatus.MISSING_CLIENT_TOOLS
        serviceConnected -> BackendStatus.READY
        else -> BackendStatus.SERVICE_UNAVAILABLE
    }
    internal fun statusMessageFor(missing: List<String>, serviceConnected: Boolean): String = when (classifyBackendStatus(missing, serviceConnected)) {
        BackendStatus.MISSING_CLIENT_TOOLS -> utilityInstallMessage(missing)
        BackendStatus.SERVICE_UNAVAILABLE -> tr("无法连接当前用户的 PipeWire-Pulse/PulseAudio 兼容服务；请检查用户音频会话和 pulse/native socket")
        BackendStatus.READY -> tr("PipeWire/PulseAudio 兼容后端")
    }

    internal fun findExecutable(
        command: String,
        pathEnv: String? = System.getenv("PATH"),
        systemDirs: List<File> = listOf(File("/usr/bin"), File("/usr/local/bin"), File("/usr/sbin"), File("/bin"), File("/sbin")),
    ): String? {
        if (command.isBlank()) return null
        if (command.contains(File.separatorChar)) return File(command).takeIf { it.isFile && it.canExecute() }?.absolutePath
        val candidates = pathEnv.orEmpty().split(File.pathSeparatorChar).filter(String::isNotBlank).map { File(it, command) } + systemDirs.map { File(it, command) }
        return candidates.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
    }

    internal fun missingUtilities(
        required: List<String> = listOf("pactl", "parec", "paplay"),
        pathEnv: String? = System.getenv("PATH"),
        systemDirs: List<File> = listOf(File("/usr/bin"), File("/usr/local/bin"), File("/usr/sbin"), File("/bin"), File("/sbin")),
    ): List<String> = required.distinct().filter { findExecutable(it, pathEnv, systemDirs) == null }

    internal fun utilityInstallMessage(missing: List<String>): String =
        tr("缺少 Linux 音频命令：{0}。请安装发行版提供的 PulseAudio 命令行工具（Debian/Ubuntu：pulseaudio-utils）", missing.joinToString(", "))

    internal fun statusMessage(required: List<String> = listOf("pactl", "parec", "paplay")): String {
        val missing = missingUtilities(required)
        return statusMessageFor(missing, DesktopPlatform.isLinux && available)
    }

    val backendStatusMessage: String
        get() = statusMessage()

    val processCaptureStatusMessage: String
        get() = statusMessage(listOf("pactl", "parec"))

    val processCaptureAvailable: Boolean
        get() = DesktopPlatform.isLinux && missingUtilities(listOf("pactl", "parec")).isEmpty() && available

    internal fun requireUtilities(required: List<String>) {
        val missing = missingUtilities(required)
        if (missing.isNotEmpty()) throw MissingLinuxAudioUtilityException(missing)
    }

    @Volatile var diagnosticsEnabled = false
        private set
    @Volatile private var lastEnumerationStatus = "尚未执行设备枚举"
    private val diagnosticLogLock = Any()
    private val diagnosticLogMemo = LinkedHashMap<String, Pair<String, Long>>()

    internal fun configureDiagnostics(args: Array<String>) {
        diagnosticsEnabled = DesktopPlatform.isLinux &&
            (BuildInfo.DIAGNOSTIC_BUILD || "--debug-audio" in args || System.getenv("MICMASK_DEBUG_AUDIO") == "1")
    }

    internal fun diagnosticReport(): String = "诊断详细日志=${diagnosticsEnabled}；最近设备枚举状态=$lastEnumerationStatus"

    /** pactl info contains a Pulse cookie; retain only the non-secret fields needed for troubleshooting. */
    internal fun safePactlInfoSummary(info: String): String {
        val allowed = setOf("Server Name:", "Server Version:", "Default Sample Specification:", "Default Channel Map:", "Default Sink:", "Default Source:")
        return cleanPactlText(info).lineSequence().map(String::trimStart).filter { line -> allowed.any(line::startsWith) }.joinToString(" | ").ifBlank { "未找到可记录的服务/默认设备字段" }
    }

    private fun cleanPactlText(text: String): String = text.removePrefix("\uFEFF").trimStart().removePrefix("\uFEFF").trimStart()

    private fun diagnostic(level: Char, message: String) {
        if (diagnosticsEnabled) DeskLog.log(level, "Linux音频", message)
    }

    private fun diagnosticThrottled(key: String, level: Char, message: String, intervalMs: Long = 30_000) {
        if (!diagnosticsEnabled) return
        val now = System.currentTimeMillis()
        val shouldLog = synchronized(diagnosticLogLock) {
            val previous = diagnosticLogMemo[key]
            if (previous?.first == message && now - previous.second < intervalMs) false
            else {
                diagnosticLogMemo[key] = message to now
                while (diagnosticLogMemo.size > 64) diagnosticLogMemo.remove(diagnosticLogMemo.keys.first())
                true
            }
        }
        if (shouldLog) DeskLog.log(level, "Linux音频", message)
    }

    private fun oneLine(value: String, max: Int = 240): String = value.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(max)

    private fun usableJsonText(value: Any?): String? {
        if (value == null || value === JSONObject.NULL) return null
        val text = value.toString().trim()
        return text.takeIf { it.isNotEmpty() && !it.equals("null", true) && !it.equals("(null)", true) }
    }

    private val endpointPropertyKeys = listOf(
        "device.description", "node.description", "node.nick", "device.product.name",
        "device.name", "alsa.long_card_name", "alsa.card_name",
    )

    private fun endpointLabel(row: JSONObject, endpointName: String): String =
        usableJsonText(row.opt("description"))
            ?: row.optJSONObject("properties")?.let { properties ->
                endpointPropertyKeys.firstNotNullOfOrNull { usableJsonText(properties.opt(it)) }
            }
            ?: endpointName

    private fun commandOutputSummary(args: List<String>, output: String): String = when {
        args.size >= 2 && args[0] == "pactl" && args[1] == "info" -> safePactlInfoSummary(output)
        args.size >= 5 && args.take(4) == listOf("pactl", "-f", "json", "list") -> runCatching {
            val rows = parseJsonArray(output)
            (0 until rows.length()).mapNotNull { i ->
                val row = rows.optJSONObject(i) ?: return@mapNotNull null
                val name = usableJsonText(row.opt("name"))?.let { oneLine(it, 160) }.orEmpty()
                if (name.isBlank()) return@mapNotNull null
                "$name — ${oneLine(endpointLabel(row, name), 180)}"
            }.ifEmpty { listOf("JSON 数组有效但没有可识别端点") }.joinToString("; ")
        }.getOrElse { "JSON 输出无法解析（${output.length} 字符；前缀=${oneLine(output, 100)}）" }
        else -> oneLine(output, 900).ifBlank { "（无输出）" }
    }

    internal fun parseDefaultDevices(info: String): PulseDefaults? {
        val lines = cleanPactlText(info).lineSequence().map(String::trimStart).toList()
        val sink = lines.firstOrNull { it.startsWith("Default Sink:") }?.substringAfter(':')?.trim() ?: return null
        val source = lines.firstOrNull { it.startsWith("Default Source:") }?.substringAfter(':')?.trim() ?: return null
        return PulseDefaults(sink, source)
    }

    internal fun parseJsonArray(raw: String): JSONArray = JSONArray(cleanPactlText(raw))

    internal fun parsePulseModuleId(output: String): String? = output.lineSequence()
        .map(String::trim).lastOrNull { it.matches(Regex("\\d+")) }

    internal data class PulseModuleRecord(val id: String, val name: String, val arguments: String)

    internal data class VirtualMicModuleIds(
        val sinkIds: List<String>,
        val sourceIds: List<String>,
        val returnSinkIds: List<String> = emptyList(),
        val returnSourceIds: List<String> = emptyList(),
    ) {
        val allIds: List<String> get() = sinkIds + sourceIds + returnSinkIds + returnSourceIds
        val isEmpty: Boolean get() = allIds.isEmpty()
    }

    internal fun parsePulseModules(raw: String): List<PulseModuleRecord> = raw.lineSequence().mapNotNull { line ->
        val fields = line.trim().split('\t', limit = 3)
        val id = fields.getOrNull(0)?.trim()?.takeIf { it.matches(Regex("\\d+")) } ?: return@mapNotNull null
        val name = fields.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        PulseModuleRecord(id, name, fields.getOrNull(2)?.trim().orEmpty())
    }.toList()

    internal fun parsePulseModuleIds(raw: String): Set<String> = parsePulseModules(raw).mapTo(linkedSetOf()) { it.id }

    /** Only recognize the exact module signatures MicMask itself loads; names alone are not enough to authorize cleanup. */
    internal fun identifyVirtualMicModules(raw: String): VirtualMicModuleIds {
        val modules = parsePulseModules(raw)
        fun hasArguments(module: PulseModuleRecord, required: List<String>): Boolean {
            val arguments = module.arguments.split(Regex("\\s+")).filter(String::isNotBlank).toSet()
            return required.all { it in arguments }
        }
        val sinkArgs = listOf(
            "sink_name=$VIRTUAL_SINK_NAME", "rate=48000", "channels=2",
            "sink_properties=device.description=MicMask-Virtual-Mic-Playback",
        )
        val sourceArgs = listOf(
            "master=$VIRTUAL_SINK_NAME.monitor", "source_name=$VIRTUAL_SOURCE_NAME", "channels=2", "rate=48000",
            "source_properties=device.description=MicMask-Virtual-Microphone",
        )
        val returnSinkArgs = listOf(
            "sink_name=$VC_RETURN_SINK_NAME", "rate=48000", "channels=2",
            "sink_properties=device.description=MicMask-Voice-Changer-Return-Playback",
        )
        val returnSourceArgs = listOf(
            "master=$VC_RETURN_SINK_NAME.monitor", "source_name=$VC_RETURN_SOURCE_NAME", "channels=2", "rate=48000",
            "source_properties=device.description=MicMask-Processed-Voice-Return",
        )
        return VirtualMicModuleIds(
            sinkIds = modules.filter { it.name == "module-null-sink" && hasArguments(it, sinkArgs) }.map { it.id },
            sourceIds = modules.filter { it.name == "module-remap-source" && hasArguments(it, sourceArgs) }.map { it.id },
            returnSinkIds = modules.filter { it.name == "module-null-sink" && hasArguments(it, returnSinkArgs) }.map { it.id },
            returnSourceIds = modules.filter { it.name == "module-remap-source" && hasArguments(it, returnSourceArgs) }.map { it.id },
        )
    }

    /** Fallback for pactl builds whose JSON formatter is unavailable or emits unexpected output. */
    internal fun parseShortEndpoints(raw: String, defaultName: String): List<AudioIO.Dev> = raw.lineSequence().mapNotNull { line ->
        val fields = line.split('\t')
        if (fields.size < 2) return@mapNotNull null
        val name = fields[1].trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        AudioIO.Dev(name, null, AudioIO.guessKind(name), name == defaultName, name)
    }.toList()
    internal fun defaultsToRestore(current: PulseDefaults, target: PulseDefaults): List<Pair<String, String>> = buildList {
        if (target.sink.isNotBlank() && current.sink != target.sink) add("sink" to target.sink)
        if (target.source.isNotBlank() && current.source != target.source) add("source" to target.source)
    }

    /** Exit may restore only defaults that still point to a live MicMask module owned by this app session. */
    internal fun ownedDefaultsToRestore(
        current: PulseDefaults,
        previous: PulseDefaults,
        ownedSinks: Set<String>,
        ownedSources: Set<String>,
    ): List<Pair<String, String>> = buildList {
        if (current.sink in ownedSinks && previous.sink.isNotBlank()) add("sink" to previous.sink)
        if (current.source in ownedSources && previous.source.isNotBlank()) add("source" to previous.source)
    }

    /** During leftover cleanup, restore only if removing the module made a MicMask endpoint the current default. */
    internal fun leftoverDefaultsToRestore(current: PulseDefaults, previous: PulseDefaults): List<Pair<String, String>> = buildList {
        if (current.sink == VIRTUAL_SINK_NAME && previous.sink.isNotBlank()) add("sink" to previous.sink)
        if (current.source == VIRTUAL_SOURCE_NAME && previous.source.isNotBlank()) add("source" to previous.source)
    }

    /** Tracks only module IDs returned by this process; pre-existing endpoints are never claimed. */
    internal class OwnedPulseModules(private val unload: (String) -> Boolean) {
        private val sinkIds = ArrayList<String>()
        private val sourceIds = ArrayList<String>()

        @Synchronized fun trackSink(id: String) { if (id !in sinkIds) sinkIds += id }
        @Synchronized fun trackSource(id: String) { if (id !in sourceIds) sourceIds += id }
        @Synchronized fun sinkIds(): List<String> = sinkIds.toList()
        @Synchronized fun sourceIds(): List<String> = sourceIds.toList()
        @Synchronized fun ownsAny(): Boolean = sinkIds.isNotEmpty() || sourceIds.isNotEmpty()

        /** Reverse dependency order: remap sources first, then null sinks in reverse creation order. */
        @Synchronized fun stop(): List<String> {
            val failed = ArrayList<String>()
            for (id in sourceIds.asReversed().toList()) if (unload(id)) sourceIds.remove(id) else failed += id
            if (sourceIds.isEmpty()) for (id in sinkIds.asReversed().toList()) if (unload(id)) sinkIds.remove(id) else failed += id
            return failed
        }

        fun stopWithRetries(maxAttempts: Int, betweenAttempts: (Int) -> Unit = {}): List<String> {
            val attempts = maxAttempts.coerceAtLeast(1)
            var failed = emptyList<String>()
            repeat(attempts) { index ->
                failed = stop()
                if (failed.isEmpty() || index == attempts - 1) return failed
                betweenAttempts(index + 1)
            }
            return failed
        }
    }

    @Volatile private var probeAt = 0L
    @Volatile private var serverReady = false
    @Volatile private var cachedAt = 0L
    @Volatile private var cached: Snapshot? = null
    private val ownedModules = OwnedPulseModules(::unloadTrackedModule)
    private val activePcmProcesses = ConcurrentHashMap<Long, Process>()
    private data class VirtualMicSession(val defaults: PulseDefaults, val sinkIds: List<String>, val sourceIds: List<String>)
    internal class PcmStartGate {
        private val shutdownStarted = AtomicBoolean(false)
        fun beginShutdown() { shutdownStarted.set(true) }
        fun canStart(): Boolean = !shutdownStarted.get()
    }
    private val pcmStartGate = PcmStartGate()
    /** Defaults observed before this process creates modules; protects against PipeWire auto-selection. */
    private var defaultsBeforeVirtualMic: PulseDefaults? = null
    private val virtualMicSessionFile: File get() = File(Settings.dir, "virtual-mic-session.properties")

    private fun sessionState(): VirtualMicSession? = runCatching {
        val f = virtualMicSessionFile
        if (!f.isFile) return null
        val p = Properties().apply { f.inputStream().use(::load) }
        val sink = p.getProperty("default_sink", "").takeIf(String::isNotBlank) ?: return null
        val source = p.getProperty("default_source", "").takeIf(String::isNotBlank) ?: return null
        fun ids(key: String) = p.getProperty(key, "").split(',').map(String::trim).filter { it.matches(Regex("\\d+")) }.distinct()
        VirtualMicSession(PulseDefaults(sink, source), ids("sink_ids"), ids("source_ids"))
    }.getOrNull()

    private fun persistSessionState() {
        val defaults = defaultsBeforeVirtualMic ?: return
        runCatching {
            val target = virtualMicSessionFile
            DesktopPlatform.ensurePrivateDirectory(target.parentFile)
            val p = Properties().apply {
                setProperty("version", "1")
                setProperty("default_sink", defaults.sink)
                setProperty("default_source", defaults.source)
                setProperty("sink_ids", ownedModules.sinkIds().joinToString(","))
                setProperty("source_ids", ownedModules.sourceIds().joinToString(","))
            }
            val tmp = File(target.parentFile, target.name + ".tmp")
            java.io.FileOutputStream(tmp).use { p.store(it, "MicMask virtual audio session") }
            DesktopPlatform.restrictFile(tmp)
            java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { diagnostic('W', "无法持久化虚拟音频退出清理记录：${it.message}") }
    }

    private fun clearSessionState() {
        runCatching { java.nio.file.Files.deleteIfExists(virtualMicSessionFile.toPath()) }
        defaultsBeforeVirtualMic = null
    }

    internal fun activePcmProcessIdsForTest(): Set<Long> = activePcmProcesses.keys.toSet()
    internal fun beginShutdownForExit() = pcmStartGate.beginShutdown()

    private fun startTrackedAudioChild(args: List<String>): Pair<Process, AtomicReference<String>> {
        check(pcmStartGate.canStart()) { "MicMask 正在退出；拒绝启动新的 parec/paplay 子进程" }
        val (process, errors) = start(args)
        activePcmProcesses[process.pid()] = process
        if (!pcmStartGate.canStart()) {
            closeProcess(process, process.inputStream, process.outputStream)
            throw IllegalStateException("MicMask 正在退出；已回收竞态启动的音频子进程")
        }
        return process to errors
    }

    /** Last-resort cleanup after DeskLink shutdown; closes any direct parec/paplay children still registered. */
    internal fun stopActivePcmStreamsForExit(): List<Long> {
        val processes = activePcmProcesses.values.toList()
        processes.forEach { process -> closeProcess(process, process.inputStream, process.outputStream) }
        return processes.filter { it.isAlive }.map { it.pid() }
    }

    private fun unloadTrackedModule(id: String): Boolean {
        if (!id.matches(Regex("\\d+"))) {
            diagnostic('E', "拒绝卸载格式无效的 Pulse 模块 ID：${oneLine(id)}")
            return false
        }
        val listed = command(listOf("pactl", "list", "short", "modules"), 1200)
        if (listed.code != 0) return false
        if (id !in parsePulseModuleIds(listed.output)) return true
        if (id !in identifyVirtualMicModules(listed.output).allIds) {
            diagnostic('W', "模块 ID=$id 在卸载前不再匹配 MicMask 精确签名；拒绝卸载")
            return false
        }
        val unload = command(listOf("pactl", "unload-module", id), 1200)
        val after = command(listOf("pactl", "list", "short", "modules"), 1200)
        if (after.code == 0) {
            val stillPresent = id in parsePulseModuleIds(after.output)
            if (!stillPresent) return true
            diagnostic('W', "pactl unload-module $id 返回 exit=${unload.code}，但模块仍在列表中")
            return false
        }
        return unload.code == 0
    }

    private fun findLoadedModuleId(moduleName: String, argument: String): String? {
        val result = command(listOf("pactl", "list", "short", "modules"), 1200)
        if (result.code != 0) return null
        val exact = identifyVirtualMicModules(result.output).allIds.toSet()
        return parsePulseModules(result.output).lastOrNull { it.name == moduleName && argument in it.arguments && it.id in exact }?.id
    }

    val available: Boolean
        get() {
            if (!DesktopPlatform.isLinux) return false
            val now = System.currentTimeMillis()
            if (now - probeAt < 1500) return serverReady
            if (findExecutable("pactl") == null) {
                synchronized(this) { serverReady = false; probeAt = System.currentTimeMillis() }
                return false
            }
            synchronized(this) {
                if (System.currentTimeMillis() - probeAt >= 1500) {
                    serverReady = command(listOf("pactl", "info"), 1500).code == 0
                    probeAt = System.currentTimeMillis()
                }
            }
            return serverReady
        }

    fun outputs(): List<AudioIO.Dev> = snapshot()?.sinks ?: emptyList()
    fun inputs(): List<AudioIO.Dev> = snapshot()?.sources ?: emptyList()
    fun defaultSinkName(): String? = snapshot()?.sinks?.firstOrNull { it.isDefault }?.name
    fun defaultSourceName(): String? = snapshot()?.sources?.firstOrNull { it.isDefault }?.name
    fun defaultMonitor(): AudioIO.Dev? {
        val s = snapshot() ?: return null
        return s.sources.firstOrNull { it.pulseName == s.defaultMonitor }
    }
    fun virtualMicReady(): Boolean {
        val s = snapshot() ?: return false
        return s.sinks.any { it.pulseName == VIRTUAL_SINK_NAME } && s.sources.any { it.pulseName == VIRTUAL_SOURCE_NAME }
    }
    fun voiceChangerReturnReady(): Boolean {
        val s = snapshot() ?: return false
        return s.sinks.any { it.pulseName == VC_RETURN_SINK_NAME } && s.sources.any { it.pulseName == VC_RETURN_SOURCE_NAME }
    }
    fun virtualMicOwnedByThisProcess(): Boolean = ownedModules.ownsAny()

    internal enum class VirtualMicButtonAction { START, STOP, CLEANUP_LEFTOVER, NONE }
    internal fun virtualMicButtonAction(ready: Boolean, owned: Boolean, busy: Boolean): VirtualMicButtonAction = when {
        busy -> VirtualMicButtonAction.NONE
        owned -> VirtualMicButtonAction.STOP
        ready -> VirtualMicButtonAction.CLEANUP_LEFTOVER
        else -> VirtualMicButtonAction.START
    }

    @Synchronized private fun snapshot(): Snapshot? {
        if (!available) {
            lastEnumerationStatus = statusMessage(listOf("pactl"))
            diagnosticThrottled("snapshot-failure", 'E', lastEnumerationStatus)
            return null
        }
        if (cached != null && System.currentTimeMillis() - cachedAt < 1000) return cached
        val infoResult = command(listOf("pactl", "info"), 2000)
        if (infoResult.code != 0) {
            lastEnumerationStatus = "pactl info 失败（退出码 ${infoResult.code}）：${infoResult.failureDetails()}"
            diagnosticThrottled("snapshot-failure", 'E', lastEnumerationStatus)
            return null
        }
        val info = infoResult.output
        val infoDefaults = parseDefaultDevices(info)
        val defaultSink = infoDefaults?.sink?.takeIf(String::isNotBlank) ?: readDefaultName("sink").orEmpty()
        val defaultSource = infoDefaults?.source?.takeIf(String::isNotBlank) ?: readDefaultName("source").orEmpty()
        if (defaultSink.isBlank() || defaultSource.isBlank()) {
            diagnosticThrottled("default-device-missing", 'W', "无法从 pactl info/get-default-* 读取默认端点；info 摘要=${safePactlInfoSummary(info)}")
        }
        val sinkResult = command(listOf("pactl", "-f", "json", "list", "sinks"), 2500)
        val sourceResult = command(listOf("pactl", "-f", "json", "list", "sources"), 2500)
        val sinkEnumeration = enumerateEndpoints("sinks", defaultSink, sinkResult)
        val sourceEnumeration = enumerateEndpoints("sources", defaultSource, sourceResult)
        val sinks = sinkEnumeration.devices
        val sources = sourceEnumeration.devices
        val monitor = sinkEnumeration.defaultMonitor.ifBlank { sources.firstOrNull { it.pulseName == "$defaultSink.monitor" }?.pulseName.orEmpty() }
        val result = Snapshot(sinks, sources, defaultSink, defaultSource, monitor)
        val methodNote = "播放=${sinkEnumeration.method}，录音=${sourceEnumeration.method}"
        lastEnumerationStatus = "枚举完成：播放端 ${sinks.size} 个，录音端 ${sources.size} 个；$methodNote；默认播放=${defaultSink.ifBlank { "未报告" }}；默认录音=${defaultSource.ifBlank { "未报告" }}"
        sinkEnumeration.issue?.let { diagnosticThrottled("sink-enumeration", if (sinks.isEmpty()) 'E' else 'W', "播放端枚举：$it") }
        sourceEnumeration.issue?.let { diagnosticThrottled("source-enumeration", if (sources.isEmpty()) 'E' else 'W', "录音端枚举：$it") }
        if (sinks.isEmpty() || sources.isEmpty()) {
            diagnosticThrottled("snapshot-result", 'W', "$lastEnumerationStatus；至少一个方向没有可识别端点")
        } else {
            diagnosticThrottled("snapshot-result", 'I', "$lastEnumerationStatus；播放=[${sinks.joinToString { "${it.name} (${it.pulseName})" }}]；录音=[${sources.joinToString { "${it.name} (${it.pulseName})" }}]")
        }
        cached = result; cachedAt = System.currentTimeMillis()
        return result
    }

    private fun enumerateEndpoints(kind: String, defaultName: String, jsonResult: CommandResult): EndpointEnumeration {
        var issue = if (jsonResult.code == 0) "" else "pactl JSON 命令退出码 ${jsonResult.code}：${jsonResult.failureDetails()}"
        val rows = if (jsonResult.code == 0) runCatching { parseJsonArray(jsonResult.output) }.getOrNull() else null
        if (rows != null) {
            val devices = parseEndpointRows(rows, defaultName)
            if (devices.isNotEmpty()) {
                val monitor = (0 until rows.length()).asSequence().mapNotNull { rows.optJSONObject(it) }
                    .firstOrNull { it.optString("name") == defaultName }?.optString("monitor_source").orEmpty()
                return EndpointEnumeration(devices, "json", defaultMonitor = monitor)
            }
            issue = "JSON 有效但未得到可识别端点（${jsonResult.output.length} 字符）"
        } else if (issue.isBlank()) {
            issue = "JSON 解析失败（${jsonResult.output.length} 字符；前缀=${oneLine(jsonResult.output, 100)}）"
        }
        val shortResult = command(listOf("pactl", "list", "short", kind), 2000)
        if (shortResult.code != 0) {
            val failure = "pactl list short $kind 也失败（退出码 ${shortResult.code}）：${shortResult.failureDetails()}"
            return EndpointEnumeration(emptyList(), "失败", "$issue；$failure")
        }
        val devices = parseShortEndpoints(shortResult.output, defaultName)
        val fallbackIssue = if (devices.isEmpty()) "$issue；short 格式也没有可识别端点" else "$issue；已改用 pactl list short 兜底"
        return EndpointEnumeration(devices, "short", fallbackIssue)
    }

    internal fun parseEndpoints(raw: String, defaultName: String): List<AudioIO.Dev> = runCatching {
        parseEndpointRows(parseJsonArray(raw), defaultName)
    }.getOrDefault(emptyList())

    private fun parseEndpointRows(a: JSONArray, defaultName: String): List<AudioIO.Dev> = runCatching {
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val name = usableJsonText(o.opt("name")) ?: return@mapNotNull null
            val label = endpointLabel(o, name)
            AudioIO.Dev(label, null, AudioIO.guessKind("$label $name"), name == defaultName, name)
        }
    }.getOrDefault(emptyList())

    /** Pulse clients may keep running with an unknown device name; reject stale/invalid explicit selections before they can use the default. */
    internal fun validateSelectedEndpoint(device: String?, endpoints: List<AudioIO.Dev>, direction: String): String? {
        val selected = device?.takeIf { it.isNotBlank() } ?: return null
        require(endpoints.any { it.pulseName == selected }) { "指定的${direction}设备不存在或已断开：$selected" }
        return selected
    }

    private fun readDefaultDevices(): PulseDefaults? {
        val result = command(listOf("pactl", "info"), 1500)
        val parsed = if (result.code == 0) parseDefaultDevices(result.output) else null
        val sink = parsed?.sink?.takeIf(String::isNotBlank) ?: readDefaultName("sink")
        val source = parsed?.source?.takeIf(String::isNotBlank) ?: readDefaultName("source")
        return if (!sink.isNullOrBlank() && !source.isNullOrBlank()) PulseDefaults(sink, source) else null
    }

    private fun readDefaultName(kind: String): String? {
        val result = command(listOf("pactl", "get-default-$kind"), 1200)
        return result.output.takeIf { result.code == 0 }?.let(::cleanPactlText)?.lineSequence()?.firstOrNull()?.trim()?.takeIf(String::isNotBlank)
    }

    /** Explicitly pin both existing defaults before adding a source/sink that PipeWire might auto-select. */
    private fun pinDefaultDevices(target: PulseDefaults, context: String): Boolean {
        if (target.sink.isBlank() || target.source.isBlank()) {
            DeskLog.w("音频", "$context：无法确认原系统默认播放/录音端点；为避免更改默认设备，未创建虚拟麦克风")
            return false
        }
        for ((kind, name) in listOf("sink" to target.sink, "source" to target.source)) {
            val result = command(listOf("pactl", "set-default-$kind", name), 1500)
            if (result.code != 0) {
                DeskLog.w("音频", "$context：无法固定原默认${if (kind == "sink") "播放" else "录音"}端点「$name」：${result.failureDetails()}")
                return false
            }
        }
        val actual = readDefaultDevices()
        if (actual != target) {
            DeskLog.w("音频", "$context：固定原默认端点后核验不一致（期望 $target，实际 $actual）")
            return false
        }
        return true
    }

    /** Restore only mismatched defaults, then verify the Pulse-compatible server accepted them. */
    private fun preserveDefaultDevices(target: PulseDefaults, context: String): Boolean {
        val current = readDefaultDevices() ?: run {
            DeskLog.w("音频", "$context：无法读取 PipeWire/PulseAudio 默认设备")
            return false
        }
        val changes = defaultsToRestore(current, target)
        if (changes.isNotEmpty()) DeskLog.w("音频", "$context：检测到默认音频设备被切换，恢复原默认端点（${changes.joinToString { "${it.first}=${it.second}" }}）")
        for ((kind, name) in changes) {
            val result = command(listOf("pactl", "set-default-$kind", name), 1500)
            if (result.code != 0) {
                DeskLog.w("音频", "$context：恢复默认${if (kind == "sink") "播放" else "录音"}端点「$name」失败：${result.failureDetails()}")
                return false
            }
        }
        val actual = readDefaultDevices()
        val ok = actual != null && defaultsToRestore(actual, target).isEmpty()
        if (!ok) DeskLog.w("音频", "$context：默认端点恢复核验失败（期望 $target，实际 $actual）")
        return ok
    }

    private fun ownedEndpointNames(rawModules: String, session: VirtualMicSession): Pair<Set<String>, Set<String>> {
        val ids = identifyVirtualMicModules(rawModules)
        val ownedSinks = (session.sinkIds.toSet() intersect (ids.sinkIds + ids.returnSinkIds).toSet())
        val ownedSources = (session.sourceIds.toSet() intersect (ids.sourceIds + ids.returnSourceIds).toSet())
        val sinks = buildSet {
            if (ownedSinks.any { it in ids.sinkIds }) add(VIRTUAL_SINK_NAME)
            if (ownedSinks.any { it in ids.returnSinkIds }) add(VC_RETURN_SINK_NAME)
        }
        val sources = buildSet {
            if (ownedSources.any { it in ids.sourceIds }) add(VIRTUAL_SOURCE_NAME)
            if (ownedSources.any { it in ids.returnSourceIds }) add(VC_RETURN_SOURCE_NAME)
            if (ownedSinks.any { it in ids.sinkIds }) add("$VIRTUAL_SINK_NAME.monitor")
            if (ownedSinks.any { it in ids.returnSinkIds }) add("$VC_RETURN_SINK_NAME.monitor")
        }
        return sinks to sources
    }

    /** Restore only if the current default still resolves to a signed module created in this session. */
    private fun restoreDefaultsOwnedBySession(previous: PulseDefaults, context: String, session: VirtualMicSession? = null): Boolean {
        val activeSession = session ?: VirtualMicSession(previous, ownedModules.sinkIds(), ownedModules.sourceIds())
        val current = readDefaultDevices() ?: run {
            DeskLog.w("音频", "$context：无法读取默认设备；保留当前设置")
            return false
        }
        val listed = command(listOf("pactl", "list", "short", "modules"), 1500)
        if (listed.code != 0) {
            DeskLog.w("音频", "$context：无法验证本进程模块 ID；保留当前默认设备")
            return false
        }
        val (ownedSinks, ownedSources) = ownedEndpointNames(listed.output, activeSession)
        val changes = ownedDefaultsToRestore(current, previous, ownedSinks, ownedSources)
        for ((kind, name) in changes) {
            val result = command(listOf("pactl", "set-default-$kind", name), 1500)
            if (result.code != 0) {
                DeskLog.w("音频", "$context：恢复 MicMask 接管的默认${if (kind == "sink") "播放" else "录音"}端点「$name」失败：${result.failureDetails()}")
                return false
            }
        }
        val actual = readDefaultDevices() ?: return false
        val remaining = ownedDefaultsToRestore(actual, previous, ownedSinks, ownedSources)
        if (remaining.isNotEmpty()) {
            DeskLog.w("音频", "$context：默认设备恢复核验不一致（$remaining）")
            return false
        }
        if (changes.isNotEmpty()) DeskLog.i("音频", "$context：已恢复仍指向 MicMask 的默认设备；用户后来选的其他设备保持不变")
        return true
    }

    /** Automatically recover only exact module IDs recorded before the previous process was interrupted. */
    @Synchronized fun recoverStaleVirtualMic(): String {
        if (!DesktopPlatform.isLinux || !available) return "PipeWire/PulseAudio 不可用；暂未执行遗留端点恢复。"
        val session = sessionState() ?: return "没有上次运行留下的虚拟音频会话记录。"
        val listed = command(listOf("pactl", "list", "short", "modules"), 1500)
        if (listed.code != 0) return "无法读取 Pulse 模块列表；保留上次退出清理记录。"
        val ids = identifyVirtualMicModules(listed.output)
        val activeSinks = session.sinkIds.filter { it in ids.sinkIds || it in ids.returnSinkIds }
        val activeSources = session.sourceIds.filter { it in ids.sourceIds || it in ids.returnSourceIds }
        if (activeSinks.isEmpty() && activeSources.isEmpty()) {
            clearSessionState()
            return "上次记录的 MicMask 模块已不存在；未触碰其他音频模块。"
        }
        val activeSession = session.copy(sinkIds = activeSinks, sourceIds = activeSources)
        if (!restoreDefaultsOwnedBySession(session.defaults, "启动时恢复上次虚拟麦克风", activeSession)) {
            return "无法安全恢复上次 MicMask 默认端点；保留匹配模块和清理记录，未卸载其他模块。"
        }
        val failed = ArrayList<String>()
        for (id in activeSources.asReversed()) if (!unloadStillMatchingVirtualMicModule(id, source = true)) failed += id
        if (failed.isEmpty()) for (id in activeSinks.asReversed()) if (!unloadStillMatchingVirtualMicModule(id, source = false)) failed += id
        refreshDevices()
        val message = if (failed.isEmpty()) {
            clearSessionState()
            "已自动恢复上次未正常退出的虚拟麦克风/变声回采端点（${activeSources.size + activeSinks.size} 个精确匹配模块）；其他模块未改动。"
        } else "上次虚拟麦克风恢复未完成（模块 ID：${failed.joinToString()}）；保留记录供下次启动重试。"
        DeskLog.i("音频", message)
        return message
    }

    /** Creates the virtual mic and a separate output/input pair for external voice-changer processed audio. */
    @Synchronized fun ensureVirtualMic(): String {
        if (!pcmStartGate.canStart()) return "MicMask 正在退出；未创建虚拟麦克风。"
        diagnostic('I', "开始手动创建/检查用户级虚拟麦克风；user=${System.getProperty("user.name")}；使用当前会话 pactl，不调用 sudo")
        requireUtilities(listOf("pactl"))
        if (!available) return "无法连接当前用户的 PipeWire-Pulse/PulseAudio 兼容服务；请检查用户音频会话和 pulse/native socket".also { diagnostic('E', it) }
        var s = snapshot() ?: return "无法读取 PipeWire/PulseAudio 设备列表。".also { diagnostic('E', "$it；${diagnosticReport()}") }
        val mainReady = s.sinks.any { it.pulseName == VIRTUAL_SINK_NAME } && s.sources.any { it.pulseName == VIRTUAL_SOURCE_NAME }
        val returnReady = s.sinks.any { it.pulseName == VC_RETURN_SINK_NAME } && s.sources.any { it.pulseName == VC_RETURN_SOURCE_NAME }
        if (mainReady && returnReady) {
            val message = if (ownedModules.ownsAny()) "本次运行的虚拟麦克风和变声回传端点已就绪；不会更改系统默认音频设备。"
                else "MicMask 虚拟端点已存在（未由本进程创建）；不会接管或更改系统默认音频设备。"
            diagnostic('I', message)
            return message
        }
        val defaults = defaultsBeforeVirtualMic ?: readDefaultDevices()
            ?: return "无法读取系统默认音频端点；为避免更改默认设备，未创建虚拟麦克风。".also { diagnostic('E', it) }
        if (defaultsBeforeVirtualMic == null) {
            if (!pinDefaultDevices(defaults, "启动虚拟麦克风前")) return "无法确认并保持原系统默认播放/录音设备；未创建虚拟麦克风。"
            defaultsBeforeVirtualMic = defaults
            persistSessionState()
        }
        fun create(module: String, args: List<String>, source: Boolean, description: String): String? {
            val r = command(listOf("pactl", "load-module", module) + args, 5000)
            if (r.code != 0) return "$description：${r.failureDetails()}（pactl 退出码 ${r.code}）"
            val hint = args.firstOrNull { it.startsWith("sink_name=") || it.startsWith("source_name=") }.orEmpty()
            val signedIds = command(listOf("pactl", "list", "short", "modules"), 1500).let { listed ->
                if (listed.code == 0) identifyVirtualMicModules(listed.output).allIds.toSet() else emptySet()
            }
            val id = parsePulseModuleId(r.output)?.takeIf { it in signedIds } ?: findLoadedModuleId(module, hint)
            if (id == null) return "$description 报告创建成功，但未能确认符合 MicMask 签名的模块 ID；未尝试卸载未知模块。"
            if (source) ownedModules.trackSource(id) else ownedModules.trackSink(id)
            persistSessionState()
            diagnostic('I', "记录本进程创建的 $module 模块 ID=$id")
            cached = null
            return null
        }

        val steps = listOf(
            Triple("module-null-sink", listOf("sink_name=$VIRTUAL_SINK_NAME", "rate=48000", "channels=2", "sink_properties=device.description=MicMask-Virtual-Mic-Playback"), false) to "创建虚拟播放端失败",
            Triple("module-remap-source", listOf("master=$VIRTUAL_SINK_NAME.monitor", "source_name=$VIRTUAL_SOURCE_NAME", "channels=2", "rate=48000", "source_properties=device.description=MicMask-Virtual-Microphone"), true) to "创建虚拟录音端失败",
            Triple("module-null-sink", listOf("sink_name=$VC_RETURN_SINK_NAME", "rate=48000", "channels=2", "sink_properties=device.description=MicMask-Voice-Changer-Return-Playback"), false) to "创建变声软件回传播放端失败",
            Triple("module-remap-source", listOf("master=$VC_RETURN_SINK_NAME.monitor", "source_name=$VC_RETURN_SOURCE_NAME", "channels=2", "rate=48000", "source_properties=device.description=MicMask-Processed-Voice-Return"), true) to "创建处理后回采端失败",
        )
        for ((spec, description) in steps) {
            val (module, args, source) = spec
            val endpointName = args.firstOrNull { it.startsWith("sink_name=") || it.startsWith("source_name=") }?.substringAfter('=')
            val exists = if (source) s.sources.any { it.pulseName == endpointName } else s.sinks.any { it.pulseName == endpointName }
            if (exists) {
                val listed = command(listOf("pactl", "list", "short", "modules"), 1500)
                val exactIds = if (listed.code == 0) identifyVirtualMicModules(listed.output).allIds else emptyList()
                val exact = listed.code == 0 && parsePulseModules(listed.output).any { row ->
                    row.id in exactIds && row.name == module && endpointName?.let { n ->
                        "sink_name=$n" in row.arguments || "source_name=$n" in row.arguments
                    } == true
                }
                if (!exact) return "$description：检测到同名但非 MicMask 托管模块；为避免接管或卸载其他程序的端点，未修改它。"
                continue
            }
            create(module, args, source, description)?.let { failure ->
                val cleanup = if (ownedModules.ownsAny()) stopVirtualMicInternal(2, allowLeftoverCleanup = false) else ""
                return "$failure${if (cleanup.isNotBlank()) "；已回滚本次创建的模块：$cleanup" else ""}"
            }
            s = snapshot() ?: s
        }
        Thread.sleep(150)
        cached = null
        if (!restoreDefaultsOwnedBySession(defaults, "启动虚拟麦克风后")) {
            val cleanup = stopVirtualMicInternal(2, allowLeftoverCleanup = false)
            return "无法确认并恢复被 MicMask 端点接管的默认设备；已尝试回滚本次创建的模块。$cleanup"
        }
        val message = if (virtualMicReady() && voiceChangerReturnReady()) "已手动启动 MicMask 虚拟麦克风和变声回采端点。手机接收音频送入「$VIRTUAL_SINK_LABEL」，变声软件把处理后输出送入「$VC_RETURN_SINK_LABEL」，MicMask 发送输入选择「$VC_RETURN_SOURCE_LABEL」。退出软件时会自动卸载本次创建的端点；系统默认设备不会被改回用户后来选的其他设备。"
            else "PipeWire/PulseAudio 已接受创建请求，但部分设备暂未出现在列表中；请刷新设备或重启音频会话。"
        diagnostic(if (virtualMicReady()) 'I' else 'W', message)
        return message
    }

    /** Unloads only module IDs loaded by this process, in dependency order. */
    @Synchronized fun stopVirtualMic(): String = stopVirtualMicInternal(maxAttempts = 1, allowLeftoverCleanup = true)

    @Synchronized internal fun stopVirtualMicForExit(maxAttempts: Int = 4): String =
        stopVirtualMicInternal(maxAttempts = maxAttempts.coerceIn(1, 4), allowLeftoverCleanup = false)

    private fun stopVirtualMicInternal(maxAttempts: Int, allowLeftoverCleanup: Boolean): String {
        if (!ownedModules.ownsAny()) {
            if (allowLeftoverCleanup) return cleanupMatchingLeftoverVirtualMic()
            return if (sessionState() != null) recoverStaleVirtualMic() else "没有由本进程创建的虚拟麦克风模块需要卸载。"
        }
        val original = defaultsBeforeVirtualMic ?: sessionState()?.defaults
        val defaultsOk = original?.let { restoreDefaultsOwnedBySession(it, "停止虚拟麦克风") } ?: true
        val failed = ownedModules.stopWithRetries(maxAttempts) { attempt ->
            diagnostic('W', "卸载虚拟麦克风模块失败，准备重试（${attempt + 1}/$maxAttempts）")
            Thread.sleep(150L * attempt)
        }
        refreshDevices()
        if (!ownedModules.ownsAny()) clearSessionState() else persistSessionState()
        val msg = when {
            failed.isNotEmpty() -> "部分虚拟麦克风模块暂时无法卸载（模块 ID：${failed.joinToString()}）；保留记录以便稍后重试。${if (defaultsOk) "" else " 系统默认音频设备恢复核验失败。"}"
            !defaultsOk -> "已卸载本次创建的虚拟麦克风和回采模块，但恢复默认设备失败；请检查系统音频设置。"
            else -> "已卸载本次运行创建的虚拟麦克风和变声回采模块；用户后来选的其他默认设备及原有端点未改动。"
        }
        DeskLog.i("音频", msg)
        return msg
    }

    /** Manual recovery remains explicit; normal exit and the next launch use the persistent exact-ID recovery path. */
    private fun cleanupMatchingLeftoverVirtualMic(): String {
        if (!available) return "PipeWire/PulseAudio 服务不可用；未修改任何音频模块。"
        val listed = command(listOf("pactl", "list", "short", "modules"), 1500)
        if (listed.code != 0) return "无法读取 PipeWire/PulseAudio 模块列表；未修改任何音频模块。"
        val candidates = identifyVirtualMicModules(listed.output)
        if (candidates.isEmpty) return "没有找到参数与 MicMask 完全匹配的遗留模块；未修改任何音频设备。"

        val defaults = readDefaultDevices()
            ?: return "无法确认当前系统默认播放/录音设备；为避免中断默认音频，未清理遗留模块。"
        if (defaults.sink in setOf(VIRTUAL_SINK_NAME, VC_RETURN_SINK_NAME) || defaults.source in setOf(VIRTUAL_SOURCE_NAME, VC_RETURN_SOURCE_NAME, "$VIRTUAL_SINK_NAME.monitor", "$VC_RETURN_SINK_NAME.monitor")) {
            return "遗留 MicMask 端点仍是系统默认设备；请先在系统音频设置中切换默认播放/录音设备，再手动清理。"
        }

        val failed = ArrayList<String>()
        for (id in (candidates.sourceIds + candidates.returnSourceIds).asReversed()) {
            if (!unloadStillMatchingVirtualMicModule(id, source = true)) failed += id
        }
        // Keep the null sink while any matching remap source could still depend on it.
        if (failed.isEmpty()) for (id in (candidates.sinkIds + candidates.returnSinkIds).asReversed()) {
            if (!unloadStillMatchingVirtualMicModule(id, source = false)) failed += id
        }

        refreshDevices()
        val defaultsOk = restoreDefaultsAfterLeftoverCleanup(defaults)
        val count = candidates.allIds.size
        val msg = when {
            failed.isNotEmpty() -> "遗留 MicMask 模块清理未完成（模块 ID：${failed.joinToString()}）；未匹配的模块未触碰。${if (defaultsOk) "" else " 系统默认音频设备恢复核验失败。"}"
            !defaultsOk -> "已清理匹配的遗留 MicMask 模块，但系统默认设备恢复核验失败；请检查音频设置。"
            else -> "已手动清理 $count 个参数精确匹配的遗留 MicMask 模块；其他模块和原系统默认设备未改动。"
        }
        DeskLog.i("音频", msg)
        return msg
    }

    /** Re-check the ID and full signature immediately before unloading to avoid acting on a stale/reused module ID. */
    private fun unloadStillMatchingVirtualMicModule(id: String, source: Boolean): Boolean {
        val listed = command(listOf("pactl", "list", "short", "modules"), 1500)
        if (listed.code != 0) return false
        val current = parsePulseModules(listed.output).firstOrNull { it.id == id } ?: return true
        val expectedIds = identifyVirtualMicModules(listed.output)
        val endpointName = when {
            source && id in expectedIds.sourceIds -> VIRTUAL_SOURCE_NAME
            source && id in expectedIds.returnSourceIds -> VC_RETURN_SOURCE_NAME
            !source && id in expectedIds.sinkIds -> VIRTUAL_SINK_NAME
            !source && id in expectedIds.returnSinkIds -> VC_RETURN_SINK_NAME
            else -> null
        }
        val stillMatches = endpointName != null
        if (!stillMatches) {
            diagnostic('W', "遗留模块 ID=$id 在清理前已不再匹配 MicMask 模块签名；拒绝卸载（${current.name}）")
            return false
        }
        val defaults = readDefaultDevices() ?: run {
            diagnostic('W', "清理遗留模块 ID=$id 前无法确认默认设备；拒绝卸载")
            return false
        }
        if (source && defaults.source == endpointName || !source && defaults.sink == endpointName) {
            diagnostic('W', "清理遗留模块 ID=$id 前该 MicMask 端点仍是对应默认设备；拒绝卸载")
            return false
        }
        return unloadTrackedModule(id)
    }

    private fun restoreDefaultsAfterLeftoverCleanup(previous: PulseDefaults): Boolean {
        val current = readDefaultDevices() ?: return false
        val changes = leftoverDefaultsToRestore(current, previous)
        for ((kind, name) in changes) {
            val result = command(listOf("pactl", "set-default-$kind", name), 1500)
            if (result.code != 0) {
                DeskLog.w("音频", "清理遗留虚拟麦克风后恢复默认${if (kind == "sink") "播放" else "录音"}端点「$name」失败：${result.failureDetails()}")
                return false
            }
        }
        val actual = readDefaultDevices() ?: return false
        return actual.sink !in setOf(VIRTUAL_SINK_NAME, VC_RETURN_SINK_NAME) && actual.source !in setOf(VIRTUAL_SOURCE_NAME, VC_RETURN_SOURCE_NAME)
    }

    /** Used by self-tests and troubleshooting. */
    fun refreshDevices() { synchronized(this) { cached = null; cachedAt = 0L; probeAt = 0L } }

    interface CaptureStream : AutoCloseable {
        val processId: Long
        val channels: Int
        fun alive(): Boolean
        fun availableBytes(): Int
        fun readFully(bytes: ByteArray): Int
        fun skipAligned(bytes: Int, alignment: Int): Int
        fun errorText(): String
        fun failureReason(): String
    }

    class Capture private constructor(private val process: Process, private val errors: AtomicReference<String>, override val channels: Int) : CaptureStream {
        override val processId: Long get() = process.pid()
        private val input: InputStream = process.inputStream
        private val closed = AtomicBoolean(false)
        override fun alive(): Boolean = process.isAlive
        override fun availableBytes(): Int = runCatching { input.available() }.getOrDefault(0)
        override fun readFully(bytes: ByteArray): Int {
            var off = 0
            while (off < bytes.size) {
                val n = input.read(bytes, off, bytes.size - off)
                if (n < 0) return if (off == 0) -1 else off
                if (n == 0) continue
                off += n
            }
            return off
        }
        override fun skipAligned(bytes: Int, alignment: Int): Int {
            var left = bytes - bytes % alignment
            val tmp = ByteArray(minOf(8192, maxOf(alignment, left)))
            var skipped = 0
            while (left > 0) {
                val n = readSome(input, tmp, 0, minOf(left, tmp.size))
                if (n <= 0) break
                val aligned = n - n % alignment
                skipped += aligned; left -= aligned
            }
            return skipped
        }
        override fun errorText(): String = errors.get()
        override fun failureReason(): String {
            errorText().trim().takeIf { it.isNotEmpty() }?.let { return it }
            return if (process.isAlive) "parec 音频流提前结束" else
                "parec 进程异常退出（退出码 ${runCatching { process.exitValue() }.getOrDefault(-1)}）"
        }
        override fun close() { if (closed.compareAndSet(false, true)) closeProcess(process, input, null) }

        companion object {
            fun open(device: String?, channels: Int): Capture {
                requireUtilities(listOf("pactl", "parec"))
                check(available) { statusMessage(listOf("pactl", "parec")) }
                val selected = validateSelectedEndpoint(device, inputs(), "录音")
                val args = mutableListOf("parec", "--raw", "--format=s16le", "--rate=48000", "--channels=$channels", "--latency-msec=20", "--client-name=MicMask")
                if (selected != null) { args += "--device"; args += selected }
                val (p, errors) = startTrackedAudioChild(args)
                Thread.sleep(80)
                if (!p.isAlive) { val why = errors.get().ifBlank { "parec 提前退出（${p.exitValue()}）" }; closeProcess(p, p.inputStream, null); throw IllegalStateException(why) }
                return Capture(p, errors, channels)
            }
        }
    }

    class Playback private constructor(private val process: Process, private val errors: AtomicReference<String>, val channels: Int) : AutoCloseable {
        val processId: Long get() = process.pid()
        private val output: OutputStream = process.outputStream
        val alive: Boolean get() = process.isAlive
        fun write(bytes: ByteArray, length: Int) { output.write(bytes, 0, length); output.flush() }
        fun errorText() = errors.get()
        override fun close() { closeProcess(process, null, output) }

        companion object {
            fun open(device: String?, channels: Int): Playback {
                requireUtilities(listOf("pactl", "paplay"))
                check(available) { statusMessage(listOf("pactl", "paplay")) }
                val selected = validateSelectedEndpoint(device, outputs(), "播放")
                val args = mutableListOf("paplay", "--raw", "--format=s16le", "--rate=48000", "--channels=$channels", "--latency-msec=30", "--client-name=MicMask")
                if (selected != null) { args += "--device"; args += selected }
                val (p, errors) = startTrackedAudioChild(args)
                Thread.sleep(80)
                if (!p.isAlive) { val why = errors.get().ifBlank { "paplay 提前退出（${p.exitValue()}）" }; p.destroyForcibly(); throw IllegalStateException(why) }
                return Playback(p, errors, channels)
            }
        }
    }

    private fun start(args: List<String>): Pair<Process, AtomicReference<String>> {
        val executable = findExecutable(args.firstOrNull().orEmpty())
            ?: throw MissingLinuxAudioUtilityException(listOf(args.firstOrNull().orEmpty().ifBlank { "未知命令" }))
        val p = ProcessBuilder(listOf(executable) + args.drop(1)).start()
        val error = AtomicReference("")
        diagnostic('I', "启动音频子进程 pid=${p.pid()}：${args.joinToString(" ") { oneLine(it, 180) }}")
        Thread({ runCatching { p.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.forEach { line ->
            val cleaned = oneLine(line, 500)
            error.updateAndGet { if (it.isEmpty()) cleaned else "$it\n$cleaned" }
            diagnosticThrottled("stderr:${p.pid()}:$cleaned", 'W', "音频子进程 stderr pid=${p.pid()}：$cleaned", 5000)
        } } } }, "mm-pulse-stderr").apply { isDaemon = true; start() }
        return p to error
    }

    private fun closeProcess(process: Process, input: InputStream?, output: OutputStream?) {
        try {
            runCatching { input?.close() }; runCatching { output?.close() }
            runCatching { process.destroy() }
            runCatching { if (!process.waitFor(150, TimeUnit.MILLISECONDS)) { process.destroyForcibly(); process.waitFor(500, TimeUnit.MILLISECONDS) } }
        } finally {
            activePcmProcesses.remove(process.pid(), process)
        }
    }

    private fun readSome(input: InputStream, dst: ByteArray, off: Int, len: Int): Int = runCatching { input.read(dst, off, len) }.getOrDefault(-1)

    private fun command(args: List<String>, timeoutMs: Long): CommandResult {
        val started = System.nanoTime()
        val result = runCatching {
            val executable = findExecutable(args.firstOrNull().orEmpty())
                ?: throw MissingLinuxAudioUtilityException(listOf(args.firstOrNull().orEmpty().ifBlank { "未知命令" }))
            val builder = ProcessBuilder(listOf(executable) + args.drop(1))
            if (args.firstOrNull() == "pactl") {
                builder.environment()["LC_ALL"] = "C"
                builder.environment()["LANG"] = "C"
                builder.environment()["LANGUAGE"] = "C"
            }
            val p = builder.start()
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val stdoutReader = Thread({ runCatching { p.inputStream.use { it.copyTo(stdout) } } }, "mm-pactl-stdout").apply { isDaemon = true; start() }
            val stderrReader = Thread({ runCatching { p.errorStream.use { it.copyTo(stderr) } } }, "mm-pactl-stderr").apply { isDaemon = true; start() }
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroyForcibly()
                p.waitFor(500, TimeUnit.MILLISECONDS)
            }
            stdoutReader.join(500)
            stderrReader.join(500)
            val outText = stdout.toString(Charsets.UTF_8)
            val errText = stderr.toString(Charsets.UTF_8)
            if (finished) CommandResult(p.exitValue(), outText, errText)
            else CommandResult(-1, outText, listOf(errText, "command timed out").filter(String::isNotBlank).joinToString("; "))
        }.getOrElse { error ->
            val code = if (error is MissingLinuxAudioUtilityException) 127 else -1
            CommandResult(code, "", error.message ?: error.javaClass.simpleName)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val diagnosticStderr = diagnosticStderrFor(args, result)
        val stderrDetails = diagnosticStderr.takeIf(String::isNotBlank)?.let { "；stderr=${oneLine(it, 500)}" }.orEmpty()
        val details = commandOutputSummary(args, result.output) + stderrDetails
        val routineJsonListing = isPactlJsonEndpointList(args)
        // Endpoint inventory has its own concise snapshot log. Avoid a timing-varying command log on every watcher poll.
        if (!routineJsonListing || result.code != 0 || diagnosticStderr.isNotBlank()) {
            diagnosticThrottled(
                "command:${args.joinToString(" ")}",
                if (result.code == 0 && diagnosticStderr.isBlank()) 'I' else 'W',
                "命令 ${args.joinToString(" ") { oneLine(it, 180) }} → exit=${result.code}, ${elapsedMs}ms；$details",
            )
        }
        return result
    }

    private fun isPactlJsonEndpointList(args: List<String>): Boolean =
        args.size == 5 && args.take(4) == listOf("pactl", "-f", "json", "list") && args[4] in setOf("sinks", "sources")

    /** Ignore only pactl's known character-conversion warning when a successful endpoint command returned valid JSON. */
    private fun diagnosticStderrFor(args: List<String>, result: CommandResult): String {
        if (result.code != 0 || !isPactlJsonEndpointList(args) || runCatching { parseJsonArray(result.output) }.isFailure) return result.stderr
        return Regex("Invalid non-ASCII character: 0x[0-9a-fA-F]{8}")
            .replace(result.stderr, "")
            .replace(Regex("[\\s,;]+"), " ")
            .trim()
    }

    internal fun diagnosticStderrForTest(args: List<String>, result: CommandResult): String = diagnosticStderrFor(args, result)

    /** Test hook: verifies that command stderr cannot be mistaken for machine-readable stdout. */
    internal fun commandForTest(args: List<String>): CommandResult = command(args, 3000)

    /** Shared, bounded pactl entry point for the process-capture routing layer. */
    internal fun routingCommand(args: List<String>, timeoutMs: Long = 2500): CommandResult = command(args, timeoutMs)

    private fun CommandResult.failureDetails(): String = oneLine(
        listOf(output, stderr).filter(String::isNotBlank).joinToString(" | ").ifBlank { "无额外输出" }, 900,
    )
}
