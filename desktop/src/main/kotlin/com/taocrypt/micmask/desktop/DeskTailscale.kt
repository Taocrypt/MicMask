package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.ts.TsBridge as TsPluginBridge
import com.taocrypt.micmask.ts.TsPeer
import com.taocrypt.micmask.ts.TsPlugin
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 远程连接（Tailscale，实验）：插件 plugins/tailscale（用户态 tsnet 节点，不建虚拟网卡、不要管理员权限）。
 *  - 插件**在线下载、不内置**：用户在设置里首次打开时，按 [MANIFEST_GH]（GitHub Release「[PLUGIN_TAG]」的 manifest.json）下载 windows-x64 的 dll，
 *    下载顺序与应用内更新相同（[Updater.plan]：用户镜像 / 直连与候选镜像测速），按清单里的 SHA-256 与大小校验，加载前再校验一次。
 *    清单本身优先直连 GitHub；直连不通时用镜像，但要求至少两个不同镜像返回**完全相同**的清单（防止单个镜像篡改 sha256）。
 *    这个 Release 还没发布时（清单 404），界面提示「插件尚未发布」，不报错。发插件需单独授权（打 ts-plugin-v* 标签）。
 *  - 登录：节点返回 login.tailscale.com 的网址，用系统浏览器打开；也支持自建 Headscale（控制服务器地址）。
 *  - 遥测默认关：插件以 uploadLogs=false 启动（TS_NO_LOGS_NO_SUPPORT，不向 log.tailscale.com 上传日志）。
 *  - 接收端：节点在线后把 47310（TCP + UDP）暴露到 tailnet（expose → 127.0.0.1:47310），本机 tailnet 地址并入「本机地址」和二维码；
 *    tailnet 里没有组播，不做 mDNS 广播——发送端改从节点的 peers 列表选设备。
 *  - 发送端：连 tailnet 地址（100.64.0.0/10、fd7a:115c:a1e0::/48、*.ts.net、peer 名）时经共享协议的 TsBridge.route 走插件 dial 出来的本机端口。
 * 与共享协议的衔接只用 app/…/link/MmLinkNet.kt 里已有的 com.taocrypt.micmask.link.TsBridge 接口（本文件的 [LinkAdapter]），不改共享代码。
 */
object DeskTailscale {
    /** 插件 Release 标签（发插件时改这里；暂无该 Release 时界面显示「插件尚未发布」） */
    const val PLUGIN_TAG = "ts-plugin-v0.1.0"
    const val MANIFEST_GH = "https://github.com/Taocrypt/MicMask/releases/download/$PLUGIN_TAG/manifest.json"
    const val TERMS = "https://tailscale.com/terms"
    const val PRIVACY = "https://tailscale.com/privacy-policy"

    enum class Phase { OFF, CHECKING, NOT_PUBLISHED, DOWNLOADING, STARTING, NEEDS_LOGIN, RUNNING, ERROR }

    var phase by mutableStateOf(Phase.OFF); private set
    var message by mutableStateOf(""); private set
    var progress by mutableStateOf(-1f); private set
    var loginUrl by mutableStateOf<String?>(null); private set
    var ips by mutableStateOf(listOf<String>()); private set
    var selfName by mutableStateOf(""); private set
    var tailnet by mutableStateOf(""); private set
    var peers by mutableStateOf(listOf<TsPeer>()); private set
    var pluginVersion by mutableStateOf(""); private set
    var health by mutableStateOf(listOf<String>()); private set

    /** 用户开关（持久化）；首次打开要先同意说明（[consented]） */
    var enabled by mutableStateOf(Settings.getBool("ts_on", false)); private set
    var consented: Boolean
        get() = Settings.getBool("ts_consent", false)
        set(v) = Settings.setBool("ts_consent", v)
    var controlUrl: String
        get() = Settings.get("ts_control")
        set(v) = Settings.set("ts_control", v.trim())

    val dir: File get() = File(SingleInstance.defaultDir, "plugins/tailscale").apply { mkdirs() }
    private val stateDir get() = File(dir, "state")
    @Volatile private var bridge: TsPluginBridge? = null
    @Volatile private var gen = 0
    private val log: (String) -> Unit = { DeskLog.i("网络", "Tailscale：$it") }

