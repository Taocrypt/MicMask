package com.taocrypt.micmask.desktop

import java.awt.Font
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.security.SecureRandom
import javax.swing.JDialog
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * 单实例：%LOCALAPPDATA%\MicMask\instance.lock（FileChannel.tryLock，进程结束系统自动释放），
 * 拿到锁的进程在 127.0.0.1 随机端口监听激活请求，端口 + 随机令牌写进 instance.port。
 * 再次启动时拿不到锁 → 把命令行参数和「激活」请求发给已运行的实例（它把窗口前置显示，含从托盘恢复）→ 新进程立即退出。
 * 已有实例还在启动、端口文件没写好时最多重试 5 秒；仍连不上也不开第二个实例（抢端口和声卡），
 * 12-09（A7）起不再静默退出：[InstanceRescue] 弹原生对话框说明「已在运行但没有响应」，可结束旧进程（只结束端口文件里记录、仍是 MicMask 的那个 PID）后继续启动。
 */
class SingleInstance(private val dir: File = defaultDir) {
    companion object {
        val defaultDir: File get() = (System.getenv("LOCALAPPDATA")?.let { File(it, "MicMask") } ?: File(System.getProperty("user.home"), ".micmask"))
        private const val SEP = "\u0001"
    }

    private var channel: FileChannel? = null
    private var lock: FileLock? = null
    private var server: ServerSocket? = null
    /** 上一次 acquire 没拿到锁时：是否已成功转交给已运行的实例；已运行实例的 PID（端口文件第三项，旧版本没有） */
    var handedOff = false; private set
    var peerPid: Long? = null; private set

    /** true = 本进程是唯一实例（已开始监听）；false = 已有实例，请求已转交（或转交失败），调用方应立即退出 */
    fun acquire(args: List<String>, onActivate: (List<String>) -> Unit): Boolean {
        dir.mkdirs()
        val lf = File(dir, "instance.lock"); val pf = File(dir, "instance.port")
        val ch = runCatching { RandomAccessFile(lf, "rw").channel }.getOrElse { return true }   // 锁文件都开不了：不做单实例，照常启动
        val l = try { ch.tryLock() } catch (_: OverlappingFileLockException) { null } catch (_: Exception) { ch.close(); return true }
        if (l == null) {
            ch.close()
            val ok = signal(pf, args)
            handedOff = ok
            peerPid = runCatching { pf.readText().trim().split(" ").getOrNull(2)?.toLong() }.getOrNull()
            System.err.println("MicMask 已在运行，${if (ok) "已把窗口前置" else "未能联系到已运行的实例（PID ${peerPid ?: "?"}）"}")
            return false
        }
        channel = ch; lock = l
        val tok = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val ss = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        server = ss
        val tmp = File(dir, "instance.port.tmp")
        tmp.writeText("${ss.localPort} $tok ${ProcessHandle.current().pid()}")
        if (!tmp.renameTo(pf)) { pf.delete(); tmp.renameTo(pf) }
        Thread({
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                runCatching {
                    s.use {
                        it.soTimeout = 3000
                        val line = it.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                        val parts = line.split(SEP)
                        if (parts.size >= 2 && parts[0] == tok && parts[1] == "ACTIVATE") {
                            it.getOutputStream().write("OK\n".toByteArray()); it.getOutputStream().flush()
                            onActivate(parts.drop(2).filter { a -> a.isNotEmpty() })
                        }
                    }
                }
            }
        }, "mm-single-instance").apply { isDaemon = true; start() }
        return true
    }

    /** 给已运行的实例发激活请求；成功返回 true */
    fun signal(pf: File = File(dir, "instance.port"), args: List<String> = emptyList()): Boolean {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            val ok = runCatching {
                val (port, tok) = pf.readText().trim().split(" ").let { it[0].toInt() to it[1] }   // 12-09 起第三项是 PID，这里不用
                Socket().use { s ->
                    s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1000)
                    s.soTimeout = 3000
                    s.getOutputStream().write((listOf(tok, "ACTIVATE") + args).joinToString(SEP).plus("\n").toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                    s.getInputStream().bufferedReader().readLine() == "OK"
                }
            }.getOrDefault(false)
            if (ok) return true
            Thread.sleep(200)
        }
        return false
    }

    fun release() {
        runCatching { server?.close() }; runCatching { lock?.release() }; runCatching { channel?.close() }
        server = null; lock = null; channel = null
    }
}


