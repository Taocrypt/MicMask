package com.taocrypt.micmask.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/*
 * 12-09 电脑端优化（未真机）里和 Windows 系统打交道的几块小功能：
 *  - PortDiag（A5）：47310 监听失败时查出真正原因（被哪个进程占用 / 在 Windows 保留端口范围里）；
 *  - AutoStart（C7）：开机时在托盘启动（HKCU\…\Run，带 --tray，默认关）；
 *  - Relaunch（D1）：应用内更新装完后自动重新打开 MicMask；
 *  - CrashFiles（A9）：收集 JVM 崩溃报告 hs_err_pid*.log 到日志目录；
 *  - WinGeom（C4）：记住窗口大小 / 位置，恢复时不超出屏幕。
 * 纯函数（parse* / fit / command）不调 tr()，自测覆盖。
 */

private val isWin = System.getProperty("os.name").startsWith("Windows")
private fun nativeCs(): java.nio.charset.Charset =
    runCatching { java.nio.charset.Charset.forName(System.getProperty("native.encoding") ?: System.getProperty("sun.jnu.encoding")) }.getOrDefault(Charsets.UTF_8)

// ================================================================ A5：端口占用诊断

object PortDiag {
    data class Holder(val proto: String, val pid: Int)

    /**
     * 解析 netstat -ano：本地地址以 :port 结尾、处于监听（TCP 对端 *:0 / UDP 对端 *:*）的行 → (协议, PID)。
     * 不看状态列文字（有的系统语言会翻译 LISTENING），只看对端地址。纯函数，自测覆盖。
     */
    fun parseNetstat(out: String, port: Int): List<Holder> = out.lines().mapNotNull { l ->
        val t = l.trim().split(Regex("\\s+"))
        if (t.size < 4) return@mapNotNull null
        val proto = t[0].uppercase()
        if (proto != "TCP" && proto != "UDP") return@mapNotNull null
        if (!t[1].endsWith(":$port")) return@mapNotNull null
        val pid = t.last().toIntOrNull() ?: return@mapNotNull null
        val listening = if (proto == "TCP") t.size >= 5 && t[2].endsWith(":0") else t[2] == "*:*"
        if (!listening) null else Holder(proto, pid)
    }.distinct()

    /** 解析 netsh int ipv4 show excludedportrange 的输出：每行两个数字 = 一段保留端口（表头随系统语言变，只认数字行）。纯函数 */
    fun parseExcluded(out: String): List<IntRange> = out.lines().mapNotNull { l ->
        val m = Regex("^\\s*(\\d+)\\s+(\\d+)\\b").find(l) ?: return@mapNotNull null
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        if (a in 1..65535 && b in a..65535) a..b else null
    }

    private fun procName(pid: Int): String {
        if (pid == 4) return "System"
        val (c, o) = runCatching { execCapture(listOf("tasklist", "/FI", "PID eq $pid", "/FO", "CSV", "/NH"), 5, nativeCs()) }.getOrDefault(-1 to "")
        if (c == 0) Regex("^\"([^\"]+)\",\"$pid\"", RegexOption.MULTILINE).find(o)?.let { return it.groupValues[1] }
        return ProcessHandle.of(pid.toLong()).flatMap { it.info().command() }.map { File(it).name }.orElse("PID $pid")
    }

