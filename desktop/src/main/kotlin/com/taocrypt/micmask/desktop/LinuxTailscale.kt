package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.ts.TsPeer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Read-only integration with the user's existing Linux Tailscale client.
 * It never starts/stops tailscaled, runs `tailscale up`, edits Serve/firewall settings,
 * or downloads a MicMask plugin. The normal OS network stack carries the MicMask link.
 */
internal object LinuxTailscaleCli {
    internal data class Snapshot(
        val backendState: String,
        val ips: List<String>,
        val selfName: String,
        val tailnet: String,
        val health: List<String>,
        val peers: List<TsPeer>,
        val loginUrl: String?,
    ) {
        val running: Boolean get() = backendState.equals("Running", ignoreCase = true)
    }

    private const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024
    private const val DEFAULT_TIMEOUT_MS = 3_000L

    val available: Boolean get() = executablePath() != null

    internal fun executablePath(
        pathEnv: String? = System.getenv("PATH"),
        systemDirs: List<File> = listOf(File("/usr/bin"), File("/usr/local/bin"), File("/usr/sbin"), File("/bin"), File("/sbin")),
    ): String? {
        val dirs = pathEnv.orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() }
        val candidates = dirs.map { File(it, "tailscale") } + systemDirs.map { File(it, "tailscale") }
        return candidates.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
    }

    fun status(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Snapshot {
        val executable = executablePath()
            ?: throw IllegalStateException("未找到系统 tailscale 命令；请安装并登录发行版提供的 Tailscale 客户端")
        return status(executable, timeoutMs)
    }

    internal fun status(executable: String, timeoutMs: Long): Snapshot {
        val process = try {
            ProcessBuilder(executable, "status", "--json").start()
        } catch (e: Exception) {
            throw IllegalStateException("无法运行系统 Tailscale 客户端：${safeMessage(e.message)}", e)
        }
        val stdout = CompletableFuture.supplyAsync { process.inputStream.use(::readBoundedUtf8) }
        val stderr = CompletableFuture.supplyAsync { process.errorStream.use(::readBoundedUtf8) }
        try {
            if (!process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)) {
                process.destroy()
                if (!process.waitFor(150, TimeUnit.MILLISECONDS)) process.destroyForcibly()
                throw IllegalStateException("读取系统 Tailscale 状态超时；请检查 tailscaled 服务")
            }
            val out = stdout.get(1, TimeUnit.SECONDS).trim()
            val err = stderr.get(1, TimeUnit.SECONDS).trim()
            if (out.isBlank()) {
                val detail = safeMessage(err).ifBlank { "退出码 ${process.exitValue()}" }
                throw IllegalStateException("无法读取系统 Tailscale 状态：$detail")
            }
            val parsed = try { parseStatus(out) } catch (e: Exception) {
                if (process.exitValue() != 0) {
                    val detail = safeMessage(err).ifBlank { "退出码 ${process.exitValue()}" }
                    throw IllegalStateException("系统 Tailscale 状态不可用：$detail", e)
                }
                throw IllegalStateException("系统 Tailscale 返回了无法识别的状态数据", e)
            }
            if (process.exitValue() != 0 && !parsed.running && parsed.backendState.isBlank()) {
                val detail = safeMessage(err).ifBlank { "退出码 ${process.exitValue()}" }
                throw IllegalStateException("系统 Tailscale 尚未就绪：$detail")
            }
            return parsed
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            process.destroyForcibly()
            throw IllegalStateException("读取系统 Tailscale 状态失败：${safeMessage(e.message)}", e)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    internal fun parseStatus(json: String): Snapshot {
        require(json.toByteArray(StandardCharsets.UTF_8).size <= MAX_OUTPUT_BYTES) { "status output too large" }
        val root = JSONObject(json)
        val self = root.optJSONObject("Self") ?: root.optJSONObject("self") ?: JSONObject()
        val backend = root.optString("BackendState", root.optString("backendState", ""))
        val ips = strings(self, "TailscaleIPs").ifEmpty { strings(root, "TailscaleIPs") }
        val selfName = self.optString("HostName").ifBlank { self.optString("DNSName").trimEnd('.') }
        val selfId = self.optString("ID")
        val selfIps = ips.toSet()
        val peersObj = root.optJSONObject("Peer") ?: root.optJSONObject("Peers") ?: JSONObject()
        val peers = ArrayList<TsPeer>()
        val keys = peersObj.keys()
        while (keys.hasNext()) {
            val peer = runCatching { peersObj.optJSONObject(keys.next()) }.getOrNull() ?: continue
            val peerId = peer.optString("ID")
            val peerIps = strings(peer, "TailscaleIPs")
            if ((selfId.isNotBlank() && selfId == peerId) || peerIps.any { it in selfIps }) continue
            val name = peer.optString("HostName").ifBlank { peer.optString("DNSName").trimEnd('.') }
            val dns = peer.optString("DNSName").trimEnd('.')
            peers += TsPeer(name, dns, peer.optString("OS"), peerIps, peer.optBoolean("Online"))
        }
        val current = root.opt("CurrentTailnet")
        val tailnet = when (current) {
            is JSONObject -> current.optString("Name").ifBlank { current.optString("DisplayName") }
                .ifBlank { current.optString("MagicDNSSuffix").trimEnd('.') }
            is String -> current
            else -> root.optString("MagicDNSSuffix").trimEnd('.')
        }
        val health = strings(root, "Health")
        val loginUrl = root.optString("AuthURL").ifBlank { root.optString("LoginURL") }.ifBlank { null }
        return Snapshot(backend, ips, selfName, tailnet, health, peers, loginUrl)
    }

    private fun strings(obj: JSONObject, key: String): List<String> {
        val array: JSONArray = obj.optJSONArray(key) ?: return emptyList()
        return List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }

    private fun readBoundedUtf8(input: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_OUTPUT_BYTES) throw IOException("Tailscale status output too large")
            out.write(buf, 0, n)
        }
        return out.toString(StandardCharsets.UTF_8)
    }

    private fun safeMessage(value: String?): String = value.orEmpty()
        .replace(Regex("[\\p{Cntrl}&&[^\\r\\n\\t]]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(240)
}
