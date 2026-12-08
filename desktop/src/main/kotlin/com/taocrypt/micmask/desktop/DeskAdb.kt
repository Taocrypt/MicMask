package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.link.MmLink
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * USB 一键连接：用电脑上已有的 adb（不随安装包分发）给 USB 连着的手机做端口映射，走 TCP（adb 不转发 UDP，协议自动回退 TCP）。
 *  - adb reverse tcp:47310 tcp:47310：手机访问 127.0.0.1:47310 = 电脑的接收端口（手机「发送」填 127.0.0.1）。
 *  - 电脑 → 手机也走这一条：reverse 让手机上的 adbd 占住了 47310，手机自己的「接收」监听必然绑不上（EADDRINUSE），
 *    以前的 adb forward tcp:47311 tcp:47310 连进去的其实是 adbd 的 reverse 监听、又绕回电脑，设计上走不通，已去掉。
 *    现在手机（2.1.4-alpha.3 起）检测到这种占用会进「USB 接收」：手机发送连接声明 CAP_RECV，电脑「发送」对这台手机时
 *    复用手机连进来的接收会话（DeskLink.duplexCandidate，按设备 ID 或 127.0.0.1 认），同一条连接双向。
 * 找 adb：设置 adb_path → PATH → ANDROID_HOME / ANDROID_SDK_ROOT / %LOCALAPPDATA%\Android\Sdk 的 platform-tools。
 * 「USB 自动连接」开着时每 3 秒看一次 adb devices，新出现的已授权设备自动做映射（找不到 adb 时什么都不跑）。
 * 12-09（A2）：映射只在电脑「接收」开着时做，并且会撤销 —— reverse 让手机上的 adbd 占住手机自己的 47310，
 * 以前映射默认开、从不撤销：插着充电的手机（开着 USB 调试）一直被占，手机「接收」只能退化成「USB 接收」，MicMask 退出后照样占着。
 * 现在：关闭接收、关掉「USB 自动连接」、退出 MicMask 时对本次映射过的设备 adb reverse --remove tcp:47310；
 * 接收没开时，新插上的手机若带着旧版本留下的 47310 映射（reverse --list 里有）也顺手撤掉。
 */
object DeskAdb {
    data class Dev(val serial: String, val state: String, val model: String)

    @Volatile var status = ""
        private set
    /** 最近一次 connectAll 是否至少映射成功一台 */
    @Volatile var lastOk = false
        private set
    private val done = HashSet<String>()
    /** 本次运行里做过 reverse 的设备（撤销时只动这些） */
    private val mapped = LinkedHashSet<String>()
    /** 接收没开时已检查过旧映射的设备（每次插上查一次） */
    private val staleChecked = HashSet<String>()
    @Volatile private var watcher: Thread? = null

    var auto: Boolean
        get() = Settings.getBool("usb_auto", true)
        set(v) {
            Settings.setBool("usb_auto", v)
            if (v) { startWatch(); kick() } else Thread({ removeAll("关闭了「USB 自动连接」") }, "mm-adb-rm").apply { isDaemon = true; start() }
        }

    /** 接收开 / 关（DeskLink 调）：开 → 马上看一次 USB 设备并映射；关 → 撤销本次的映射 */
    fun onRxChanged(on: Boolean) {
        if (on) kick()
        // 不在界面线程上拿锁（自动映射线程跑 adb 时可能持锁十几秒）：后台线程里判断，没映射过 removeAll 直接返回
        else Thread({ removeAll("关闭了接收") }, "mm-adb-rm").apply { isDaemon = true; start() }
    }
    private fun kick() { watcher?.interrupt() }

    /** 撤销本次做过的 adb reverse（每台最多等 3 秒）；没映射过什么就什么都不跑 */
    fun removeAll(why: String) {
        val list = synchronized(this) { mapped.toList().also { mapped.clear(); done.clear() } }
        if (list.isEmpty()) return
        val adb = find() ?: return
        val p = MmLink.DEFAULT_PORT
        for (serial in list) {
            val r = runCatching { run(adb, "-s", serial, "reverse", "--remove", "tcp:$p", timeoutS = 3) }.getOrElse { -1 to (it.message ?: "") }
            DeskLink.addLog("USB：$why，撤销 $serial 的映射（reverse --remove tcp:$p）${if (r.first == 0) "成功" else "：" + r.second.trim().take(120).ifEmpty { "退出码 ${r.first}" }}")
        }
        status = ""; lastOk = false
    }