    /** 查原因并给出人话（后台线程调；最多几秒） */
    fun explain(port: Int, err: String): String {
        if (!isWin) return tr("端口 {0} 无法监听：{1}", port, err)
        val holders = runCatching { parseNetstat(execCapture(listOf("netstat", "-ano"), 8, nativeCs()).second, port) }.getOrDefault(emptyList())
            .filter { it.pid.toLong() != ProcessHandle.current().pid() }
        if (holders.isNotEmpty()) {
            val pid = holders.first().pid
            val name = procName(pid)
            DeskLog.i("网络", "端口 $port 被占用：${holders.joinToString { "${it.proto} PID ${it.pid}" }}（$name）")
            return tr("端口 {0} 已被「{1}」（PID {2}，{3}）占用：关掉这个程序后再打开接收", port, name, pid, holders.filter { it.pid == pid }.joinToString("/") { it.proto })
        }
        for (proto in listOf("tcp", "udp")) {
            val out = runCatching { execCapture(listOf("netsh", "int", "ipv4", "show", "excludedportrange", "protocol=$proto"), 8, nativeCs()).second }.getOrDefault("")
            val r = parseExcluded(out).firstOrNull { port in it }
            if (r != null) {
                DeskLog.i("网络", "端口 $port 在 Windows 保留端口范围 ${r.first}-${r.last}（$proto）")
                return tr("端口 {0} 在 Windows 保留的端口范围 {1}–{2} 内（Hyper-V / WSL / Docker 等会保留一段端口），任何程序都不能监听。可以在管理员命令行运行 net stop winnat 再 net start winnat，或重启电脑后再试", port, r.first, r.last)
            }
        }
        return tr("端口 {0} 无法监听：{1}", port, err)
    }
}

// ================================================================ C7：开机时在托盘启动

object AutoStart {
    const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    const val NAME = "MicMask"
    private const val LINUX_FILE = "micmask.desktop"
    private const val LINUX_MARKER = "X-MicMask-AutoStart=true"

    /** 当前进程的 MicMask 启动器（Windows 安装版或 Linux AppImage/jpackage）；开发 / 自测（java 直接跑）时为 null */
    val exe: String? by lazy {
        when {
            isWin -> ProcessHandle.current().info().command().orElse(null)?.takeIf { it.endsWith("\\MicMask.exe", true) && File(it).isFile }
            DesktopPlatform.isLinux -> linuxExecutable(System.getenv("APPIMAGE"), ProcessHandle.current().info().command().orElse(null))
            else -> null
        }
    }
    val supported get() = exe != null

    /** Run 键里写的命令（纯函数） */
    fun command(exe: String) = "\"$exe\" --tray"

