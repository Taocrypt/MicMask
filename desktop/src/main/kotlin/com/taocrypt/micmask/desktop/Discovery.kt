package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.link.MmLink
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/** 局域网里找到的 MicMask 设备（手机开着「接收」，或另一台电脑）；[idHex] = mDNS TXT 里的设备 ID 前缀（协议设备 ID 的前 4 字节十六进制） */
data class PeerDevice(val name: String, val host: String, val port: Int, val platform: String, val idHex: String = "", val direct: Boolean = false)

/** 本机一个网卡地址：[vpn] = EasyTier / Tailscale / ZeroTier / WireGuard 等虚拟网卡（按网卡名识别） */
data class LocalAddr(val ip: InetAddress, val ifName: String, val vpn: Boolean)

/**
 * mDNS：广播本机 _micmask._tcp（接收开着时），并发现其它 MicMask 设备。每个支持组播的 IPv4 网卡各开一个 JmDNS。
 * 地址列表（界面显示）包含所有启用的网卡，含虚拟网卡（异地组网时手动输入这些地址连接；mDNS 一般过不了这些网络）。
 */
object Discovery {
    private const val TYPE = MmLink.MDNS_TYPE + ".local."
    /** 每个网卡地址一个 JmDNS（12-09：按地址记，网卡集合变了只增删变化的那几个，不动其余） */
    private val inst = LinkedHashMap<String, JmDNS>()
    /** 12-09：扫描兜底——单播探测通了的已保存设备（mDNS 没发现时列出，标「已保存 · 直连」）；key = 已保存设备 ID */
    private val direct = LinkedHashMap<String, PeerDevice>()
    private val found = LinkedHashMap<String, PeerDevice>()
    @Volatile var onChange: (List<PeerDevice>) -> Unit = {}
    private val VPN = listOf("easytier", "tailscale", "zerotier", "wireguard", "wintun", "openvpn", "tap-windows", "tap-", "tun", "radmin", "hamachi", "sakura", "n2n", "vpn", "wg")

