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
data class PeerDevice(val name: String, val host: String, val port: Int, val platform: String, val idHex: String = "")

/** 本机一个网卡地址：[vpn] = EasyTier / Tailscale / ZeroTier / WireGuard 等虚拟网卡（按网卡名识别） */
data class LocalAddr(val ip: InetAddress, val ifName: String, val vpn: Boolean)

/**
 * mDNS：广播本机 _micmask._tcp（接收开着时），并发现其它 MicMask 设备。每个支持组播的 IPv4 网卡各开一个 JmDNS。
 * 地址列表（界面显示）包含所有启用的网卡，含虚拟网卡（异地组网时手动输入这些地址连接；mDNS 一般过不了这些网络）。
 */
object Discovery {
    private const val TYPE = MmLink.MDNS_TYPE + ".local."
    private val inst = ArrayList<JmDNS>()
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

    /** 按现在的网卡重建 JmDNS（旧实例后台关、不等），之前在广播就重新广播 */
    @Synchronized private fun rebuild(log: (String) -> Unit, mk: String) {
        val old = ArrayList(inst); inst.clear()
        synchronized(found) { found.clear() }
        publish()
        old.forEach { j -> Thread({ runCatching { j.close() } }, "mdns-close").apply { isDaemon = true; start() } }
        log("mDNS：网卡变化（${mdnsKey.ifEmpty { "无" }} → ${mk.ifEmpty { "无" }}），重建发现与广播")
        open(log)
        reg?.let { (n, p, id) -> registerOn(inst, n, p, id, log) }
    }

    @Synchronized fun start(log: (String) -> Unit) {
        if (inst.isNotEmpty()) return
        open(log)
    }

    private fun open(log: (String) -> Unit) {
        val ips = mdnsIps()
        mdnsKey = ips.map { it.hostAddress }.sorted().joinToString(",")
        for (ip in ips) runCatching {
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
            inst.add(j)
        }.onFailure { log("mDNS 在 ${ip.hostAddress} 上启动失败：${it.message}") }
        log("mDNS 发现已开启（${inst.size} 个网卡）")
    }

    fun current(): List<PeerDevice> = synchronized(found) { found.values.sortedBy { it.name } }

    /** 正在运行的 JmDNS 实例数（= 开了 mDNS 的网卡数；「检查连接」用） */
    @Synchronized fun instanceCount() = inst.size

    /** C11（12-09 第二批）：「重新扫描」——按现在的网卡重建发现与广播（清空已发现列表，重新查询） */
    fun rescan(log: (String) -> Unit) { synchronized(this) { rebuild(log, mdnsKeyNow()) } }
    private fun publish() { onChange(current()) }

    /** 广播本机接收端 */
    @Synchronized fun register(name: String, port: Int, idHex: String, log: (String) -> Unit) {
        if (inst.isEmpty()) start(log)
        reg = Triple(name, port, idHex)
        registerOn(inst, name, port, idHex, log)
    }

    private fun registerOn(list: List<JmDNS>, name: String, port: Int, idHex: String, log: (String) -> Unit) {
        val props = mapOf("app" to "micmask", "v" to MmLink.VERSION.toString(), "plat" to "windows", "id" to idHex)
        for (j in list) runCatching { j.registerService(ServiceInfo.create(TYPE, name, port, 0, 0, props)) }.onFailure { log("mDNS 广播失败：${it.message}") }
        log("mDNS 已广播「$name」端口 $port（${list.size} 个网卡）")
    }

    /** 取消广播：JmDNS 发告别包会阻塞几百毫秒，调用方放后台线程 */
    @Synchronized fun unregister() { reg = null; for (j in inst) runCatching { j.unregisterAllServices() } }

    /**
     * 关闭所有 JmDNS：每个实例的 close() 会发告别包并等待内部定时任务（实测本机约 0.3–1 秒/个），并行关；最多等 [waitMs]。
     * 退出时不必等完：进程结束后对方 mDNS 记录会按 TTL 过期。
     */
    fun stop(waitMs: Long = 1500) {
        val list = synchronized(this) { reg = null; ArrayList(inst).also { inst.clear() } }
        synchronized(found) { found.clear() }
        val ts = list.map { j -> Thread({ runCatching { j.close() } }, "mdns-close").apply { isDaemon = true; start() } }
        val end = System.currentTimeMillis() + waitMs
        for (t in ts) { val w = end - System.currentTimeMillis(); if (w > 0) t.join(w) }
    }
}
