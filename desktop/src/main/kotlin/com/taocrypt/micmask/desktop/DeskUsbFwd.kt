package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.link.MmLink

/**
 * 12-17 fb405 第 4 项（用户 22:20「USB 连不上」，日志实测：WLAN 断开后电脑「发送」/ 代为变声都连不到手机）——电脑 → 手机走 USB（**未真机**）。
 *
 * 以前 USB 只有 adb reverse（手机 → 电脑：手机「发送」连 127.0.0.1 = 电脑接收端口）；电脑主动连手机（电脑发送、请手机代为变声）没有通路，
 * 只能等手机先经 reverse 连进来再复用那条会话。现在另做 adb forward：电脑本地 127.0.0.1:[BASE]+ → 手机 47310（手机自己的「接收」）。
 *  - 只在手机的 47310 不是被我们的 reverse 占着时做（reverse 用了 47310 时手机接收根本绑不上，forward 进去会绕回电脑自己；
 *    这种情况手机会进「USB 接收」，照旧复用手机连进来的会话）。手机接收开着时 reverse 会落到备用端口 47312…，forward 正好连手机接收。
 *  - 列表里每台 forward 好的手机显示「<手机名>（USB）」，点它连 127.0.0.1:<forward 端口>（只走 TCP）；握手拿到设备 ID 后记住「adb 序列号 → 设备 ID」，
 *    同一台手机在 WLAN 的已保存记录不改地址（只更新配对码 / 最近连接时间），代为变声、音色远程切换照常（回传走发送会话本身）。
 *  - 自动连接：默认「WLAN 优先，断了走 USB」——已保存手机的 WLAN 地址最近连不上（无路由 / 超时 / 拒绝）且同一台手机 USB 在线时改走 USB；
 *    WLAN 恢复后不强行切回（不打断正在进行的会话），下次重连再按规则选。
 *  - 手填 127.0.0.1 / 127.0.0.1:端口：有 USB 手机就改连它的 forward 端口并提示；没有时提示怎么用 USB。
 * 本对象只放状态与纯函数（自测覆盖）；跑 adb 的部分在 [DeskAdb]（同一把锁、同一个 adb）。
 */
object UsbFwd {
    /** 本程序 forward 用的电脑本地端口段（只清理 / 撤销这一段，别的程序或用户自己建的 forward 不动） */
    const val BASE = 47320
    const val SPAN = 20
    val RANGE = BASE until BASE + SPAN

    data class Target(val serial: String, val model: String, val port: Int)

    /** 当前 forward 好的 USB 手机（界面列表 / 发送目标） */
    var targets by mutableStateOf(listOf<Target>())

    fun isOurPort(port: Int) = port in RANGE
    fun serialForPort(port: Int): String? = targets.firstOrNull { it.port == port }?.serial
    fun target(serial: String): Target? = targets.firstOrNull { it.serial == serial }

    /** 纯函数：从 [RANGE] 里选第一个没被本程序占用、本机也空闲的端口；都不行返回 null */
    fun pickPort(used: Set<Int>, isFree: (Int) -> Boolean, range: IntRange = RANGE.first..RANGE.last): Int? = range.firstOrNull { it !in used && isFree(it) }

