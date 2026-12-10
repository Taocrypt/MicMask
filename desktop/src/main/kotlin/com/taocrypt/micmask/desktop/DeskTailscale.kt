package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.ts.TsLinkAdapter
import com.taocrypt.micmask.ts.TsNode
import com.taocrypt.micmask.ts.TsPeer
import com.taocrypt.micmask.ts.TsPlugin
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Tailscale 的平台分支：
 * - Linux 只轮询系统 `tailscale status --json`，不调用 up/down/logout、不会启停 tailscaled、安装插件或配置网络/防火墙。
 *   接收端和发送端都走系统已配置的 tailnet 路由；常规 Link TCP/UDP 连接不需要 MicMask 插件代理。
 * - 其他桌面平台可按 [MANIFEST_GH] 下载并校验独立 tsnet 插件，使用 [TsLinkAdapter] 暴露端口和代理 tailnet 连接。
 * 插件节点接口 [TsNode] 与共享协议适配层均仅用于这一插件路径。此对象维护开关、平台状态轮询和 UI 状态。
 */
object DeskTailscale {
    /** 插件 Release 标签（发插件时改这里；暂无该 Release 时界面显示「插件尚未发布」） */
    const val PLUGIN_TAG = "ts-plugin-v0.1.1"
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
    @Volatile private var bridge: TsNode? = null
    /** 节点在线时设给共享协议的适配器（TsBridge.current）；停用 / 掉线时 clear 掉 */
    @Volatile private var adapter: TsLinkAdapter? = null
    @Volatile private var gen = 0
    private val log: (String) -> Unit = { DeskLog.i("网络", "Tailscale：$it") }

    /** tsnet 主机名：小写字母数字和连字符，≤ 63（tailnet 里显示、MagicDNS 名） */
    fun hostName(dev: String = DeskLink.deviceName): String = TsLinkAdapter.hostName(dev, "micmask-pc")

    /** tailnet 地址或名字（CGNAT 100.64.0.0/10、Tailscale ULA fd7a:115c:a1e0::/48、*.ts.net、当前 peers 里的名字），规则在共享适配层 */
    fun isTailnet(host: String): Boolean = TsLinkAdapter.isTailnet(host, peers)

    private fun dropAdapter() {
        com.taocrypt.micmask.link.TsBridge.current = com.taocrypt.micmask.link.TsBridge.None
        adapter?.clear(); adapter = null
    }

    // ------------------------------------------------------------ 开关

    /** 用户打开开关（已同意说明）：Linux 只读轮询系统客户端；其他平台加载或下载插件并启动节点。 */
    fun enable() {
        enabled = true; Settings.setBool("ts_on", true)
        val g = ++gen
        Thread({ runCatching { bringUp(g, allowDownload = true) }.onFailure { fail(g, it) } }, "mm-ts").apply { isDaemon = true; start() }
    }

    /** 启动时恢复：Linux 轮询系统客户端；其他平台只启动已缓存插件（不联网下载）。 */
    fun restoreOnStartup() {
        if (!enabled) return
        if (!DesktopPlatform.isLinux && TsPlugin.installed(dir) == null) return
        val g = ++gen
        Thread({ runCatching { bringUp(g, allowDownload = false) }.onFailure { fail(g, it) } }, "mm-ts").apply { isDaemon = true; start() }
    }

    /** 关掉：停节点（保留登录状态与插件，下次打开不用重新下载/登录） */
    fun disable() {
        enabled = false; Settings.setBool("ts_on", false); gen++
        val b = bridge
        dropAdapter()
        phase = Phase.OFF; message = ""; loginUrl = null; ips = emptyList(); peers = emptyList(); health = emptyList(); selfName = ""; tailnet = ""; progress = -1f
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
        if (DesktopPlatform.isLinux) {
            pollLinuxSystemClient(g)
            return
        }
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
    private fun poll(g: Int, b: TsNode) {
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
            if (wasRunning && !st.running) { wasRunning = false; dropAdapter() }
            try { Thread.sleep(if (!st.running) 2000 else if (Ui.windowShown) 5000 else 15000) } catch (_: InterruptedException) { return }
        }
    }

    /** Linux uses the user's already-authenticated system daemon and only reads its local JSON status. */
    private fun pollLinuxSystemClient(g: Int) {
        phase = Phase.CHECKING; progress = -1f; message = tr("正在检查系统 Tailscale…")
        var last = ""
        while (g == gen) {
            val result = runCatching { LinuxTailscaleCli.status() }
            if (g != gen) return
            val stateKey = result.fold(
                onSuccess = { st ->
                    ips = st.ips
                    selfName = st.selfName
                    tailnet = st.tailnet
                    health = st.health
                    peers = st.peers.sortedWith(compareByDescending<TsPeer> { it.online }.thenBy { it.name })
                    loginUrl = null
                    pluginVersion = tr("系统客户端")
                    if (st.running) {
                        phase = Phase.RUNNING; message = ""
                        "running:${st.ips.joinToString(",")}:${st.peers.size}"
                    } else {
                        phase = Phase.ERROR
                        message = if (st.backendState.equals("NeedsLogin", true) || st.loginUrl != null)
                            tr("系统 Tailscale 尚未登录；请在系统客户端完成登录后重试")
                        else tr("系统 Tailscale 未在线（状态：{0}）；请检查系统客户端", st.backendState.ifBlank { "unknown" })
                        "offline:${st.backendState}"
                    }
                },
                onFailure = { e ->
                    ips = emptyList(); peers = emptyList(); health = emptyList(); loginUrl = null; selfName = ""; tailnet = ""
                    phase = Phase.ERROR
                    message = e.message ?: e.javaClass.simpleName
                    "error:$message"
                },
            )
            if (stateKey != last) {
                if (stateKey.startsWith("running:")) log("已连接系统 Tailscale（只读状态）；本机 ${ips.joinToString()}，peers ${peers.size}")
                else log(message)
                last = stateKey
            }
            try { Thread.sleep(if (Ui.windowShown) 5000 else 15000) } catch (_: InterruptedException) { return }
        }
    }

    private fun onRunning(b: TsNode) {
        dropAdapter()
        val a = TsLinkAdapter(b, running = { phase == Phase.RUNNING }, ips = { ips }, peers = { peers }, log = { log(it) })
        adapter = a
        com.taocrypt.micmask.link.TsBridge.current = a
        log("在线：tailnet ${tailnet.ifEmpty { "?" }}，本机 ${ips.joinToString()}（${selfName}），peers ${peers.size}")
        // 接收已开着（端口先于插件监听）：补一次暴露；之后开接收时由共享协议的 MmLinkServer.start 调 expose
        if (DeskLink.rxOn) runCatching { if (a.expose(MmLink.DEFAULT_PORT)) log("端口 ${MmLink.DEFAULT_PORT} 已暴露到 tailnet（TCP + UDP）") }.onFailure { log("暴露端口失败：${it.message}") }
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
}