    /** A12（12-09 第二批）：最近一次看到的 USB 设备（自动映射线程 / 一键连接时刷新） */
    @Volatile var lastDevs: List<Dev> = emptyList(); private set
    /** 本次映射着的设备数（同设备判断用：多台 USB 手机时不能按 127.0.0.1 认） */
    val mappedCount: Int get() = synchronized(this) { mapped.size }
    fun isMapped(serial: String) = synchronized(this) { serial in mapped }
    /** 界面显示：型号（序列号） */
    fun label(d: Dev) = if (d.model.isNotEmpty()) "${d.model}（${d.serial}）" else d.serial

    /** 现在跑一次 adb devices -l（「检查连接」用，最多 8 秒）；没装 adb 返回空 */
    fun listNow(): List<Dev> {
        val adb = find() ?: return emptyList()
        val (c, o) = runCatching { run(adb, "devices", "-l", timeoutS = 8) }.getOrDefault(-1 to "")
        return if (c == 0) parseDevices(o).also { lastDevs = it } else lastDevs
    }

    /** reverse --list 的输出里有没有 tcp:<port> 的映射（纯函数，自测覆盖） */
    fun hasReverse(listOut: String, port: Int): Boolean = listOut.lines().any { l -> l.split(Regex("\\s+")).any { it == "tcp:$port" } }