    /** tsnet 主机名：小写字母数字和连字符，≤ 63（tailnet 里显示、MagicDNS 名） */
    fun hostName(dev: String = DeskLink.deviceName): String =
        dev.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-').take(63).ifEmpty { "micmask-pc" }

    /** tailnet 地址或名字（CGNAT 100.64.0.0/10、Tailscale ULA fd7a:115c:a1e0::/48、*.ts.net、当前 peers 里的名字） */
    fun isTailnet(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").lowercase()
        val v4 = h.split('.').mapNotNull { it.toIntOrNull() }
        if (v4.size == 4 && h.count { it == '.' } == 3 && v4[0] == 100 && v4[1] in 64..127) return true
        if (h.startsWith("fd7a:115c:a1e0:")) return true
        if (h.endsWith(".ts.net") || h.endsWith(".ts.net.")) return true
        return peers.any { p -> p.name.equals(h, true) || p.dns.trimEnd('.').equals(h.trimEnd('.'), true) }
    }

    // ------------------------------------------------------------ 开关

    /** 用户打开开关（已同意说明）：没装插件就下载，然后启动节点 */
    fun enable() {
        enabled = true; Settings.setBool("ts_on", true)
        val g = ++gen
        Thread({ runCatching { bringUp(g, allowDownload = true) }.onFailure { fail(g, it) } }, "mm-ts").apply { isDaemon = true; start() }
    }

    /** 启动时：上次开着且插件已下载过 → 后台启动（不联网下载） */
    fun restoreOnStartup() {
        if (!enabled || TsPlugin.installed(dir) == null) return
        val g = ++gen
        Thread({ runCatching { bringUp(g, allowDownload = false) }.onFailure { fail(g, it) } }, "mm-ts").apply { isDaemon = true; start() }
    }

    /** 关掉：停节点（保留登录状态与插件，下次打开不用重新下载/登录） */
    fun disable() {
        enabled = false; Settings.setBool("ts_on", false); gen++
        val b = bridge
        com.taocrypt.micmask.link.TsBridge.current = com.taocrypt.micmask.link.TsBridge.None
        LinkAdapter.clear()
        phase = Phase.OFF; message = ""; loginUrl = null; ips = emptyList(); peers = emptyList(); progress = -1f
        if (b != null) Thread({ runCatching { b.stop() }.onFailure { log("停止出错：${it.message}") }; log("已停止（登录状态保留）") }, "mm-ts-stop").apply { isDaemon = true; start() }
    }

    /** 登出 tailnet 并删除插件与状态文件（已加载的 dll 要重启后才从磁盘删掉） */
    fun logoutAndRemove() {
        val b = bridge
        disable()
        Thread({
            runCatching { b?.logout(true) }.onFailure { log("登出出错：${it.message}") }
            runCatching { TsPlugin.uninstall(dir, keepState = false) }
            log("已登出并删除插件文件")
        }, "mm-ts-logout").apply { isDaemon = true; start() }
        consented = false
    }

    private fun fail(g: Int, t: Throwable) {
        if (g != gen) return
        phase = Phase.ERROR; progress = -1f
        message = t.message ?: t.javaClass.simpleName
        DeskLog.w("网络", "Tailscale：出错：${t.javaClass.simpleName}: ${t.message}")
    }

