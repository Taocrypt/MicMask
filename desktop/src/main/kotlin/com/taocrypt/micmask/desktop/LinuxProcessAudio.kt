package com.taocrypt.micmask.desktop

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Per-process/system-mix capture built on the PipeWire Pulse compatibility API.
 *
 * PulseAudio has no equivalent of WASAPI process loopback. We therefore route eligible
 * sink-inputs through a private null sink, capture its monitor, and loop that monitor back
 * to each original sink. Only streams still routed through our private sink are restored;
 * user changes made while capture is active are respected. No default device is changed.
 */
object LinuxProcessAudio {
    internal data class SinkInput(
        val id: Int,
        val pid: Int?,
        val executable: String,
        val application: String,
        val sinkName: String,
        val corked: Boolean,
    )

    internal data class StaleCaptureModule(val id: String, val name: String, val sinkName: String, val tokens: Set<String>)

    /** Recognize only exact MicMask temporary-capture signatures with an owner PID that has exited. */
    internal fun identifyStaleModules(raw: String, processExists: (Long) -> Boolean): List<StaleCaptureModule> {
        val records = LinuxAudio.parsePulseModules(raw)
        val sinks = records.mapNotNull { row ->
            if (row.name != "module-null-sink") return@mapNotNull null
            val args = row.arguments.split(Regex("\\s+")).filter(String::isNotBlank).toSet()
            val sink = args.firstOrNull { it.startsWith("sink_name=micmask_appcap_") }?.removePrefix("sink_name=") ?: return@mapNotNull null
            if (args != setOf("sink_name=$sink", "rate=48000", "channels=2", "sink_properties=device.description=MicMask-App-Capture")) return@mapNotNull null
            val pid = sink.removePrefix("micmask_appcap_").substringBefore('_').toLongOrNull() ?: return@mapNotNull null
            if (processExists(pid)) return@mapNotNull null
            StaleCaptureModule(row.id, row.name, sink, args)
        }
        val staleSinks = sinks.mapTo(hashSetOf()) { it.sinkName }
        val loops = records.mapNotNull { row ->
            if (row.name != "module-loopback") return@mapNotNull null
            val args = row.arguments.split(Regex("\\s+")).filter(String::isNotBlank).toSet()
            val source = args.firstOrNull { it.startsWith("source=micmask_appcap_") }?.removePrefix("source=") ?: return@mapNotNull null
            val sinkName = source.removeSuffix(".monitor")
            if (sinkName !in staleSinks || source != "$sinkName.monitor") return@mapNotNull null
            val original = args.firstOrNull { it.startsWith("sink=") } ?: return@mapNotNull null
            if (args != setOf("source=$source", original, "latency_msec=30", "source_dont_move=true", "sink_dont_move=true", "source_output_properties=application.name=MicMask-App-Capture")) return@mapNotNull null
            StaleCaptureModule(row.id, row.name, sinkName, setOf("source=$source", original))
        }
        return loops + sinks
    }

    /** Remove only MicMask app-capture modules owned by processes that have exited. */
    fun recoverStaleCaptureModules(): String {
        val missing = LinuxAudio.missingUtilities(listOf("pactl"))
        if (missing.isNotEmpty()) return "按应用捕获模块恢复跳过：${LinuxAudio.utilityInstallMessage(missing)}"
        if (!LinuxAudio.available) return "按应用捕获模块恢复跳过：${LinuxAudio.statusMessage(listOf("pactl"))}"
        val listed = LinuxAudio.routingCommand(listOf("pactl", "list", "short", "modules"))
        if (listed.code != 0) return "按应用捕获模块恢复失败：无法枚举 Pulse 模块"
        val stale = identifyStaleModules(listed.output) { pid -> runCatching { ProcessHandle.of(pid).orElse(null) != null }.getOrDefault(false) }
        if (stale.isEmpty()) return "没有已退出 MicMask 进程遗留的按应用捕获模块"
        val failedSinks = hashSetOf<String>()
        val failedIds = arrayListOf<String>()
        var removed = 0
        for (loop in stale.filter { it.name == "module-loopback" }.asReversed()) {
            if (PactlBackend.removeOwnedModule(loop.id, loop.tokens, loop.name)) removed++ else { failedSinks += loop.sinkName; failedIds += loop.id }
        }
        for (sink in stale.filter { it.name == "module-null-sink" }.asReversed()) {
            if (sink.sinkName in failedSinks) continue
            if (PactlBackend.removeOwnedModule(sink.id, sink.tokens, sink.name)) removed++ else failedIds += sink.id
        }
        LinuxAudio.refreshDevices()
        return "已回收 $removed 个孤儿按应用捕获模块" + if (failedIds.isEmpty()) "" else "；模块 ${failedIds.joinToString()} 未能安全卸载，依赖 sink 已保留"
    }