    /** 本机 127.0.0.1:[port] 现在能不能绑（选端口前探一下，adb 自己报 cannot bind 时还会再换下一个） */
    fun localFree(port: Int): Boolean = runCatching { java.net.ServerSocket().use { it.reuseAddress = false; it.bind(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port)) }; true }.getOrDefault(false)

    /** 纯函数：adb forward --list 里本程序留下的条目（电脑端口在 [RANGE]、手机端是 tcp:47310）→ (序列号, 端口) */
    fun ownForwards(listOut: String): List<Pair<String, Int>> = listOut.lines().mapNotNull { l ->
        val p = l.trim().split(Regex("\\s+"))
        if (p.size < 3) return@mapNotNull null
        val local = p[1].removePrefix("tcp:").toIntOrNull() ?: return@mapNotNull null
        if (!p[1].startsWith("tcp:") || p[2] != "tcp:${MmLink.DEFAULT_PORT}" || local !in RANGE) null else p[0] to local
    }

    /** 纯函数：forward 失败是不是电脑本地端口被占（换下一个端口重试） */
    fun isLocalBusy(out: String): Boolean = out.contains("cannot bind", true) || out.contains("already in use", true) || out.contains("10048") || out.contains("already bound", true)

    // ---------------------------------------------------------------- 设备关联

    /** adb 序列号 → 协议设备 ID（经 USB 握手成功时记住，存盘） */
    private fun idMap(): Map<String, String> = Settings.get("usb_ids").split(';').mapNotNull { kv ->
        val k = kv.substringBefore('=', ""); val v = kv.substringAfter('=', "")
        if (k.isBlank() || v.length < 8) null else k to v
    }.toMap()

    fun idOf(serial: String): String? = idMap()[serial]

    fun learn(serial: String, id: String) {
        if (idMap()[serial] == id) return
        val m = idMap().filterValues { it != id } + (serial to id)
        Settings.set("usb_ids", m.entries.take(16).joinToString(";") { "${it.key}=${it.value}" })
        DeskLog.i("传音", "USB：记住 $serial = 设备 ${id.take(8)}（以后自动连接 WLAN 不通时可改走 USB）")
    }

    /**
     * 纯函数：已保存设备 [savedId]（名字 [savedName]）对应哪台 USB 手机。先按记住的「序列号 → 设备 ID」；没有时按型号推断：
     * 恰好一台 USB 手机的型号（去空格、不分大小写）出现在已保存名字里（如型号 V2329A ↔「MicMask-V2329A」）。推断的连上后再按握手 ID 核对。
     */
    fun match(savedId: String, savedName: String, ts: List<Target>, ids: Map<String, String>): Target? {
        ts.firstOrNull { ids[it.serial]?.let { v -> v == savedId || (v.length < 32 && savedId.startsWith(v)) } == true }?.let { return it }
        // 已经关联到别的设备的 USB 手机不再按型号猜
        val free = ts.filter { ids[it.serial] == null }
        val norm = { s: String -> s.replace(" ", "").replace("_", "").lowercase() }
        val hit = free.filter { it.model.isNotBlank() && norm(savedName).contains(norm(it.model)) }
        return hit.singleOrNull()
    }

    fun targetFor(d: SavedDev): Target? = match(d.id, d.name, targets, idMap())

    // ---------------------------------------------------------------- 自动连接走哪路

    /** 0 = WLAN 优先，断了走 USB（默认）；1 = USB 优先；2 = 只用 WLAN */
    var routePref: Int
        get() = Settings.getInt("usb_route", 0).coerceIn(0, 2)
        set(v) { Settings.setInt("usb_route", v.coerceIn(0, 2)) }

    /** WLAN 最近一次连不上的时间（按已保存设备 ID）；WLAN 连上就清 */
    private val wlanFailAt = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
    fun noteWlanFail(id: String, why: String, now: Long = System.currentTimeMillis()) { wlanFailAt[id] = now to why }
    fun noteWlanOk(id: String) { wlanFailAt.remove(id) }
    fun wlanFail(id: String): Pair<Long, String>? = wlanFailAt[id]
    /** WLAN 失败后多久内自动连接改走 USB（之后再试一次 WLAN） */
    const val WLAN_FAIL_WINDOW_MS = 60_000L

    /**
     * 纯函数（自测）：自动连接这一轮走哪路。返回 "wlan" / "usb" / "none"。
     * [hasWlanHost] 有可用的 WLAN 地址（mDNS 看到或上次地址不是 127.0.0.1）；[mdnsSeen] 此刻 mDNS / 直连探测看得到；
     * [wlanFailAgoMs] 距上次 WLAN 连不上多久（null = 最近没失败）；[usbPort] 同一台手机的 forward 端口（null = USB 不在线 / 没关联上）。
     */
    fun route(pref: Int, hasWlanHost: Boolean, mdnsSeen: Boolean, wlanFailAgoMs: Long?, usbPort: Int?): String {
        if (usbPort == null || pref == 2) return if (hasWlanHost) "wlan" else "none"
        if (pref == 1 || !hasWlanHost) return "usb"
        if (mdnsSeen) return "wlan"
        return if (wlanFailAgoMs != null && wlanFailAgoMs in 0 until WLAN_FAIL_WINDOW_MS) "usb" else "wlan"
    }

    /** WLAN 连接失败是不是「网络到不了」这一类（换 USB 有意义；配对码错 / 版本不兼容之类不算） */
    fun isNetFail(t: Throwable): Boolean = when (t) {
        is com.taocrypt.micmask.link.MmConnectFail -> t.stage == 0 && t.kind in setOf(com.taocrypt.micmask.link.MmNet.F_TIMEOUT, com.taocrypt.micmask.link.MmNet.F_REFUSED, com.taocrypt.micmask.link.MmNet.F_UNREACHABLE)
        is java.net.NoRouteToHostException, is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.UnknownHostException -> true
        else -> false
    }

    // ---------------------------------------------------------------- 手填 127.0.0.1

    sealed class Manual {
        /** 照原样连 */
        object Keep : Manual()
        /** 改连 USB 手机的 forward 端口 */
        data class ToUsb(val t: Target) : Manual()
        /** 有多台 USB 手机，分不出要哪台 */
        object Multi : Manual()
        /** 没有 USB 手机：不连（连上只会是电脑自己 / 手机侧端口），提示怎么用 USB */
        object NoUsb : Manual()
    }

    /**
     * 纯函数（自测）：手动填的地址是回环时怎么办。[ts] = forward 好的 USB 手机。
     * 不是回环、或端口本来就是我们的 forward 端口 → Keep；一台 USB 手机 → ToUsb；多台 → Multi；
     * 没有 USB 手机：端口是 47310 或 reverse 备用端口（47312…，那是手机侧端口，电脑上没人听）→ NoUsb；其它端口（可能是用户自己建的 forward）→ Keep。
     */
    fun manual(host: String, port: Int, ts: List<Target>, altPorts: IntArray = DeskAdb.ALT_PORTS): Manual {
        if (!UsbRule.isLoop(host) && host != "localhost") return Manual.Keep
        if (isOurPort(port) && ts.any { it.port == port }) return Manual.Keep
        return when {
            ts.size == 1 -> Manual.ToUsb(ts[0])
            ts.size > 1 -> Manual.Multi
            port == MmLink.DEFAULT_PORT || port in altPorts || isOurPort(port) -> Manual.NoUsb
            else -> Manual.Keep
        }
    }

    /** 同一原因的日志 30 秒内只记一次（「不连接自己」之类，用户反复点时不刷屏） */
    private val onceAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun logOnce(key: String, now: Long = System.currentTimeMillis(), windowMs: Long = 30_000, log: () -> Unit) {
        val last = onceAt[key]
        if (last != null && now - last < windowMs) return
        onceAt[key] = now; log()
    }

    /** USB 状态（界面 / 检查连接）：两路各一句 */
    fun twoWay(serial: String): String {
        val rev = if (DeskAdb.isMapped(serial)) tr("{0}（reverse）", DeskAdb.phoneAddr(DeskAdb.phonePort(serial)).let { if (it == "127.0.0.1") "127.0.0.1:${MmLink.DEFAULT_PORT}" else it })
            else if (DeskLink.rxOn) tr("还没映射") else tr("没映射（电脑「接收」开着时才映射）")
        val fwd = target(serial)?.let { tr("已映射（forward {0}）", it.port) }
            ?: if (DeskAdb.isMapped(serial) && DeskAdb.phonePort(serial) == MmLink.DEFAULT_PORT) tr("走手机连进来的同一条连接（手机「发送」连 127.0.0.1 后在这里点发送）") else tr("没映射")
        return tr("手机→电脑：{0}；电脑→手机：{1}", rev, fwd)
    }
}
