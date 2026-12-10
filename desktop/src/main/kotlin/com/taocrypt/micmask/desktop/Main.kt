package com.taocrypt.micmask.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.unit.isSpecified
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.luminance
import javax.swing.SwingUtilities
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/*
 * MicMask 电脑版 0.x（Windows / Linux）：与手机 MicMask 用 MicMask Link v1 互传声音。
 * 进程模型：窗口可以关到托盘（Window 的组合真正销毁，释放 Skia/D3D 资源），收发与自动连接在后台线程继续；
 * 只有「退出」才清理；网络服务阶段并行等待最多 1.5 秒，Linux PCM 子进程和本会话 Pulse 模块随后清理（各命令有上限，但没有单一的整体墙钟截止），再结束进程。
 */

fun main(args: Array<String>) {
    StartupTimer.mark("main")
    LinuxAudio.configureDiagnostics(args)
    // JNA：安装包把 jnidispatch.dll 放在 app\resources（构建时从 JNA jar 原样取出），直接从这里加载，
    // 不再每次启动解压到 %TEMP% 的随机文件名（新文件每次都会被杀毒软件完整扫描，可能拖慢启动数秒）。开发构建找不到时 JNA 照旧解压
    System.getProperty("compose.application.resources.dir")?.let { d -> if (java.io.File(d, "jnidispatch.dll").isFile && System.getProperty("jna.boot.library.path") == null) System.setProperty("jna.boot.library.path", d) }
    // 界面渲染后端：设置里选「软件渲染」时用 Skia CPU 渲染（CI 实测比 DIRECT3D 少约 25–35 MB 工作集，CPU 略高），重启生效
    if (System.getProperty("skiko.renderApi") == null) Settings.get("render_api").takeIf { it == "SOFTWARE" || it == "OPENGL" }?.let { System.setProperty("skiko.renderApi", it) }
    // CI 升级测试用：--version-out=文件 写出显示版本后退出；--apply-update=安装包 [--update-args=/qn] 走应用内更新的「启动安装并退出」路径
    args.firstOrNull { it.startsWith("--version-out=") }?.let { java.io.File(it.substringAfter('=')).writeText(BuildInfo.VERSION); kotlin.system.exitProcess(0) }
    // CI 升级测试用：--iid-out=文件 写出 Beacon 安装 ID（赞助绑定用的设备 ID，存在 %APPDATA%\MicMask\desktop.properties 的 beacon_iid）后退出
    args.firstOrNull { it.startsWith("--iid-out=") }?.let { java.io.File(it.substringAfter('=')).writeText(DeskBeacon.installId); kotlin.system.exitProcess(0) }
    args.firstOrNull { it.startsWith("--apply-update=") }?.let { applyUpdateCli(java.io.File(it.substringAfter('=')), args.filter { a -> a.startsWith("--update-args=") }.map { a -> a.substringAfter('=') }) }
    StartupTimer.mark("设置")
    if ("--smoke" in args) { installJvmShutdownHook(); smokeMain(args); return }
    // 构建期 AppCDS 训练 / 首帧测量（build.gradle.kts）：正常开窗口，首帧后 1.5 秒把耗时写进文件并退出；不做单实例、不发统计
    args.firstOrNull { it.startsWith("--startup-probe=") }?.let { StartupTimer.probeOut = java.io.File(it.substringAfter('=')); installJvmShutdownHook(); gui(startInTray = false); return }
    // 单实例：已有实例时把参数和激活请求交给它（窗口前置，含从托盘恢复），本进程立即退出
    val si = SingleInstance()
    val onActivate: (List<String>) -> Unit = { a -> SwingUtilities.invokeLater { DeskLog.i("系统", "收到另一次启动的激活请求 ${a.joinToString(" ")}".trim()); Ui.show() } }
    if (!si.acquire(args.toList(), onActivate)) {
        // A7（12-09）：转交成功 = 已有窗口已前置，安静退出；联系不上（旧实例卡死）时弹框说明，可结束旧进程后继续启动
        if (si.handedOff || !InstanceRescue.ask(si.peerPid) || !si.acquire(args.toList(), onActivate)) kotlin.system.exitProcess(0)
    }
    StartupTimer.mark("单实例锁")
    installJvmShutdownHook()
    StartArgs.afterUpdate = "--after-update" in args
    gui(startInTray = "--tray" in args)
}