    internal fun parseSinkInputs(sinksJson: String, inputsJson: String): List<SinkInput> = runCatching {
        val sinks = JSONArray(sinksJson)
        val sinkNames = buildMap<Int, String> {
            for (i in 0 until sinks.length()) {
                val row = sinks.optJSONObject(i) ?: continue
                val id = row.optInt("index", -1)
                val name = row.optString("name").takeIf(String::isNotBlank)
                if (id >= 0 && name != null) put(id, name)
            }
        }
        val inputs = JSONArray(inputsJson)
        buildList {
            for (i in 0 until inputs.length()) {
                val row = inputs.optJSONObject(i) ?: continue
                val id = row.optInt("index", -1)
                val sinkName = sinkNames[row.optInt("sink", -1)] ?: continue
                val p = row.optJSONObject("properties") ?: JSONObject()
                val pid = listOf("application.process.id", "process.id").firstNotNullOfOrNull { key ->
                    p.opt(key)?.toString()?.toIntOrNull()?.takeIf { it > 0 }
                }
                val binary = listOf("application.process.binary", "application.process.name", "process.binary")
                    .firstNotNullOfOrNull { p.optString(it).takeIf(String::isNotBlank) }.orEmpty()
                val app = listOf("application.name", "media.name", "node.name")
                    .firstNotNullOfOrNull { p.optString(it).takeIf(String::isNotBlank) }.orEmpty()
                add(SinkInput(id, pid, binary, app, sinkName, row.optBoolean("corked", false)))
            }
        }
    }.getOrDefault(emptyList())

    /** Current playback clients, in Windows UI-compatible form. Only applications with a Pulse playback stream appear. */
    fun sessions(): List<NativeAudio.AppSession> {
        if (!LinuxAudio.available) return emptyList()
        val rows = readSinkInputs() ?: return emptyList()
        return rows.filter { it.pid != null && it.executable.isNotBlank() }
            .groupBy { it.pid!! }
            .map { (pid, streams) ->
                val row = streams.maxByOrNull { !it.corked }!!
                NativeAudio.AppSession(pid, streams.any { !it.corked }, 0f, row.executable)
            }
            .sortedWith(compareByDescending<NativeAudio.AppSession> { it.active }.thenBy { it.exe.lowercase() })
    }

    private fun readSinkInputs(): List<SinkInput>? {
        val sinks = LinuxAudio.routingCommand(listOf("pactl", "-f", "json", "list", "sinks"))
        val inputs = LinuxAudio.routingCommand(listOf("pactl", "-f", "json", "list", "sink-inputs"))
        if (sinks.code != 0 || inputs.code != 0) return null
        return parseSinkInputs(sinks.output, inputs.output)
    }

    internal interface Backend {
        fun sinkInputs(): List<SinkInput>?
        fun currentSink(inputId: Int): String?
        fun sinkExists(sinkName: String): Boolean
        fun createNullSink(sinkName: String): String?
        fun createLoopback(sourceName: String, sinkName: String, clientName: String): String?
        fun move(inputId: Int, sinkName: String): Boolean
        fun removeOwnedModule(id: String, expectedTokens: Set<String>, expectedName: String): Boolean
    }

