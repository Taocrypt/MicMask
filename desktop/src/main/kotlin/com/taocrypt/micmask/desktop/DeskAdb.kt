package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.link.MmLink
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * USB 一键连接：用电脑上已有的 adb（不随安装包分发）给 USB 连着的手机做端口映射，走 TCP（adb 不转发 UDP，协议自动回退 TCP）。
 *  - adb reverse tcp:47310 tcp:47310：手机访问 127.0.0.1:47310 = 电脑的接收端口（手机「发送」填 127.0.0.1）。
 *  - 电脑 → 手机也走这一条：reverse 让手机上的 adbd 占住了 47310，手机自己的「接收」监听必然绑不上（EADDRINUSE），
 *    以前的 adb forward tcp:47311 tcp:47310 连进去的其实是 adbd 的 reverse 监听、又绕回电脑，设计上走不通，已去掉。
 *    12-17 fb405：手机「接收」开着时 reverse 会落到备用端口（47312…），手机自己的 47310 是它的接收在听，这时
 *    adb forward tcp:47320 tcp:47310 真正连到手机接收（电脑发送 / 代为变声走 USB），见 [UsbFwd] / [syncForwards]；
 *    reverse 用的是 47310 时仍不做 forward（会绕回电脑自己）。
 *    现在手机（2.1.4-alpha.3 起）检测到这种占用会进「USB 接收」：手机发送连接声明 CAP_RECV，电脑「发送」对这台手机时
 *    复用手机连进来的接收会话（DeskLink.duplexCandidate，按设备 ID 或 127.0.0.1 认），同一条连接双向。
 * 找 adb：设置 adb_path → 一键下载的 %LOCALAPPDATA%\MicMask\platform-tools\adb.exe（12-17，AdbDownload）→ PATH → ANDROID_HOME / ANDROID_SDK_ROOT / %LOCALAPPDATA%\Android\Sdk 的 platform-tools；
 * 12-09 起跳过版本 < 1.0.32（不支持 reverse）的。
 * 「USB 自动连接」开着时每 3 秒看一次 adb devices，新出现的已授权设备自动做映射（找不到 adb 时什么都不跑）。
 * 12-09（A2）：映射只在电脑「接收」开着时做，并且会撤销 —— reverse 让手机上的 adbd 占住手机自己的 47310，
 * 以前映射默认开、从不撤销：插着充电的手机（开着 USB 调试）一直被占，手机「接收」只能退化成「USB 接收」，MicMask 退出后照样占着。
 * 现在：关闭接收、关掉「USB 自动连接」、退出 MicMask 时对本次映射过的设备 adb reverse --remove tcp:47310；
 * 接收没开时，新插上的手机若带着旧版本留下的 47310 映射（reverse --list 里有）也顺手撤掉。
 * 12-17 第二轮（用户实测 dev.68：一键下载的 adb 1.0.41 照样「cannot bind listener: Address already in use」）：
 * 手机「接收」开着（双向 / 为对方变声时）手机自己正监听 0.0.0.0:47310，reverse tcp:47310 要在手机上占同一个端口，必然失败，换 adb 也一样。
 * 手机「发送」的地址栏接受「host:port」（手机 MmNet.parseHostPort；127.0.0.1 不论端口都按 USB 走 TCP，只读手机代码确认，未改手机），
 * 所以识别这个错误后改用备用手机端口 [ALT_PORTS]：reverse tcp:47312 tcp:47310（电脑这边仍是 47310），
 * 日志与 USB 状态写明「手机发送请填 127.0.0.1:47312」；撤销按实际映射的手机端口撤。备用端口也都被占时写明原因，不再泛泛地说映射失败。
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
    /** 12-17 第二轮：设备映射用的手机端口（没有 = 默认 47310；手机接收占着 47310 时是 [ALT_PORTS] 之一） */
    private val phonePorts = HashMap<String, Int>()
    /** 手机 47310 被手机自己的「接收」占着时依次尝试的备用手机端口 */
    val ALT_PORTS = intArrayOf(47312, 47313, 47314)
    /** 设备映射用的手机端口（手机「发送」应填 127.0.0.1:这个端口；47310 时只填 127.0.0.1 即可） */
    fun phonePort(serial: String): Int = synchronized(this) { phonePorts[serial] } ?: MmLink.DEFAULT_PORT

    /** 纯函数（自测）：adb reverse 失败是不是「手机上这个端口被占用」（手机自己的接收在监听） */
    fun isPhonePortBusy(out: String): Boolean = out.contains("cannot bind listener", true) &&
        (out.contains("Address already in use", true) || out.contains("EADDRINUSE", true))

    /** 纯函数（自测）：手机端口给用户看的地址（47310 = 127.0.0.1，其它 = 127.0.0.1:端口） */
    fun phoneAddr(port: Int): String = if (port == MmLink.DEFAULT_PORT) "127.0.0.1" else "127.0.0.1:$port"
    /** 接收没开时已检查过旧映射的设备（每次插上查一次） */
    private val staleChecked = HashSet<String>()
    @Volatile private var watcher: Thread? = null

    var auto: Boolean
        get() = Settings.getBool("usb_auto", true)
        set(v) {
            Settings.setBool("usb_auto", v)
            if (v) { startWatch(); kick() } else Thread({ removeAll("关闭了「USB 自动连接」"); removeForwards("关闭了「USB 自动连接」") }, "mm-adb-rm").apply { isDaemon = true; start() }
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
        val list = synchronized(this) { mapped.map { it to (phonePorts[it] ?: MmLink.DEFAULT_PORT) }.also { mapped.clear(); done.clear(); phonePorts.clear() } }
        if (list.isEmpty()) return
        val adb = find() ?: return
        for ((serial, p) in list) {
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

    /** reverse --list 里有没有「手机端口 = [port]」的映射（第 2 列；纯函数，自测覆盖）：「UsbFfs tcp:47312 tcp:47310」→ 47312 有、47310 没有 */
    fun hasReverseOnPhone(listOut: String, port: Int): Boolean = listOut.lines().any { l -> l.trim().split(Regex("\\s+")).getOrNull(1) == "tcp:$port" }

    /** adb reverse 从这个版本起才有（更老的 adb 不认 reverse，只打印用法） */
    val MIN_VER = Triple(1, 0, 32)
    const val PLATFORM_TOOLS_URL = "https://developer.android.com/tools/releases/platform-tools"

    /** 从 `adb version`（或旧 adb 打印的用法）里取版本号（纯函数，自测覆盖）：「Android Debug Bridge version 1.0.41」→ (1, 0, 41)；取不到 null */
    fun parseVersion(out: String): Triple<Int, Int, Int>? =
        Regex("""Android Debug Bridge version (\d+)\.(\d+)\.(\d+)""").find(out)?.destructured?.let { (a, b, c) -> Triple(a.toInt(), b.toInt(), c.toInt()) }

    /** 版本够不够做 reverse（纯函数） */
    fun versionOk(v: Triple<Int, Int, Int>): Boolean = compareValuesBy(v, MIN_VER, { it.first }, { it.second }, { it.third }) >= 0

    private fun verText(v: Triple<Int, Int, Int>?) = v?.let { "${it.first}.${it.second}.${it.third}" } ?: "?"

    /** 候选 adb：设置 adb_path → 一键下载的（12-17）→ PATH 全部条目 → SDK 目录（去重，只留存在的文件） */
    fun candidates(): List<File> {
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "adb.exe" else "adb"
        val c = ArrayList<File>()
        Settings.get("adb_path").takeIf { it.isNotBlank() }?.let { c += File(it.trim().trim('"')) }
        c += AdbDownload.adbExe
        (System.getenv("PATH") ?: "").split(File.pathSeparatorChar).filter { it.isNotBlank() }.forEach { c += File(it.trim().trim('"'), exe) }
        listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
            System.getenv("LOCALAPPDATA")?.let { "$it\\Android\\Sdk" }).forEach { c += File(it, "platform-tools/$exe") }
        return c.filter { it.isFile }.distinctBy { runCatching { it.canonicalPath.lowercase() }.getOrDefault(it.path.lowercase()) }
    }

    /** 版本缓存：路径 → (修改时间, 大小, 版本)；文件没变就不再跑 `adb version` */
    private val verCache = HashMap<String, Triple<Long, Long, Triple<Int, Int, Int>?>>()
    private val skipLogged = HashSet<String>()
    /** 候选都太旧时：找到的那个（版本, 路径）；有可用的 adb 或一个都没有时为 null */
    @Volatile var tooOld: Pair<String, String>? = null; private set
    @Volatile private var lastPick = ""

    private fun versionOf(f: File): Triple<Int, Int, Int>? = synchronized(verCache) {
        val k = f.path; val m = f.lastModified(); val n = f.length()
        verCache[k]?.takeIf { it.first == m && it.second == n }?.let { return it.third }
        val v = runCatching { parseVersion(execCapture(listOf(f.path, "version"), 5).second) }.getOrNull()
        verCache[k] = Triple(m, n, v); v
    }

    /**
     * 12-09 真机：PATH 里的 C:\WINDOWS\adb.exe 是 1.0.26（某些手机助手装的），不认 reverse，每 3 秒映射失败一次。
     * 现在逐个候选跑 `adb version`，低于 1.0.32 的跳过（每个只记一次 I 日志）继续找下一个；版本取不到的照用（记日志）。
     * 全都太旧时返回 null，并在 [tooOld] 里记下第一个，状态 / 检查连接据此提示装 Platform-Tools。
     */
    fun find(): File? {
        var old: Pair<String, String>? = null
        for (f in candidates()) {
            val v = versionOf(f)
            if (v != null && !versionOk(v)) {
                if (old == null) old = verText(v) to f.path
                if (synchronized(skipLogged) { skipLogged.add(f.path + "@" + verText(v)) })
                    DeskLink.addLog("USB：跳过 ${f.path}（adb 版本 ${verText(v)}，低于 ${verText(MIN_VER)} 不支持 reverse 端口映射），继续找下一个")
                continue
            }
            tooOld = null
            val key = f.path + "@" + verText(v)
            if (key != lastPick) {
                if (lastPick.isNotEmpty()) synchronized(this) { failAt.clear() }   // 换了 adb：映射失败的退避重新计
                lastPick = key
                if (v == null) DeskLink.addLog("USB：${f.path} 取不到 adb 版本，照常使用")
            }
            return f
        }
        tooOld = old
        return null
    }

    /** 没有可用 adb 时给界面 / 检查连接的一句话 */
    fun missingText(): String = tooOld?.let { (v, path) -> tr("找到的 adb 太旧（版本 {0}，路径 {1}），不支持 USB 映射；可点「一键下载」从 Google 官方下载 Platform-Tools，或在设置里指定 adb 路径", v, path) }
        ?: tr("没找到 adb：可点「一键下载」从 Google 官方下载 Platform-Tools，或自行安装并加入 PATH（MicMask 安装包不附带 adb）")

    /**
     * 12-17：一键下载完成后立即重新探测（清缓存、映射失败退避重置），自动映射线程没起来就起；
     * 电脑「接收」开着时马上做一次映射（同手动，不受退避限制）。后台线程调用。
     */
    fun retryAfterDownload() {
        pathChanged()
        val adb = find()
        DeskLog.i(AdbDownload.TAG, "重新探测 adb：${adb?.path ?: "仍然没有可用的 adb"}${if (DeskLink.rxOn) "；接收开着，立即重试映射" else ""}")
        if (adb == null) return
        startWatch()
        if (DeskLink.rxOn) runCatching { status = connectAll(startRx = false, manual = true) }
    }

    /** 设置里改了 adb 路径：清缓存，下次重新找 */
    fun pathChanged() { synchronized(this) { failAt.clear() }; lastPick = ""; tooOld = null; synchronized(skipLogged) { skipLogged.clear() }; kick() }

    private fun run(adb: File, vararg a: String, timeoutS: Long = 8): Pair<Int, String> = execCapture(listOf(adb.path) + a, timeoutS).also { (_, o) -> checkMismatch(adb, o) }

    @Volatile private var mismatchLogged = false
    /** 旧 adb server（别的程序 / 旧 adb 拉起的）与选中的新 adb 版本不一致时会互相杀掉重启：只提示一次 */
    private fun checkMismatch(adb: File, out: String) {
        if (mismatchLogged || !isMismatch(out)) return
        mismatchLogged = true
        DeskLink.addLog("USB：adb server 版本不一致（${out.lines().firstOrNull { isMismatch(it) }?.trim()?.take(160) ?: ""}）：电脑上另有旧 adb（如 C:\\WINDOWS\\adb.exe、手机助手自带的）在跑，" +
            "两边会互相重启 adb server、映射可能时有时无；MicMask 用的是 ${adb.path}，建议关掉手机助手类程序或删除 / 改名旧 adb")
    }

    /** 纯函数（自测）：adb 输出里是否有 server 版本不一致 */
    fun isMismatch(out: String) = out.contains("mismatch", true) || Regex("""server version \(\d+\) doesn't match""", RegexOption.IGNORE_CASE).containsMatchIn(out)

    // ---- 12-09：映射失败退避（同一设备同一错误只记一次日志；设备拔掉 / 换 adb 时重置）
    class Fail(val key: String, val n: Int, val next: Long, val first: String)
    private val failAt = HashMap<String, Fail>()
    val FAIL_BACKOFF_S = longArrayOf(3, 10, 30, 60)
    /** 最近一次映射失败的原因首行（检查连接用）；没失败 null */
    fun lastFail(serial: String): String? = synchronized(this) { failAt[serial]?.first }

    /** 纯函数（自测）：第 [n] 次失败后等几秒 */
    fun backoffS(n: Int): Long = FAIL_BACKOFF_S[(n - 1).coerceIn(0, FAIL_BACKOFF_S.size - 1)]

    /** 解析 adb devices -l 的输出（纯函数，自测覆盖） */
    fun parseDevices(out: String): List<Dev> = out.lines().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("List of devices") && !it.startsWith("*") && !it.startsWith("adb ") }
        .mapNotNull { l ->
            val p = l.split(Regex("\\s+"))
            if (p.size < 2) null else Dev(p[0], p[1], p.firstOrNull { it.startsWith("model:") }?.substringAfter(':')?.replace('_', ' ') ?: "")
        }

    /** 对所有已授权设备做 reverse，返回给界面看的一句话；失败原因也写日志 */
    @Synchronized fun connectAll(startRx: Boolean = false, manual: Boolean = startRx): String {
        lastOk = false
        // 「USB 一键连接」（手动）：映射只有电脑「接收」开着才有用（手机连 127.0.0.1 = 电脑的接收端口），没开就先开
        var rxNote = ""
        if (startRx && !DeskLink.rxOn) {
            DeskLink.startReceive()
            if (!DeskLink.rxOn) return DeskLink.rxError.ifEmpty { tr("电脑「接收」打不开，没有做映射") }.also { status = it }
            rxNote = tr("已开启电脑「接收」。")
        }
        val adb = find() ?: return missingText().also { status = it }
        val (code, out) = runCatching { run(adb, "devices", "-l", timeoutS = 15) }.getOrElse { return tr("adb 运行失败：{0}", it.message ?: "").also { s -> status = s } }
        if (code != 0) return tr("adb devices 失败：{0}", out.trim().take(200)).also { status = it; DeskLink.addLog(it) }
        val devs = parseDevices(out)
        lastDevs = devs
        val ok = devs.filter { it.state == "device" }
        if (ok.isEmpty()) return (if (devs.any { it.state == "unauthorized" }) tr("手机上还没允许 USB 调试：解锁手机，在弹窗里点「允许」")
            else tr("没有检测到 USB 连接的手机（需要在开发者选项里打开 USB 调试）")).also { status = it }
        val now = System.currentTimeMillis()
        // 自动模式：上次失败还在退避期的设备这轮跳过（手动「USB 一键连接」不受限）
        val todo = ok.filter { manual || (failAt[it.serial]?.next ?: 0L) <= now }
        if (todo.isEmpty()) return status
        val altNotes = ArrayList<String>()
        val res = todo.map { d ->
            val p = MmLink.DEFAULT_PORT
            var r = run(adb, "-s", d.serial, "reverse", "tcp:$p", "tcp:$p")
            var used = p
            val name = label(d)
            // 12-17 第二轮：手机「接收」开着占了手机的 47310 → 换备用手机端口（电脑这边仍是 47310）
            var busyAll = false
            if (r.first != 0 && isPhonePortBusy(r.second)) {
                busyAll = true
                for (alt in ALT_PORTS) {
                    val ra = run(adb, "-s", d.serial, "reverse", "tcp:$alt", "tcp:$p")
                    if (ra.first == 0) { r = ra; used = alt; busyAll = false; break }
                    if (!isPhonePortBusy(ra.second)) { r = ra; busyAll = false; break }
                }
            }
            if (r.first == 0) {
                val same = d.serial in mapped && (phonePorts[d.serial] ?: p) == used
                done += d.serial; mapped += d.serial
                if (used == p) phonePorts.remove(d.serial) else phonePorts[d.serial] = used
                if (failAt.remove(d.serial) != null) DeskLink.addLog("USB：$name 映射恢复正常")
                if (used != p) {
                    // 12-17 fb405：同一台、同一备用端口重复映射（反复点「USB 一键连接」）不再每次记一行
                    if (!same) DeskLink.addLog("USB：$name 手机的「接收」开着，占用了手机的 $p（reverse tcp:$p 报 cannot bind listener: Address already in use），" +
                        "已改映射到手机 127.0.0.1:$used → 电脑 $p（reverse tcp:$used tcp:$p）；手机「发送」请填 127.0.0.1:$used")
                    altNotes += tr("{0}：手机的「接收」开着占用了 {1}，已改映射到 127.0.0.1:{2}，手机「发送」请填这个地址", name, p, used)
                } else if (!same) DeskLink.addLog("USB：$name 已映射（reverse $p；电脑 → 手机走手机发起的同一条连接）")
                name
            } else if (busyAll) {
                val first = tr("手机的「接收」正在占用 {0}（双向 / 为对方变声时），备用端口 {1} 也被占用，USB 映射做不了；请先关手机接收再插 USB，或继续用 WLAN", p, ALT_PORTS.joinToString("/"))
                val key = adb.path + "|busy"
                val prev = failAt[d.serial]
                val n = if (prev?.key == key) prev.n + 1 else 1
                failAt[d.serial] = Fail(key, n, now + backoffS(n) * 1000, first)
                if (prev?.key != key) DeskLink.addLog("USB：$name 映射失败（${adb.path}）：手机的「接收」占用了手机的 $p，备用端口 ${ALT_PORTS.joinToString("/")} 也报 Address already in use；请先关手机接收再插 USB，或继续用 WLAN")
                null
            } else {
                val first = r.second.trim().lines().firstOrNull { it.isNotBlank() }?.trim()?.take(160) ?: tr("退出码 {0}", r.first)
                val key = adb.path + "|" + first
                val prev = failAt[d.serial]
                val n = if (prev?.key == key) prev.n + 1 else 1
                val wait = backoffS(n)
                failAt[d.serial] = Fail(key, n, now + wait * 1000, first)
                // 同一设备同一错误只记一次（以前每 3 秒一条，12-09 真机 42 条）
                if (prev?.key != key) DeskLink.addLog("USB：$name 映射失败（${adb.path}）：$first${if (r.second.trim().lines().size > 1) " …" else ""}；之后按 ${FAIL_BACKOFF_S.joinToString("→")} 秒退避重试，同样的错误不再重复记录")
                null
            }
        }
        val names = res.filterNotNull()
        // 12-17 fb405：顺手把电脑 → 手机的 forward 也做好（手机接收开着、reverse 落到备用端口时，电脑发送可直接选「（USB）」）
        runCatching { syncForwards(adb, ok) }
        lastOk = names.isNotEmpty()
        status = rxNote + (if (names.isEmpty()) tr("端口映射失败：{0}", todo.mapNotNull { failAt[it.serial]?.first }.distinct().joinToString("；").ifEmpty { tr("详见日志") })
            else (if (altNotes.isNotEmpty()) altNotes.joinToString("\n") + "\n" + tr("（关闭接收或退出 MicMask 时自动撤销映射）")
                else tr("已通过 USB 映射：{0}。手机「发送」连 127.0.0.1 即可双向：手机的声音传到电脑，电脑对这台手机点发送时走同一条连接传回手机", names.joinToString()) +
                tr("（关闭接收或退出 MicMask 时自动撤销映射）"))) +
            // A12：adb reverse 对多台设备用同一个电脑端口，手机连进来时都是 127.0.0.1，分不出是哪一台
            (if (names.size > 1) "\n" + tr("检测到 {0} 台 USB 手机：USB 同时只支持一台（手机经 USB 连进来时都是 127.0.0.1，电脑分不出是哪一台），请只插一台，或在「已保存的设备」里点那台手机连接", names.size) else "")
        return status
    }

    // ---------------------------------------------------------------- 12-17 fb405：电脑 → 手机（adb forward），见 UsbFwd

    @Volatile private var fwdCleaned = false
    /** 序列号 → 本程序建的 forward 电脑端口 */
    private val fwd = LinkedHashMap<String, Int>()
    private val fwdFail = HashMap<String, Long>()

    /** 启动后第一次看到 adb 时：撤销本程序端口段里遗留的 forward（上次没正常退出时留下的；别的端口不动） */
    private fun cleanStaleForwards(adb: File) {
        val (c, o) = runCatching { run(adb, "forward", "--list", timeoutS = 5) }.getOrDefault(-1 to "")
        if (c != 0) return
        for ((sn, port) in UsbFwd.ownForwards(o)) {
            val r = runCatching { run(adb, "-s", sn, "forward", "--remove", "tcp:$port", timeoutS = 3) }.getOrDefault(-1 to "")
            DeskLink.addLog("USB：清理上次遗留的 forward（$sn tcp:$port → 手机 ${MmLink.DEFAULT_PORT}）${if (r.first == 0) "成功" else "失败：" + r.second.trim().take(120)}")
        }
    }

    /**
     * 让每台在线的手机都有一条 forward（电脑 127.0.0.1:47320… → 手机 47310），拔掉的忘掉（adb 断开时自己会删）。
     * 手机 47310 被我们的 reverse 占着（reverse 用的是 47310）时不做、已有的撤掉：那时 forward 进去会绕回电脑自己。
     */
    @Synchronized fun syncForwards(adb: File, online: List<Dev>) {
        val now = System.currentTimeMillis()
        val ids = online.map { it.serial }.toSet()
        for (sn in fwd.keys.toList()) if (sn !in ids) {
            val port = fwd.remove(sn)
            runCatching { run(adb, "-s", sn, "forward", "--remove", "tcp:$port", timeoutS = 3) }
            DeskLink.addLog("USB：$sn 已拔出（或关了 USB 调试），电脑→手机的 forward $port 撤销")
        }
        for (d in online) {
            val loops = d.serial in mapped && (phonePorts[d.serial] ?: MmLink.DEFAULT_PORT) == MmLink.DEFAULT_PORT
            val have = fwd[d.serial]
            if (loops) {
                if (have != null) {
                    fwd.remove(d.serial)
                    val r = runCatching { run(adb, "-s", d.serial, "forward", "--remove", "tcp:$have", timeoutS = 3) }.getOrDefault(-1 to "")
                    DeskLink.addLog("USB：${label(d)} 的手机 ${MmLink.DEFAULT_PORT} 现在被 reverse 占着（手机接收没开），forward $have 会绕回电脑自己，已撤销${if (r.first == 0) "" else "（" + r.second.trim().take(80) + "）"}；电脑→手机改走手机连进来的同一条连接")
                }
                continue
            }
            if (have != null) continue
            if ((fwdFail[d.serial] ?: 0L) > now) continue
            var port: Int? = null; var last = ""
            val tried = HashSet<Int>()
            for (attempt in 0 until 3) {
                val p = UsbFwd.pickPort(fwd.values.toSet() + tried, UsbFwd::localFree) ?: break
                tried += p
                val r = runCatching { run(adb, "-s", d.serial, "forward", "--no-rebind", "tcp:$p", "tcp:${MmLink.DEFAULT_PORT}", timeoutS = 5) }.getOrElse { -1 to (it.message ?: "") }
                if (r.first == 0) { port = p; break }
                last = r.second.trim().lines().firstOrNull { it.isNotBlank() }?.take(160) ?: "退出码 ${r.first}"
                // 电脑本地端口被占（别的程序 / 别的 forward）才换下一个端口；其它错误（设备掉线等）这轮不再试
                if (!UsbFwd.isLocalBusy(r.second)) break
            }
            val ok = port
            if (ok != null) {
                fwd[d.serial] = ok; fwdFail.remove(d.serial)
                DeskLink.addLog("USB：${label(d)} 电脑→手机已映射（adb forward tcp:$ok tcp:${MmLink.DEFAULT_PORT}）：列表里选「${d.model.ifEmpty { d.serial }}（USB）」或自动连接 WLAN 不通时经 127.0.0.1:$ok 连手机「接收」")
            } else {
                val first = fwdFail[d.serial] == null
                fwdFail[d.serial] = now + 30_000
                if (first) DeskLink.addLog("USB：${label(d)} 电脑→手机的 forward 没建成（试了 ${tried.joinToString("/").ifEmpty { "无空闲端口" }}）：${last.ifEmpty { "端口 ${UsbFwd.RANGE.first}–${UsbFwd.RANGE.last} 都被占用" }}；30 秒后再试")
            }
        }
        publishTargets(online)
    }

    private fun publishTargets(online: List<Dev>) {
        val t = online.mapNotNull { d -> fwd[d.serial]?.let { UsbFwd.Target(d.serial, d.model, it) } }
        if (t != UsbFwd.targets) UsbFwd.targets = t
    }

    /** 撤销本程序建的全部 forward（关掉「USB 自动连接」/ 退出 MicMask） */
    fun removeForwards(why: String) {
        val list = synchronized(this) { fwd.toList().also { fwd.clear(); fwdFail.clear() } }
        UsbFwd.targets = emptyList()
        if (list.isEmpty()) return
        val adb = find() ?: return
        for ((sn, port) in list) {
            val r = runCatching { run(adb, "-s", sn, "forward", "--remove", "tcp:$port", timeoutS = 3) }.getOrElse { -1 to (it.message ?: "") }
            DeskLink.addLog("USB：$why，撤销 $sn 电脑→手机的 forward（--remove tcp:$port）${if (r.first == 0) "成功" else "：" + r.second.trim().take(120).ifEmpty { "退出码 ${r.first}" }}")
        }
    }

    /** 自动模式：电脑「接收」开着时，新插上的已授权设备自动映射；没有 adb 时线程直接结束 */
    fun startWatch() {
        if (watcher?.isAlive == true || !auto) return
        val adb0 = find()
        if (adb0 == null) {
            if (tooOld != null) { status = missingText(); DeskLink.addLog("USB 自动连接：" + missingText()) }
            return
        }
        watcher = Thread({
            DeskLink.addLog("USB 自动连接：使用 ${adb0.path}（只在电脑「接收」开着时映射）")
            while (auto) {
                runCatching {
                    // 每轮重新选（有缓存，文件没变不重跑 adb version）：设置里改了路径 / 装了新 Platform-Tools 后自动换
                    val adb = find()
                    if (adb == null) { status = missingText(); return@runCatching }
                    val (code, out) = run(adb, "devices", "-l", timeoutS = 15)
                    if (code == 0) {
                        val all = parseDevices(out); lastDevs = all
                        val now = all.filter { it.state == "device" }.map { it.serial }.toSet()
                        synchronized(this) { done.retainAll(now); mapped.retainAll(now); phonePorts.keys.retainAll(now); staleChecked.retainAll(now); failAt.keys.retainAll(now) }
                        if (!fwdCleaned) { fwdCleaned = true; cleanStaleForwards(adb) }
                        if (DeskLink.rxOn) { if (now.any { it !in done }) connectAll() }
                        else for (sn in now.filter { synchronized(this) { staleChecked.add(it) } }) {
                            // 接收没开：旧版本（12-09 之前）映射了从不撤销，手机的 47310 可能还被 adbd 占着 → 撤掉
                            val p = MmLink.DEFAULT_PORT
                            val (lc, lo) = run(adb, "-s", sn, "reverse", "--list", timeoutS = 5)
                            // 12-17 第二轮：备用手机端口（47312…）上留下的映射也撤
                            if (lc == 0) for (pp in listOf(p) + ALT_PORTS.toList()) if (hasReverseOnPhone(lo, pp)) {
                                val r = run(adb, "-s", sn, "reverse", "--remove", "tcp:$pp", timeoutS = 5)
                                DeskLink.addLog("USB：$sn 上有之前留下的 $pp 映射（电脑接收没开），已撤销${if (r.first == 0) "" else "失败：" + r.second.trim().take(120)}")
                            }
                        }
                        // 12-17 fb405：电脑 → 手机的 adb forward（不论电脑接收开没开；只占电脑本地端口，不占手机端口）
                        syncForwards(adb, all.filter { it.state == "device" })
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
/**
 * 子进程输出解码（12-17 fb405）：[cs] = null 时自动——先按 UTF-8 严格解码，不是合法 UTF-8 就按系统代码页
 * （PowerShell 管道默认用 OEM 代码页，中文 Windows 是 GBK / 936）再解一次；以前固定 UTF-8，「拒绝访问。」变成乱码。纯函数，自测覆盖。
 */
fun decodeOut(b: ByteArray, cs: java.nio.charset.Charset? = null, fallback: () -> java.nio.charset.Charset = ::systemCodePage): String {
    if (cs != null) return String(b, cs)
    val utf = runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString() }.getOrNull()
    if (utf != null) return utf.removePrefix("\uFEFF")
    return String(b, fallback())
}

/** 控制台 / 子进程用的代码页：sun.stdout.encoding / sun.jnu.encoding / native.encoding 里第一个不是 UTF-8 的；都没有时中文环境按 GBK */
fun systemCodePage(): java.nio.charset.Charset {
    for (k in listOf("sun.stdout.encoding", "sun.jnu.encoding", "native.encoding")) {
        val n = System.getProperty(k)?.trim().orEmpty()
        if (n.isEmpty()) continue
        val c = runCatching { java.nio.charset.Charset.forName(n) }.getOrNull() ?: continue
        if (c != Charsets.UTF_8) return c
    }
    return if (java.util.Locale.getDefault().language == "zh") runCatching { java.nio.charset.Charset.forName("GBK") }.getOrDefault(Charsets.ISO_8859_1) else Charsets.ISO_8859_1
}

fun execCapture(cmd: List<String>, timeoutS: Long, cs: java.nio.charset.Charset? = Charsets.UTF_8): Pair<Int, String> {
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val buf = java.io.ByteArrayOutputStream()
    val rd = Thread({ runCatching { p.inputStream.use { i -> val b = ByteArray(8192); while (true) { val n = i.read(b); if (n < 0) break; synchronized(buf) { buf.write(b, 0, n) } } } } }, "mm-exec-rd").apply { isDaemon = true; start() }
    val ok = p.waitFor(timeoutS, TimeUnit.SECONDS)
    if (!ok) { p.destroyForcibly(); rd.join(300) } else rd.join(2000)
    val out = synchronized(buf) { decodeOut(buf.toByteArray(), cs) }
    return (if (ok) p.exitValue() else -1) to out
}