private val shutdownHookInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
private fun installJvmShutdownHook() {
    if (!shutdownHookInstalled.compareAndSet(false, true)) return
    runCatching {
        Runtime.getRuntime().addShutdownHook(Thread({
            runCatching { shutdownDesktop(2500) }
                .onFailure { DeskLog.w("系统", "JVM 关闭钩子清理失败：${it.message}") }
            DeskLog.flushNow()
        }, "micmask-jvm-shutdown"))
    }.onFailure { DeskLog.w("系统", "无法注册 JVM 关闭清理钩子：${it.message}") }
}

private fun applyUpdateCli(f: java.io.File, extra: List<String>) {
    DeskLog.start()
    val code = runCatching { Updater.launchInstaller(f, extra) }
        .onSuccess { DeskLog.i("更新", "安装程序已启动（命令行），退出") }
        .onFailure { DeskLog.e("更新", "启动安装失败：${it.message}") }
        .fold({ 0 }, { 2 })
    DeskLog.flushNow()
    Runtime.getRuntime().halt(code)
}

/** 启动参数里界面以外要用的 */
object StartArgs { @Volatile var afterUpdate = false }

/** 窗口 / 托盘的界面状态 */
object Ui {
    var windowShown by mutableStateOf(true)
    var page by mutableIntStateOf(0)
    var closePrompt by mutableStateOf(false)
    @Volatile var trayOk = false
    /** Skia 实际用的渲染后端（DIRECT3D / OPENGL / SOFTWARE…），自测打印 */
    @Volatile var renderApi = "?"
    /** 每次 show() 加一：窗口据此前置（toFront / 取消最小化），根布局据此重绘一帧（用来测「恢复到首帧」） */
    var activateTick by mutableIntStateOf(0)
    /** 缩到托盘时释放窗口（销毁 Compose 窗口与 Skia 上下文，更省内存、恢复稍慢）；默认关 = 只隐藏，恢复即时 */
    var releaseOnTray by mutableStateOf(Settings.getBool("tray_release", false))
    /** C5（12-09 第二批）：外观 0 跟随系统 / 1 浅色 / 2 深色 */
    var theme by mutableIntStateOf(Settings.getInt("theme", 0).coerceIn(0, 2))
    fun changeTheme(v: Int) { theme = v.coerceIn(0, 2); Settings.setInt("theme", theme) }
    /** C9（12-09 第二批）：窗口每次获得焦点加一（剪贴板只在这时读一次，不再每 1.5 秒轮询） */
    var focusTick by mutableIntStateOf(0)
    /** 「使用说明」：用系统浏览器打开网页版（本机渲染内存超预算，见 Manual.kt） */
    fun openManual() { Manual.open() }

    /** 显示并前置主窗口（托盘点击、托盘菜单、另一次启动的激活请求都走这里；须在 EDT 调用） */
    fun show() { windowShown = true; AudioIO.watchFast = true; activateTick++ }

    /** 关到托盘：默认只隐藏窗口（界面轮询/电平表暂停）；选了「释放窗口」时窗口移出组合（真正 dispose）。稍后 GC 一次让堆回缩 */
    fun hideToTray() {
        windowShown = false
        AudioIO.watchFast = false
        DeskLink.stopPreview()
        if (!Settings.getBool("tray_hinted", false)) {
            Settings.setBool("tray_hinted", true)
            AppTray.notify("MicMask", tr("MicMask 在托盘里继续运行，收发不受影响。单击托盘图标打开窗口；右键可退出。"))
        }
        Thread({ Thread.sleep(1500); System.gc() }, "mm-gc").apply { isDaemon = true; start() }
    }