    private fun bringUp(g: Int, allowDownload: Boolean) {
        var b = TsPlugin.loadedOrNull()
        if (b == null) {
            val have = TsPlugin.installed(dir)
            if (have != null && !allowDownload) {
                b = TsPlugin.load(have)
            } else {
                phase = Phase.CHECKING; message = tr("正在检查插件…")
                val m = try { fetchManifest() } catch (e: NotPublished) {
                    if (have != null) null else { if (g == gen) { phase = Phase.NOT_PUBLISHED; message = tr("插件尚未发布（{0}）。发布后再打开这个开关即可下载。", PLUGIN_TAG) }; log("清单 404：插件尚未发布"); return }
                }
                if (g != gen) return
                b = if (m == null) TsPlugin.load(have!!) else {
                    val a = m.forThisDevice() ?: throw IllegalStateException(tr("插件没有这台电脑的版本（{0}）", TsPlugin.platformId() ?: System.getProperty("os.arch")))
                    if (have != null && have.version == m.version && have.sha256 == a.sha256) TsPlugin.load(have) else {
                        phase = Phase.DOWNLOADING; progress = 0f; message = tr("正在测速…")
                        val order = Updater.plan(a.urls.first())
                        val urls = (order.map { Updater.mirrorUrl(it, a.urls.first()) } + a.urls).distinct()
                        log("下载插件 ${a.file}（${a.size} 字节，sha256 ${a.sha256.take(12)}…），来源顺序：${order.joinToString { Updater.nameOf(it) }}")
                        message = tr("正在下载插件（约 {0} MB）…", "%.1f".format(a.size / 1048576.0))
                        val inst = TsPlugin.install(dir, m, a.copy(urls = urls), { done, total -> progress = if (total > 0) done.toFloat() / total else -1f }, { g == gen })
                        log("插件已下载并校验 SHA-256：${inst.file}")
                        TsPlugin.load(inst)
                    }
                }
            }
        }
        if (g != gen) return
        bridge = b
        pluginVersion = runCatching { b.pluginVersion }.getOrDefault("?")
        runCatching { b.setLogFile(File(DeskLog.dir, "tailscale-plugin.log").path) }
        phase = Phase.STARTING; progress = -1f; message = tr("正在启动节点…")
        val url = b.start(stateDir.path, hostName(), null, controlUrl.ifBlank { null }, ephemeral = false, waitMs = 15_000)
        log("节点启动（插件 $pluginVersion，主机名 ${hostName()}${if (controlUrl.isNotBlank()) "，控制服务器 $controlUrl" else ""}，遥测上传 关）" + (if (url != null) "，需要登录" else ""))
        poll(g, b)
    }

    /** 状态轮询：登录前 2 秒一次，在线后 5 秒一次（含 peers）；窗口在托盘时 15 秒 */
    private fun poll(g: Int, b: TsPluginBridge) {
        var wasRunning = false
        while (g == gen) {
            val st = runCatching { b.status(withPeers = true) }.getOrElse { fail(g, it); return }
            if (g != gen) return
            ips = st.ips; selfName = st.self ?: ""; tailnet = st.tailnet ?: ""; health = st.health
            peers = st.peers.sortedWith(compareByDescending<TsPeer> { it.online }.thenBy { it.name })
            when {
                st.running -> {
                    phase = Phase.RUNNING; loginUrl = null; message = ""
                    if (!wasRunning) { wasRunning = true; onRunning(b) }
                }
                st.loginUrl != null -> { phase = Phase.NEEDS_LOGIN; loginUrl = st.loginUrl; message = tr("需要登录 Tailscale：点「在浏览器中登录」") }
                else -> { phase = Phase.STARTING; message = st.error ?: tr("正在连接控制服务器（{0}）…", st.state) }
            }
            if (wasRunning && !st.running) { wasRunning = false; com.taocrypt.micmask.link.TsBridge.current = com.taocrypt.micmask.link.TsBridge.None; LinkAdapter.clear() }
            try { Thread.sleep(if (!st.running) 2000 else if (Ui.windowShown) 5000 else 15000) } catch (_: InterruptedException) { return }
        }
    }

    private fun onRunning(b: TsPluginBridge) {
        LinkAdapter.plugin = b
        com.taocrypt.micmask.link.TsBridge.current = LinkAdapter
        log("在线：tailnet ${tailnet.ifEmpty { "?" }}，本机 ${ips.joinToString()}（${selfName}），peers ${peers.size}")
        // 接收已开着（端口先于插件监听）：补一次暴露；之后开接收时由共享协议的 MmLinkServer.start 调 expose
        if (DeskLink.rxOn) runCatching { if (LinkAdapter.expose(MmLink.DEFAULT_PORT)) log("端口 ${MmLink.DEFAULT_PORT} 已暴露到 tailnet（TCP + UDP）") }.onFailure { log("暴露端口失败：${it.message}") }
    }

    // ------------------------------------------------------------ 清单

    class NotPublished : Exception("not published")