/**
 * A7（12-09）：另一次启动联系不上已运行的实例（界面线程卡死、Skia 挂起…）时，以前只往 stderr 写一行就退出，GUI 程序没有控制台，
 * 用户看到的是「双击没反应」（11-30 反馈「打不开 app」）。现在弹 Swing 原生对话框（不依赖 Compose）：
 *  - 知道旧进程 PID 且它确实是 MicMask.exe：可「结束旧进程并重新打开」→ 强制结束、等它退出（锁随进程释放），返回 true 让调用方继续启动；
 *  - 不知道 PID（旧版本写的端口文件）或不是 MicMask：只提示去任务管理器结束「MicMask」。
 * 对话框文字走 tr()，字体用托盘同一套挑选（精简运行时里逻辑字体显示不了中文）。
 */
object InstanceRescue {
    fun ask(pid: Long?): Boolean {
        if (java.awt.GraphicsEnvironment.isHeadless()) return false
        val ph = pid?.let { ProcessHandle.of(it).orElse(null) }?.takeIf { h ->
            h.isAlive && h.info().command().map { c -> c.endsWith("MicMask.exe", true) || c.endsWith("java.exe", true) || c.endsWith("java", true) }.orElse(false)
        }
        val title = "MicMask"
        val msg = if (ph != null) tr("MicMask 已经在运行（PID {0}），但没有响应，没能把它的窗口调出来。\n\n可以结束旧的 MicMask 再重新打开（正在进行的收发会中断）。", ph.pid())
            else tr("MicMask 已经在运行，但没有响应，没能把它的窗口调出来。\n\n请在任务管理器里结束「MicMask」后再打开。")
        val kill = tr("结束旧进程并重新打开"); val cancel = tr("取消"); val ok = tr("知道了")
        var choice = -1
        runCatching {
            SwingUtilities.invokeAndWait {
                runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
                val f = AppTray.pickFont(msg + kill + cancel + ok)
                for (k in listOf("OptionPane.messageFont", "OptionPane.buttonFont", "Button.font", "Label.font")) UIManager.put(k, javax.swing.plaf.FontUIResource(f))
                choice = if (ph != null) javax.swing.JOptionPane.showOptionDialog(null, msg, title, javax.swing.JOptionPane.YES_NO_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE, null, arrayOf(kill, cancel), cancel)
                    else { javax.swing.JOptionPane.showOptionDialog(null, msg, title, javax.swing.JOptionPane.DEFAULT_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE, null, arrayOf(ok), ok); 1 }
            }
        }
        if (ph == null || choice != 0) return false
        ph.destroyForcibly()
        runCatching { ph.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS) }
        Thread.sleep(300)
        return !ph.isAlive
    }
}

/**
 * 托盘：自己用 java.awt.SystemTray + Swing JPopupMenu，不用 Compose 的 Tray。
 * 原因：Compose Tray 的菜单是 AWT 原生 PopupMenu，文字经 AWT 逻辑字体（Dialog）映射到系统字体，
 * 在精简（jlink）运行时里中文映射不到 → 菜单显示成方块。Swing 菜单由 Java2D 直接用指定的物理字体绘制，
 * 这里显式选能显示中文菜单文字的 Windows 字体：Microsoft YaHei UI → 微软雅黑 → SimSun → 等线 → 正黑 → Segoe UI，都不行才用 Dialog。
 * 左键单击 / 双击：前置显示主窗口；右键：菜单（每次打开时按当前收发状态重建）。
 */