    /** 关闭按钮：tray = 最小化到托盘（默认），exit = 直接退出；没选过时先问一次 */
    fun onCloseRequest() {
        when (Settings.get("close_action")) {
            "exit" -> AppExit.quit()
            "tray" -> if (trayOk) hideToTray() else AppExit.quit()
            else -> if (trayOk) closePrompt = true else AppExit.quit()
        }
    }
}

/** 窗口隐藏在托盘时挂起，直到窗口再次显示（界面里的轮询循环每轮先调它：隐藏期间不读电平、不查剪贴板、不枚举会话） */
suspend fun awaitWindowShown() { if (!Ui.windowShown) snapshotFlow { Ui.windowShown }.first { it } }

object AppExit {
    @Volatile private var quitting = false
    /** 退出：立即隐藏窗口和托盘，后台完成有限时长的音频/服务清理后结束进程 */
    fun quit() {
        if (quitting) return
        quitting = true
        Ui.windowShown = false; Ui.trayOk = false
        SwingUtilities.invokeLater { AppTray.remove() }
        Thread({
            val t0 = System.currentTimeMillis()
            DeskLog.i("系统", "退出")
            val parts = runCatching { shutdownDesktop(1500) }.getOrDefault(emptyMap())
            DeskLog.i("系统", "退出清理 ${System.currentTimeMillis() - t0} ms $parts")
            DeskLog.flushNow()
            AppTray.remove()
            Runtime.getRuntime().halt(0)
        }, "mm-exit").apply { isDaemon = false; start() }
    }
}

/** Shared by normal exit and GUI smoke: close streams first, then unload only process-owned Pulse modules. */
internal fun shutdownDesktop(timeoutMs: Long = 1500): Map<String, Long> {
    val linux = DesktopPlatform.isLinux
    if (linux) LinuxAudio.beginShutdownForExit()
    if (linux) Hotkeys.stop()
    val result = runCatching { DeskLink.shutdown(timeoutMs) }.getOrDefault(emptyMap())
    if (!linux) return result
    val pcmStarted = System.currentTimeMillis()
    val trackedPids = LinuxAudio.activePcmProcessIdsForTest()
    val remainingPids = runCatching { LinuxAudio.stopActivePcmStreamsForExit() }.getOrElse {
        DeskLog.w("音频", "退出时兜底关闭 parec/paplay 子进程失败：${it.message}")
        trackedPids.toList()
    }
    DeskLog.i("音频", "退出时回收 PCM 子进程 ${trackedPids.size} 个；仍存活 PID=${remainingPids.joinToString().ifBlank { "无" }}")
    val pcmElapsed = System.currentTimeMillis() - pcmStarted
    val started = System.currentTimeMillis()
    runCatching { LinuxAudio.stopVirtualMicForExit() }
        .onFailure { DeskLog.w("音频", "退出时卸载本进程创建的虚拟麦克风失败：${it.message}") }
    if (LinuxAudio.virtualMicOwnedByThisProcess()) DeskLog.w("音频", "退出时仍有本进程创建的虚拟麦克风模块未能卸载")
    return result + mapOf(
        "pcm-streams" to pcmElapsed,
        "virtual-mic" to (System.currentTimeMillis() - started),
    )
}

val appIcon: Painter? by lazy {
    runCatching { BitmapPainter(javax.imageio.ImageIO.read(Thread.currentThread().contextClassLoader.getResourceAsStream("micmask.png")).toComposeImageBitmap()) }.getOrNull()
}

/** 后台初始化的一步：计时，异常只记日志；返回耗时毫秒 */
private inline fun step(times: MutableList<String>, name: String, f: () -> Unit) {
    val t = System.currentTimeMillis()
    runCatching(f).onFailure { DeskLog.w("系统", "后台初始化「$name」出错：$it") }
    times += "$name ${System.currentTimeMillis() - t}"
}