    private object PactlBackend : Backend {
        private fun json(args: List<String>) = LinuxAudio.routingCommand(args)

        override fun sinkInputs(): List<SinkInput>? {
            val sinks = json(listOf("pactl", "-f", "json", "list", "sinks"))
            val inputs = json(listOf("pactl", "-f", "json", "list", "sink-inputs"))
            if (sinks.code != 0 || inputs.code != 0) return null
            return parseSinkInputs(sinks.output, inputs.output)
        }

        override fun currentSink(inputId: Int): String? = sinkInputs()?.firstOrNull { it.id == inputId }?.sinkName

        override fun sinkExists(sinkName: String): Boolean {
            val result = json(listOf("pactl", "-f", "json", "list", "sinks"))
            if (result.code != 0) return false
            return runCatching {
                val a = JSONArray(result.output)
                (0 until a.length()).any { a.optJSONObject(it)?.optString("name") == sinkName }
            }.getOrDefault(false)
        }

        private fun loadModule(name: String, args: List<String>, required: Set<String>): String? {
            val created = json(listOf("pactl", "load-module", name) + args)
            if (created.code != 0) return null
            val id = LinuxAudio.parsePulseModuleId(created.output) ?: return null
            val listed = LinuxAudio.routingCommand(listOf("pactl", "list", "short", "modules"))
            if (listed.code != 0) return null
            val match = LinuxAudio.parsePulseModules(listed.output).firstOrNull { it.id == id && it.name == name } ?: return null
            val actual = match.arguments.split(Regex("\\s+")).filter(String::isNotBlank).toSet()
            return id.takeIf { required.all(actual::contains) }
        }

        override fun createNullSink(sinkName: String): String? {
            val args = listOf("sink_name=$sinkName", "rate=48000", "channels=2", "sink_properties=device.description=MicMask-App-Capture")
            return loadModule("module-null-sink", args, args.toSet())
        }

        override fun createLoopback(sourceName: String, sinkName: String, clientName: String): String? {
            val args = listOf("source=$sourceName", "sink=$sinkName", "latency_msec=30", "source_dont_move=true", "sink_dont_move=true", "source_output_properties=application.name=$clientName")
            return loadModule("module-loopback", args, setOf("source=$sourceName", "sink=$sinkName"))
        }

        override fun move(inputId: Int, sinkName: String): Boolean =
            json(listOf("pactl", "move-sink-input", inputId.toString(), sinkName)).code == 0

        override fun removeOwnedModule(id: String, expectedTokens: Set<String>, expectedName: String): Boolean {
            if (!id.matches(Regex("\\d+"))) return false
            val listed = LinuxAudio.routingCommand(listOf("pactl", "list", "short", "modules"))
            if (listed.code != 0) return false
            val row = LinuxAudio.parsePulseModules(listed.output).firstOrNull { it.id == id } ?: return true
            if (row.name != expectedName) return false
            val tokens = row.arguments.split(Regex("\\s+")).filter(String::isNotBlank).toSet()
            if (!expectedTokens.all(tokens::contains)) return false
            val unloaded = LinuxAudio.routingCommand(listOf("pactl", "unload-module", id))
            val check = LinuxAudio.routingCommand(listOf("pactl", "list", "short", "modules"))
            return check.code == 0 && id !in LinuxAudio.parsePulseModuleIds(check.output) && (unloaded.code == 0 || id !in LinuxAudio.parsePulseModuleIds(check.output))
        }
    }