    fun addrs(): List<LocalAddr> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { ni ->
            val label = (ni.displayName ?: ni.name).trim()
            val vpn = VPN.any { label.lowercase().contains(it) || ni.name.lowercase().startsWith(it) } || ni.isPointToPoint
            ni.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { !it.isLinkLocalAddress && !it.isLoopbackAddress }.map { LocalAddr(it, label, vpn) }
        }.sortedBy { if (it.vpn) 1 else 0 }
    }.getOrDefault(emptyList())

    fun localIps(): List<InetAddress> = addrs().map { it.ip }

    /** 开 JmDNS 的网卡：支持组播、不是点对点隧道 */
    private fun mdnsIps(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && it.supportsMulticast() && !it.isPointToPoint }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { !it.isLinkLocalAddress }
    }.getOrDefault(emptyList())

    // ---------------------------------------------------------------- A3 / A4（12-09）：网络变化
    /** 本机地址集合变了就加一（界面据此刷新地址列表、二维码与链接；Compose 可观察） */
    var netRev by mutableIntStateOf(0); private set
    /** 网络变化回调（DeskLink：清掉自动连接的退避，让已保存设备马上重试） */
    @Volatile var onNetChange: (String) -> Unit = {}
    /** 上次广播的参数：网卡变化重建 JmDNS 后重新广播（unregister / stop 时清掉） */
    private var reg: Triple<String, Int, String>? = null
    @Volatile private var mdnsKey = ""
    @Volatile private var watcher: Thread? = null

    /** 当前网卡的指纹（地址 + 网卡名），用于比对变化；纯读，不建 JmDNS */
    private fun addrKey(): String = addrs().joinToString(",") { it.ip.hostAddress + "@" + it.ifName }
    private fun mdnsKeyNow(): String = mdnsIps().map { it.hostAddress }.sorted().joinToString(",")

    /** 界面「刷新」：立即重读网卡（地址列表 / 二维码重算） */
    fun bump() { netRev++ }

    /**
     * 每 10 秒比对一次本机 IPv4（换 Wi-Fi、DHCP 换地址、插拔网线、VPN 上下线、睡眠唤醒、开机时网络还没就绪）：
     *  - 地址变了 → netRev+1（接收卡地址列表、二维码、链接跟着刷新）+ 日志「网络变化」+ [onNetChange]；
     *  - 能开 mDNS 的网卡变了 → 关掉旧的 JmDNS（后台并行，不等，JmDNS 关闭可能 >1.5 秒/个）、按现在的网卡重建并重新广播。
     * 用定时比对而不是 Windows NotifyIpInterfaceChange：不加 native 回调，10 秒内生效，开销只是枚举一次网卡。
     */
    @Synchronized fun startNetWatch(log: (String) -> Unit) {
        if (watcher != null) return
        var last = addrKey()
        watcher = Thread({
            while (true) {
                try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
                runCatching {
                    val now = addrKey()
                    if (now != last) {
                        log("网络变化：本机地址 [${last.ifEmpty { "无" }}] → [${now.ifEmpty { "无" }}]")
                        last = now
                        netRev++
                        runCatching { onNetChange(now) }
                    }
                    val mk = mdnsKeyNow()
                    if (mk != mdnsKey) rebuild(log, mk)
                }.onFailure { log("mDNS 网络检查出错：${it.message}") }
            }
        }, "mm-netwatch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /**
     * 按现在的网卡更新 JmDNS。12-09 真机：① 集合没变也整套重建（「网卡变化（A → A）」，用户点「重新扫描」时）；
     * ② 一块虚拟网卡（172.30.0.3）每 10–40 秒上下线，每次都把所有网卡的发现 / 广播一起拆掉重建，手机那边刚解析到的记录跟着丢。
     * 现在：集合相同 → 不重建（[force] = 重新扫描时只清列表、重新查询）；不同 → 只关掉消失的、只给新出现的开 JmDNS（之前在广播就在新网卡上广播）。
     */
    @Synchronized private fun rebuild(log: (String) -> Unit, mk: String, force: Boolean = false) {
        val now = mk.split(',').filter { it.isNotEmpty() }.toSet()
        val had = inst.keys.toSet()
        if (now == had) {
            mdnsKey = mk
            if (force) {
                synchronized(found) { found.clear() }
                publish()
                log("mDNS：网卡没变（${mk.ifEmpty { "无" }}），不重建，重新查询（${inst.size} 个网卡）")
                requery(ArrayList(inst.values))
            }
            return
        }
        val gone = had - now; val added = now - had
        val old = gone.mapNotNull { inst.remove(it) }
        if (old.isNotEmpty()) {
            // 只丢掉经这些网卡看到的设备：发现结果不记来源网卡，保守做法是清空后让剩下的网卡重新查询
            synchronized(found) { found.clear() }
            publish()
            old.forEach { j -> Thread({ runCatching { j.close() } }, "mdns-close").apply { isDaemon = true; start() } }
        }
        log("mDNS：网卡变化（${mdnsKey.ifEmpty { "无" }} → ${mk.ifEmpty { "无" }}；新增 ${added.joinToString().ifEmpty { "无" }}，移除 ${gone.joinToString().ifEmpty { "无" }}），只增删变化的网卡")
        val fresh = open(log, added.toList().mapNotNull { a -> runCatching { InetAddress.getByName(a) }.getOrNull() })
        mdnsKey = mk
        reg?.let { (n, p, id) -> registerOn(fresh, n, p, id, log) }
        if (old.isNotEmpty()) requery(ArrayList(inst.values))
    }

    @Synchronized fun start(log: (String) -> Unit) {
        if (inst.isNotEmpty()) return
        open(log)
    }

    /** 后台在这些 JmDNS 上重新查询一次（并行，每个最多 1.5 s），查到的直接记入发现列表（监听器也会收到） */
    private fun requery(list: List<JmDNS>) {
        for (j in list) Thread({
            runCatching { j.list(TYPE, 1500) }.getOrNull()?.forEach { i ->
                val host = i.inet4Addresses.firstOrNull()?.hostAddress ?: return@forEach
                if (localIps().any { it.hostAddress == host }) return@forEach
                synchronized(found) { found[i.name] = PeerDevice(i.name, host, i.port, i.getPropertyString("plat") ?: "?", (i.getPropertyString("id") ?: "").lowercase()) }
                publish()
            }
        }, "mdns-requery").apply { isDaemon = true; start() }
    }

    /** 在 [ips]（默认：所有能开 mDNS 的网卡）上各开一个 JmDNS，返回新开的 */
    private fun open(log: (String) -> Unit, ips: List<InetAddress> = mdnsIps().also { l -> mdnsKey = l.map { it.hostAddress }.sorted().joinToString(",") }): List<JmDNS> {
        val fresh = ArrayList<JmDNS>()
        for (ip in ips) runCatching {
            if (inst.containsKey(ip.hostAddress)) return@runCatching
            val j = JmDNS.create(ip, "MicMask-PC-" + ip.hostAddress.replace('.', '-'))
            j.addServiceListener(TYPE, object : ServiceListener {
                override fun serviceAdded(e: ServiceEvent) { j.requestServiceInfo(e.type, e.name, 1500) }
                override fun serviceRemoved(e: ServiceEvent) { synchronized(found) { found.remove(e.name) }; publish() }
                override fun serviceResolved(e: ServiceEvent) {
                    val i = e.info
                    val host = i.inet4Addresses.firstOrNull()?.hostAddress ?: return
                    if (localIps().any { it.hostAddress == host }) return
                    synchronized(found) { found[e.name] = PeerDevice(e.name, host, i.port, i.getPropertyString("plat") ?: "?", (i.getPropertyString("id") ?: "").lowercase()) }
                    publish()
                }
            })
            inst[ip.hostAddress] = j; fresh += j
        }.onFailure { log("mDNS 在 ${ip.hostAddress} 上启动失败：${it.message}") }
        log("mDNS 发现已开启（${inst.size} 个网卡${if (fresh.size != inst.size) "，本次新开 ${fresh.size} 个" else ""}）")
        return fresh
    }

    /** mDNS 发现的设备（不含直连探测项） */
    fun mdnsOnly(): List<PeerDevice> = synchronized(found) { found.values.sortedBy { it.name } }

    /**
     * 12-09：设置直连探测通了的已保存设备（覆盖上一轮）。列表里 mDNS 优先：同一设备（ID 前缀 / 同名）或同一 IP:端口已被 mDNS 发现的不重复列。
     */
    fun setDirect(m: Map<String, PeerDevice>) {
        val changed = synchronized(direct) { if (direct == m) false else { direct.clear(); direct.putAll(m); true } }
        if (changed) publish()
    }

    /** 纯函数（自测用）：mDNS 结果 + 直连项去重合并，mDNS 优先 */
    fun merge(md: List<PeerDevice>, dir: Collection<PeerDevice>): List<PeerDevice> {
        fun same(a: PeerDevice, b: PeerDevice) = (a.idHex.length >= 8 && b.idHex.length >= 8 && (a.idHex.startsWith(b.idHex) || b.idHex.startsWith(a.idHex))) ||
            (a.host == b.host && a.port == b.port)
        return md + dir.filter { d -> md.none { same(it, d) } }.sortedBy { it.name }
    }

    fun current(): List<PeerDevice> = merge(mdnsOnly(), synchronized(direct) { ArrayList(direct.values) })

    /** 正在运行的 JmDNS 实例数（= 开了 mDNS 的网卡数；「检查连接」用） */
    @Synchronized fun instanceCount() = inst.size

    /** C11（12-09 第二批）：「重新扫描」——按现在的网卡重建发现与广播（清空已发现列表，重新查询） */
    fun rescan(log: (String) -> Unit) { synchronized(this) { rebuild(log, mdnsKeyNow(), force = true) } }
    private fun publish() { onChange(current()) }

    /** 广播本机接收端 */
    @Synchronized fun register(name: String, port: Int, idHex: String, log: (String) -> Unit) {
        if (inst.isEmpty()) start(log)
        reg = Triple(name, port, idHex)
        registerOn(inst.values.toList(), name, port, idHex, log)
    }

    private fun registerOn(list: List<JmDNS>, name: String, port: Int, idHex: String, log: (String) -> Unit) {
        val props = mapOf("app" to "micmask", "v" to MmLink.VERSION.toString(), "plat" to DesktopPlatform.id, "id" to idHex)
        for (j in list) runCatching { j.registerService(ServiceInfo.create(TYPE, name, port, 0, 0, props)) }.onFailure { log("mDNS 广播失败：${it.message}") }
        log("mDNS 已广播「$name」端口 $port（${list.size} 个网卡）")
    }

    /** 取消广播：JmDNS 发告别包会阻塞几百毫秒，调用方放后台线程 */
    @Synchronized fun unregister() { reg = null; for (j in inst.values) runCatching { j.unregisterAllServices() } }

    /**
     * 关闭所有 JmDNS：每个实例的 close() 会发告别包并等待内部定时任务（实测本机约 0.3–1 秒/个），并行关；最多等 [waitMs]。
     * 退出时不必等完：进程结束后对方 mDNS 记录会按 TTL 过期。
     */
    fun stop(waitMs: Long = 1500) {
        val list = synchronized(this) { reg = null; ArrayList(inst.values).also { inst.clear() } }
        synchronized(found) { found.clear() }
        synchronized(direct) { direct.clear() }
        val ts = list.map { j -> Thread({ runCatching { j.close() } }, "mdns-close").apply { isDaemon = true; start() } }
        val end = System.currentTimeMillis() + waitMs
        for (t in ts) { val w = end - System.currentTimeMillis(); if (w > 0) t.join(w) }
    }
}