/** 带超时在独立线程里跑一步（可能卡住的外部调用：adb、注册表、字体扫描）；超时不等，线程自己跑完 */
private fun stepAsync(times: MutableList<String>, name: String, timeoutMs: Long, f: () -> Unit) {
    val t = System.currentTimeMillis()
    val th = Thread({ runCatching(f).onFailure { DeskLog.w("系统", "后台初始化「$name」出错：$it") } }, "mm-init-$name").apply { isDaemon = true; start() }
    th.join(timeoutMs)
    times += if (th.isAlive) "$name >${timeoutMs}(超时，继续在后台)" else "$name ${System.currentTimeMillis() - t}"
}

/** 启动后台部分（设备监视、mDNS 发现、自动连接、恢复接收）；各步耗时写进 [times] */
fun startBackground(times: MutableList<String> = ArrayList()) {
    step(times, "本机名") { DeskLink.addLog("MicMask 电脑版 ${BuildInfo.VERSION} 启动${if (StartArgs.afterUpdate) "（应用内更新装完后自动重新打开）" else ""}；${System.getProperty("os.name")} ${System.getProperty("os.version")}，Java ${System.getProperty("java.version")}；本机「${DeskLink.deviceName}」") }
    step(times, "崩溃报告") { CrashFiles.collect() }
    if (DesktopPlatform.isLinux) step(times, "恢复遗留按应用捕获") {
        val recovered = LinuxProcessAudio.recoverStaleCaptureModules()
        if (!recovered.startsWith("没有已退出")) DeskLog.i("音频", recovered)
    }
    if (DesktopPlatform.isLinux) step(times, "恢复遗留虚拟音频") {
        val recovered = LinuxAudio.recoverStaleVirtualMic()
        if (!recovered.startsWith("没有上次运行留下的")) DeskLog.i("音频", recovered)
    }
    step(times, "声卡枚举") { AudioIO.startWatch(DeskLink::onDevicesChanged) }
    step(times, "mDNS") { DeskLink.startDiscovery() }
    step(times, "自动连接") { DeskLink.startAuto() }
    if (Settings.getBool("rx_restore", true) && Settings.getBool("rx_on", false)) step(times, "恢复接收") { DeskLink.startReceive() }
    if (StartupTimer.probeOut == null) step(times, "Beacon") { DeskBeacon.start() }
    step(times, "Tailscale") { DeskTailscale.restoreOnStartup() }
    if (StartupTimer.probeOut == null) step(times, "开机启动项") { AutoStart.repairOnStartup() }
    if (StartupTimer.probeOut == null) step(times, "快捷键") { Hotkeys.start() }
}