object AppTray {
    /** 菜单里会出现的文字（字体检查用） */
    val SAMPLE get() = listOf("显示主窗口", "停止接收（接收中）", "开始接收（手机 → 电脑）", "开始发送（先在窗口里连一次手机）", "导出日志…", "退出 MicMask",
        "静音接收", "取消接收静音", "静音发送", "取消发送静音", "发送到", "检查连接…", "打开设置", "反馈问题…", "需要更新：当前版本已停用（最低 {0}）…").joinToString("") { tr(it) }
    private val CANDIDATES = listOf("Microsoft YaHei UI", "Microsoft YaHei", "微软雅黑", "SimSun", "宋体", "DengXian", "Microsoft JhengHei UI", "Segoe UI")

    /** 选出的菜单字体（第一个真实存在且能显示 SAMPLE 全部字符的） */
    val font: Font by lazy { pickFont(SAMPLE).also { fontPicked = it.family } }
    @Volatile private var fontPicked: String? = null
    /** 日志用：字体还在后台挑选（Java2D 字体扫描慢）时不等它 */
    fun fontNameOrPending(): String = fontPicked ?: "挑选中"

    fun pickFont(sample: String, size: Int = 13): Font {
        for (n in CANDIDATES) {
            val f = Font(n, Font.PLAIN, size)
            // 不存在的字体名会被映射成 Dialog：用 family 判断是否真的拿到了这个字体
            if (!f.family.equals(Font.DIALOG, true) && f.canDisplayUpTo(sample) == -1) return f
        }
        return Font(Font.DIALOG, Font.PLAIN, size)
    }

    @Volatile var icon: TrayIcon? = null; private set
    private var host: JDialog? = null
    private var lafSet = false