    /** XDG Exec 字段：单独引用可执行路径，不经过 shell。 */
    internal fun desktopExecArgument(value: String): String = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")}\""
    internal fun linuxExec(exe: String) = "Exec=${desktopExecArgument(exe)} --tray"
    internal fun linuxConfigHome(home: File, xdg: String?): File = xdg?.takeIf { it.isNotBlank() && File(it).isAbsolute }?.let(::File) ?: File(home, ".config")
    internal fun linuxAutostartFile(home: File, xdg: String?): File = File(File(linuxConfigHome(home, xdg), "autostart"), LINUX_FILE)
    internal fun linuxDesktop(exe: String) = "[Desktop Entry]\nType=Application\nName=MicMask\n$LINUX_MARKER\nX-GNOME-Autostart-enabled=true\n${linuxExec(exe)}\n"
    private fun linuxExecutable(appImage: String?, processCommand: String?): String? {
        val path = appImage?.takeIf { File(it).isAbsolute } ?: processCommand
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.isAbsolute || !file.isFile || file.name.equals("java", true) || file.name.equals("javaw", true)) return null
        return file.absolutePath
    }
    private fun linuxFile() = linuxAutostartFile(File(System.getProperty("user.home")), System.getenv("XDG_CONFIG_HOME"))
    private fun linuxManaged(file: File) = runCatching { !Files.isSymbolicLink(file.toPath()) && file.isFile && file.readText(Charsets.UTF_8).lineSequence().any { it == LINUX_MARKER } }.getOrDefault(false)
    private fun linuxRead() = linuxFile().takeIf(::linuxManaged)?.readText(Charsets.UTF_8)
    private fun linuxWrite(text: String): Boolean {
        val file = linuxFile(); val parent = file.parentFile
        if (!parent.exists()) parent.mkdirs()
        if (!parent.isDirectory || Files.isSymbolicLink(file.toPath())) return false
        return runCatching {
            val tmp = Files.createTempFile(parent.toPath(), ".micmask-autostart-", ".tmp")
            try {
                Files.writeString(tmp, text, Charsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING)
                DesktopPlatform.restrictFile(tmp.toFile())
                if (file.exists()) {
                    runCatching { Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                        .getOrElse { Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                } else {
                    runCatching { Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                        .getOrElse { Files.move(tmp, file.toPath()) }
                }
            } finally { Files.deleteIfExists(tmp) }
            true
        }.getOrDefault(false)
    }

    /** 读 Run 键里 MicMask 的值；没有返回 null */
    fun read(): String? {
        if (DesktopPlatform.isLinux) return linuxRead()
        if (!isWin) return null
        val (c, o) = runCatching { execCapture(listOf("reg", "query", KEY, "/v", NAME), 5, nativeCs()) }.getOrDefault(-1 to "")
        return if (c == 0) Updater.parseRegValue(o, NAME) else null
    }

    fun enabled() = read() != null

    /** 打开 / 关闭；成功返回 true。reg.exe 用原样命令行启动（值里带引号，ProcessBuilder 会把它整体再加一层引号） */
    fun set(on: Boolean): Boolean {
        if (DesktopPlatform.isLinux) {
            val file = linuxFile()
            val ok = if (on) {
                val e = exe ?: return false
                if (file.exists() && !linuxManaged(file)) false else linuxWrite(linuxDesktop(e))
            } else if (!file.exists()) true else if (!linuxManaged(file)) false else runCatching { Files.delete(file.toPath()); true }.getOrDefault(false)
            DeskLog.i("系统", "开机时在托盘启动：${if (on) "打开" else "关闭"}${if (ok) "" else "失败（Linux XDG autostart 文件不可安全修改）"}")
            return ok
        }
        if (!isWin) return false
        val line = if (on) {
            val e = exe ?: return false
            "reg add ${WinProc.quote(KEY)} /v $NAME /t REG_SZ /d ${WinProc.quote(command(e))} /f"
        } else "reg delete ${WinProc.quote(KEY)} /v $NAME /f"
        val code = runCatching { val p = WinProc.start(line); p.waitFor(10_000).also { p.close() } }.getOrNull()
        val ok = if (on) code == 0 && read() == command(exe!!) else read() == null
        DeskLog.i("系统", "开机时在托盘启动：${if (on) "打开" else "关闭"}${if (ok) "" else "失败（reg 退出码 $code）"}")
        return ok
    }

    /** 启动时：已开启但路径不是当前安装位置（换了安装目录）就改成当前的 */
    fun repairOnStartup() {
        if (DesktopPlatform.isLinux) {
            val cur = linuxRead() ?: return
            val e = exe ?: return
            if (cur != linuxDesktop(e)) { DeskLog.i("系统", "Linux 开机启动项路径已过时，改为当前安装位置"); linuxWrite(linuxDesktop(e)) }
            return
        }
        val cur = read() ?: return
        val e = exe ?: return
        if (cur != command(e)) { DeskLog.i("系统", "开机启动项路径已过时（$cur），改为当前安装位置"); set(true) }
    }
}

// ================================================================ D1：应用内更新后自动重新打开

object Relaunch {
    /**
     * 安装程序（msiexec / EXE 外壳）启动后、MicMask 退出前调用：起一个隐藏的 PowerShell 等安装程序结束，再以当前用户身份重新打开 MicMask。
     * 不用 MicMask 自己等（会占着安装目录里的文件，MSI 要重启才能替换），也不在 MSI 里以 SYSTEM 身份起用户进程。
     * 安装目录以 MSI 写的 HKLM\Software\Taocrypt\MicMask「InstallDir」为准（向导里改了目录也能找到），读不到用当前路径。
     * 用户取消安装时同样会重新打开（旧版本），不至于「更新一下 MicMask 就没了」。
     */
    fun afterInstaller(installerPid: Int, window: Boolean) {
        val e = AutoStart.exe ?: run { DeskLog.i("更新", "不是安装版运行，更新后不自动重新打开"); return }
        val ps = script(installerPid, e, if (window) "--after-update" else "--after-update --tray")
        val enc = java.util.Base64.getEncoder().encodeToString(ps.toByteArray(Charsets.UTF_16LE))
        val sys = System.getenv("SystemRoot") ?: "C:\\Windows"
        val line = WinProc.quote("$sys\\System32\\WindowsPowerShell\\v1.0\\powershell.exe") + " -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -EncodedCommand $enc"
        runCatching { WinProc.start(line).close() }
            .onSuccess { DeskLog.i("更新", "安装结束后自动重新打开 MicMask（等待安装程序 PID $installerPid）") }
            .onFailure { DeskLog.w("更新", "安排更新后重新打开失败：${it.message}") }
    }

    /** PowerShell 脚本（纯函数，自测检查引号转义） */
    fun script(pid: Int, exe: String, args: String): String {
        fun q(s: String) = "'" + s.replace("'", "''") + "'"
        return """
            ${'$'}ErrorActionPreference = 'SilentlyContinue'
            Wait-Process -Id $pid -Timeout 7200
            Start-Sleep -Seconds 2
            ${'$'}e = ${q(exe)}
            ${'$'}d = (Get-ItemProperty -Path 'HKLM:\Software\Taocrypt\MicMask' -Name InstallDir).InstallDir
            if (${'$'}d) { ${'$'}c = Join-Path ${'$'}d 'MicMask.exe'; if (Test-Path -LiteralPath ${'$'}c) { ${'$'}e = ${'$'}c } }
            if (Test-Path -LiteralPath ${'$'}e) { Start-Process -FilePath ${'$'}e -ArgumentList ${q(args)} }
        """.trimIndent()
    }
}

// ================================================================ A9：JVM 崩溃报告

/**
 * mmaudio.dll 经 JNA 调用，native 崩溃会直接带走进程，日志里什么都没有；JVM 会写 hs_err_pid*.log。
 * Linux 的设置、日志和崩溃报告归集目录统一为 ~/.local/share/micmask（尊重 XDG_DATA_HOME）；HotSpot 原始报告位置仍由 JVM/启动器决定，
 * 下次启动时仅收集明确属于 MicMask 的报告，并归档到统一 logs/ 子目录。Windows 侧本想用 -XX:ErrorFile 直接写到日志目录，但 jpackage（JDK 21）的 cfg 只展开 $APPDIR / $BINDIR / $ROOTDIR，
 * 不展开 %LOCALAPPDATA%（JDK 25 才支持，JDK-8341641），而安装目录不可写。没指定 ErrorFile 时 JVM 写到当前目录，
 * 不可写（Program Files、System32）就写到 %TEMP%。所以每次启动在这几个地方找属于 MicMask 的 hs_err（内容含本程序包名），
 * 移到日志目录（最多留 3 个），导出日志时一起打包，并在日志里记一行「上次运行崩溃」。
 */
object CrashFiles {
    fun candidates(): List<File> = listOfNotNull(System.getProperty("user.dir"), System.getProperty("java.io.tmpdir"), System.getenv("TEMP"),
        System.getProperty("compose.application.resources.dir")?.let { File(it).parent }).map { File(it) }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.path) }

    /** 是不是 MicMask 的 hs_err（纯函数：看内容） */
    fun isOurs(text: String) = text.contains("com.taocrypt.micmask") || text.contains("MicMask.exe", ignoreCase = true)

    fun collect() {
        val moved = collectFrom(candidates(), DeskLog.dir)
        if (moved.isNotEmpty()) DeskLog.w("崩溃", "上次运行 JVM 崩溃，崩溃报告已收进日志目录：${moved.joinToString()}（导出日志会一起打包）")
        files().drop(3).forEach { it.delete() }
    }

    internal fun collectFrom(directories: List<File>, destination: File): List<String> {
        DesktopPlatform.ensurePrivateDirectory(destination)
        val moved = ArrayList<String>()
        for (d in directories) {
            if (runCatching { d.canonicalFile == destination.canonicalFile }.getOrDefault(false)) continue
            val fs = d.listFiles { f -> f.isFile && f.name.startsWith("hs_err_pid") && f.name.endsWith(".log") } ?: continue
            for (f in fs) runCatching {
                if (f.length() > 8L shl 20) return@runCatching
                if (!isOurs(f.readText(Charsets.ISO_8859_1))) return@runCatching
                val dst = File(destination, f.name)
                if (!f.renameTo(dst)) { f.copyTo(dst, true); f.delete() }
                DesktopPlatform.restrictFile(dst)
                moved += "${f.name}（${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(dst.lastModified()))}，来自 ${d.path}）"
            }
        }
        return moved
    }

    fun files(): List<File> = (DeskLog.dir.listFiles { f -> f.name.startsWith("hs_err_pid") && f.name.endsWith(".log") } ?: emptyArray()).sortedByDescending { it.lastModified() }
}