private fun gui(startInTray: Boolean) {
    DeskLog.start()
    if (LinuxAudio.diagnosticsEnabled) DeskLog.i("音频", "Linux 音频诊断模式已启用；详细日志位于 ${DeskLog.dir.absolutePath}")
    StartupTimer.mark("日志")
    if (!startInTray) StartupTimer.startWatchdog()
    if (startInTray) Ui.windowShown = false
    // native 音频库（JNA + mmaudio.dll）不等首帧，马上在后台加载：界面线程从不加载它（没加载完时界面按「还没就绪」显示，加载完自动刷新）
    Thread({ val t = System.currentTimeMillis(); NativeAudio.preload(); DeskLog.i("音频", "native 音频库预加载 ${System.currentTimeMillis() - t} ms") }, "mm-native").apply { isDaemon = true; start() }
    // 冷启动：先把窗口显示出来，首帧之后（或 --tray 启动时立即）再在后台装托盘、枚举声卡、开 mDNS、恢复收发、Beacon
    Thread({
        if (!startInTray) StartupTimer.awaitFirstFrame(5000)
        val t0 = System.currentTimeMillis()
        val times = ArrayList<String>()
        var tray = false
        step(times, "托盘") { tray = AppTray.install() }
        Ui.trayOk = tray
        if (startInTray && !tray) SwingUtilities.invokeLater { Ui.show() }   // 不支持托盘：只能显示窗口
        runCatching { startBackground(times) }.onFailure { DeskLog.e("系统", "后台初始化失败：$it") }
        // 自动检查更新：后台线程，再等几秒才查（不和启动抢网络 / CPU），之后约每 12 小时一次；构建期首帧测量不查
        if (StartupTimer.probeOut == null) step(times, "更新检查") { AutoUpdate.start() }
        // adb 探测（PATH 里逐个目录找 adb.exe）与托盘菜单字体（Java2D 字体扫描）都可能很慢：放独立线程、限时等
        stepAsync(times, "adb探测", 3000) { DeskAdb.startWatch() }
        stepAsync(times, "菜单字体", 3000) { AppTray.font }
        DeskLog.i("系统", "后台初始化 ${System.currentTimeMillis() - t0} ms（托盘 ${if (tray) "已装" else "不支持"}，字体 ${AppTray.fontNameOrPending()}；${times.joinToString(" · ")} ms）")
    }, "mm-init").apply { isDaemon = true; start() }
    StartupTimer.mark("Compose")
    application(exitProcessOnExit = false) { AppContent() }
    AppExit.quit()
}