    fun find(): File? {
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "adb.exe" else "adb"
        val c = ArrayList<File>()
        Settings.get("adb_path").takeIf { it.isNotBlank() }?.let { c += File(it) }
        (System.getenv("PATH") ?: "").split(File.pathSeparatorChar).filter { it.isNotBlank() }.forEach { c += File(it.trim('"'), exe) }
        listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
            System.getenv("LOCALAPPDATA")?.let { "$it\\Android\\Sdk" }).forEach { c += File(it, "platform-tools/$exe") }
        return c.firstOrNull { it.isFile }
    }

    private fun run(adb: File, vararg a: String, timeoutS: Long = 8): Pair<Int, String> = execCapture(listOf(adb.path) + a, timeoutS)

    /** 解析 adb devices -l 的输出（纯函数，自测覆盖） */
    fun parseDevices(out: String): List<Dev> = out.lines().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("List of devices") && !it.startsWith("*") && !it.startsWith("adb ") }
        .mapNotNull { l ->
            val p = l.split(Regex("\\s+"))
            if (p.size < 2) null else Dev(p[0], p[1], p.firstOrNull { it.startsWith("model:") }?.substringAfter(':')?.replace('_', ' ') ?: "")
        }

    /** 对所有已授权设备做 reverse，返回给界面看的一句话；失败原因也写日志 */
    @Synchronized fun connectAll(startRx: Boolean = false): String {
        lastOk = false
        // 「USB 一键连接」（手动）：映射只有电脑「接收」开着才有用（手机连 127.0.0.1 = 电脑的接收端口），没开就先开
        var rxNote = ""
        if (startRx && !DeskLink.rxOn) {
            DeskLink.startReceive()
            if (!DeskLink.rxOn) return DeskLink.rxError.ifEmpty { tr("电脑「接收」打不开，没有做映射") }.also { status = it }
            rxNote = tr("已开启电脑「接收」。")
        }
        val adb = find() ?: return tr("没找到 adb：请安装 Android SDK Platform-Tools 并加入 PATH（MicMask 不附带 adb）").also { status = it }
        val (code, out) = runCatching { run(adb, "devices", "-l", timeoutS = 15) }.getOrElse { return tr("adb 运行失败：{0}", it.message ?: "").also { s -> status = s } }
        if (code != 0) return tr("adb devices 失败：{0}", out.trim().take(200)).also { status = it; DeskLink.addLog(it) }
        val devs = parseDevices(out)
        lastDevs = devs
        val ok = devs.filter { it.state == "device" }
        if (ok.isEmpty()) return (if (devs.any { it.state == "unauthorized" }) tr("手机上还没允许 USB 调试：解锁手机，在弹窗里点「允许」")
            else tr("没有检测到 USB 连接的手机（需要在开发者选项里打开 USB 调试）")).also { status = it }
        val res = ok.map { d ->
            val p = MmLink.DEFAULT_PORT
            val r = run(adb, "-s", d.serial, "reverse", "tcp:$p", "tcp:$p")
            val name = label(d)
            if (r.first == 0) { done += d.serial; mapped += d.serial; DeskLink.addLog("USB：$name 已映射（reverse $p；电脑 → 手机走手机发起的同一条连接）"); name }
            else { DeskLink.addLog("USB：$name 映射失败：${r.second.trim().take(200)}"); null }
        }
        val names = res.filterNotNull()
        lastOk = names.isNotEmpty()
        status = rxNote + (if (names.isEmpty()) tr("端口映射失败，详见日志")
            else tr("已通过 USB 映射：{0}。手机「发送」连 127.0.0.1 即可双向：手机的声音传到电脑，电脑对这台手机点发送时走同一条连接传回手机", names.joinToString()) +
                tr("（关闭接收或退出 MicMask 时自动撤销映射）")) +
            // A12：adb reverse 对多台设备用同一个电脑端口，手机连进来时都是 127.0.0.1，分不出是哪一台
            (if (names.size > 1) "\n" + tr("检测到 {0} 台 USB 手机：USB 同时只支持一台（手机经 USB 连进来时都是 127.0.0.1，电脑分不出是哪一台），请只插一台，或在「已保存的设备」里点那台手机连接", names.size) else "")
        return status
    }

    /** 自动模式：电脑「接收」开着时，新插上的已授权设备自动映射；没有 adb 时线程直接结束 */
    fun startWatch() {
        if (watcher?.isAlive == true || !auto) return
        val adb = find() ?: return
        watcher = Thread({
            DeskLink.addLog("USB 自动连接：使用 ${adb.path}（只在电脑「接收」开着时映射）")
            while (auto) {
                runCatching {
                    val (code, out) = run(adb, "devices", "-l", timeoutS = 15)
                    if (code == 0) {
                        val all = parseDevices(out); lastDevs = all
                        val now = all.filter { it.state == "device" }.map { it.serial }.toSet()
                        synchronized(this) { done.retainAll(now); mapped.retainAll(now); staleChecked.retainAll(now) }
                        if (DeskLink.rxOn) { if (now.any { it !in done }) connectAll() }
                        else for (sn in now.filter { synchronized(this) { staleChecked.add(it) } }) {
                            // 接收没开：旧版本（12-09 之前）映射了从不撤销，手机的 47310 可能还被 adbd 占着 → 撤掉
                            val p = MmLink.DEFAULT_PORT
                            val (lc, lo) = run(adb, "-s", sn, "reverse", "--list", timeoutS = 5)
                            if (lc == 0 && hasReverse(lo, p)) {
                                val r = run(adb, "-s", sn, "reverse", "--remove", "tcp:$p", timeoutS = 5)
                                DeskLink.addLog("USB：$sn 上有之前留下的 47310 映射（电脑接收没开），已撤销${if (r.first == 0) "" else "失败：" + r.second.trim().take(120)}")
                            }
                        }
                    }
                }
                try { Thread.sleep(3000) } catch (_: InterruptedException) { }
            }
        }, "mm-adb").apply { isDaemon = true; start() }
    }
}

/**
 * 跑外部命令并收集输出，真正限时：旧写法先 readText() 再 waitFor(超时)，子进程（或它拉起的 adb server 继承了输出管道）不退出时
 * readText 永远不返回，超时形同虚设。现在输出由读线程收集，主调用只等 [timeoutS] 秒，超时强杀并返回 -1 和已读到的部分。
 */
fun execCapture(cmd: List<String>, timeoutS: Long, cs: java.nio.charset.Charset = Charsets.UTF_8): Pair<Int, String> {
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val buf = java.io.ByteArrayOutputStream()
    val rd = Thread({ runCatching { p.inputStream.use { i -> val b = ByteArray(8192); while (true) { val n = i.read(b); if (n < 0) break; synchronized(buf) { buf.write(b, 0, n) } } } } }, "mm-exec-rd").apply { isDaemon = true; start() }
    val ok = p.waitFor(timeoutS, TimeUnit.SECONDS)
    if (!ok) { p.destroyForcibly(); rd.join(300) } else rd.join(2000)
    val out = synchronized(buf) { String(buf.toByteArray(), cs) }
    return (if (ok) p.exitValue() else -1) to out
}