    /** 安装托盘图标；不支持托盘返回 false */
    fun install(): Boolean {
        if (icon != null) return true
        if (!runCatching { SystemTray.isSupported() }.getOrDefault(false)) return false
        val img = runCatching { javax.imageio.ImageIO.read(Thread.currentThread().contextClassLoader.getResourceAsStream("micmask.png")) }.getOrNull() ?: return false
        baseImg = img
        val ti = TrayIcon(img, "MicMask").apply { isImageAutoSize = true }
        ti.addActionListener { Ui.show() }   // 双击（Windows 的 TrayIcon 动作）
        ti.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger || SwingUtilities.isRightMouseButton(e)) showMenu(e.xOnScreen, e.yOnScreen)
                else if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) Ui.show()
            }
        })
        return runCatching { SystemTray.getSystemTray().add(ti); icon = ti; true }.getOrDefault(false).also { ok ->
            if (ok) Thread({
                var last = ""
                var lastLv = TrayLevel.IDLE
                while (icon != null) {
                    val t = runCatching { trayTooltip() }.getOrDefault("MicMask")
                    if (t != last) { last = t; runCatching { icon?.toolTip = t } }
                    // C6（12-09 第二批）：图标右下角圆点：灰（无点）空闲、绿收发中、黄等待 / 连接中、红出错或静音
                    val lv = runCatching { level() }.getOrDefault(TrayLevel.IDLE)
                    if (lv != lastLv) { lastLv = lv; runCatching { icon?.image = TrayLevel.icon(img, lv) } }
                    try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                }
            }, "mm-tray-tip").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        }
    }

    fun remove() { val i = icon ?: return; icon = null; runCatching { SystemTray.getSystemTray().remove(i) } }

    @Volatile private var baseImg: java.awt.image.BufferedImage? = null

    /** 当前托盘状态（C6） */
    fun level(): Int = TrayLevel.of(DeskLink.rxOn, DeskLink.rxPeer != null, DeskLink.txOn, DeskLink.txPhase == DeskLink.TxPhase.CONNECTING,
        error = (!DeskLink.rxOn && DeskLink.rxError.isNotEmpty()) || (!DeskLink.txOn && DeskLink.txError.isNotEmpty()),
        muted = DeskLink.rxMuted || DeskLink.txMuted)

    fun notify(title: String, msg: String) { runCatching { icon?.displayMessage(title, msg, TrayIcon.MessageType.INFO) } }

    private fun item(m: JPopupMenu, text: String, enabled: Boolean = true, a: () -> Unit) {
        m.add(JMenuItem(text).apply { font = AppTray.font; isEnabled = enabled; addActionListener { a() } })
    }

    fun buildMenu(): JPopupMenu {
        val m = JPopupMenu()
        // 12-17 强制更新：当前版本已停用时菜单第一项提示（点开主窗口里的强制更新框）
        AutoUpdate.forced?.let { f -> item(m, tr("需要更新：当前版本已停用（最低 {0}）…", f.min)) { Ui.show() }; m.addSeparator() }
        item(m, tr("显示主窗口")) { Ui.show() }
        m.addSeparator()
        item(m, if (DeskLink.rxOn) tr("停止接收（接收中）") else tr("开始接收（手机 → 电脑）")) { DeskLink.toggleReceive() }
        val q = DeskLink.quickTarget()
        item(m, when {
            DeskLink.txOn -> tr("停止发送（→ {0}）", DeskLink.txTarget)
            q != null -> tr("开始发送 → {0}", q.title)
            else -> tr("开始发送（先在窗口里连一次手机）")
        }, enabled = DeskLink.txOn || q != null) { if (DeskLink.txOn) DeskLink.stopSend() else q?.let { DeskLink.connectSaved(it) } }
        // C6（12-09 第二批）：发送到 ▸ 已保存设备（有配对码的）
        val saved = SavedDevices.list.filter { it.code.length == 6 }
        if (saved.isNotEmpty() && !DeskLink.txOn) {
            val sub = javax.swing.JMenu(tr("发送到")).apply { font = AppTray.font }
            saved.take(12).forEach { d -> sub.add(JMenuItem(d.title).apply { font = AppTray.font; addActionListener { DeskLink.connectSaved(d) } }) }
            m.add(sub)
        }
        m.addSeparator()
        val hk = { a: Hotkeys.Action -> Hotkeys.get(a)?.let { "  (" + Hotkeys.format(it) + ")" } ?: "" }
        item(m, (if (DeskLink.rxMuted) tr("取消接收静音") else tr("静音接收")) + hk(Hotkeys.Action.RX_MUTE)) { DeskLink.toggleRxMute("托盘菜单") }
        item(m, (if (DeskLink.txMuted) tr("取消发送静音") else tr("静音发送")) + hk(Hotkeys.Action.TX_MUTE)) { DeskLink.toggleTxMute("托盘菜单") }
        m.addSeparator()
        // 12-17（用户定）：「打开设置」放在「检查连接…」前面
        item(m, tr("打开设置")) { Ui.show(); Ui.page = 1 }
        item(m, tr("检查连接…")) { ConnCheck.show(); ConnCheck.start() }
        // 12-17：软件内反馈（后台没启用时灰掉）
        item(m, tr("反馈问题…"), enabled = DeskBeacon.feedbackEnabled()) { FeedbackUi.show() }
        item(m, tr("导出日志…")) { ExportUi.request() }
        item(m, tr("退出 MicMask")) { AppExit.quit() }
        return m
    }

    private fun showMenu(x: Int, y: Int) = SwingUtilities.invokeLater {
        if (!lafSet) { lafSet = true; runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) } }
        // 菜单挂在一个 1×1 的无边框置顶小窗上：小窗失焦（点了别处）时菜单自动收起
        val h = host ?: JDialog().apply {
            isUndecorated = true; type = java.awt.Window.Type.UTILITY; isAlwaysOnTop = true; setSize(1, 1)
            addWindowFocusListener(object : java.awt.event.WindowAdapter() {
                override fun windowLostFocus(e: java.awt.event.WindowEvent) { isVisible = false }
            })
        }.also { host = it }
        val m = buildMenu()
        m.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {}
            override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) { h.isVisible = false }
            override fun popupMenuCanceled(e: PopupMenuEvent) { h.isVisible = false }
        })
        h.setLocation(x, y); h.isVisible = true; h.toFront()
        val ps = m.preferredSize
        val scr = h.graphicsConfiguration?.bounds
        val up = scr != null && y + ps.height > scr.y + scr.height - 48   // 任务栏在下方：菜单往上开
        m.show(h, 0, if (up) -ps.height else 0)
    }
}