/** 主窗口（托盘由 AppTray 管，不在组合里；自测也用这一份） */
@Composable
fun ApplicationScope.AppContent(title: String = "MicMask") {
    // C4（12-09）：恢复上次的窗口大小 / 位置 / 最大化，夹到当前显示器可用区内（拔了副屏、分辨率变小不会跑到屏外）
    val screens = remember { WinGeom.screens() }
    val geo = remember { WinGeom.fit(WinGeom.saved(), screens) }
    val state: WindowState = rememberWindowState(placement = if (WinGeom.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
        position = WindowPosition(geo.x.dp, geo.y.dp), size = DpSize(geo.w.dp, geo.h.dp))
    LaunchedEffect(state) {
        snapshotFlow { Triple(state.size, state.position, state.placement) }.collectLatest { (sz, pos, pl) ->
            delay(800)
            WinGeom.maximized = pl == WindowPlacement.Maximized
            if (pl == WindowPlacement.Floating && pos.isSpecified && sz.isSpecified)
                WinGeom.save(WinGeom.R(pos.x.value.toInt(), pos.y.value.toInt(), sz.width.value.toInt(), sz.height.value.toInt()))
        }
    }
    if (!Ui.releaseOnTray || Ui.windowShown) {
        Window(onCloseRequest = { Ui.onCloseRequest() }, state = state, visible = Ui.windowShown, title = title, icon = appIcon,
            onPreviewKeyEvent = { DlgKeys.handle(it) }) {
            remember {
                StartupTimer.mark("窗口创建")
                val scr = screens.firstOrNull()
                window.minimumSize = java.awt.Dimension(minOf(WinGeom.MIN_W, scr?.w ?: WinGeom.MIN_W), minOf(WinGeom.MIN_H, scr?.h ?: WinGeom.MIN_H))
                Ui.renderApi = runCatching { window.renderApi.toString() }.getOrDefault("?")
                window.addWindowFocusListener(object : java.awt.event.WindowAdapter() {
                    override fun windowGainedFocus(e: java.awt.event.WindowEvent) { Ui.focusTick++ }
                }); 0
            }
            LaunchedEffect(Ui.activateTick) {
                if (Ui.activateTick > 0 && Ui.windowShown) {
                    state.isMinimized = false
                    // Windows 不让后台进程抢前台：临时置顶再取消，保证从托盘 / 另一次启动唤起时窗口在最前
                    window.toFront(); window.isAlwaysOnTop = true; window.isAlwaysOnTop = false; window.requestFocus()
                }
            }
            val mode = when (Ui.theme) { 1 -> ColorSchemeMode.Light; 2 -> ColorSchemeMode.Dark; else -> ColorSchemeMode.System }
            MiuixTheme(controller = remember(mode) { ThemeController(mode) }) {
                // 读 activateTick 让每次唤起都重绘一帧（StartupTimer 测首帧 / 恢复耗时）
                remember { StartupTimer.mark("首组合"); 0 }
                // C5：深色主题时系统标题栏也改深色（DWM），随主题 / 窗口重新显示更新
                val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
                LaunchedEffect(dark, Ui.windowShown) { if (Ui.windowShown) { delay(50); DarkTitle.apply(window, dark) } }
                Box(Modifier.fillMaxSize().drawBehind { Ui.activateTick; StartupTimer.frame() }) { Root() }
            }
        }
    } else {
        // 「释放窗口」模式下窗口已销毁：留一个从不显示的空窗口占位，Compose application 才不会因为没有窗口而退出
        Window(onCloseRequest = {}, visible = false, title = title, state = rememberWindowState(size = DpSize(1.dp, 1.dp))) {}
    }
}

internal fun trayTooltip(): String = "MicMask · " + listOfNotNull(
    if (DeskLink.rxOn) (if (DeskLink.rxPeer != null) tr("接收中") else tr("等待手机")) else null,
    when (DeskLink.txPhase) { DeskLink.TxPhase.ON -> tr("发送中 → {0}", DeskLink.txTarget); DeskLink.TxPhase.CONNECTING -> tr("连接中"); else -> null },
    if (DeskLink.rxMuted) tr("接收已静音") else null,
    if (DeskLink.txMuted) tr("发送已静音") else null,
).ifEmpty { listOf(tr("空闲")) }.joinToString(" · ")

/**
 * --smoke：先跑无界面自测；有桌面时再真开主窗口（含托盘），依次测内存：开窗口 → 收发 10 秒 → 关到托盘 → 退出清理耗时。
 * --mem-only：跳过无界面自测，只做窗口与内存这一段（CI 用它对比不同 JVM 参数 / Skia 渲染后端）。
 */
private fun smokeMain(args: Array<String>) {
    val memOnly = "--mem-only" in args
    val f = args.firstOrNull { it.startsWith("--smoke-out=") }?.substringAfter('=') ?: java.io.File(System.getProperty("java.io.tmpdir"), "micmask-smoke.txt").path
    var code = if (memOnly) 0 else SelfTest.run(args)
    val exerciseVirtualMicExit = DesktopPlatform.isLinux && !memOnly && System.getenv("MICMASK_TEST_VIRTUAL_MIC_LIFECYCLE") == "1"
    if (exerciseVirtualMicExit && !LinuxAudio.virtualMicReady()) {
        val startMessage = LinuxAudio.ensureVirtualMic()
        LinuxAudio.refreshDevices(); AudioIO.refresh()
        if (!LinuxAudio.virtualMicReady()) {
            System.err.println("FAIL virtual-mic exit setup: $startMessage"); code = 1
            if (LinuxAudio.virtualMicOwnedByThisProcess()) LinuxAudio.stopVirtualMic()
        }
    }
    val virtualMicOwnedForExitTest = exerciseVirtualMicExit && LinuxAudio.virtualMicOwnedByThisProcess()
    if (memOnly) runCatching { java.io.File(f).writeText("") }
    fun out(s: String) { println(s); runCatching { java.io.File(f).appendText(s + "\n", Charsets.UTF_8) } }
    if (java.awt.GraphicsEnvironment.isHeadless() || "--no-window" in args) {
        if (virtualMicOwnedForExitTest) {
            val pcmPids = mutableListOf<Long>()
            runCatching {
                val frame = ByteArray(3840) // 20 ms, 48 kHz, stereo, signed 16-bit PCM
                for (sampleIndex in 0 until 960) {
                    val sample = (kotlin.math.sin(2.0 * Math.PI * 440.0 * sampleIndex / 48000.0) * 12000.0).toInt()
                    for (channel in 0..1) {
                        val offset = (sampleIndex * 2 + channel) * 2
                        frame[offset] = sample.toByte()
                        frame[offset + 1] = (sample shr 8).toByte()
                    }
                }
                fun exercisePcmRoute(label: String, sinkName: String, sourceName: String) {
                    val sink = LinuxAudio.outputs().first { it.pulseName == sinkName }
                    val source = LinuxAudio.inputs().first { it.pulseName == sourceName }
                    val playback = LinuxAudio.Playback.open(sink.pulseName, 2)
                    pcmPids += playback.processId
                    val capture = LinuxAudio.Capture.open(source.pulseName, 2)
                    pcmPids += capture.processId
                    val signalSeen = java.util.concurrent.atomic.AtomicBoolean(false)
                    val reader = Thread({
                        val chunk = ByteArray(1920) // 10 ms, stereo
                        while (capture.alive() && !signalSeen.get()) {
                            val count = capture.readFully(chunk)
                            if (count <= 0) break
                            var i = 0
                            while (i + 1 < count) {
                                val value = (chunk[i].toInt() and 0xff) or (chunk[i + 1].toInt() shl 8)
                                val sample = if (value and 0x8000 != 0) value - 0x10000 else value
                                if (sample > 512 || sample < -512) { signalSeen.set(true); break }
                                i += 2
                            }
                        }
                    }, "mm-smoke-pcm-$label").apply { isDaemon = true; start() }
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
                    while (!signalSeen.get() && System.nanoTime() < deadline) {
                        playback.write(frame, frame.size)
                        Thread.sleep(20)
                    }
                    check(signalSeen.get()) { "$label source 没收到写入 sink 的非静音 PCM" }
                    check(reader.isAlive || signalSeen.get())
                    println("PASS PCM route $label: sink=$sinkName → source=$sourceName 收到非静音 PCM")
                }
                exercisePcmRoute("virtual-microphone", LinuxAudio.VIRTUAL_SINK_NAME, LinuxAudio.VIRTUAL_SOURCE_NAME)
                exercisePcmRoute("processed-voice-return", LinuxAudio.VC_RETURN_SINK_NAME, LinuxAudio.VC_RETURN_SOURCE_NAME)
                println("PASS exit cleanup setup: 四端点 PCM playback/capture 子进程运行中，PID=${pcmPids.joinToString()}")
            }.onFailure {
                System.err.println("FAIL exit cleanup setup: ${it.message}")
                code = 1
            }
            shutdownDesktop(1500)
            val alive = pcmPids.filter { pid -> java.lang.ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
            if (alive.isNotEmpty()) { System.err.println("FAIL exit cleanup left PCM child processes alive: ${alive.joinToString()}"); code = 1 }
            else if (pcmPids.isNotEmpty()) println("PASS exit cleanup: parec/paplay child processes reaped")
            LinuxAudio.refreshDevices()
            if (LinuxAudio.virtualMicOwnedByThisProcess() || LinuxAudio.virtualMicReady()) {
                System.err.println("FAIL virtual-mic exit cleanup: owned=${LinuxAudio.virtualMicOwnedByThisProcess()} ready=${LinuxAudio.virtualMicReady()}")
                code = 1
            } else println("PASS exit cleanup: owned virtual-mic modules and endpoints removed")
        }
        kotlin.system.exitProcess(code)
    }

    out(MemProbe.header())
    out(MemProbe.line("start"))
    val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
    Thread.setDefaultUncaughtExceptionHandler { _, e -> err.compareAndSet(null, e) }
    Thread({ Thread.sleep(90_000); runCatching { java.io.File(f).appendText("FAIL  window  timeout\nWINDOW FAILED\n") }; runCatching { shutdownDesktop(2000) }; DeskLog.flushNow(); Runtime.getRuntime().halt(1) }, "smoke-watchdog").apply { isDaemon = true; start() }
    val t0 = System.currentTimeMillis()
    Thread({ NativeAudio.preload() }, "mm-native").apply { isDaemon = true; start() }
    Ui.trayOk = runCatching { AppTray.install() }.getOrDefault(false)
    Ui.releaseOnTray = false
    val appNs = System.nanoTime()
    // 自测时不碰用户的设置文件里的收发状态：只用内存里的设备与端口
    var scope: ApplicationScope? = null
    var exitMs = -1L
    var exitParts: Map<String, Long> = emptyMap()
    val driver = Thread({
        try {
            val ff = StartupTimer.waitFrameAfter(appNs, 30_000)
            out((if (ff >= 0) "PASS" else "FAIL") + "  first-frame  ($ff ms 从 application 启动；JVM 起算 ${StartupTimer.firstFrameMs} ms，含无界面自测)")
            Thread.sleep(3500)
            out(MemProbe.line("window"))
            val r = SmokeTraffic.run(10_000)
            out(MemProbe.line("active-10s") + "  " + r)
            // 两种托盘模式：只隐藏（默认）/ 释放窗口。各测托盘状态内存与「托盘恢复 → 首帧」耗时
            for (rel in listOf(false, true)) {
                val tag = if (rel) "released" else "hidden"
                javax.swing.SwingUtilities.invokeAndWait { Ui.releaseOnTray = rel; Ui.hideToTray() }
                Thread.sleep(5000)
                out(MemProbe.line("tray($tag+gc)"))
                val ns = System.nanoTime()
                javax.swing.SwingUtilities.invokeLater { Ui.show() }
                val ms = StartupTimer.waitFrameAfter(ns, 15_000)
                out((if (ms >= 0) "PASS" else "FAIL") + "  tray-restore-$tag  ($ms ms 到首帧)")
                if (ms < 0) throw IllegalStateException("托盘恢复（$tag）15 秒内没有画出一帧")
                Thread.sleep(2500)
                out(MemProbe.line("window-again($tag)"))
            }
            javax.swing.SwingUtilities.invokeAndWait { Ui.releaseOnTray = false }
            // 退出：隐藏窗口 → 后台清理（与 AppExit.quit 同一路径，只是不 halt）
            val a = System.currentTimeMillis()
            Ui.windowShown = false
            exitParts = shutdownDesktop(1500)
            exitMs = System.currentTimeMillis() - a
            if (virtualMicOwnedForExitTest && (LinuxAudio.virtualMicOwnedByThisProcess() || LinuxAudio.virtualMicReady()))
                err.compareAndSet(null, IllegalStateException("GUI 退出清理未卸载本次 smoke 创建的虚拟麦克风"))
        } catch (t: Throwable) { err.compareAndSet(null, t) }
        javax.swing.SwingUtilities.invokeLater { scope?.exitApplication() }
    }, "smoke-driver").apply { isDaemon = true }
    runCatching {
        application(exitProcessOnExit = false) {
            scope = this
            remember { driver.start(); 0 }
            AppContent(title = "MicMask 自测")
        }
    }.onFailure { err.compareAndSet(null, it) }
    val e = err.get()
    out(if (exitMs in 0..1600) "PASS  exit-cleanup  ($exitMs ms) $exitParts" else "FAIL  exit-cleanup  ($exitMs ms，上限 1600) $exitParts")
    if (exitMs !in 0..1600) code = 1
    out(if (e == null) "PASS  window  (${System.currentTimeMillis() - t0} ms) tray=${Ui.trayOk}" else "FAIL  window  ${e.javaClass.name}: ${e.message}")
    if (e != null) { code = 1; e.stackTrace.take(10).forEach { out("        at $it") } }
    out(if (e == null && code == 0) "WINDOW OK" else "WINDOW FAILED")
    AppTray.remove()
    Runtime.getRuntime().halt(code)
}