    /** Owns temporary routing and makes bounded best-effort restoration on stream close. */
    internal class Router(
        private val selectedPid: Int,
        private val excludeSelected: Boolean,
        private val backend: Backend,
        private val ownPid: Int = ProcessHandle.current().pid().toInt(),
        private val sinkName: String,
        private val pollMs: Long = 700,
    ) : AutoCloseable {
        private data class Module(val id: String, val name: String, val tokens: Set<String>)
        private data class Moved(val originalSink: String)
        private val closed = AtomicBoolean(false)
        private val modules = mutableListOf<Module>()
        private val moved = linkedMapOf<Int, Moved>()
        private val seen = mutableSetOf<Int>()
        private val loopbacks = mutableMapOf<String, String>()
        private val failures = AtomicReference("")
        private val sourceName get() = "$sinkName.monitor"
        private val worker = Thread({
            while (!closed.get()) {
                runCatching { routeCurrentStreams() }.onFailure { setFailure(it.message ?: it.javaClass.simpleName) }
                try { Thread.sleep(pollMs.coerceAtLeast(100)) } catch (_: InterruptedException) { break }
            }
        }, "mm-linux-app-route").apply { isDaemon = true }

        fun start() {
            LinuxAudio.requireUtilities(listOf("pactl", "parec"))
            check(LinuxAudio.available) { LinuxAudio.statusMessage(listOf("pactl", "parec")) }
            val args = setOf("sink_name=$sinkName", "rate=48000", "channels=2", "sink_properties=device.description=MicMask-App-Capture")
            val sinkModule = backend.createNullSink(sinkName) ?: throw IllegalStateException("无法创建 Linux 按应用捕获用的临时音频端点")
            modules += Module(sinkModule, "module-null-sink", args)
            worker.start()
        }

        private fun processMatches(pid: Int?, target: Int): Boolean {
            if (pid == null || pid <= 0) return false
            if (pid == target) return true
            var current = runCatching { ProcessHandle.of(pid.toLong()).orElse(null) }.getOrNull() ?: return false
            repeat(64) {
                current = current.parent().orElse(null) ?: return false
                if (current.pid() == target.toLong()) return true
            }
            return false
        }

        private fun isMicMask(input: SinkInput): Boolean =
            processMatches(input.pid, ownPid) || input.application.contains("micmask", true) || input.executable.contains("micmask", true)

        private fun selected(input: SinkInput): Boolean = processMatches(input.pid, selectedPid)

        private fun eligible(input: SinkInput): Boolean {
            if (input.sinkName == sinkName || isMicMask(input) || input.application.contains("MicMask-App-Capture", true)) return false
            return if (excludeSelected) !selected(input) else selected(input)
        }

        @Synchronized internal fun routeCurrentStreams() {
            if (closed.get()) return
            val inputs = backend.sinkInputs() ?: run { setFailure("无法枚举 Pulse 播放流，按应用捕获将重试"); return }
            for (input in inputs) {
                val prior = moved[input.id]
                if (prior != null) {
                    if (input.sinkName != sinkName) moved.remove(input.id) // Respect a user's manual move during capture.
                    continue
                }
                if (input.id in seen || !eligible(input)) continue
                seen += input.id
                val tokenSet = setOf("source=$sourceName", "sink=${input.sinkName}")
                val loopback = loopbacks[input.sinkName] ?: backend.createLoopback(sourceName, input.sinkName, "MicMask-App-Capture")
                    ?.also { id ->
                        loopbacks[input.sinkName] = id
                        modules += Module(id, "module-loopback", tokenSet)
                    } ?: run { setFailure("无法创建到原输出 ${input.sinkName} 的捕获回放"); continue }
                if (loopback.isBlank()) continue
                if (backend.move(input.id, sinkName)) moved[input.id] = Moved(input.sinkName)
                else setFailure("无法将播放流 ${input.id} 路由到临时捕获端点")
            }
        }

        fun failure(): String = failures.get()
        fun managedSinkName(): String = sinkName

        private fun setFailure(message: String) {
            while (true) {
                val previous = failures.get()
                if (message in previous.split("; ")) return
                val updated = listOf(previous, message).filter(String::isNotBlank).joinToString("; ")
                if (failures.compareAndSet(previous, updated)) {
                    DeskLog.log('W', "音频", message)
                    return
                }
            }
        }

        @Synchronized override fun close() {
            if (!closed.compareAndSet(false, true)) return
            worker.interrupt()
            if (worker.isAlive && Thread.currentThread() !== worker) runCatching { worker.join(300) }
            val finalInputs = backend.sinkInputs()
            var preserveModules = finalInputs == null
            if (finalInputs == null) setFailure("无法核验捕获时的播放流路由；为避免中断其他应用，保留临时捕获模块")
            for ((id, original) in moved.toList().asReversed()) {
                val finalSink = finalInputs?.firstOrNull { it.id == id }?.sinkName
                if (finalSink != sinkName) continue // Removed stream or user manually changed its route.
                if (!backend.sinkExists(original.originalSink)) {
                    preserveModules = true
                    setFailure("原输出 ${original.originalSink} 已不存在；为避免中断播放流 $id，保留临时捕获模块")
                } else if (!backend.move(id, original.originalSink)) {
                    preserveModules = true
                    setFailure("无法将播放流 $id 恢复到 ${original.originalSink}；保留临时捕获模块")
                }
            }
            moved.clear()
            var loopbackFailed = false
            if (!preserveModules) {
                for (module in modules.filter { it.name == "module-loopback" }.asReversed()) {
                    if (!backend.removeOwnedModule(module.id, module.tokens, module.name)) {
                        loopbackFailed = true
                        setFailure("无法安全卸载按应用捕获 loopback ${module.id}")
                    }
                }
                for (module in modules.filter { it.name == "module-null-sink" }.asReversed()) {
                    if (loopbackFailed) setFailure("loopback 未卸载，保留其依赖 null sink ${module.id}")
                    else if (!backend.removeOwnedModule(module.id, module.tokens, module.name)) setFailure("无法安全卸载按应用捕获 null sink ${module.id}")
                }
            } else {
                setFailure("按应用捕获仍有播放流依赖临时端点；为避免破坏其他应用路由，保留本次创建的模块")
            }
            modules.clear()
            LinuxAudio.refreshDevices()
        }
    }