    private fun get(url: String, timeoutMs: Int): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
        try {
            val code = c.responseCode
            if (code != 200) return code to ""
            if (c.contentType?.startsWith("text/html") == true) return -2 to ""
            return code to c.inputStream.use { String(it.readNBytes(1 shl 20), Charsets.UTF_8) }
        } finally { c.disconnect() }
    }

    /** 直连 GitHub 取清单；404 = 未发布。直连不通时要两个不同镜像给出相同内容 */
    fun fetchManifest(gh: String = MANIFEST_GH): TsPlugin.Manifest {
        val direct = runCatching { get(gh, 8000) }
        direct.getOrNull()?.let { (code, body) ->
            if (code == 200) return TsPlugin.parseManifest(body)
            if (code == 404) throw NotPublished()
        }
        log("直连取清单失败（${direct.exceptionOrNull()?.message ?: "HTTP " + direct.getOrNull()?.first}），改用镜像（需两个镜像一致）")
        val got = ConcurrentHashMap<String, String>()
        val mirrors = (Updater.userMirrors + Updater.mirrorCandidates()).distinct()
        val ts = mirrors.map { m -> Thread({ runCatching { get(Updater.mirrorUrl(m, gh), 8000) }.getOrNull()?.let { (c, b) -> if (c == 200 && b.isNotBlank()) got[m] = b else if (c == 404) got[m] = "404" } }, "mm-ts-mf").apply { isDaemon = true; start() } }
        ts.forEach { it.join(10_000) }
        val votes = got.values.groupingBy { it }.eachCount()
        val best = votes.maxByOrNull { it.value }
        if (best != null && best.value >= 2) { if (best.key == "404") throw NotPublished(); return TsPlugin.parseManifest(best.key) }
        throw IllegalStateException(tr("取不到插件清单：GitHub 直连不通，镜像结果不足以确认（{0} 个镜像有响应）", got.size))
    }

    // ------------------------------------------------------------ 与共享协议的衔接

    /** 共享协议（app/…/link/MmLinkNet.kt）的 TsBridge 实现：快速返回、不抛异常 */
    object LinkAdapter : com.taocrypt.micmask.link.TsBridge {
        @Volatile var plugin: TsPluginBridge? = null
        private val routes = ConcurrentHashMap<String, com.taocrypt.micmask.link.TsBridge.Route>()
        private val exposed = ConcurrentHashMap.newKeySet<Int>()
        override val enabled: Boolean get() = plugin != null && phase == Phase.RUNNING
        override fun tailnetAddrs(): List<String> = if (enabled) ips else emptyList()
        override fun expose(port: Int): Boolean {
            val p = plugin ?: return false
            if (!exposed.add(port)) return true
            return runCatching { p.expose(port, false); p.expose(port, true); true }.getOrElse { exposed.remove(port); DeskLog.w("网络", "Tailscale：暴露端口 $port 失败：${it.message}"); false }
        }
        override fun unexpose(port: Int) {
            val p = plugin ?: return
            if (exposed.remove(port)) { runCatching { p.unexpose(port, false) }; runCatching { p.unexpose(port, true) } }
        }
        override fun route(host: String, port: Int): com.taocrypt.micmask.link.TsBridge.Route? {
            val p = plugin ?: return null
            if (!isTailnet(host)) return null
            val key = "$host:$port"
            routes[key]?.let { return it }
            return runCatching {
                val tcp = p.dial(host, port, false)
                val udp = runCatching { p.dial(host, port, true) }.getOrNull()
                com.taocrypt.micmask.link.TsBridge.Route("127.0.0.1", tcp, if (udp != null) "127.0.0.1" else null, udp ?: 0).also { routes[key] = it }
            }.onFailure { DeskLog.w("网络", "Tailscale：连 $host:$port 的本地代理建不起来：${it.message}") }.getOrNull()
        }
        fun clear() {
            val p = plugin; plugin = null
            if (p != null) {
                routes.values.forEach { r -> runCatching { p.undial(r.tcpPort, false) }; if (r.udpHost != null) runCatching { p.undial(r.udpPort, true) } }
                exposed.forEach { runCatching { p.unexpose(it, false) }; runCatching { p.unexpose(it, true) } }
            }
            routes.clear(); exposed.clear()
        }
    }
}