// ================================================================ C4：窗口大小 / 位置

object WinGeom {
    data class R(val x: Int, val y: Int, val w: Int, val h: Int)

    const val DEF_W = 1100
    const val DEF_H = 720
    const val MIN_W = 900
    const val MIN_H = 600

    private fun overlap(a: R, b: R): Pair<Int, Int> =
        (minOf(a.x + a.w, b.x + b.w) - maxOf(a.x, b.x)).coerceAtLeast(0) to (minOf(a.y + a.h, b.y + b.h) - maxOf(a.y, b.y)).coerceAtLeast(0)

    /**
     * 恢复窗口：[saved] 上次的位置大小（没有为 null），[screens] 各显示器的可用区（去掉任务栏，第一个是主显示器）。
     * 上次的标题栏（顶上 40 高）在某块屏上露出至少 120×20 才放回原处，否则（拔了副屏、分辨率变了）放到主屏居中；
     * 宽高夹到那块屏的可用区内；没有记录时取 1100×720 与可用区 90% 的较小者。纯函数，自测覆盖。
     */
    fun fit(saved: R?, screens: List<R>): R {
        val prim = screens.firstOrNull() ?: R(0, 0, 1280, 800)
        val home = saved?.let { s ->
            val bar = R(s.x, s.y, s.w, 40)
            screens.map { it to overlap(bar, it) }.filter { (_, o) -> o.first >= 120 && o.second >= 20 }.maxByOrNull { (_, o) -> o.first * o.second }?.first
        }
        val scr = home ?: prim
        val w = (saved?.w ?: minOf(DEF_W, scr.w * 9 / 10)).coerceAtMost(scr.w).coerceAtLeast(minOf(MIN_W, scr.w))
        val h = (saved?.h ?: minOf(DEF_H, scr.h * 9 / 10)).coerceAtMost(scr.h).coerceAtLeast(minOf(MIN_H, scr.h))
        val centered = R(scr.x + (scr.w - w) / 2, scr.y + (scr.h - h) / 2, w, h)
        if (home == null) return centered
        val position = saved
        return R(position.x.coerceIn(scr.x, scr.x + scr.w - w), position.y.coerceIn(scr.y, scr.y + scr.h - h), w, h)
    }

    /** 各显示器可用区（主显示器在前）；无界面环境返回空 */
    fun screens(): List<R> = runCatching {
        val ge = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
        val def = ge.defaultScreenDevice
        (listOf(def) + ge.screenDevices.filter { it !== def }).map { d ->
            val gc = d.defaultConfiguration; val b = gc.bounds; val i = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(gc)
            R(b.x + i.left, b.y + i.top, b.width - i.left - i.right, b.height - i.top - i.bottom)
        }
    }.getOrDefault(emptyList())

    fun saved(): R? {
        val w = Settings.getInt("win_w", 0); val h = Settings.getInt("win_h", 0)
        if (w <= 0 || h <= 0) return null
        return R(Settings.getInt("win_x", 0), Settings.getInt("win_y", 0), w, h)
    }

    fun save(r: R) {
        if (r == saved()) return
        Settings.setInt("win_x", r.x); Settings.setInt("win_y", r.y); Settings.setInt("win_w", r.w); Settings.setInt("win_h", r.h)
    }

    var maximized: Boolean
        get() = Settings.getBool("win_max", false)
        set(v) { if (v != maximized) Settings.setBool("win_max", v) }
}