/**
 * 启动计时：JVM 启动 → 首帧；托盘恢复 → 首帧。
 * 分段（[mark]）：JVM 启动 → main → 设置 → 单实例锁 → 日志 → Compose application → 窗口创建 → 首组合 → 首帧，首帧时写一行「启动分段」。
 * 用户实测 2026-11-29（alpha.3）：首帧 20 s、后台初始化 14.5 s（CI 1.3 s），连「启动」日志都在 20 s 后才写出 → 卡在很早的阶段。
 * 为能区分卡在哪：首帧 3 s 还没出来时 [startWatchdog] 把 main / 界面线程 / 后台初始化线程的调用栈写进日志（3 s、8 s、15 s 各一次）。
 */
object StartupTimer {
    val jvmStartMs: Long = runCatching { java.lang.management.ManagementFactory.getRuntimeMXBean().startTime }.getOrDefault(System.currentTimeMillis())
    @Volatile var firstFrameMs = -1L; private set
    @Volatile var lastFrameNs = 0L; private set
    private val firstLatch = java.util.concurrent.CountDownLatch(1)
    private val marks = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, Long>>()
    /** --startup-probe=文件：首帧后写结果并退出（构建期 AppCDS 训练与对比用） */
    @Volatile var probeOut: java.io.File? = null

    /** 记一个启动分段点（从 JVM 启动算的毫秒）；首帧前的点在首帧时一起写进日志 */
    fun mark(name: String) { marks.add(name to System.currentTimeMillis() - jvmStartMs) }
    fun marksText(): String {
        var prev = 0L
        return marks.joinToString(" → ") { (n, t) -> "$n ${t} ms(+${t - prev})".also { prev = t } }
    }

    /** 根布局每次真正绘制时调用 */
    fun frame() {
        lastFrameNs = System.nanoTime()
        if (firstFrameMs < 0) {
            firstFrameMs = System.currentTimeMillis() - jvmStartMs
            firstLatch.countDown()
            mark("首帧")
            DeskLog.i("系统", "首帧 $firstFrameMs ms（从 JVM 启动算）")
            DeskLog.i("系统", "启动分段：${marksText()}")
            probeOut?.let { f ->
                Thread({
                    Thread.sleep(1500)
                    runCatching { f.writeText("firstFrame=$firstFrameMs\nsegments=${marksText()}\n") }
                    DeskLog.flushNow()
                    System.exit(0)
                }, "mm-probe").apply { isDaemon = true; start() }
            }
        }
    }

    /** 首帧迟迟不出时把关键线程的调用栈写进日志（不影响启动；首帧出来后线程自动结束） */
    fun startWatchdog() {
        Thread({
            for (at in longArrayOf(3000, 8000, 15000)) {
                val wait = jvmStartMs + at - System.currentTimeMillis()
                if (wait > 0 && firstLatch.await(wait, java.util.concurrent.TimeUnit.MILLISECONDS)) return@Thread
                if (firstFrameMs >= 0) return@Thread
                val sb = StringBuilder("启动慢诊断：JVM 启动后 ${System.currentTimeMillis() - jvmStartMs} ms 还没有首帧；已过分段：${marksText()}")
                for ((t, st) in Thread.getAllStackTraces()) {
                    val n = t.name
                    if ((n == "main" || n.startsWith("AWT-EventQueue") || n.startsWith("mm-") || n.startsWith("AWT-Windows") || n.startsWith("DefaultDispatcher")) && n != "mm-start-watch") {
                        if (st.isEmpty()) continue
                        sb.append("\n  [").append(n).append("] ").append(t.state)
                        st.take(28).forEach { sb.append("\n      at ").append(it) }
                    }
                }
                DeskLog.w("系统", sb.toString())
            }
        }, "mm-start-watch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    fun awaitFirstFrame(ms: Long) = firstLatch.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)

    /** 等 since 之后的下一帧，返回耗时毫秒；超时 -1 */
    fun waitFrameAfter(sinceNs: Long, timeoutMs: Long = 10_000): Long {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (lastFrameNs > sinceNs) return (lastFrameNs - sinceNs) / 1_000_000; Thread.sleep(2) }
        return -1
    }
}