    private class RoutedCapture(private val pcm: LinuxAudio.CaptureStream, private val router: Router) : LinuxAudio.CaptureStream {
        override val processId get() = pcm.processId
        override val channels get() = pcm.channels
        override fun alive() = pcm.alive()
        override fun availableBytes() = pcm.availableBytes()
        override fun readFully(bytes: ByteArray) = pcm.readFully(bytes)
        override fun skipAligned(bytes: Int, alignment: Int) = pcm.skipAligned(bytes, alignment)
        override fun errorText() = listOf(pcm.errorText(), router.failure()).filter(String::isNotBlank).joinToString("; ")
        override fun failureReason() = listOf(pcm.failureReason(), router.failure()).filter(String::isNotBlank).joinToString("; ")
        override fun close() {
            runCatching { pcm.close() }
            router.close()
        }
    }

    /** include=false selector: capture only that process; exclude=true: capture all desktop playback except it and MicMask. */
    fun openCapture(pid: Int, exclude: Boolean, channels: Int): LinuxAudio.CaptureStream {
        require(pid > 0) { "Linux 按应用捕获需要有效的进程 ID" }
        LinuxAudio.requireUtilities(listOf("pactl", "parec"))
        check(LinuxAudio.available) { LinuxAudio.statusMessage(listOf("pactl", "parec")) }
        val suffix = java.security.SecureRandom().nextInt().toUInt().toString(16).takeLast(8)
        val sink = "micmask_appcap_${ProcessHandle.current().pid()}_$suffix"
        val router = Router(pid, exclude, PactlBackend, sinkName = sink)
        router.start()
        LinuxAudio.refreshDevices()
        try {
            var last: Throwable? = null
            repeat(12) {
                try {
                    return RoutedCapture(LinuxAudio.Capture.open("$sink.monitor", channels), router)
                } catch (t: Throwable) {
                    last = t
                    Thread.sleep(80)
                    LinuxAudio.refreshDevices()
                }
            }
            throw IllegalStateException("PipeWire 未及时公开按应用捕获 monitor：${last?.message ?: "未知错误"}", last)
        } catch (t: Throwable) {
            router.close()
            throw t
        }
    }
}
