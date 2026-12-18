package com.taocrypt.micmask.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.taocrypt.micmask.link.MmCaps
import com.taocrypt.micmask.link.MmCrypto
import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmLinkClient
import com.taocrypt.micmask.link.MmLinkConfig
import com.taocrypt.micmask.link.MmLinkServer
import com.taocrypt.micmask.link.MmSession
import com.taocrypt.micmask.link.MmSessionListener
import com.taocrypt.micmask.link.MmVoiceInfo as VI
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 无界面自测：`MicMask.exe --smoke [--smoke-out=路径]`。CI 在装好/解包的安装包上跑它，确认精简后的 JDK 运行时（jlink modules）
 * 和 ProGuard 处理过的 jar 都还能用：Compose + miuix 离屏渲染整页、Skia 本地库、加解密、Opus、本机回环传音、mDNS、声卡枚举、HTTPS(TLS)。
 * 结果写到 stdout 和文件（Windows GUI 启动器没有控制台），全部通过退出码 0，否则 1。
 */
object SelfTest {
    private val out = StringBuilder()
    private var fails = 0
    private var pngOut: String? = null

    private fun line(s: String) { println(s); out.append(s).append('\n') }

    /** --only=a,b：只跑这些检查（本地调试用；CI 跑全部） */
    private var only: Set<String>? = null

    private fun check(name: String, block: () -> String) {
        only?.let { if (name !in it) return }
        val t0 = System.nanoTime()
        try {
            val r = block()
            line("PASS  $name  (${(System.nanoTime() - t0) / 1_000_000} ms)  $r")
        } catch (t: Throwable) {
            fails++
            line("FAIL  $name  ${t.javaClass.name}: ${t.message}")
            var c: Throwable? = t
            var depth = 0
            while (c != null && depth++ < 4) {
                if (c !== t) line("    caused by ${c.javaClass.name}: ${c.message}")
                c.stackTrace.take(8).forEach { line("        at $it") }
                c = c.cause
            }
        }
    }

    fun run(args: Array<String>): Int {
        val outFile = args.firstOrNull { it.startsWith("--smoke-out=") }?.substringAfter('=')
            ?: File(System.getProperty("java.io.tmpdir"), "micmask-smoke.txt").path
        pngOut = args.firstOrNull { it.startsWith("--smoke-png=") }?.substringAfter('=')
        only = args.firstOrNull { it.startsWith("--only=") }?.substringAfter('=')?.split(',')?.filter { it.isNotBlank() }?.toSet()
        line("MicMask 电脑版 ${BuildInfo.VERSION} 自测；${System.getProperty("os.name")} ${System.getProperty("os.arch")}，Java ${System.getProperty("java.version")}")
        line("modules: " + ModuleLayer.boot().modules().map { it.name }.sorted().joinToString(","))

        check("jdk-modules") {
            val need = listOf("java.desktop", "jdk.crypto.ec", "jdk.unsupported", "jdk.charsets")
            val have = ModuleLayer.boot().modules().map { it.name }.toSet()
            val miss = need - have
            require(miss.isEmpty()) { "缺少模块 $miss" }
            "ok"
        }
        check("charsets") {
            for (c in listOf("GBK", "GB18030", "UTF-8", "UTF-16LE")) java.nio.charset.Charset.forName(c)
            "native=${System.getProperty("native.encoding")} jnu=${System.getProperty("sun.jnu.encoding")}"
        }
        check("crypto") {
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(ByteArray(16), "AES"), javax.crypto.spec.GCMParameterSpec(128, ByteArray(12)))
            c.doFinal(ByteArray(32))
            javax.crypto.Mac.getInstance("HmacSHA256"); java.security.MessageDigest.getInstance("SHA-256")
            java.security.KeyPairGenerator.getInstance("EC"); javax.crypto.KeyAgreement.getInstance("X25519")
            val ctx = javax.net.ssl.SSLContext.getInstance("TLSv1.3"); ctx.init(null, null, null)
            "AES-GCM/HMAC/EC/X25519/TLSv1.3 ok, code=${MmCrypto.newPairingCode().length} 位"
        }
        check("json") { org.json.JSONObject("{\"tag_name\":\"win-v1.2.3\",\"assets\":[]}").getString("tag_name") }
        check("i18n") {
            val n = I18n.en.size
            require(n > 100) { "英文表只有 $n 条" }
            val old = I18n.lang
            I18n.set(2); val e = tr("设置"); val e2 = tr("已连接 {0}", "X"); I18n.set(1); val z = tr("设置"); I18n.set(old)
            require(e == "Settings" && z == "设置" && e2 == "Connected to X") { "翻译不对：$e / $z / $e2" }
            "en=$n 条"
        }
        check("tray-font") {
            // 托盘菜单（Swing JPopupMenu，Java2D 用物理字体绘制）的中文要能显示：选中的字体必须能显示全部菜单文字
            val zh = listOf("显示主窗口", "停止接收（接收中）", "开始接收（手机 → 电脑）", "开始发送（先在窗口里连一次手机）", "导出日志…", "退出 MicMask").joinToString("")
            val f = AppTray.pickFont(zh)
            val bad = f.canDisplayUpTo(zh)
            if (isWin()) require(bad == -1) { "托盘菜单字体 ${f.family} 显示不了「${zh.getOrNull(bad)}」（第 $bad 个字符）" }
            val dlg = java.awt.Font(java.awt.Font.DIALOG, java.awt.Font.PLAIN, 13).canDisplayUpTo(zh)
            "字体 ${f.fontName}（family=${f.family}）canDisplayUpTo=$bad；对照：逻辑字体 Dialog canDisplayUpTo=$dlg"
        }
        check("single-instance") {
            val d = java.io.File(System.getProperty("java.io.tmpdir"), "mm-si-test-${System.nanoTime()}").apply { mkdirs() }
            val got = java.util.concurrent.LinkedBlockingQueue<List<String>>()
            val first = SingleInstance(d)
            require(first.acquire(emptyList()) { got.add(it) }) { "第一个实例没拿到锁" }
            val t0 = System.currentTimeMillis()
            val second = SingleInstance(d).acquire(listOf("--tray", "--x=中文")) { error("第二个实例不应监听") }
            val a = got.poll(3, java.util.concurrent.TimeUnit.SECONDS)
            first.release()
            val third = SingleInstance(d)
            val again = third.acquire(emptyList()) { }
            third.release(); d.deleteRecursively()
            require(!second) { "已有实例时第二次启动没有被拦下" }
            require(a == listOf("--tray", "--x=中文")) { "激活请求没送到或参数不对：$a" }
            require(again) { "第一个实例释放后重新获取失败" }
            "第二次启动被拦下并转交参数（${System.currentTimeMillis() - t0} ms）；释放后可重新获取"
        }
        check("install-dir-arg") {
            val o = "\r\nHKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\{X}\r\n    InstallLocation    REG_SZ    D:\\Apps\\Mic Mask\\\r\n"
            val v = Updater.parseRegValue(o, "InstallLocation")
            require(v == "D:\\Apps\\Mic Mask\\") { "解析 InstallLocation 不对：$v" }
            require(Updater.installDirArg(v) == "INSTALLDIR=\"D:\\Apps\\Mic Mask\"") { "INSTALLDIR 参数不对：${Updater.installDirArg(v)}" }
            require(WinProc.quote("C:\\a b\\") == "\"C:\\a b\\\\\"" && WinProc.quote("/qn") == "/qn" && WinProc.quote("x\"y") == "\"x\\\"y\"") { "命令行加引号不对" }
            if (System.getProperty("os.name").startsWith("Windows")) {
                // 原样命令行启动：cmd 回显带引号的属性参数，确认引号没被改写
                val out = File(System.getProperty("java.io.tmpdir"), "mm-winproc.txt"); out.delete()
                val p = WinProc.start("cmd.exe /d /c echo INSTALLDIR=\"C:\\x y\" > " + WinProc.quote(out.path))
                require(p.waitFor(10_000) == 0) { "WinProc 启动 cmd 失败" }; p.close()
                val t = out.readText().trim(); require(t == "INSTALLDIR=\"C:\\x y\"") { "WinProc 命令行被改写：$t" }
            }
            "ok；本机安装目录 ${Updater.currentInstallDir() ?: "（未安装）"}"
        }
        check("update-mirror") {
            require(Updater.normalizeMirror("gh-proxy.com/") == "https://gh-proxy.com") { "镜像地址规范化不对" }
            require(Updater.normalizeMirror("ftp://x.y") == null && Updater.normalizeMirror("a b") == null && Updater.normalizeMirror("https://x.y/?q=1") == null) { "非法镜像没被拒" }
            require(Updater.mirrorUrl("https://m.x", "https://github.com/a") == "https://m.x/https://github.com/a")
            val S = Updater::Speed
            require(Updater.order(listOf(S(null, true, 400e3), S("a", true, 900e3))) == listOf(null, "a")) { "直连 ≥300KB/s 应优先" }
            require(Updater.order(listOf(S(null, true, 50e3), S("a", true, 900e3), S("b", false, 0.0))) == listOf("a", null, "b")) { "直连慢时快镜像应优先" }
            require(Updater.order(listOf(S(null, false, 0.0), S("a", false, 0.0))) == listOf(null, "a"))
            val r = Updater.fromFeed("""{"version":"0.1.0-alpha.3","tag":"win-v0.1.0-alpha.3","notes":"n","assets":[{"name":"MicMask-0.1.0-alpha.3-windows-x64.msi","size":5,"url":"https://github.com/x.msi"}]}""")
            require(r.version == "0.1.0-alpha.3" && r.pre && r.installer()?.size == 5L) { "通道清单解析不对：$r" }
            require(runCatching { Updater.fromFeed("""{"tag":"v2.1.1"}""") }.isFailure) { "手机端清单不应被电脑版接受" }
            val live = runCatching { Updater.check("0.0.1", true) }
            "规则 ok；在线检查：" + live.fold({ it?.let { x -> "${x.tag}（${x.installer()?.name}）" } ?: "无" }, { "失败 ${it.message}" }) + "；候选镜像 ${Updater.mirrorCandidates().size} 个"
        }
        check("update-channel") {
            require(Updater.defaultBeta("0.1.0-alpha.7") && Updater.defaultBeta("0.2.0-beta.1") && !Updater.defaultBeta("0.1.0") && !Updater.defaultBeta("1.2.3")) { "默认通道判断不对" }
            require(Updater.feedJson(false).endsWith("/update-feed/win-stable.json") && Updater.feedJson(true).endsWith("/update-feed/win-beta.json")) { "通道清单地址不对" }
            fun R(v: String, pre: Boolean) = Updater.Release("win-v$v", v, pre, "", "", emptyList())
            val rels = listOf(R("0.1.0-alpha.9", true), R("0.1.0", false), R("0.2.0-alpha.1", true), R("0.0.9", false))
            require(Updater.pickBest(rels, true)?.version == "0.2.0-alpha.1") { "测试版通道应取全部中最新的" }
            require(Updater.pickBest(rels, false)?.version == "0.1.0") { "正式版通道只看 prerelease=false" }
            require(Updater.pickBest(rels.filter { it.pre }, false) == null) { "正式版通道没有正式版时应为空" }
            require(Updater.shouldPrompt("0.1.0-alpha.8", "") && !Updater.shouldPrompt("0.1.0-alpha.8", "0.1.0-alpha.8")) { "跳过此版本：同版本不应再提示" }
            require(Updater.shouldPrompt("0.1.0-alpha.9", "0.1.0-alpha.8") && !Updater.shouldPrompt("0.1.0-alpha.7", "0.1.0-alpha.8")) { "跳过此版本：只提示更新的" }
            val long = Updater.notesForDialog("## [x]\n### 标题\n- **粗** 一条\n" + "很长".repeat(3000))
            require(long.startsWith("[x]\n标题\n- 粗 一条") && long.length < 4100) { "更新说明处理不对：${long.take(40)}" }
            require(Updater.notesForDialog(" ").isNotBlank()) { "空说明应有占位文字" }
            val live = runCatching { Updater.check("0.0.1", false) }
            "默认通道 ${if (Updater.defaultBeta()) "测试版" else "正式版"}（当前设置 ${if (Updater.beta) "测试版" else "正式版"}）；正式版通道在线：" +
                live.fold({ it?.tag ?: "无（还没有正式版）" }, { "失败 ${it.message}" })
        }
        check("update-dialog") { updateDialogTest(File(outFile).absoluteFile.parentFile ?: File(".")) }
        check("adb-parse") {
            val d = DeskAdb.parseDevices("* daemon not running; starting now at tcp:5037\n* daemon started successfully\nList of devices attached\nR5CT1234 device usb:1-1 product:x model:SM_S9180 device:y transport_id:1\nemulator-5554\tunauthorized\n\n")
            require(d.size == 2 && d[0].serial == "R5CT1234" && d[0].state == "device" && d[0].model == "SM S9180" && d[1].state == "unauthorized") { "adb devices 解析不对：$d" }
            "ok；本机 adb：${DeskAdb.find()?.path ?: "（没装）"}"
        }
        // ---- 12-09 电脑端优化（纯函数，不调 tr）
        check("dev-retry") {
            require((1..5).map { DevRetry.delayMs(it) } == listOf(1000L, 2000L, 4000L, 10_000L, 10_000L) && DevRetry.delayMs(0) == 0L) { "重试间隔不对" }
            require(!DevRetry.fallbackAllowed(3, false, false, false)) { "快速重试没用完就回退了" }
            require(DevRetry.fallbackAllowed(4, false, false, false)) { "普通设备快速重试用完应可临时回退" }
            require(!DevRetry.fallbackAllowed(9, false, true, false)) { "所选是虚拟线（CABLE）时不应回退（会外放 / 发错麦）" }
            require(!DevRetry.fallbackAllowed(9, false, false, true)) { "系统默认是虚拟线时不应回退" }
            require(!DevRetry.fallbackAllowed(9, true, false, false)) { "选的就是系统默认，没有可回退的" }
            "ok"
        }
        check("win-geom") {
            val prim = WinGeom.R(0, 0, 1280, 680)            // 1920×1080 @150% 去掉任务栏
            val side = WinGeom.R(1280, 0, 1920, 1040)
            val a = WinGeom.fit(null, listOf(prim))
            require(a.w == 1100 && a.h == 612 && a.x == 90 && a.y == 34) { "首次默认尺寸 / 居中不对：$a" }
            val b = WinGeom.fit(WinGeom.R(1500, 100, 1000, 700), listOf(prim, side))
            require(b == WinGeom.R(1500, 100, 1000, 700)) { "副屏上的位置没保留：$b" }
            val c = WinGeom.fit(WinGeom.R(1500, 100, 1000, 700), listOf(prim))   // 副屏拔掉
            require(c.x >= 0 && c.x + c.w <= 1280 && c.y >= 0 && c.y + c.h <= 680) { "拔掉副屏后没回到主屏：$c" }
            val d = WinGeom.fit(WinGeom.R(-50, 600, 2000, 1500), listOf(prim))
            require(d.w == 1280 && d.h == 680 && d.x == 0 && d.y == 0) { "超大窗口没夹到屏内：$d" }
            val e = WinGeom.fit(WinGeom.R(10, -500, 800, 600), listOf(prim))   // 标题栏在屏外
            require(e.y >= 0) { "标题栏在屏外没校正：$e" }
            "ok"
        }
        check("port-diag-parse") {
            val ns = "\r\n活动连接\r\n\r\n  协议  本地地址          外部地址        状态           PID\r\n" +
                "  TCP    0.0.0.0:135            0.0.0.0:0              LISTENING       1044\r\n" +
                "  TCP    0.0.0.0:47310          0.0.0.0:0              LISTENING       5120\r\n" +
                "  TCP    192.168.1.5:47310      192.168.1.9:51000      ESTABLISHED     5120\r\n" +
                "  TCP    [::]:47310             [::]:0                 ABH\u00d6REN        5120\r\n" +
                "  UDP    0.0.0.0:47310          *:*                                    5120\r\n" +
                "  UDP    0.0.0.0:473100         *:*                                    9\r\n"
            val h = PortDiag.parseNetstat(ns, 47310)
            require(h == listOf(PortDiag.Holder("TCP", 5120), PortDiag.Holder("UDP", 5120))) { "netstat 解析不对：$h" }
            val ex = PortDiag.parseExcluded("\r\n协议 tcp 端口排除范围\r\n\r\n开始端口    结束端口\r\n----------    --------\r\n     47284       47383\r\n     50000       50059     *\r\n\r\n* - 管理的端口排除。\r\n")
            require(ex == listOf(47284..47383, 50000..50059) && ex.any { 47310 in it }) { "保留端口解析不对：$ex" }
            "ok"
        }
        // ---- 12-09 真机修复（纯函数，不调 tr）：旧 adb 跳过 / 映射失败退避 / 防火墙处理后轮询复查 / 扫描直连项去重 / Opus 编码断言自愈
        check("realtest-1209") {
            require(DeskAdb.parseVersion("Android Debug Bridge version 1.0.26.29\n\n -d  - directs command") == Triple(1, 0, 26)) { "旧 adb 版本解析不对" }
            require(DeskAdb.parseVersion("Android Debug Bridge version 1.0.41\nVersion 35.0.2-12147458\n") == Triple(1, 0, 41) && DeskAdb.parseVersion("garbage") == null) { "adb 版本解析不对" }
            require(!DeskAdb.versionOk(Triple(1, 0, 26)) && !DeskAdb.versionOk(Triple(1, 0, 31)) && DeskAdb.versionOk(Triple(1, 0, 32)) && DeskAdb.versionOk(Triple(1, 1, 0))) { "adb 版本门槛不对" }
            require(DeskAdb.isMismatch("adb server version (41) doesn't match this client (39); killing...") && !DeskAdb.isMismatch("List of devices attached")) { "server 版本不一致识别不对" }
            require((1..6).map { DeskAdb.backoffS(it) } == listOf(3L, 10L, 30L, 60L, 60L, 60L)) { "映射失败退避不对" }
            val allow = FwCheck.Result(listOf(FwCheck.Net("WLAN", "Public")), mapOf("Public" to true), listOf(FwCheck.Rule(true, "Allow", "Private, Public")), true)
            val none = allow.copy(rules = emptyList())
            require(FwCheck.fixedFor(allow, listOf("Public")) && !FwCheck.fixedFor(none, listOf("Public")) && !FwCheck.fixedFor(allow.copy(rulesKnown = false), listOf("Public"))) { "防火墙规则覆盖判断不对" }
            val sleeps = ArrayList<Long>(); var n = 0
            val got = FwCheck.fixAndVerify(listOf("Public"), sleep = { sleeps += it }, check = { if (++n < 3) none else allow }, doFix = { true })
            require(got == allow && n == 3 && sleeps == listOf(2000L, 1500L, 1500L)) { "处理后轮询复查不对：n=$n sleeps=$sleeps" }
            require(FwCheck.fixAndVerify(listOf("Public"), sleep = {}, check = { none }, doFix = { false }) == null) { "处理失败时不该复查" }
            val m = PeerDevice("MicMask-V2329A", "192.168.139.150", 47310, "android", "a1b2c3d4")
            val dSame = PeerDevice("V2329A", "192.168.139.150", 47310, "?", "a1b2c3d4", direct = true)
            val dOther = PeerDevice("Pad", "192.168.139.20", 47310, "?", "ffff0000", direct = true)
            require(Discovery.merge(listOf(m), listOf(dSame, dOther)) == listOf(m, dOther)) { "直连项去重不对（mDNS 优先）" }
            require(Discovery.merge(emptyList(), listOf(dSame)) == listOf(dSame)) { "mDNS 没发现时应列直连项" }
            var ph = 0.0; val sq = ShortArray(480 * 200) { ph += 1500.0 / 48000; if (ph % 1 < 0.5) 32767 else -32768 }
            val enc = com.taocrypt.micmask.link.MmOpusEncoder()
            for (k in 0 until 200) require(enc.encodeSafe(sq, k * 480) != null) { "Opus 编码出错后没有自愈（第 $k 帧）" }
            "ok；Opus 断言自愈 ${enc.errors} 次"
        }
        check("adb-reverse-list") {
            require(DeskAdb.hasReverse("UsbFfs tcp:47310 tcp:47310\n", 47310) && !DeskAdb.hasReverse("UsbFfs tcp:47311 tcp:47311\n", 47310) && !DeskAdb.hasReverse("", 47310)) { "reverse --list 解析不对" }
            "ok"
        }
        // ---- 12-17（纯逻辑 / 本地文件，不联网、不调 tr）：一键下载 adb 的解压与替换、同一台手机两路音频去重、防火墙一键处理结果解析
        check("adb-dl-install") {
            val root = java.nio.file.Files.createTempDirectory("mm-adbdl").toFile()
            try {
                fun mkZip(name: String, files: Map<String, String>): File = File(root, name).also { f ->
                    java.util.zip.ZipOutputStream(f.outputStream()).use { z -> for ((k, v) in files) { z.putNextEntry(java.util.zip.ZipEntry(k)); z.write(v.toByteArray()); z.closeEntry() } }
                }
                val dest = File(root, "MicMask/platform-tools")
                val z1 = mkZip("a.zip", mapOf("platform-tools/adb.exe" to "ADB-1", "platform-tools/AdbWinApi.dll" to "API-1", "platform-tools/AdbWinUsbApi.dll" to "USB-1",
                    "platform-tools/fastboot.exe" to "FB", "platform-tools/source.properties" to "Pkg.UserSrc=false\nPkg.Revision=35.0.2\n"))
                val rev = AdbDownload.installFromZip(z1, dest, onBusy = {})
                require(rev == "35.0.2") { "source.properties 版本没取到：$rev" }
                require(File(dest, "adb.exe").readText() == "ADB-1" && File(dest, "AdbWinApi.dll").readText() == "API-1" && File(dest, "AdbWinUsbApi.dll").readText() == "USB-1") { "首次解压内容不对" }
                require(!File(dest, "fastboot.exe").exists()) { "不该取出 adb 以外的文件" }
                // 重新下载：整目录替换，不留 .new / .old
                val z2 = mkZip("b.zip", mapOf("platform-tools/adb.exe" to "ADB-2", "platform-tools/AdbWinApi.dll" to "API-2"))
                AdbDownload.installFromZip(z2, dest, onBusy = {})
                require(File(dest, "adb.exe").readText() == "ADB-2" && !File(dest, "AdbWinUsbApi.dll").exists()) { "替换后内容不对" }
                require(dest.parentFile.listFiles()!!.map { it.name }.sorted() == listOf("platform-tools")) { "替换后留下了临时目录：${dest.parentFile.list()?.toList()}" }
                // 坏包：没有 adb.exe / 不是 zip → 抛异常，已装的不动
                val z3 = mkZip("c.zip", mapOf("platform-tools/AdbWinApi.dll" to "X"))
                require(runCatching { AdbDownload.installFromZip(z3, dest, onBusy = {}) }.isFailure) { "缺 adb.exe 的包应当失败" }
                val z4 = File(root, "d.zip").apply { writeText("<html>not a zip</html>") }
                require(runCatching { AdbDownload.installFromZip(z4, dest, onBusy = {}) }.isFailure) { "不是 zip 应当失败" }
                require(File(dest, "adb.exe").readText() == "ADB-2" && dest.parentFile.list()!!.size == 1) { "失败后已装的被动了 / 留下临时目录" }
                require(AdbDownload.describe("Android Debug Bridge version 1.0.41\nVersion 35.0.2-12147458\nInstalled as C:\\x\\adb.exe\n") == "Platform-Tools 35.0.2（adb 1.0.41）") { "版本描述不对" }
                require(AdbDownload.describe("garbage") == null) { "取不到版本应为 null" }
                "ok；下载目录 ${AdbDownload.dir.path}"
            } finally { root.deleteRecursively() }
        }
        check("rx-dedup") {
            // 同一台手机：普通接收会话（手机自己的发送）+ 发送会话上的代为变声回传，各 10 ms 一包，播放器每 10 ms 读 10 ms，模拟 10 秒
            fun sim(dedup: Boolean): Pair<Long, Long> {
                val pb = DeskPlayout(); val g = RxDedup()
                val fr = ShortArray(MmLink.FRAME) { ((it % 48) * 600 - 14000).toShort() }
                val dst = ShortArray(MmLink.FRAME)
                for (i in 0 until 1000) {
                    val now = i * 10L
                    if (!dedup || g.onRx("dev-a", now) == 0) pb.write(fr)
                    g.onBack("dev-a", now); pb.write(fr)
                    pb.read(dst, MmLink.FRAME)
                }
                return pb.trimmedMs to g.dropped
            }
            val (bad, _) = sim(false)
            val (good, dropped) = sim(true)
            require(bad > 3000) { "不去重时应当持续裁剪（复现 12-17 日志），实际 $bad ms" }
            require(good < 200 && dropped >= 990) { "去重后不该持续裁剪：裁剪 $good ms，丢弃 $dropped 包" }
            val g = RxDedup(1000)
            require(g.onRx("a", 0) == 0) { "没有回传时照常播放" }
            require(g.onBack("a", 0) && !g.onBack("a", 10)) { "开始回传只报一次" }
            require(g.onRx("a", 20) == 2 && g.onRx("a", 30) == 1) { "第一次丢弃报 2，之后报 1" }
            require(g.onRx("b", 30) == 0) { "别的手机不受影响" }
            require(g.expired(500).isEmpty() && g.onRx("a", 1009) == 1) { "1 秒内仍在回传" }
            require(g.onRx("a", 1011) == 0) { "回传停止约 1 秒后恢复普通接收" }
            require(g.expired(1011) == listOf("a" to true) && g.expired(1012).isEmpty()) { "回传停止只报一次" }
            require(g.onBack("a", 2000)) { "再次回传应重新报开始" }
            "ok；不去重裁剪 $bad ms / 去重后 $good ms（丢弃 $dropped 包）"
        }
        // 12-18 selfloop：输入 = 手机麦克风且目标就是来源手机时不请代为变声、去重改为普通接收优先（纯逻辑；连线部分见 self-loop-vc）
        // 12-18 autoskip：自动连接跳过「手机麦克风」的来源手机，手动不受影响（纯逻辑）
        check("self-loop-auto") {
            val x = "0873d604aabbccddeeff001122334455"; val y = "46e15542aabbccddeeff001122334455"
            require(SelfLoop.autoSkip("phone", x, x)) { "输入 = 手机 X 时自动连接应跳过手机 X" }
            require(SelfLoop.autoSkip("phone", x, x.take(8))) { "只有 ID 前缀的已保存设备也应跳过" }
            require(!SelfLoop.autoSkip("phone", x, y)) { "输入 = 手机 X 时手机 Y 照常自动连接" }
            require(!SelfLoop.autoSkip("pcmic", x, x)) { "输入是电脑麦克风时照常自动连接" }
            require(!SelfLoop.autoSkip("phone", null, x)) { "没有来源手机时照常自动连接" }
            "ok"
        }
        // 12-19 ui/desktop-simple：传音页「② 用途」三问 → 填哪些开关（纯逻辑，不调 tr()）。
        // 00:17 用户修正：只是填充器，不置灰任何组合（少见组合只给一行提示，照样填）；电脑上的变声软件是合法处理方
        check("purpose-map") {
            val all = Purpose.Src.entries.flatMap { s -> Purpose.Vc.entries.flatMap { v -> Purpose.Dst.entries.map { d -> Purpose.Use(s, v, d) } } }
            val hinted = all.filter { Purpose.reason(it) != null }
            require(all.size == 18) { "组合数不对" }
            // 每个组合都有计划（不阻断）；没提示的 10 个是常规路线
            for (u in all) Purpose.plan(u)
            require(all.size - hinted.size == 10) { "常规组合应为 10：${all.size - hinted.size}" }
            // 第一个常用组合 = 手机麦 → 手机变声 → 电脑当麦克风：对方连进来、播放到 VB-CABLE、不请代为变声、耳返听收到的（手机变声结果）
            val p0 = Purpose.plan(Purpose.PRESETS[0])
            require(Purpose.PRESETS[0] == Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.PEER, Purpose.Dst.PC) && p0.cable && !p0.tx && !p0.vcReq && p0.mon == 1 && p0.input == null) { "常用组合 1 不对：$p0" }
            require(Purpose.PRESETS.all { Purpose.reason(it) == null }) { "常用组合都应是常规路线" }
            // 手机麦 → 电脑 RVC → 回同一台手机：一键配好（接收开、播放到 CABLE、输入 = 应用 / 第二根虚拟线、连回去、耳返听发出的）
            val rvc = Purpose.plan(Purpose.PRESETS[2])
            require(Purpose.PRESETS[2] == Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.PC_APP, Purpose.Dst.PEER) && rvc == Purpose.Plan("app", false, true, true, 2)) { "手机麦 → 电脑变声软件 → 回手机不对：$rvc" }
            // 12-01 最主要场景：电脑选「手机麦克风」+ 同时发送接收（回给对方，可以是同一台：12-18 定案提示不阻断）
            val relay = Purpose.plan(Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.PEER, Purpose.Dst.PEER))
            require(relay.input == "phone" && relay.tx && !relay.vcReq && relay.mon == 1) { "手机麦转发不对：$relay" }
            require(Purpose.plan(Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.NONE, Purpose.Dst.PEER)).input == "phone") { "手机原声回传应允许（提示不阻断）" }
            // 电脑麦 → 手机代为变声 → 电脑当麦克风：输入电脑麦、请代为变声、意图带 CAP_VC_REQ
            val vc = Purpose.plan(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.PEER, Purpose.Dst.PC))
            require(vc.input == "pcmic" && vc.vcReq && vc.cable && vc.tx && vc.mon == 1) { "电脑麦代为变声不对：$vc" }
            require(SelfLoop.intent(rx = true, vcReq = vc.vcReq, loop = false) and MmLink.CAP_VC_REQ != 0) { "代为变声意图应带 CAP_VC_REQ" }
            // 电脑 → 对方（手机或另一台电脑）：电脑麦 / 电脑变声软件 / 程序声音
            require(Purpose.plan(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.NONE, Purpose.Dst.PEER)) == Purpose.Plan("pcmic", false, false, true, 2)) { "电脑麦 → 对方不对" }
            require(Purpose.plan(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.PC_APP, Purpose.Dst.PEER)).input == "app") { "电脑变声软件应抓程序" }
            require(Purpose.plan(Purpose.Use(Purpose.Src.APP, Purpose.Vc.NONE, Purpose.Dst.PEER)).input == "app-or-sysmix") { "程序声音 → 对方不对" }
            // 耳返听负责变声那台：手机变声 → 收到的；电脑变声软件且发出去 → 发出的
            for (u in all) { val p = Purpose.plan(u); if (u.vc == Purpose.Vc.PEER) require(p.mon == 1) { "手机变声时耳返应听收到的：$u" }; if (u.vc == Purpose.Vc.PC_APP && p.tx) require(p.mon == 2) { "电脑变声发出去时耳返应听发出的：$u" } }
            // 当电脑麦克风的常规路线都要 VB-CABLE；去对方的都要连过去
            for (u in all.filter { Purpose.reason(it) == null }) { val p = Purpose.plan(u); if (u.dst == Purpose.Dst.PC) require(p.cable) { "当电脑麦克风应播放到 VB-CABLE：$u" }; if (u.dst == Purpose.Dst.PEER) require(p.tx) { "去对方应连过去：$u" } }
            // 提示（不阻断）：少见组合照样有计划
            require(Purpose.reason(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.NONE, Purpose.Dst.PC)) == Purpose.R_LOCAL && Purpose.plan(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.NONE, Purpose.Dst.PC)).input == null) { "本机到本机只提示、不改输入" }
            require(Purpose.reason(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.PEER, Purpose.Dst.PEER)) == Purpose.R_VC_BACK && Purpose.plan(Purpose.Use(Purpose.Src.PC_MIC, Purpose.Vc.PEER, Purpose.Dst.PEER)).vcReq) { "手机代为变声去对方：提示并按回电脑填" }
            require(Purpose.reason(Purpose.Use(Purpose.Src.APP, Purpose.Vc.PC_APP, Purpose.Dst.PEER)) == Purpose.R_APP_IS_VC && Purpose.plan(Purpose.Use(Purpose.Src.APP, Purpose.Vc.PC_APP, Purpose.Dst.PEER)).input == "app") { "程序当变声软件" }
            require(Purpose.reason(Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.PC_APP, Purpose.Dst.PC)) == Purpose.R_TWO_CABLES && Purpose.plan(Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.PC_APP, Purpose.Dst.PC)).cable) { "两根虚拟线：提示并照样接收到 CABLE" }
            require(Purpose.reason(Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.PEER, Purpose.Dst.PC), peerIsPc = true) == Purpose.R_PC_NO_VC && Purpose.reason(Purpose.Use(Purpose.Src.PEER_MIC, Purpose.Vc.NONE, Purpose.Dst.PC), peerIsPc = true) == null) { "对方是电脑时只提示" }
            require(Purpose.decode(Purpose.encode(Purpose.PRESETS[2])) == Purpose.PRESETS[2] && Purpose.decode("") == null && Purpose.decode("9,0,0") == null) { "编码 / 解码不对" }
            require(Purpose.inputOk("pcmic", "dev:Microphone") && Purpose.inputOk("pcmic", "default") && !Purpose.inputOk("pcmic", "phone") && !Purpose.inputOk("pcmic", "sysmix")) { "电脑麦判断不对" }
            require(Purpose.inputOk("app", "app:rvc.exe") && !Purpose.inputOk("app", "sysmix") && Purpose.inputOk("app-or-sysmix", "sysmix") && Purpose.inputOk(null, "phone")) { "程序判断不对" }
            "18 组合都有计划（10 常规 + ${hinted.size} 只提示不阻断）；常用组合 ${Purpose.PRESETS.size} 个；手机麦 → 电脑 RVC → 回手机一键；耳返 / VB-CABLE ok"
        }
        check("self-loop") {
            val x = "0873d604aabbccddeeff001122334455"; val y = "46e15542aabbccddeeff001122334455"
            require(SelfLoop.sameId(x, x.uppercase()) && SelfLoop.sameId(x, x.take(8)) && !SelfLoop.sameId(x, y) && !SelfLoop.sameId(x, null) && !SelfLoop.sameId("", "")) { "设备 ID 比较不对" }
            // 输入 = 手机 X、目标 = 手机 X（USB 下地址都是 127.0.0.1，只按 ID）：自回环，不请代为变声
            require(SelfLoop.isLoop("phone", x, x) && !SelfLoop.vcEffective(true, true)) { "手机 X → 手机 X 应判自回环" }
            val iLoop = SelfLoop.intent(rx = true, vcReq = true, loop = true)
            require(iLoop and MmLink.CAP_VC_REQ == 0 && iLoop and MmLink.CAP_SEND != 0 && iLoop and MmLink.CAP_RECV != 0) { "自回环意图不该带 CAP_VC_REQ：$iLoop" }
            require(!SelfLoop.preferBack(relay = true, vcEff = false)) { "自回环时去重应普通接收优先" }
            // 输入 = 电脑麦克风、目标 = 手机 X：照旧代为变声，回传优先
            require(!SelfLoop.isLoop("pcmic", x, x)) { "电脑麦克风不是自回环" }
            val iPc = SelfLoop.intent(rx = true, vcReq = true, loop = false)
            require(iPc == DeskLink.txIntentOf(rx = true, vc = true) && iPc and MmLink.CAP_VC_REQ != 0) { "电脑麦克风 → 手机应照旧请代为变声：$iPc" }
            require(SelfLoop.preferBack(relay = false, vcEff = true) && SelfLoop.preferBack(relay = false, vcEff = false)) { "电脑本机声源时回传优先" }
            // 输入 = 手机 X、目标 = 手机 Y：不是自回环，代为变声照旧，回传（Y 的变声结果）优先
            require(!SelfLoop.isLoop("phone", x, y) && SelfLoop.vcEffective(true, false) && SelfLoop.preferBack(relay = true, vcEff = true)) { "手机 X → 手机 Y 应照旧代为变声" }
            require(!SelfLoop.isLoop("phone", null, x)) { "没有来源手机时不算自回环" }
            // 去重：普通接收优先模式，同一台手机自己的发送 + 发送会话上的回传各 10 ms 一包，模拟 10 秒：只播放它自己的发送、不持续裁剪
            val pb = DeskPlayout(); val g = RxDedup()
            val own = ShortArray(MmLink.FRAME) { 1000 }; val back = ShortArray(MmLink.FRAME) { -1000 }
            val dst = ShortArray(MmLink.FRAME)
            var ownPlayed = 0; var backPlayed = 0
            for (i in 0 until 1000) {
                val now = i * 10L
                g.noteRx("x", now); pb.write(own); ownPlayed++
                if (g.onBackNormalFirst("x", now) == 0) { pb.write(back); backPlayed++ }
                pb.read(dst, MmLink.FRAME)
            }
            require(backPlayed <= 1 && g.droppedBack >= 998 && pb.trimmedMs < 200) { "普通接收优先：回传应被丢（播放 $backPlayed 包 / 丢 ${g.droppedBack}），裁剪 ${pb.trimmedMs} ms" }
            require(g.onBackNormalFirst("x", 9990 + 1001) == 0) { "手机自己的发送停了约 1 秒后应改播回传" }
            require(g.onBackNormalFirst("y", 0) == 0) { "别的手机不受影响" }
            // 模式切换：回传优先时记的状态在普通接收优先时不再丢手机自己的发送
            val h = RxDedup(); h.onBack("x", 0); h.noteRx("x", 10)
            require(h.onRx("x", 20) == 0) { "切到普通接收优先后不该再丢手机自己的发送" }
            "ok；普通接收优先：播放自己的发送 $ownPlayed 包、丢回传 ${g.droppedBack} 包、裁剪 ${pb.trimmedMs} ms"
        }
        // 12-18：手机节点状态行的音色显示名（声纹音色 ID 换成列表里的名字，找不到显示 ID）
        check("voice-label") {
            val l = listOf("atri48" to "亚托莉", "vp20261216132930" to "我的声音", "x" to "")
            require(VoiceLabel.of(l, "vp20261216132930") == "我的声音" && VoiceLabel.of(l, "atri48") == "亚托莉") { "按 id 找 label 不对" }
            require(VoiceLabel.of(l, "vp1") == "vp1" && VoiceLabel.of(emptyList(), "vp1") == "vp1" && VoiceLabel.of(l, "x") == "x") { "找不到 / label 为空时应显示 id" }
            require(DeskLink.voiceName("no-such-phone", "vp20261216132930") == "vp20261216132930") { "没有这台手机的列表时应显示 id" }
            "ok"
        }
        // 12-18 selfloop：使用引导选「场景 1 手机当电脑麦克风」时关掉「请手机代为变声」，撤销能恢复
        check("guide-scene1") {
            val oldVc = DeskLink.vcReq; val oldKey = DeskLink.inputKey; val oldRx = DeskLink.rxOn; val oldOpen = Guide.open
            try {
                if (DeskLink.rxOn) DeskLink.stopReceive(remember = false)
                DeskLink.setInput("pcmic")
                DeskLink.changeVcReq(true)   // 会自动开接收
                if (DeskLink.rxOn) DeskLink.stopReceive(remember = false)
                Thread.sleep(800)   // 关端口在后台做，等它放开 47310
                Guide.reopen()
                // 12-19：引导场景并入「② 用途」常用组合；先点「电脑麦 → 手机变声 → 电脑当麦克风」（代为变声保持开），再点「手机当电脑麦克风」
                Guide.apply(3); Guide.apply(0)
                require(!DeskLink.vcReq && (Guide.step.contains("代为变声") || Guide.step.contains("change my voice"))) { "场景 1 应关掉代为变声并说明：vcReq=${DeskLink.vcReq} step=${Guide.step}" }
                require(DeskLink.rxOn) { "场景 1 应打开接收" }
                Guide.undoLast()
                require(DeskLink.vcReq && !DeskLink.rxOn && DeskLink.inputKey == "pcmic") { "撤销应退回点场景之前（连点两个场景也是第一次之前）：vcReq=${DeskLink.vcReq} rx=${DeskLink.rxOn} input=${DeskLink.inputKey}" }
                "ok；场景 1 关代为变声、撤销恢复（含连点组合 4→1）"
            } finally {
                if (DeskLink.vcReq != oldVc) DeskLink.changeVcReq(oldVc)
                if (DeskLink.rxOn && !oldRx) DeskLink.stopReceive(remember = false)
                DeskLink.setInput(oldKey)
                if (oldOpen) Guide.reopen() else Guide.open = false
                Thread.sleep(300)
            }
        }
        check("fw-fixlog") {
            val ok = FwCheck.parseFixLog("\uFEFFSTART\t2026-12-17T20:14:05\tuser\tadmin=True\nEXE\tC:\\Program Files\\MicMask\\MicMask.exe\texists=True\nBLOCK\t0\n" +
                "NEW\tTCP\tok\t{abc}\tPrivate, Public\nNEW\tUDP\tok\t{def}\tPrivate, Public\nVERIFY\t2\tC:\\Program Files\\MicMask\\MicMask.exe\nNAMED\t2\nEND\n")
            require(ok.ran && ok.ok && !ok.uac && ok.detail.contains("2/2")) { "成功结果解析不对：$ok" }
            val bad = FwCheck.parseFixLog("START\tx\tu\tadmin=True\nNEW\tTCP\tfail\tAccess is denied.\nNEW\tUDP\tok\t{d}\tAny\nEND\n")
            require(bad.ran && !bad.ok && bad.detail.contains("Access is denied")) { "失败结果解析不对：$bad" }
            val cut = FwCheck.parseFixLog("START\tx\tu\tadmin=True\n")
            require(cut.ran && !cut.ok && cut.detail.contains("没跑完")) { "没跑完的结果解析不对：$cut" }
            val uac = FwCheck.parseFixLog(null)
            require(!uac.ran && uac.uac && !uac.ok) { "没有结果文件应判为 UAC 被取消" }
            val r = FwCheck.parse("NET\tWLAN\tPrivate\nRULE\tTrue\tAllow\tPrivate\t%ProgramFiles%\\MicMask\\MicMask.exe\nRULES-DONE\nNAMED\tTrue\tAllow\tAny\tInbound\tC:\\old\\MicMask.exe\nNAMED\tTrue\tAllow\tAny\tOutbound\tx\n")
            require(r.rules.size == 1 && r.progs == listOf("%ProgramFiles%\\MicMask\\MicMask.exe") && r.named.size == 1 && r.named[0].second == "C:\\old\\MicMask.exe") { "检测输出解析不对：$r" }
            val sc = FwCheck.fixScript("C:\\Program Files\\Mic'Mask\\MicMask.exe", listOf("Private", "Public"), "C:\\T\\micmask-fw-1.txt")
            require(sc.contains("ErrorActionPreference = 'Stop'") && sc.contains("'C:\\Program Files\\Mic''Mask\\MicMask.exe'") && sc.contains("@('Private','Public')") && sc.contains("-Profile (") && !sc.contains("§") && !sc.contains("{{")) { "处理脚本不对" }
            "ok"
        }
        // ---- 12-17 第二轮（离线，纯函数）：检测脚本出错可见 / COM 兜底 / 以管理员核对为准 / 去重 / 只看与手机同网段的网卡
        check("fw-round2") {
            val sc = FwCheck.script("D:\\Program Files\\MicMask\\MicMask.exe")
            require(!sc.contains("SilentlyContinue") && sc.contains("ERR`t") && sc.contains("HNetCfg.FwPolicy2") && sc.contains("ObjectNotFound") && sc.contains("exit ([int]") && !sc.contains("§")) { "检测脚本不对" }
            // dev.68 实测的失败形态：NetSecurity 查规则出错（没有 RULES-DONE），COM 列到了 → 用 COM
            val out = "CTX\tGhost\tadmin=False\tps=5.1\tx64=True\nNET\tWLAN\tPrivate\nNET\ttun0\tPublic\nADDR\tWLAN\t192.168.139.59\t24\nADDR\ttun0\t172.18.0.1\t30\n" +
                "FW\tDomain\tTrue\nFW\tPrivate\tTrue\nFW\tPublic\tTrue\nERR\tcim-rules\tAccess is denied.\tWindows System Error 5,Get-NetFirewallApplicationFilter\tPermissionDenied\n" +
                "CRULE\tTrue\tAllow\tPrivate, Public\tD:\\Program Files\\MicMask\\MicMask.exe\tMicMask\nCOM-DONE\nERRS\t1\t1\nERRX\tAccess is denied.\n"
            val r = FwCheck.parse(out, listOf("192.168.139.150"))
            require(r.src == "com" && r.rulesKnown && r.rules.size == 1 && r.errs.size == 1 && r.errs[0].contains("Access is denied") && r.ctx.contains("admin=False")) { "COM 兜底解析不对：$r" }
            require(FwCheck.relevantNets(r) == setOf("WLAN") && FwCheck.assess(r).isEmpty()) { "tun0（VPN）不和手机同网段，不该报 public：${FwCheck.assess(r)}" }
            require(FwCheck.assess(r.copy(peers = emptyList())).map { it.code } == listOf("public")) { "不知道手机地址时照旧看全部网卡" }
            require(FwCheck.relevantNets(r.copy(peers = listOf("10.0.0.9"))) == null) { "一张都对不上时不筛" }
            val ts = r.copy(nets = listOf(FwCheck.Net("Tailscale", "Public")), addrs = mapOf("Tailscale" to listOf("100.101.1.2/32")), peers = listOf("100.88.7.6"))
            require(FwCheck.relevantNets(ts) == setOf("Tailscale")) { "CGNAT 组网（/32）应算同网段" }
            // 两边都失败：规则不可知
            val dead = FwCheck.parse("NET\tWLAN\tPrivate\nFW\tPrivate\tTrue\nERR\tcim-rules\tx\nERR\tcom-rules\ty\n")
            require(!dead.rulesKnown && dead.errs.size == 2) { "两种查法都出错应判为不可知" }
            // （b）以管理员核对为准
            val none = FwCheck.parse("NET\tWLAN\tPrivate\nNET\ttun0\tPublic\nFW\tPrivate\tTrue\nFW\tPublic\tTrue\nRULES-DONE\n")
            require(FwCheck.assess(none).map { it.code } == listOf("noallow", "public")) { "没规则应报 noallow" }
            val v = FwCheck.AdminVerify(setOf("Private", "Public"), 1L)
            val ov = FwCheck.withAdmin(none, v)
            require(ov.adminVerified && FwCheck.assess(ov).map { it.code } == listOf("public") && FwCheck.fixedFor(ov, listOf("Private", "Public"))) { "提权核对覆盖时应按已放行：$ov" }
            require(!FwCheck.withAdmin(none, FwCheck.AdminVerify(setOf("Private"), 1L)).adminVerified) { "提权核对没覆盖 Public 时不该放行" }
            require(!FwCheck.withAdmin(none, null).adminVerified) { "没有提权核对不该放行" }
            // 12-17 fb405：COM 兜底成功时 cim-* 出错降为 I（可忽略）；其它步骤出错 / COM 没跑完照旧 W
            val q = FwCheck.errLog(1, r) ?: error("有出错应有日志")
            require(!q.first && q.second.contains("已由 COM 接口查到，可忽略") && q.second.contains("Access is denied")) { "COM 兜底成功应降为 I：$q" }
            val gbkErr = FwCheck.parse(out.replace("Access is denied.", "拒绝访问。") + "ERR\tcim-named\t拒绝访问。\tx\tPermissionDenied\n", listOf("192.168.139.150"))
            require(FwCheck.errLog(1, gbkErr)?.first == false) { "多个 cim-* 出错、COM 成功也应降为 I" }
            require(FwCheck.errLog(1, FwCheck.parse(out + "ERR\tfwprofile\tx\ty\tz\n"))?.first == true) { "非规则步骤出错应仍为 W" }
            require(FwCheck.errLog(1, dead)?.first == true && FwCheck.errLog(0, none) == null) { "COM 也失败应为 W；没出错不记" }
            require(FwCheck.script(null).contains("[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding \$false")) { "检测脚本没设 UTF-8 输出" }
            val gbk = java.nio.charset.Charset.forName("GBK")
            require(decodeOut("拒绝访问。".toByteArray(gbk), null) { gbk } == "拒绝访问。" && decodeOut("\uFEFF拒绝访问。".toByteArray(Charsets.UTF_8), null) { gbk } == "拒绝访问。" &&
                decodeOut("ERR\tcim-rules".toByteArray(Charsets.US_ASCII), null) { gbk } == "ERR\tcim-rules") { "输出解码不对（GBK / UTF-8 BOM / ASCII）" }
            require(FwCheck.parse("\uFEFFCTX\tu\tadmin=False\n").ctx.startsWith("u")) { "首行 BOM 没去掉" }
            val blk = none.copy(rules = listOf(FwCheck.Rule(true, "Block", "Any")))
            require(FwCheck.withAdmin(blk, v) == blk) { "看得到阻止规则时不覆盖" }
            val sees = none.copy(rules = listOf(FwCheck.Rule(true, "Allow", "Private")))
            require(FwCheck.withAdmin(sees, v) == sees) { "非提权看得到放行规则时以它为准" }
            var n = 0
            val got = FwCheck.fixAndVerify(listOf("Private", "Public"), sleep = {}, check = { n++; FwCheck.withAdmin(dead, v) }, doFix = { true })
            require(got != null && got.adminVerified && n == 1) { "非提权出错 + 提权核对覆盖：第一次复查就该结束（n=$n）" }
            n = 0
            val bad = FwCheck.fixAndVerify(listOf("Private"), sleep = {}, check = { n++; FwCheck.withAdmin(dead, null) }, doFix = { true })
            require(bad != null && !bad.adminVerified && n == FwCheck.FIX_POLLS) { "都查不到时应复查满 ${FwCheck.FIX_POLLS} 次后警告" }
            // 结果文件：VERIFY2 / DEDUP
            val fl = FwCheck.parseFixLog("START\tx\tGhost\tadmin=True\nEXE\tD:\\M.exe\texists=True\nBLOCK\t0\nNEW\tTCP\tok\t{a}\tPrivate, Public\nNEW\tUDP\tok\t{b}\tPrivate, Public\n" +
                "DEDUP\t10\nVERIFY\t4\tD:\\M.exe\nVERIFY2\t4\tPrivate,Public\t0\nNAMED\t4\nEND\n")
            require(fl.ok && fl.dedup == 10 && fl.verified == setOf("Private", "Public") && fl.verifyBlock == 0 && fl.detail.contains("重复旧规则 10 条") && fl.detail.contains("管理员核对")) { "结果文件解析不对：$fl" }
            val skip = FwCheck.parseFixLog("START\tx\tu\tadmin=True\nNEW\tTCP\tfail\tdenied\nNEW\tUDP\tok\t{b}\tAny\nDEDUP\t0\tskipped\nEND\n")
            require(!skip.ok && skip.dedup == null && skip.verified == null && skip.detail.contains("旧规则保留")) { "新建失败时不该清旧规则：$skip" }
            val fs = FwCheck.fixScript("D:\\M.exe", listOf("Private", "Public"), "C:\\T\\fw.txt")
            require(fs.contains("Get-NetFirewallPortFilter") && fs.contains("-eq '47310'") && fs.contains("if (\$newOk -eq 2)") && fs.contains("VERIFY2") && fs.indexOf("New-NetFirewallRule") < fs.indexOf("\$old | Remove-NetFirewallRule")) { "去重脚本不对（应先建后删、只删端口 47310 的）" }
            "ok"
        }
        // ---- 12-17 fb405（离线，纯函数）：电脑 → 手机走 USB（adb forward）
        check("usb-forward") {
            require(UsbFwd.pickPort(setOf(47320), { it != 47321 }) == 47322 && UsbFwd.pickPort(emptySet(), { true }) == 47320 && UsbFwd.pickPort(emptySet(), { false }) == null &&
                UsbFwd.pickPort(UsbFwd.RANGE.toSet() - 47339, { true }) == 47339) { "forward 端口选择不对" }
            require(UsbFwd.ownForwards("R5CT tcp:47320 tcp:47310\nR5CT tcp:5555 tcp:47310\nX tcp:47321 tcp:8000\nY tcp:47339 tcp:47310\n") == listOf("R5CT" to 47320, "Y" to 47339)) { "forward --list 解析不对（只认本程序端口段 → 47310）" }
            require(UsbFwd.isLocalBusy("error: cannot bind listener: cannot bind to 127.0.0.1:47320: 通常每个套接字地址只允许使用一次。 (10048)") && !UsbFwd.isLocalBusy("error: device offline")) { "本地端口被占识别不对" }
            val t1 = UsbFwd.Target("10ADB", "V2329A", 47320); val t2 = UsbFwd.Target("R5CT", "SM S9180", 47321)
            // 手填 127.0.0.1（用户 22:17 实测：先填 127.0.0.1 被拒、再填 127.0.0.1:47312 被拒绝连接）
            require(UsbFwd.manual("127.0.0.1", 47310, listOf(t1)) == UsbFwd.Manual.ToUsb(t1) && UsbFwd.manual("127.0.0.1", 47312, listOf(t1)) == UsbFwd.Manual.ToUsb(t1) &&
                UsbFwd.manual("localhost", 9999, listOf(t1)) == UsbFwd.Manual.ToUsb(t1)) { "有 USB 手机时 127.0.0.1 应改连 forward" }
            require(UsbFwd.manual("127.0.0.1", 47310, emptyList()) == UsbFwd.Manual.NoUsb && UsbFwd.manual("127.0.0.1", 47312, emptyList()) == UsbFwd.Manual.NoUsb &&
                UsbFwd.manual("127.0.0.1", 5555, emptyList()) == UsbFwd.Manual.Keep) { "没有 USB 手机时 47310 / 备用端口应提示、其它端口照连" }
            require(UsbFwd.manual("127.0.0.1", 47320, listOf(t1)) == UsbFwd.Manual.Keep && UsbFwd.manual("192.168.1.5", 47310, listOf(t1)) == UsbFwd.Manual.Keep &&
                UsbFwd.manual("127.0.0.1", 47310, listOf(t1, t2)) == UsbFwd.Manual.Multi) { "forward 端口 / 非回环 / 多台 USB 判断不对" }
            // 自动连接走哪路：0 WLAN 优先 / 1 USB 优先 / 2 只用 WLAN
            require(UsbFwd.route(0, true, false, 5_000, 47320) == "usb" && UsbFwd.route(0, true, true, 5_000, 47320) == "wlan" && UsbFwd.route(0, true, false, null, 47320) == "wlan" &&
                UsbFwd.route(0, true, false, 70_000, 47320) == "wlan" && UsbFwd.route(0, false, false, null, 47320) == "usb" && UsbFwd.route(0, true, false, 1_000, null) == "wlan" &&
                UsbFwd.route(1, true, true, null, 47320) == "usb" && UsbFwd.route(2, true, false, 1_000, 47320) == "wlan" && UsbFwd.route(2, false, false, null, 47320) == "none" &&
                UsbFwd.route(0, false, false, null, null) == "none") { "WLAN / USB 选路不对" }
            // 已保存设备 ↔ USB 手机
            val id = "0873d604" + "0".repeat(24)
            require(UsbFwd.match(id, "MicMask-V2329A", listOf(t1, t2), emptyMap()) == t1 && UsbFwd.match(id, "MicMask-V2329A", listOf(t1), mapOf("10ADB" to id)) == t1 &&
                UsbFwd.match(id, "MicMask-V2329A", listOf(t1), mapOf("10ADB" to "ffff0000" + "0".repeat(24))) == null &&
                UsbFwd.match(id, "MicMask-V2329A", listOf(t1, t1.copy(serial = "B")), emptyMap()) == null && UsbFwd.match(id, "Pad", listOf(t1), emptyMap()) == null &&
                UsbFwd.match(id, "x", listOf(t2), mapOf("R5CT" to id)) == t2) { "USB 手机关联不对" }
            require(UsbFwd.isNetFail(java.net.NoRouteToHostException("x")) && UsbFwd.isNetFail(com.taocrypt.micmask.link.MmConnectFail(3, 0, "无法到达", null)) &&
                !UsbFwd.isNetFail(com.taocrypt.micmask.link.MmConnectFail(4, 1, "握手超时", null)) && !UsbFwd.isNetFail(IllegalStateException("x"))) { "WLAN 网络失败分类不对" }
            var n = 0
            UsbFwd.logOnce("st", 1000) { n++ }; UsbFwd.logOnce("st", 20_000) { n++ }; UsbFwd.logOnce("st", 31_001) { n++ }; UsbFwd.logOnce("st2", 31_002) { n++ }
            require(n == 3) { "30 秒内同一原因只记一次不对：$n" }
            "ok；端口选择 / 遗留清理解析 / 手填 127.0.0.1 改写 / WLAN↔USB 选路 10 组 / 设备关联 / 日志限频"
        }
        check("adb-portbusy") {
            val e = "adb.exe: error: cannot bind listener: Address already in use"
            require(DeskAdb.isPhonePortBusy(e) && DeskAdb.isPhonePortBusy("error: cannot bind listener: EADDRINUSE") && !DeskAdb.isPhonePortBusy("error: device unauthorized") && !DeskAdb.isPhonePortBusy("cannot bind listener: Permission denied")) { "端口被占识别不对" }
            require(DeskAdb.phoneAddr(47310) == "127.0.0.1" && DeskAdb.phoneAddr(47312) == "127.0.0.1:47312" && DeskAdb.ALT_PORTS.first() == 47312 && 47310 !in DeskAdb.ALT_PORTS) { "备用端口不对" }
            require(DeskAdb.hasReverseOnPhone("UsbFfs tcp:47312 tcp:47310\n", 47312) && !DeskAdb.hasReverseOnPhone("UsbFfs tcp:47312 tcp:47310\n", 47310)) { "按手机端口识别映射不对" }
            require(DeskAdb.phonePort("no-such-serial") == 47310) { "没映射过的设备应是默认端口" }
            "ok"
        }
        check("autostart-relaunch") {
            require(AutoStart.command("C:\\Program Files\\MicMask\\MicMask.exe") == "\"C:\\Program Files\\MicMask\\MicMask.exe\" --tray") { "启动项命令不对" }
            val q = WinProc.quote(AutoStart.command("C:\\Program Files\\MicMask\\MicMask.exe"))
            require(q == "\"\\\"C:\\Program Files\\MicMask\\MicMask.exe\\\" --tray\"") { "reg /d 参数加引号不对：$q" }
            val ps = Relaunch.script(1234, "D:\\it's\\MicMask.exe", "--after-update")
            require(ps.contains("Wait-Process -Id 1234") && ps.contains("'D:\\it''s\\MicMask.exe'") && ps.contains("-ArgumentList '--after-update'")) { "重新打开脚本不对：$ps" }
            require(CrashFiles.isOurs("java_command: com.taocrypt.micmask.desktop.MainKt") && !CrashFiles.isOurs("java_command: org.other.Main")) { "hs_err 归属判断不对" }
            "启动项：${if (AutoStart.supported) AutoStart.exe else "（非安装版，不提供）"}"
        }
        // ---- 12-09 电脑端优化第二批（纯函数，不调 tr）
        check("hotkey-parse") {
            val c = Hotkeys.parse("Ctrl+Alt+M")
            require(c == Hotkeys.Combo(Hotkeys.MOD_CTRL or Hotkeys.MOD_ALT, 0x4D) && Hotkeys.format(c) == "Ctrl+Alt+M") { "Ctrl+Alt+M 解析不对：$c" }
            require(Hotkeys.parse("f9") == Hotkeys.Combo(0, 0x78) && Hotkeys.format(Hotkeys.Combo(0, 0x78)) == "F9") { "F9 不对" }
            require(Hotkeys.parse("shift + win + 7")?.let { Hotkeys.format(it) } == "Shift+Win+7") { "Shift+Win+7 不对" }
            require(Hotkeys.parse("M") == null && Hotkeys.parse("Ctrl+F13") == null && Hotkeys.parse("Hyper+A") == null && Hotkeys.parse("") == null) { "非法组合没拒绝" }
            require(Hotkeys.fromAwt(java.awt.event.KeyEvent.VK_P, true, false, true, false) == Hotkeys.Combo(Hotkeys.MOD_CTRL or Hotkeys.MOD_SHIFT, 0x50)) { "AWT 键码转换不对" }
            require(Hotkeys.fromAwt(java.awt.event.KeyEvent.VK_F8, false, false, false, false) == Hotkeys.Combo(0, 0x77)) { "F8 单独应可用" }
            require(Hotkeys.fromAwt(java.awt.event.KeyEvent.VK_CONTROL, true, false, false, false) == null && Hotkeys.fromAwt(java.awt.event.KeyEvent.VK_A, false, false, false, false) == null) { "只按修饰键 / 字母不带修饰键应继续等" }
            "ok"
        }
        check("tray-level-notify") {
            require(TrayLevel.of(false, false, false, false, false, false) == TrayLevel.IDLE) { "空闲" }
            require(TrayLevel.of(true, false, false, false, false, false) == TrayLevel.WAIT && TrayLevel.of(false, false, true, true, false, false) == TrayLevel.WAIT) { "等待 / 连接中" }
            require(TrayLevel.of(true, true, false, false, false, false) == TrayLevel.ACTIVE && TrayLevel.of(false, false, true, false, false, false) == TrayLevel.ACTIVE) { "收发中" }
            require(TrayLevel.of(true, true, true, false, false, true) == TrayLevel.ERROR && TrayLevel.of(false, false, false, false, true, false) == TrayLevel.ERROR) { "静音 / 出错应为红" }
            val th = Throttle(60_000)
            require(th.allow("rx-drop", 0) && !th.allow("rx-drop", 59_999) && th.allow("tx-drop", 10) && th.allow("rx-drop", 60_000)) { "同类 1 分钟合并不对" }
            "ok"
        }
        check("latency-mode-advice") {
            require(DeskPlayout.bounds(1, false) == DeskPlayout.Bounds(30, 150, 60) && DeskPlayout.bounds(1, true) == DeskPlayout.Bounds(60, 250, 100)) { "平衡档应与以前一致" }
            require(DeskPlayout.bounds(0, false).lo < 30 && DeskPlayout.bounds(2, false).lo > 30 && DeskPlayout.bounds(2, true).hi >= 250) { "延迟优先 / 稳定优先范围不对" }
            val pb = DeskPlayout(); pb.mode = 0; val lo0 = pb.targetMs(); pb.mode = 2; val lo2 = pb.targetMs()
            require(lo0 == 20 && lo2 == 60) { "模式没作用到目标水位：$lo0 / $lo2" }
            require(LatencyAdvice.rxEstimate(60, 30, 20) == 100 && LatencyAdvice.rxEstimate(60, 30, null) == 90) { "端到端估算不对" }
            require(LatencyAdvice.advise(LatencyAdvice.In()) == listOf("none")) { "没有会话应为 none" }
            require(LatencyAdvice.advise(LatencyAdvice.In(rxBufMs = 40, jitterMs = 3f, lossPct = 0f, rttMs = 8, tcp = false, underruns = 0)) == listOf("ok")) { "好网络应为 ok" }
            val bad = LatencyAdvice.advise(LatencyAdvice.In(rxBufMs = 180, jitterMs = 35f, lossPct = 5f, rttMs = 120, tcp = true, underruns = 9, mode = 0, vcInferMs = 200, vcThermal = 3))
            require(listOf("tcp", "jitter", "loss", "rtt", "underrun", "vc_slow", "vc_hot").all { it in bad }) { "差网络建议不全：$bad" }
            "ok"
        }
        check("vc-stat-level") {
            fun v(st: Int = com.taocrypt.micmask.link.MmVcStat.RUNNING, inf: Int = 60, t: Int = 350, th: Int = 0) = com.taocrypt.micmask.link.MmVcStat(st, 80, t, inf, 40, "x", th)
            require(VcInfo.level(v()) == 0 && VcInfo.level(v(inf = 160)) == 1 && VcInfo.level(v(th = 1)) == 1 && VcInfo.level(v(t = 430)) == 1) { "黄色判断不对" }
            require(VcInfo.level(v(st = com.taocrypt.micmask.link.MmVcStat.FAILED)) == 2 && VcInfo.level(v(th = 2)) == 2 && VcInfo.level(v(inf = 300)) == 2 && VcInfo.level(v(t = -2000)) == 0) { "红色 / 未知温度判断不对" }
            "ok"
        }
        check("fw-parse") {
            val out = "NET\tWLAN\tPublic\r\nNET\t以太网\t1\r\nFW\tDomain\tTrue\r\nFW\tPrivate\tTrue\r\nFW\tPublic\tTrue\r\nRULE\tTrue\tBlock\tPublic\r\nRULE\tTrue\tAllow\tPrivate\r\nRULES-DONE\r\n"
            val r = FwCheck.parse(out)
            require(r.nets == listOf(FwCheck.Net("WLAN", "Public"), FwCheck.Net("以太网", "Private")) && r.rulesKnown && r.rules.size == 2) { "解析不对：$r" }
            val iss = FwCheck.assess(r).map { it.code }
            require(iss == listOf("block", "noallow", "public")) { "评估不对：$iss" }
            val ok = FwCheck.assess(FwCheck.parse("NET\tWLAN\tPrivate\nFW\tPrivate\tTrue\nRULE\tTrue\tAllow\tDomain, Private\nRULES-DONE\n"))
            require(ok.isEmpty()) { "专用网络 + 放行规则应无问题：$ok" }
            require(FwCheck.assess(FwCheck.parse("NET\tWLAN\tPublic\nFW\tPublic\tFalse\nRULES-DONE\n")).isEmpty()) { "防火墙关着不应报问题" }
            require(FwCheck.assess(FwCheck.parse("NET\tWLAN\tPrivate\nFW\tPrivate\tTrue\nRULE\tTrue\tAllow\tAny\nRULES-DONE\n")).isEmpty()) { "Any 规则应覆盖" }
            require(FwCheck.script("C:\\it's\\MicMask.exe").contains("'C:\\it''s\\MicMask.exe'") && FwCheck.fixScript("D:\\M.exe", listOf("Private", "Public"), "C:\\T\\fw.txt").contains("@('Private','Public')")) { "脚本引号 / 配置文件不对" }
            "ok"
        }
        check("usb-same-device") {
            val id = "0123456789abcdef0123456789abcdef"
            require(UsbRule.sameDevice(id, id, "127.0.0.1", "127.0.0.1", 3)) { "按设备 ID 应认" }
            require(UsbRule.sameDevice(null, id, "127.0.0.1", "127.0.0.1", 1) && UsbRule.sameDevice(null, id, "127.0.0.1", "127.0.0.1", 0)) { "单台 USB 应按 127.0.0.1 认" }
            require(!UsbRule.sameDevice(null, id, "127.0.0.1", "127.0.0.1", 2)) { "多台 USB 不应按 127.0.0.1 认" }
            require(UsbRule.sameDevice(null, id, "192.168.1.9", "192.168.1.9", 2) && !UsbRule.sameDevice(null, id, "192.168.1.9", "192.168.1.8", 0)) { "局域网按地址认不对" }
            require(!UsbRule.sameDevice("ffff0000", id, "192.168.1.9", "192.168.1.8", 0)) { "ID 不同、地址不同不应认" }
            "ok"
        }
        check("dev-name-monclash") {
            require(DevName.same("CABLE Input (VB-Audio Virtual Cable)", "cable input (vb-audio virtual cable)") && !DevName.same("", "") && !DevName.same("Speakers", "Speakers (Realtek)")) { "同名判断不对" }
            require(DevName.same("Speakers (Realtek(R) Audio)", "Speakers (Realtek(R) Audio) 2nd")) { "截短名（≥24 字）应认同一台" }
            require(DevName.monClash(true, "", "", null) && DevName.monClash(true, "", "CABLE Input (VB-Audio Virtual Cable)", "CABLE Input (VB-Audio Virtual Cable)")) { "耳返系统默认 = CABLE 时应冲突" }
            require(!DevName.monClash(true, "", "CABLE Input (VB-Audio Virtual Cable)", "Speakers (Realtek(R) Audio)") && !DevName.monClash(false, "", "", null)) { "不该冲突的冲突了" }
            require(DevName.monClash(true, "Speakers (Realtek(R) Audio)", "", "Speakers (Realtek(R) Audio)")) { "播放到系统默认 = 耳返设备时应冲突" }
            val ep = EndpointList.parse("0\tSpeakers (Realtek(R) Audio)\n1\tCABLE Input (VB-Audio Virtual Cable)\n\nbad\n")
            require(ep.size == 2 && EndpointList.defaultOf("0\tA\n1\tB\n") == "B" && EndpointList.defaultOf("0\tA\n") == null) { "mm_list_endpoints 解析不对：$ep" }
            "ok"
        }
        check("settings-backup") {
            val all = mapOf("beacon_iid" to "IID", "link_code" to "123456", "link_dev_id" to "abc", "in_key" to "pcmic", "lang" to "2", "win_x" to "5",
                "saved_devs" to "[{\"id\":\"a\",\"name\":\"P\",\"code\":\"dpapi:xx\"}]")
            val f = SettingsBackup.filter(all)
            require(f.keys == setOf("in_key", "lang", "saved_devs") && !f.getValue("saved_devs").contains("dpapi")) { "备份内容不对：$f" }
            require(SettingsBackup.parse(mapOf("beacon_iid" to "X", "lang" to "1", "micmask_desktop_backup" to "1")) == mapOf("lang" to "1")) { "恢复白名单不对" }
            val m = SettingsBackup.mergeSaved("[{\"id\":\"a\",\"code\":\"dpapi:LOCAL\"},{\"id\":\"b\",\"code\":\"\"}]", "[{\"id\":\"a\",\"name\":\"New\",\"code\":\"\"},{\"id\":\"c\",\"code\":\"\"}]")
            val a = org.json.JSONArray(m)
            require(a.length() == 3 && a.getJSONObject(0).getString("name") == "New" && a.getJSONObject(0).getString("code") == "dpapi:LOCAL") { "合并已保存设备不对：$m" }
            "ok"
        }
        check("code-store") {
            require(CodeStore.decode("123456") == "123456" && CodeStore.decode("") == "" && CodeStore.isPlain("123456") && !CodeStore.isPlain("dpapi:AAAA")) { "旧明文兼容不对" }
            val fake = CodeStore.encode("654321") { it.reversedArray() }
            require(fake.startsWith("dpapi:") && CodeStore.decode(fake) { it.reversedArray() } == "654321" && CodeStore.decode(fake) { null } == "" && CodeStore.decode("dpapi:@@@") == "") { "加解密包装不对" }
            require(CodeStore.encode("111222") { null } == "111222") { "DPAPI 不可用时应退回明文" }
            val real = CodeStore.encode("987654")
            require(CodeStore.decode(real) == "987654") { "本机往返失败" }
            "本机 DPAPI ${if (real.startsWith("dpapi:")) "可用（已加密）" else "不可用（明文）"}"
        }
        check("export-name") {
            require(DeskLog.exportBase("连不上", "手机扫不到") == "【连不上】手机扫不到" && DeskLog.exportBase("", "a/b") == "a b" && DeskLog.exportBase("瞎写", "") == null) { "文件名不对" }
            require(DeskLog.exportBase("卡顿", "")?.startsWith("【卡顿】micmask-desktop-logs-") == true) { "只有类型时文件名不对" }
            val (d1, d23, d4) = KnownFolder.guidParts(KnownFolder.DESKTOP)
            require(d1 == 0xB4BFCC3A.toInt() && d23.first == 0xDB2C.toShort() && d23.second == 0x424C.toShort() && d4[0] == 0xB0.toByte() && d4[7] == 0x41.toByte()) { "FOLDERID_Desktop 解析不对" }
            "桌面：${KnownFolder.desktop()?.path ?: "（Shell 没给，用旧写法）"} → 导出目录 ${DeskLog.exportDir().path}"
        }
        check("beacon-slot") {
            val c = org.json.JSONObject("""{"slots":[{"id":1,"position":"about","title":"A","weight":1,"priority":0},{"id":2,"position":"about","title":"B","weight":3,"priority":5},{"id":3,"position":"about","title":"C","weight":1,"priority":5},{"id":4,"position":"home_bottom","title":"D","platforms":["android"]},{"id":5,"position":"home_bottom","title":"E","plat":"windows,android"}]}""")
            val ss = DeskBeacon.slots(c)
            require(ss.map { it.id } == listOf(1L, 2L, 3L, 5L)) { "平台过滤不对：${ss.map { it.id }}" }
            val ab = ss.filter { it.position == "about" }
            require(DeskBeacon.pick(ab, 0.0)?.id == 2L && DeskBeacon.pick(ab, 0.99)?.id == 3L) { "优先级/权重挑选不对" }
            "ok（平台过滤、优先级 + 权重）"
        }
        check("msi-error-text") { require(Updater.msiError(1638).contains("另一版本")); "ok" }
        check("audio-enum") {
            val ins = AudioIO.inputs(); val outs = AudioIO.outputs()
            "out=${outs.size} in=${ins.size} cable=${AudioIO.hasCable()} 录音设备：" + ins.joinToString(" | ") { AudioIO.label(it, ins, true) }
        }
        check("win-endpoints-parse") {
            val m = WinEndpoints.parse(REG_SAMPLE)
            val mic = m["microphone (realtek(r) audio)"]; val bt = m["headset (airpods pro hands-free)"]; val usb = m["microphone (usb audio device)"]
            require(mic?.kind == AudioIO.Kind.BUILTIN && bt?.kind == AudioIO.Kind.BLUETOOTH && usb?.kind == AudioIO.Kind.USB) { "类型识别不对：$m" }
            require(usb.isDefault && !mic.isDefault) { "默认设备识别不对：$m" }
            val real = WinEndpoints.capture()
            "样例 ok；本机注册表录音端点 ${real.size} 个" + (if (real.isNotEmpty()) "：" + real.values.joinToString { "${it.name}[${it.kind}${if (it.isDefault) ",默认" else ""}]" } else "")
        }
        check("win-endpoints-api") {
            // 12-12：读端点属性改用进程内注册表 API（不再 reg query /s 递归扫全部历史设备）。纯函数部分各平台都测
            require(WinReg.dword(byteArrayOf(1, 0, 0, 0)) == 1L && WinReg.dword(byteArrayOf(0x10, 0, 0, 0)) == 16L && WinReg.dword(byteArrayOf(1)) == null) { "dword 换算不对" }
            require(WinReg.sz("Microphone\u0000".toByteArray(Charsets.UTF_16LE)) == "Microphone") { "REG_SZ 换算不对" }
            require(WinReg.hex(byteArrayOf(0xE8.toByte(), 0x07, 0x0B, 0)) == "E8070B00") { "REG_BINARY 换算不对" }
            val raws = WinEndpoints.parseRaw(REG_SAMPLE)
            require(raws.size == 4 && raws.count { it.state == 1L } == 3) { "parseRaw 设备键数不对：${raws.size}" }
            require(WinEndpoints.assemble(raws) == WinEndpoints.parse(REG_SAMPLE)) { "assemble 与 parse 不一致" }
            // 历史设备（DeviceState ≠ 1）即使有属性也不出现
            val ghost = WinEndpoints.Raw("{ghost}").apply { state = 4; desc = "Microphone"; iface = "Old USB Mic" }
            require(WinEndpoints.assemble(raws + ghost).size == 3) { "拔掉过的设备不该出现" }
            if (!isWin()) "纯函数 ok；非 Windows，跳过注册表 API 实读"
            else "纯函数 ok；" + WinEndpoints.selfTestBoth("Capture") + "；" + WinEndpoints.selfTestBoth("Render")
        }
        check("capture-backlog") {
            val fb = 960
            require(AudioIO.backlogSkip(fb * 5, fb, fb * 6, fb * 2) == 0)
            val k = AudioIO.backlogSkip(fb * 10, fb, fb * 6, fb * 2)
            require(k == fb * 8) { "k=$k" }
            "积压 100 ms → 丢 80 ms 留 20 ms"
        }
        check("playout-drift") { playoutDrift() }
        check("tx-drift") {
            val d = TxDrift(); val silent = ShortArray(480)
            var drops = 0
            for (sec in 0 until 20) {
                val st = com.taocrypt.micmask.link.MmStats(5, 1f, 0f, if (sec < 5) 40 else 40 + sec * 20, 0)
                repeat(100) { if (d.drop(silent, st)) drops++ }
            }
            require(drops in 20..100) { "drops=$drops" }
            "手机缓冲持续上涨时 20 秒追 $drops 帧"
        }
        check("log-export") {
            DeskLog.start()
            DeskLink.addLog("自测：配对码 ${DeskLink.code} 不应出现在日志里")
            Thread.sleep(800)
            val f = File(System.getProperty("java.io.tmpdir"), DeskLog.defaultExportName())
            DeskLog.exportZip(f)
            val names = ArrayList<String>(); val all = StringBuilder()
            java.util.zip.ZipInputStream(f.inputStream()).use { z -> while (true) { val e = z.nextEntry ?: break; names += e.name; all.append(z.readBytes().toString(Charsets.UTF_8)) } }
            require("system-info.txt" in names && names.any { it.startsWith("logs/") }) { "zip 内容 $names" }
            require(!all.contains(DeskLink.code)) { "导出内容里有配对码" }
            require(all.contains("不应出现在日志里")) { "日志没写进文件" }
            "zip ${f.length() / 1024} KB：$names；配对码已脱敏；日志目录 ${DeskLog.dir}"
        }
        check("local-addrs") { Discovery.addrs().joinToString { "${it.ip.hostAddress}(${it.ifName}${if (it.vpn) ",虚拟" else ""})" }.ifEmpty { "无" } }
        check("codec-follow") { codecFollow() }
        // 协议修订 2（12-09，电脑端）：A11 / E8 / B9a / B9b
        check("mix-math") { mixMath() }
        check("playout-stereo") { playoutStereo() }
        check("codec-split") { codecSplit() }
        check("voice-ctl") { voiceCtl() }
        check("voice-ctl-old") { voiceCtlOld() }
        check("multi-rx") { multiRx() }
        check("stereo-loop") { stereoLoop() }
        check("stereo-old-peer") { stereoOldPeer() }
        check("opus-bench") {
            val enc = com.taocrypt.micmask.link.MmOpusEncoder(); val dec = com.taocrypt.micmask.link.MmOpusDecoder()
            val f = ShortArray(MmLink.FRAME) { (6000 * Math.sin(it / 7.0)).toInt().toShort() }
            repeat(300) { dec.decode(enc.encode(f)) }
            val t = System.nanoTime(); repeat(500) { dec.decode(enc.encode(f)) }
            val us = (System.nanoTime() - t) / 500 / 1000
            "编码+解码 ${us} µs/帧（10 ms 帧，占单核 ${"%.1f".format(us / 100.0)}%）"
        }
        check("native-audio") { nativeAudio() }
        check("native-fallback") { nativeFallback() }
        check("app-capture") { appCapture() }
        check("downmix") {
            // 立体声只有左声道有声：旧做法平均成一半（−6 dB），新做法取有信号的声道
            val st = ByteArray(480 * 4); for (i in 0 until 480) { val v = 10000; st[i * 4] = v.toByte(); st[i * 4 + 1] = (v shr 8).toByte() }
            val o = ShortArray(480); AudioIO.downmix(st, 2, o, 480)
            require(o[10].toInt() == 10000) { "单边立体声下混后 ${o[10]}（期望 10000）" }
            // 8 声道（Voicemeeter VAIO）只有前两个声道有相同信号
            val m8 = ByteArray(480 * 16); for (i in 0 until 480) for (c in 0 until 2) { val v = 8000; m8[(i * 8 + c) * 2] = v.toByte(); m8[(i * 8 + c) * 2 + 1] = (v shr 8).toByte() }
            AudioIO.downmix(m8, 8, o, 480)
            require(o[10].toInt() == 8000) { "8 声道下混后 ${o[10]}（期望 8000，旧做法 2000）" }
            "单边立体声 10000→10000；8 声道（2 声道有声）8000→8000"
        }
        check("gain-agc-limiter") { gainTest() }
        check("playout-tcp") {
            val pb = DeskPlayout(); pb.jitterMs = 5f
            val u = pb.targetMs(); pb.tcp = true; val t = pb.targetMs()
            require(u == 30 && t == 60) { "UDP 目标 $u / TCP 目标 $t" }
            // TCP 突发：每 120 ms 来一批 12 帧
            val f = ShortArray(480) { 500 }; val o = ShortArray(480)
            for (i in 0 until 60) { repeat(12) { pb.write(f) }; Thread.sleep(120) }
            "UDP 目标 $u ms、TCP 目标 $t ms；TCP 每 120 ms 一批时目标 ${pb.targetMs()} ms（最大到达间隔 ${pb.peakGapMs()} ms）".also { pb.read(o, 480) }
        }
        check("playout-wifi-spike") {
            // win-alpha.9 草稿：12-09 实测 Wi-Fi 每 30–60 s 一次尖峰。平衡看 60 s 第二大、稳定看最大、延迟优先只看 10 s
            val ring = IntArray(DeskPlayout.GAP_SEC) { 20 }
            ring[5] = 460; ring[45] = 180
            val now = 50L
            val bal = DeskPlayout.spikeMs(ring, now, 1); val st = DeskPlayout.spikeMs(ring, now, 2); val lo = DeskPlayout.spikeMs(ring, now, 0)
            require(bal == 180 && st == 460 && lo == 180) { "平衡 $bal / 稳定 $st / 延迟优先 $lo" }
            val lo2 = DeskPlayout.spikeMs(ring, 59L, 0)
            require(lo2 == 20) { "延迟优先 10 s 窗口外的尖峰不该算：$lo2" }
            require(DeskPlayout.boostHoldSec(0) == 30 && DeskPlayout.boostHoldSec(1) == 60) { "补偿回落等待" }
            "平衡 $bal ms · 稳定 $st ms · 延迟优先 $lo→$lo2 ms"
        }
        check("link-uri-qr") {
            val l = LinkUri.Link(listOf("192.168.31.253", "10.126.126.1"), 47310, "123456", "00112233445566778899aabbccddeeff", "我的 PC & 电脑")
            val u = LinkUri.build(l)
            val p2 = LinkUri.parse("请扫码 $u 谢谢") ?: error("解析失败：$u")
            require(p2 == l) { "往返不一致：$p2" }
            require(LinkUri.parse("micmask://link?h=1.2.3.4%2C5.6.7.8&p=1&n=a+b")?.let { it.hosts.size == 2 && it.port == 1 && it.name == "a b" } == true) { "兼容写法解析不对" }
            require(LinkUri.parse("http://x") == null && LinkUri.parse("micmask://link?p=1") == null) { "非法链接没拒绝" }
            val q = LinkUri.qr(u)
            // 二维码用的精简链接：手机端同一解析（MmPairUri.parse）必须认，地址/端口/配对码不变
            val cq = LinkUri.buildQr(l)
            val pq = com.taocrypt.micmask.link.MmPairUri.parse(cq) ?: error("精简链接手机端解析失败：$cq")
            require(pq.hosts == l.hosts && pq.port == l.port && pq.code == l.code) { "精简链接解析不一致：$pq" }
            require(LinkUri.buildQr(LinkUri.Link(listOf("192.168.139.150", "10.144.144.5"), 47310, "012345", "x", "y")) == "micmask://link?h=192.168.139.150,10.144.144.5&c=012345") { "精简规则与手机端不一致" }
            require(LinkUri.buildQr(LinkUri.Link(listOf("1.1.1.1", "fe80::1", "2.2.2.2", "3.3.3.3", "4.4.4.4", "5.5.5.5"), 47310, "012345", "", "")).substringAfter("h=").substringBefore("&").split(",").size == 4) { "应只写最多 4 个 IPv4" }
            val cq2 = LinkUri.buildQr(l.copy(port = 50000))
            require(com.taocrypt.micmask.link.MmPairUri.parse(cq2)?.port == 50000) { "非默认端口丢了：$cq2" }
            val qq = LinkUri.qr(cq); val k = LinkUri.logoModules(qq.size)
            val frac = k * k / (qq.size * qq.size).toFloat()
            require(frac < 0.10f && (qq.size - k) % 2 == 0) { "logo 遮挡 ${"%.1f".format(frac * 100)}% 太大或没居中" }
            "完整 ${u.length} 字符 → ${q.size}×${q.size}（M 级，旧）；二维码用 $cq（${cq.length} 字符）→ ${qq.size}×${qq.size}（H 级），logo ${k}×$k 模块占 ${"%.1f".format(frac * 100)}%"
        }
        // 12-17 第二轮：传音页宽屏瀑布式双栏（纯函数）
        check("masonry") {
            // 左 tx 300 + targets 200 = 500；右 rx 400；耳返 100、VB-CABLE 500 → VB-CABLE 放左（1000 vs 500）还是 右（500 vs 1000）…… 最优：耳返 + CABLE 都放右？500 vs 1000；CABLE 左、耳返右 1000 vs 500；耳返左、CABLE 右 600 vs 900 → 差 300 最小
            require(Masonry.assign(listOf(0, 0, 1, -1, -1), listOf(300, 200, 400, 100, 500)) == listOf(0, 0, 1, 0, 1)) { "选栏不对" }
            // 用户截图的情形：左栏短、右栏长 → VB-CABLE 卡移到左栏
            require(Masonry.assign(listOf(0, 0, 1, -1, -1), listOf(260, 160, 520, 0, 380)) == listOf(0, 0, 1, 1, 0)) { "左栏短时 VB-CABLE 应并入左栏：${Masonry.assign(listOf(0, 0, 1, -1, -1), listOf(260, 160, 520, 0, 380))}" }
            // 一样差时保持原排法（可选卡在右栏）
            require(Masonry.assign(listOf(0, 1, -1), listOf(100, 100, 0)) == listOf(0, 1, 1)) { "平局应保持原排法" }
            // 防抖：新排法只好一点点时不换栏
            val prev = listOf(0, 0, 1, 1, 1)
            require(Masonry.assign(listOf(0, 0, 1, -1, -1), listOf(300, 200, 300, 100, 120), prev, 48) == prev) { "差别小于防抖阈值时不该换栏" }
            require(Masonry.assign(listOf(0, 0, 1, -1, -1), listOf(300, 200, 400, 100, 500), prev, 48) == listOf(0, 0, 1, 0, 1)) { "差别大时应换栏" }
            "ok"
        }
        check("force-update") { forceUpdateTest() }
        check("beacon-feedback") { feedbackTest() }
        check("beacon") { beaconTest() }
        check("beacon-sponsor") { sponsorTest() }
        check("beacon-essential") { essentialTest() }
        check("consent-offline") { consentOfflineTest(File(outFile).absoluteFile.parentFile ?: File(".")) }
        check("duplex-reuse") { duplexReuse() }
        check("auto-takeover") { autoTakeover() }
        check("relay-loop") { relayLoop() }
        check("self-loop-vc") { selfLoopVc() }
        // alpha.6 之后：「播放到」与「输入通道」是同一根虚拟线两端时提示（原声会被录回去、与变声软件输出混在一起）
        check("cable-clash") {
            val ins = listOf("Microphone (Realtek(R) Audio)", "CABLE Output (VB-Audio Virtual Cable)", "CABLE-A Output (VB-Audio Cable A)")
            val play = "CABLE Input (VB-Audio Virtual Cable)"
            require(DeskLink.cableClash("dev:CABLE Output (VB-Audio Virtual Cable)", play, ins) == "CABLE Output (VB-Audio Virtual Cable)") { "同一根线没提示" }
            require(DeskLink.cableClash("dev:CABLE-A Output (VB-Audio Cable A)", play, ins) == null) { "两根线误报" }
            require(DeskLink.cableClash("app:rvc.exe", play, ins) == null && DeskLink.cableClash("phone", play, ins) == null) { "按应用抓 / 手机麦克风误报" }
            require(DeskLink.cableClash("dev:CABLE Output (VB-Audio Virtual Cable)", "", ins) == null) { "接收没开时误报" }
            "ok"
        }
        // 0.1.0-alpha.6：共享 MmNet 按网卡显示名认隧道；请手机代为变声的意图位；耳返选路；声音设备参考图
        check("kind-of-tunnel") {
            val nm = com.taocrypt.micmask.link.MmNet
            require(nm.kindOf("eth5", "10.126.126.3", "EasyTier") == ("vpn" to "EasyTier")) { "EasyTier 显示名没认出：${nm.kindOf("eth5", "10.126.126.3", "EasyTier")}" }
            require(nm.kindOf("eth7", "10.147.17.5", "ZeroTier Virtual Port") == ("vpn" to "ZeroTier")) { "ZeroTier 没认出" }
            require(nm.kindOf("net3", "10.0.0.2", "WireGuard Tunnel") == ("vpn" to "WireGuard")) { "WireGuard 没认出" }
            require(nm.kindOf("eth9", "10.6.0.2", "Wintun Userspace Tunnel").first == "vpn") { "Wintun 没认出" }
            require(nm.kindOf("ppp0", "10.9.0.2", "", p2p = true).first == "vpn" && nm.kindOf("eth0", "10.9.0.2", "", p2p = true).first == "vpn") { "点对点接口没算隧道" }
            require(nm.kindOf("eth0", "192.168.1.5", "Intel(R) Ethernet").first == "ethernet") { "普通以太网误判：${nm.kindOf("eth0", "192.168.1.5", "Intel(R) Ethernet")}" }
            "ok"
        }
        check("vc-req-intent") {
            val i0 = DeskLink.txIntentOf(rx = false, vc = false); val i1 = DeskLink.txIntentOf(rx = false, vc = true); val i2 = DeskLink.txIntentOf(rx = true, vc = false)
            require(i1 and MmLink.CAP_VC_REQ != 0 && i1 and MmLink.CAP_RECV != 0 && i1 and MmLink.CAP_SEND != 0) { "代为变声意图缺位：$i1" }
            require(i0 == MmLink.CAP_SEND && i2 and MmLink.CAP_VC_REQ == 0 && i2 and MmLink.CAP_RECV != 0) { "意图不对：$i0 / $i2" }
            "send=$i0 vcReq=$i1 duplex=$i2"
        }
        check("monitor-route") {
            val c = listOf(
                DeskLink.monPick(rx = true, tx = false, vc = false, mode = 0, processed = false) to "rx",
                DeskLink.monPick(rx = false, tx = true, vc = false, mode = 0, processed = false) to "tx",
                DeskLink.monPick(rx = true, tx = true, vc = false, mode = 0, processed = true) to "tx",
                DeskLink.monPick(rx = true, tx = true, vc = false, mode = 0, processed = false) to "rx",
                DeskLink.monPick(rx = true, tx = true, vc = true, mode = 0, processed = true) to "rx",
                DeskLink.monPick(rx = true, tx = true, vc = false, mode = 2, processed = false) to "tx",
                DeskLink.monPick(rx = false, tx = false, vc = false, mode = 0, processed = false) to "")
            c.forEachIndexed { i, (got, want) -> require(got == want) { "第 $i 种情况耳返选 $got，应为 $want" } }
            "${c.size} 种情况 ok"
        }
        check("device-graph") {
            val ins = listOf("CABLE Output (VB-Audio Virtual Cable)", "麦克风 (Realtek(R) Audio)")
            require(DeskGraph.captureSideOf("CABLE Input (VB-Audio Virtual Cable)", ins) == "CABLE Output (VB-Audio Virtual Cable)") { "VB-CABLE 对应端没找到" }
            val loop = DeskGraph.model("CABLE Input (VB-Audio Virtual Cable)", ins, "dev:CABLE Output (VB-Audio Virtual Cable)", "CABLE Output", emptyList())
            require(loop.warnings.isNotEmpty()) { "回环没提示" }
            val ok = DeskGraph.model("CABLE Input (VB-Audio Virtual Cable)", ins, "app:rvc.exe", "应用：RVC", listOf("RVC"))
            require(ok.warnings.isEmpty() && ok.playToCapture.startsWith("CABLE Output")) { "带节点的图不对：${ok.warnings}" }
            "ok"
        }
        check("tailscale-plugin") {
            require(DeskTailscale.hostName("MicMask-PC-GHOST") == "micmask-pc-ghost") { "主机名：${DeskTailscale.hostName("MicMask-PC-GHOST")}" }
            require(DeskTailscale.hostName("电脑 #1") == "1") { "主机名（中文）：${DeskTailscale.hostName("电脑 #1")}" }
            for (h in listOf("100.64.0.1", "100.101.102.103", "fd7a:115c:a1e0::1", "phone.tail1234.ts.net")) require(DeskTailscale.isTailnet(h)) { "$h 应是 tailnet" }
            for (h in listOf("100.128.0.1", "192.168.1.5", "127.0.0.1", "10.0.0.1")) require(!DeskTailscale.isTailnet(h)) { "$h 不应是 tailnet" }
            // 第 5 轮：适配层搬到插件侧共用（ts.TsLinkAdapter），插件接口改名 ts.TsNode
            val pe = listOf(com.taocrypt.micmask.ts.TsPeer("pixel-8", "pixel-8.tail1234.ts.net.", "android", listOf("100.70.1.2", "fd7a:115c:a1e0::2"), true),
                com.taocrypt.micmask.ts.TsPeer("old-pc", "old-pc.tail1234.ts.net.", "windows", listOf("100.70.1.9"), false))
            require(com.taocrypt.micmask.ts.TsLinkAdapter.isTailnet("pixel-8", pe) && !com.taocrypt.micmask.ts.TsLinkAdapter.isTailnet("pixel-9", pe)) { "peer 名判断不对" }
            require(com.taocrypt.micmask.ts.TsLinkAdapter.targets(pe).first() == ("pixel-8" to "100.70.1.2")) { "发送端 tailnet 设备列表不对：${com.taocrypt.micmask.ts.TsLinkAdapter.targets(pe)}" }
            require(com.taocrypt.micmask.ts.TsPlugin.platformId() == (if (isWin()) "windows-x64" else null) || !isWin()) { "platformId=${com.taocrypt.micmask.ts.TsPlugin.platformId()}" }
            require(com.taocrypt.micmask.link.TsBridge.current === com.taocrypt.micmask.link.TsBridge.None) { "没开插件时共享协议的 TsBridge 应是 None" }
            // 清单：Release 还没发布时应识别为「未发布」（404），而不是报错；网络不通只记警告
            val mf = try { val m = DeskTailscale.fetchManifest(); "已发布：插件 ${m.version}，平台 ${m.assets.keys}" }
                catch (e: DeskTailscale.NotPublished) { "清单 404 → 界面显示「插件尚未发布」" }
                catch (e: Exception) { "WARN 取清单失败：${e.message}" }
            "标签 ${DeskTailscale.PLUGIN_TAG}；$mf"
        }
        // CI：用 tailscale-plugin 工作流的构建产物（--ts-manifest=file:///…/manifest.json）在装好的程序里真加载插件、连 Tailscale 控制服务器拿登录网址，然后登出
        val tsMf = args.firstOrNull { it.startsWith("--ts-manifest=") }?.substringAfter('=')
        if (tsMf != null) check("tailscale-live") {
            val d = File(System.getProperty("java.io.tmpdir"), "mm-ts-ci-${System.nanoTime()}").apply { mkdirs() }
            val t0 = System.currentTimeMillis()
            val b = com.taocrypt.micmask.ts.TsPlugin.ensure(d, listOf(tsMf))
            val tl = System.currentTimeMillis() - t0
            try {
                val url = b.start(File(d, "state").path, "micmask-desktop-ci", null, null, ephemeral = true, waitMs = 25_000)
                val st = b.status()
                require(url != null || st.running || st.loginUrl != null) { "既没有登录网址也没在线：state=${st.state} err=${st.error}" }
                "插件 ${b.pluginVersion} 下载校验加载 $tl ms；state=${st.state}；登录网址 ${(url ?: st.loginUrl)?.substringBefore("/a/")}/a/…"
            } finally { runCatching { b.logout(true) } }
        }
        check("vbcable-bundled") { "bundled=${VbCable.bundled()} installed=${VbCable.installed()}" }
        check("link-loopback-opus") { loopback() }
        check("mdns") {
            Discovery.start { }
            Discovery.register("selftest-pc", 47399, "00112233") { }
            Thread.sleep(300)
            val t = System.currentTimeMillis()
            Discovery.stop(1500)
            "ips=${Discovery.localIps().size} 关闭耗时 ${System.currentTimeMillis() - t} ms"
        }
        check("compose-miuix-render") { render() }
        check("render-qr-export") { renderExtras(File(outFile).absoluteFile.parentFile ?: File(".")) }
        check("render-proto2") { renderProto2(File(outFile).absoluteFile.parentFile ?: File(".")) }
        check("https") {
            // TLS 握手确认 jdk.crypto.ec 等在；纯网络不通（无网、DNS）只记警告，不算失败
            try {
                val c = java.net.URI("https://api.github.com/").toURL().openConnection() as javax.net.ssl.HttpsURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                val code = c.responseCode
                "HTTP $code cipher=${c.cipherSuite}"
            } catch (e: java.net.UnknownHostException) { "WARN 无网络：${e.message}" }
            catch (e: java.net.SocketTimeoutException) { "WARN 超时：${e.message}" }
            catch (e: java.net.ConnectException) { "WARN 连不上：${e.message}" }
        }
        line(if (fails == 0) "SMOKE OK" else "SMOKE FAILED ($fails)")
        runCatching { File(outFile).apply { parentFile?.mkdirs() }.writeText(out.toString(), Charsets.UTF_8) }
        return if (fails == 0) 0 else 1
    }

    /**
     * 自测里起「模拟手机」接收端用的端口。MmLinkServer 先绑 TCP（port=0 时系统分配）再用同号绑 UDP；
     * CI 46281737683（Windows Server 2025）四项都在 UDP 绑定处 BindException：系统分到的 TCP 端口号落在 UDP 被占用 / 保留
     * （Hyper-V/WinNAT 排除段）的范围里。这里先找一个 TCP、UDP 同号都能绑的端口再交给 MmLinkServer（共享协议代码不动）。
     */
    @Volatile private var linkPortSkips = 0
    private val linkPortsGiven = HashSet<Int>()
    private fun linkPort(): Int {
        repeat(64) {
            val u = java.net.DatagramSocket(0)
            val p = u.localPort
            try {
                if (!linkPortsGiven.add(p)) return@repeat
                java.net.ServerSocket().use { s -> s.reuseAddress = true; s.bind(java.net.InetSocketAddress(p)) }
                return p
            } catch (_: Exception) { linkPortSkips++ } finally { u.close() }
        }
        error("64 次都找不到 TCP/UDP 同号可用的端口")
    }

    /** 本机回环：模拟手机（发送端）连本机接收端，SPAKE2 配对 + AES-GCM + Opus，收到 ≥80/100 帧算通过 */
    private fun loopback(): String {
        val got = AtomicInteger()
        val code = "246810"
        val srv = MmLinkServer(linkPort(), MmLinkConfig(MmCrypto.random(16), "selftest-pc", "windows", MmLink.CAP_RECV), { code },
            { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { got.incrementAndGet() } } }, {})
        srv.start()
        try {
            val phone = MmLinkClient.connect("127.0.0.1", srv.boundPort, MmLinkConfig(MmCrypto.random(16), "selftest-phone", "android", MmLink.CAP_SEND), code, false, object : MmSessionListener {})
            try {
                Thread.sleep(500)
                val f = ShortArray(MmLink.FRAME) { (5000 * Math.sin(it / 10.0)).toInt().toShort() }
                repeat(100) { phone.sendPcm(f); Thread.sleep(10) }
                Thread.sleep(1200)
                require(got.get() >= 80) { "只收到 ${got.get()}/100 帧" }
                return "收到 ${got.get()}/100 帧 udp=${phone.udpTx} codec=${phone.txCodec}；自测端口跳过 $linkPortSkips 个（TCP/UDP 不能同号）"
            } finally { phone.close() }
        } finally { srv.stop() }
    }

    /** 离屏把整页界面（miuix 主题 + 所有卡片）渲染几帧：ProGuard 删掉/改坏 Compose 或 miuix 的类会在这里炸 */
    private fun render(): String {
        val scene = ImageComposeScene(1100, 720, Density(1f)) {
            MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) { Root() }
        }
        try {
            var img = scene.render(0)
            for (i in 1..5) img = scene.render(i * 16_000_000L)
            val bmp = org.jetbrains.skia.Bitmap.makeFromImage(img)
            var nonWhite = 0
            for (y in 0 until bmp.height step 20) for (x in 0 until bmp.width step 20) if (bmp.getColor(x, y) != -1) nonWhite++
            require(nonWhite > 0) { "渲染结果全白" }
            pngOut?.let { p -> img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes?.let { File(p).writeBytes(it) } }
            return "${img.width}x${img.height} 非白采样点=$nonWhite"
        } finally { scene.close(); DeskLink.stopPreview() }
    }

    /** 离屏渲染二维码（浅色 / 深色主题）、使用说明页、导出对话框，存 PNG 供人工查看（smoke-*.png，CI 产物 smoke-test-log） */
    private fun renderExtras(dir: File): String {
        val qrText = LinkUri.buildQr(LinkUri.Link(listOf("192.168.31.253", "10.126.126.1"), MmLink.DEFAULT_PORT, "123456", "", ""))
        val res = ArrayList<String>()
        fun shot(name: String, w: Int, h: Int, frames: Int = 6, content: @Composable () -> Unit): Int {
            val scene = ImageComposeScene(w, h, Density(1f)) { content() }
            try {
                var img = scene.render(0)
                for (i in 1..frames) { Thread.sleep(if (frames > 6) 60 else 0); img = scene.render(i * 16_000_000L) }
                val bmp = org.jetbrains.skia.Bitmap.makeFromImage(img)
                var dark = 0
                for (y in 0 until bmp.height step 4) for (x in 0 until bmp.width step 4) { val c = bmp.getColor(x, y); if (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF) < 200) dark++ }
                img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes?.let { File(dir, "smoke-$name.png").writeBytes(it) }
                return dark
            } finally { scene.close() }
        }
        for (mode in listOf(ColorSchemeMode.Light, ColorSchemeMode.Dark)) {
            val n = shot("qr-${mode.name.lowercase()}", 260, 260) {
                MiuixTheme(controller = remember { ThemeController(mode) }) {
                    Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface), contentAlignment = Alignment.Center) { QrImage(qrText, 200.dp) }
                }
            }
            require(n > 100) { "二维码（$mode）没画出来" }
            res += "qr-$mode 深色点 $n"
        }
        // 12-17 第二轮：传音页宽屏瀑布式双栏，按用户窗口尺寸 1920×1000 / 1280×800 出图（另出整页高图看参考图上方有没有空洞）
        for ((w, h) in listOf(1920 to 1000, 1280 to 800, 1920 to 2600, 1280 to 2800)) {
            Masonry.last = null
            shot("linkpage-${w}x$h", w, h) { MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) { Root() } }
            val m = Masonry.last
            res += "传音页 ${w}x$h " + (m?.let { (l, r, c) -> "双栏 左 $l / 右 $r px（差 ${kotlin.math.abs(l - r)}），栏号 $c" } ?: "单栏")
        }
        // 12-19 ui/desktop-simple：传音页「高级」展开、设置页（默认 / 高级展开），供人工核对
        LinkUi.adv = true
        shot("linkpage-adv-1280x3600", 1280, 3600) { MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) { Root() } }
        LinkUi.adv = false
        val oldPage = Ui.page
        try {
            Ui.page = 1
            shot("settings-1280x800", 1280, 800) { MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) { Root() } }
        } finally { Ui.page = oldPage }
        res += "传音页高级展开 / 设置页 已出图"
        DeskLink.stopPreview()
        shot("export-dialog", 900, 640) {
            MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) { Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) { ExportDialog() } }
        }
        return res.joinToString("；") + "；PNG 在 ${dir.path}"
    }

    /** 自适应抖动缓冲（共享 MmPlayout）：手机时钟快 1%（每 100 次读写 101 帧）+ 随机突发，模拟 120 秒：恒定音与连续音乐水位都要稳定、裁剪要发生、断流少 */
    private fun playoutDrift(): String {
        val pb = DeskPlayout(); pb.jitterMs = 10f
        val f = ShortArray(480) { 1000 }; val o = ShortArray(480)
        val rnd = java.util.Random(1)
        var pending = 0; var maxMs = 0
        for (i in 0 until 12_000) {
            pending += if (i % 100 == 0) 2 else 1
            // 网络突发：偶尔攒 3 帧一起到
            if (rnd.nextInt(20) != 0 || pending > 3) { repeat(pending) { pb.write(f) }; pending = 0 }
            pb.read(o, 480)
            if (i > 1000) maxMs = maxOf(maxMs, pb.sizeMs())
        }
        require(maxMs < 120) { "水位涨到 $maxMs ms" }
        require(pb.trimmedMs in 600..2400) { "裁剪 ${pb.trimmedMs} ms（期望约 1200）" }
        require(pb.underruns <= 3) { "断流 ${pb.underruns}" }
        // 第 5 轮：连续「音乐」（和弦，始终有声）+ 手机时钟快 1 %：共享 MmPlayout 在有声段平滑拼接，水位贴近目标、无爆音
        val m = DeskPlayout(); m.jitterMs = 10f
        fun mus(i: Long): Short { val t = i / 48000.0; var v = 0.0; for ((j, x) in doubleArrayOf(196.0, 246.94, 293.66, 392.0, 523.25).withIndex()) v += Math.sin(2 * Math.PI * x * t + j); return (1800 * v * (0.6 + 0.4 * Math.sin(2 * Math.PI * 0.3 * t))).toInt().toShort() }
        var wi = 0L; var pend = 0; var mMax = 0; var sum = 0L; var cnt = 0; var worst = 0; var prev = Int.MIN_VALUE
        val mf = ShortArray(480)
        for (i in 0 until 12_000) {
            pend += if (i % 100 == 0) 2 else 1
            if (rnd.nextInt(20) != 0 || pend > 3) { repeat(pend) { for (k in 0 until 480) mf[k] = mus(wi++); m.write(mf) }; pend = 0 }
            val k = m.read(o, 480)
            if (k == 480) { if (prev != Int.MIN_VALUE) worst = maxOf(worst, kotlin.math.abs(o[0] - prev)); for (x in 1 until 480) worst = maxOf(worst, kotlin.math.abs(o[x] - o[x - 1])); prev = o[479].toInt() }
            if (i > 1000) { mMax = maxOf(mMax, m.sizeMs()); sum += m.sizeMs(); cnt++ }
        }
        val mAvg = sum / cnt
        require(mAvg <= m.targetMs() + 40 && mMax < 150) { "连续音乐水位 平均 $mAvg / 最高 $mMax ms（目标 ${m.targetMs()}）" }
        require(worst < 600) { "连续音乐拼接处跳变 $worst（原信号约 360）" }
        require(m.underruns <= 3) { "连续音乐断流 ${m.underruns}" }
        return "恒定音：最高水位 $maxMs ms · 目标 ${pb.targetMs()} ms · 裁剪 ${pb.trimmedMs} ms · 断流 ${pb.underruns}；" +
            "连续音乐 1%：平均 $mAvg / 最高 $mMax ms · 平滑拼接 ${m.smoothOps} 次 · 裁剪 ${m.trimmedMs} ms · 最大跳变 $worst · 断流 ${m.underruns}"
    }

    /** 编码跟随接收方：接收端偏好 PCM 时，电脑「跟随手机」发 PCM；偏好 Opus 时发 Opus（共享协议 followPeerCodec，电脑端不再用反射） */
    private fun codecFollow(): String {
        val r = StringBuilder()
        val oldKey = DeskLink.inputKey; val oldCodec = DeskLink.codecMode
        for (pref in listOf(MmLink.CODEC_PCM16, MmLink.CODEC_OPUS)) {
            val got = java.util.concurrent.atomic.AtomicInteger(-1)
            val srv = MmLinkServer(linkPort(), MmLinkConfig(MmCrypto.random(16), "selftest-phone", "android", MmLink.CAP_RECV, pref), { "112233" },
                { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { got.set(s.rxCodec) } } }, {})
            srv.start()
            try {
                DeskLink.setCodec(0)
                DeskLink.setInput("test:sine")
                DeskLink.startSend("127.0.0.1", srv.boundPort, "自测", "112233")
                val end = System.currentTimeMillis() + 4000
                while (got.get() < 0 && System.currentTimeMillis() < end) Thread.sleep(50)
                require(got.get() == pref) { "接收方偏好 $pref，实际收到编码 ${got.get()}；${DeskLink.txError}" }
                r.append(if (pref == MmLink.CODEC_OPUS) "Opus→Opus " else "PCM→PCM ")
            } finally {
                DeskLink.stopSend(); srv.stop()
                SavedDevices.list.filter { it.name == "selftest-phone" }.forEach { SavedDevices.remove(it.id) }
                DeskLink.setInput(oldKey); DeskLink.setCodec(oldCodec)
            }
        }
        return r.toString().trim()
    }

    /**
     * 用户日志 2026-11-29 00:40：两个电脑端实例自动连同一台手机，互相「被新连接接管」每秒一次。模拟：本机起一个「手机」接收端，
     * 电脑端连上 → 有活动会话时自动连接一轮不发新连接；另一个客户端（模拟另一个实例）连上手机把电脑端踢掉 →
     * 电脑端提示「已被其他设备或程序接管」、该设备自动连接暂停，6 秒内手机端不再收到电脑端的新连接；手动连接后恢复。
     */
    private fun autoTakeover(): String {
        val oldKey = DeskLink.inputKey
        val phoneId = MmCrypto.random(16)
        val conns = AtomicInteger()
        val srv = MmLinkServer(linkPort(), MmLinkConfig(phoneId, "selftest-takeover-phone", "android", MmLink.CAP_RECV), { "246810" },
            { object : MmSessionListener {} }, { conns.incrementAndGet() })
        srv.start()
        var other: MmSession? = null
        val id = DeskLink.hex(phoneId)
        val oldAuto = DeskLink.autoConnect
        try {
            if (!oldAuto) DeskLink.setAuto(true)
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", srv.boundPort, "自测接管", "246810")
            var end = System.currentTimeMillis() + 5000
            while (DeskLink.txPhase != DeskLink.TxPhase.ON && System.currentTimeMillis() < end) Thread.sleep(50)
            require(DeskLink.txPhase == DeskLink.TxPhase.ON) { "没连上模拟手机：${DeskLink.txError}" }
            require(SavedDevices.byId(id) != null) { "连接成功后没记住设备" }
            // 1 已有活动会话：自动连接一轮不发新连接
            val t1 = DeskLink.autoTick(System.currentTimeMillis() + 3_600_000)
            require(t1 == "busy") { "已有活动会话时自动连接应跳过，实际 $t1" }
            // 2 另一个实例连上手机 → 电脑端被接管
            other = MmLinkClient.connect("127.0.0.1", srv.boundPort, MmLinkConfig(MmCrypto.random(16), "selftest-other-instance", "windows", MmLink.CAP_SEND), "246810", false, object : MmSessionListener {})
            end = System.currentTimeMillis() + 5000
            while (DeskLink.txPhase != DeskLink.TxPhase.IDLE && System.currentTimeMillis() < end) Thread.sleep(50)
            require(DeskLink.txPhase == DeskLink.TxPhase.IDLE) { "被接管后发送没结束" }
            require(id in DeskLink.takenOver) { "被接管后没暂停该设备：${DeskLink.takenOver}" }
            require(DeskLink.txError.contains("接管") || I18n.english) { "没有提示被接管：${DeskLink.txError}" }
            val c0 = conns.get()
            val ticks = (1..3).map { DeskLink.autoTick(System.currentTimeMillis() + 3_600_000L * it) }
            Thread.sleep(1500)
            require(ticks.none { it.startsWith("start:") } && ticks.all { it.contains(id) }) { "被接管后自动连接仍在重连：$ticks" }
            require(conns.get() == c0 && other.closed == false) { "被接管后手机又收到电脑端的新连接（${conns.get() - c0} 次），另一实例${if (other.closed) "被踢掉" else "仍在"}" }
            // 3 手动连接 → 恢复
            other.close("自测结束"); other = null
            val sv = SavedDevices.byId(id)!!
            require(DeskLink.connectSaved(sv)) { "手动连接没发起" }
            require(id !in DeskLink.takenOver) { "手动连接后没恢复自动连接" }
            end = System.currentTimeMillis() + 5000
            while (DeskLink.txPhase != DeskLink.TxPhase.ON && System.currentTimeMillis() < end) Thread.sleep(50)
            require(DeskLink.txPhase == DeskLink.TxPhase.ON) { "手动接回失败：${DeskLink.txError}" }
            return "活动会话时自动连接跳过（busy）；被另一实例接管 → 暂停该设备（3 轮 autoTick 都跳过，手机端 0 次新连接，另一实例保持连接）；手动连接后恢复并接回"
        } finally {
            runCatching { other?.close("自测结束") }
            DeskLink.stopSend(); srv.stop()
            SavedDevices.remove(id)
            if (!oldAuto) DeskLink.setAuto(false)
            DeskLink.setInput(oldKey)
        }
    }

    private fun isWin() = System.getProperty("os.name").lowercase().contains("win")

    /** native 库：Windows 上必须能加载（安装包里带了 mmaudio.dll），列端点 / 正在出声的程序，试开默认录音和播放 */
    private fun nativeAudio(): String {
        NativeAudio.resetForTest()
        val l = NativeAudio.load()
        if (!isWin()) { require(l == null); return "非 Windows：不加载（${NativeAudio.loadError}），回退 javax.sound" }
        require(l != null) { "Windows 上 mmaudio.dll 加载失败：${NativeAudio.loadError}（dll=${NativeAudio.dllFile()}）" }
        val b = ByteArray(16384)
        val ep = l.mm_list_endpoints(1, b, b.size).let { if (it < 0) "失败" else String(b, 0, it, Charsets.UTF_8).lines().count { x -> x.isNotBlank() }.toString() }
        val rp = l.mm_list_endpoints(0, b, b.size).let { if (it < 0) "失败" else String(b, 0, it, Charsets.UTF_8).lines().count { x -> x.isNotBlank() }.toString() }
        val sess = NativeAudio.sessions()
        val cap = runCatching { NativeAudio.Stream.device(true, "", 200).let { s -> Thread.sleep(300); val i = s.info(); s.close(); i } }.getOrElse { "打不开（${it.message}）" }
        val ren = runCatching { NativeAudio.Stream.device(false, "", 20).let { s -> val n = s.write(ShortArray(480), 480, 200); val i = s.info(); s.close(); "写入 $n · $i" } }.getOrElse { "打不开（${it.message}）" }
        // 协议修订 2（B9b）：CI 构建的 dll 必须是 v2（有双声道环形缓冲）；试开双声道录音 / 播放（runner 没声卡时只记录）
        require(NativeAudio.version >= 2) { "mmaudio v${NativeAudio.version}，应为 v2+（mm_open_device2 / mm_open_process2）" }
        val cap2 = runCatching { NativeAudio.Stream.device(true, "", 200, 2).let { s -> Thread.sleep(300); val n = s.read(ShortArray(960), 960, 200); val i = s.info(); s.close(); require(s.channels == 2); "读到 $n · $i" } }.getOrElse { "打不开（${it.message}）" }
        val ren2 = runCatching { NativeAudio.Stream.device(false, "", 20, 2).let { s -> val n = s.write(ShortArray(960), 960, 200); val i = s.info(); s.close(); require(n % 2 == 0) { "写入 $n 不是整帧" }; "写入 $n · $i" } }.getOrElse { "打不开（${it.message}）" }
        return "mmaudio v${NativeAudio.version} · Windows build ${NativeAudio.winBuild} · 录音端点 $ep / 播放端点 $rp · 出声程序 ${sess.size} 个" +
            (if (sess.isNotEmpty()) "（" + sess.take(5).joinToString { it.exe } + "）" else "") + " · 默认录音：$cap · 默认播放：$ren · 双声道录音：$cap2 · 双声道播放：$ren2"
    }

    /** 回退：native 加载失败（模拟 dll 缺失）时 Capturer / Player 走 DirectSound */
    private fun nativeFallback(): String {
        NativeAudio.overridePath = File(System.getProperty("java.io.tmpdir"), "no-such-mmaudio.dll").path
        NativeAudio.resetForTest()
        try {
            require(!NativeAudio.available) { "dll 不存在时仍报告可用" }
            val c = AudioIO.Capturer(null) { }.start()
            val p = AudioIO.Player(null, DeskPlayout()).start()
            Thread.sleep(600)
            val r = "录音 ${c.backend}${c.error?.let { "（$it）" } ?: ""} · 播放 ${p.backend}${p.error?.let { "（$it）" } ?: ""}"
            c.stop(); p.stop()
            require(c.backend == "DirectSound" && p.backend == "DirectSound") { r }
            return "dll 缺失 → $r；原因：${NativeAudio.loadError}"
        } finally { NativeAudio.overridePath = null; NativeAudio.resetForTest(); NativeAudio.load() }
    }

    /** 按应用抓声音：抓「除本进程以外的所有声音」1 秒（runner 上没人出声，应读到 native 补的静音帧）。环境不支持只记录，不算失败 */
    private fun appCapture(): String {
        if (!NativeAudio.processLoopbackSupported) return "不支持：${if (!NativeAudio.available) NativeAudio.loadError else "Windows build ${NativeAudio.winBuild} < 19041"}"
        val n = AtomicInteger()
        val c = AudioIO.AppCapturer(ProcessHandle.current().pid().toInt(), true, "selftest") { n.incrementAndGet() }.start()
        Thread.sleep(1200); c.stop()
        return if (c.error != null) "WARN 环境不支持进程回环：${c.error}" else "1.2 秒收到 ${n.get()} 帧（10 ms/帧，目标没出声时补静音）"
    }

    /** 增益 / AGC / 限幅 */
    private fun gainTest(): String {
        fun sine(amp: Int, ph0: Int) = ShortArray(480) { (amp * Math.sin((ph0 + it) * 2 * Math.PI * 440 / 48000)).toInt().toShort() }
        fun rmsDb(s: ShortArray) = AudioIO.Level.db(Math.sqrt(s.sumOf { it.toDouble() * it } / s.size) / 32768.0)
        val g = Gain(); g.agc = true
        var last = ShortArray(0)
        for (i in 0 until 600) { last = sine(1000, i * 480); g.process(last) }   // 6 秒，输入约 −33 dBFS RMS
        val agcOut = rmsDb(last)
        require(agcOut in -22f..-15f) { "AGC 后 ${"%.1f".format(agcOut)} dBFS（目标 −18），AGC ${g.agcDb} dB" }
        val g2 = Gain(); g2.gainDb = 12f
        var pk = 0
        for (i in 0 until 50) { val s = sine(30000, i * 480); g2.process(s); for (v in s) pk = maxOf(pk, Math.abs(v.toInt())) }
        require(pk <= Gain.CEIL.toInt() + 2) { "限幅后峰值 $pk > ${Gain.CEIL.toInt()}" }
        val g3 = Gain(); g3.gainDb = 6f; val s3 = sine(1000, 0); val before = s3.maxOf { Math.abs(it.toInt()) }; g3.process(s3); val after = s3.maxOf { Math.abs(it.toInt()) }
        require(after in (before * 1.9).toInt()..(before * 2.1).toInt()) { "+6 dB：$before → $after" }
        return "AGC：−33 → ${"%.1f".format(agcOut)} dBFS（AGC ${"%+.1f".format(g.agcDb)} dB）；+12 dB 满幅正弦限幅后峰值 $pk（≤ −1 dBFS）；+6 dB：$before → $after"
    }

    /** Beacon：未启用时一个请求都不发；用本机模拟后台验证公告平台过滤、赞赏墙空表、统计上报 ch=windows / plat=windows */
    private fun beaconTest(): String {
        val r0 = DeskBeacon.requests
        val builtIn = DeskBeacon.enabled
        if (!builtIn) {
            DeskBeacon.fetchConfig(); DeskBeacon.track("x"); DeskBeacon.flush()
            require(DeskBeacon.sponsors() == null && DeskBeacon.requests == r0) { "未启用时发了请求" }
        }
        val ss = java.net.ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        val got = java.util.concurrent.CopyOnWriteArrayList<String>()
        val notices = """{"notices":[{"id":1,"title":"all","body":"b","rev":1,"style":"dialog","frequency":"once"},{"id":2,"title":"android","body":"b","rev":1,"platforms":["android"]},{"id":3,"title":"win","body":"b","rev":1,"plat":"windows,macos","style":"banner"},{"id":4,"title":"old","body":"b","rev":1,"end":1000}]}"""
        val th = Thread({
            runCatching {
                while (true) {
                    ss.accept().use { c ->
                        c.soTimeout = 3000
                        val inp = c.getInputStream().bufferedReader(Charsets.UTF_8)
                        val first = inp.readLine() ?: return@use
                        var len = 0
                        while (true) { val h = inp.readLine() ?: break; if (h.isEmpty()) break; if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(':').trim().toInt() }
                        val body = if (len > 0) CharArray(len).also { var o = 0; while (o < len) { val k = inp.read(it, o, len - o); if (k < 0) break; o += k } }.concatToString() else ""
                        got += "$first $body"
                        val resp = when { first.contains("/config") -> notices; first.contains("/sponsors") -> """{"count":0,"total":0,"sponsors":[],"contributors":[]}"""; else -> """{"ok":true}""" }
                        val rb = resp.toByteArray()
                        c.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${rb.size}\r\nConnection: close\r\n\r\n").toByteArray() + rb)
                    }
                }
            }
        }, "beacon-mock").apply { isDaemon = true; start() }
        val oldA = DeskBeacon.analytics
        DeskBeacon.testOverride = Triple("http://127.0.0.1:${ss.localPort}", "selftest", "k")
        try {
            DeskBeacon.fetchConfig()
            val ids = DeskBeacon.notices().map { it.id }
            require(ids.sorted() == listOf(1L, 3L)) { "平台过滤 / 过期过滤不对：$ids" }
            val w = DeskBeacon.sponsors() ?: error("赞赏墙 null")
            require(w.sponsors.isEmpty() && w.contributors.isEmpty()) { "空赞赏墙解析出了名字" }
            DeskBeacon.enableAnalytics(true); DeskBeacon.track("selftest_event", mapOf("k" to 1)); DeskBeacon.flush()
            val ev = got.firstOrNull { it.startsWith("POST") } ?: error("没有上报：$got")
            require(ev.contains("\"ch\":\"windows\"") && ev.contains("\"plat\":\"windows\"") && ev.contains("selftest_event")) { "上报内容不对：$ev" }
            val cfgReq = got.first { it.contains("/config") }
            require(cfgReq.contains("ch=windows") && !cfgReq.contains("ver=")) { "config 请求参数不对：$cfgReq" }
            return (if (builtIn) "本构建已启用后台（跳过 0 请求检查）" else "未启用时 0 请求") + "；模拟后台：公告 4→${ids.size} 条（平台/过期过滤）、空赞赏墙 0 个名字、统计 ch=windows plat=windows"
        } finally {
            DeskBeacon.enableAnalytics(oldA); DeskBeacon.testOverride = null; runCatching { ss.close() }
            runCatching { File(Settings.dir, "beacon_config.json").delete(); File(Settings.dir, "beacon_queue.json").delete() }
        }
    }

    /** 12-17 强制更新（离线）：低于 / 等于 / 高于最低可用版本、清单拉取失败不拦、「跳过此版本」不影响强制、发布说明里的最低版本、feed 字段名 */
    private fun forceUpdateTest(): String {
        require(Updater.mustUpdate("0.1.0-alpha.8", "0.1.0-alpha.9") && !Updater.mustUpdate("0.1.0-alpha.9", "0.1.0-alpha.9") && !Updater.mustUpdate("0.1.0", "0.1.0-alpha.9") && !Updater.mustUpdate("0.1.0-dev.68", "")) { "版本比较不对" }
        // 12-17 fb405：dev 构建比同核心 alpha / beta / rc 都新、比同核心正式版旧（以前 dev 排最低，dev.69 被提示「发现 alpha.8」）
        val newer = listOf("0.1.0-dev.69" to "0.1.0-alpha.8", "0.1.0-dev.69" to "0.1.0-alpha.199", "0.1.0-dev.1" to "0.1.0-beta.3", "0.1.0-dev.1" to "0.1.0-rc.2",
            "0.1.0-dev.70" to "0.1.0-dev.69", "0.1.0" to "0.1.0-dev.99", "0.1.1-alpha.1" to "0.1.0-dev.99", "0.2.0-dev.1" to "0.1.9", "0.1.0-rc.1" to "0.1.0-beta.9", "0.1.0-beta.1" to "0.1.0-alpha.9")
        newer.forEach { (a, b) -> require(Updater.isNewer(a, b) && !Updater.isNewer(b, a)) { "版本比较不对：应 $a > $b" } }
        require(!Updater.isNewer("0.1.0-dev.69", "0.1.0-dev.69") && Updater.shouldPrompt("0.1.0", "") ) { "同版本不该算更新" }
        require(!Updater.mustUpdate("0.1.0-dev.69", "0.1.0-alpha.8") && !Updater.mustUpdate("0.1.0-dev.69", "0.1.0-rc.1") && Updater.mustUpdate("0.1.0-dev.69", "0.1.0") &&
            Updater.mustUpdate("0.1.0-dev.69", "0.1.1-alpha.1") && Updater.mustUpdate("0.1.0-dev.68", "0.1.0-dev.69") && !Updater.mustUpdate("0.1.0-dev.69", "0.1.0-dev.69")) { "dev 包强制更新判断不对" }
        val feedTxt = """{"version":"0.1.0-alpha.9","tag":"win-v0.1.0-alpha.9","notes":"x\n最低支持版本: 0.1.0-alpha.8","min_supported_version":"v0.1.0-alpha.9","assets":[{"name":"MicMask-0.1.0-alpha.9-windows-x64.msi","url":"u","size":1}]}"""
        val f = Updater.parseFeed(feedTxt)
        require(f.minVersion == "0.1.0-alpha.9" && f.rel?.version == "0.1.0-alpha.9") { "清单解析不对：$f" }
        require(Updater.parseFeed("""{"tag":"win-v1.0.0","minVersion":"win-v0.9.0"}""").minVersion == "0.9.0" && Updater.parseFeed("""{"tag":"win-v1.0.0","min_supported_version":null}""").minVersion == "") { "minVersion / null 字段不对" }
        require(Updater.minFromNotes("说明\n- 最低支持版本：v0.1.0-alpha.8\n") == "0.1.0-alpha.8" && Updater.minFromNotes("没有") == "") { "发布说明里的最低版本不对" }
        require(Updater.maxMin("0.1.0-alpha.8", "0.1.0-alpha.9") == "0.1.0-alpha.9" && Updater.maxMin("", "1.0.0") == "1.0.0") { "取较高最低版本不对" }
        require(!Updater.notesForDialog("a\n最低支持版本: 0.1.0\nb").contains("最低支持版本")) { "弹窗说明里应去掉最低版本行" }
        val oldProbe = AutoUpdate.feedProbe; val oldSkip = Settings.get("upd_skip")
        try {
            AutoUpdate.testForced(null)
            AutoUpdate.feedProbe = { throw java.io.IOException("offline") }
            require(AutoUpdate.checkForced(null, true, "0.1.0-dev.1") == null && AutoUpdate.forced == null) { "离线时不该拦" }
            AutoUpdate.testSkip("0.1.0-alpha.9")
            AutoUpdate.feedProbe = { f }
            val lo = AutoUpdate.checkForced(null, true, "0.1.0-alpha.8") ?: error("低于最低版本应强制")
            require(lo.min == "0.1.0-alpha.9" && lo.rel?.version == "0.1.0-alpha.9" && AutoUpdate.badge) { "强制结果不对：$lo（跳过记录不应影响）" }
            AutoUpdate.later(); AutoUpdate.skip()
            require(AutoUpdate.forced != null && AutoUpdate.prompt == null) { "稍后 / 跳过不该解除强制" }
            // 已知强制后又离线：沿用本次运行里的结果
            AutoUpdate.feedProbe = { throw java.io.IOException("offline") }
            require(AutoUpdate.checkForced(null, true, "0.1.0-alpha.8") != null) { "本次运行已知的强制结果应保留" }
            AutoUpdate.feedProbe = { f }
            require(AutoUpdate.checkForced(null, true, "0.1.0-alpha.9") == null && AutoUpdate.forced == null) { "等于最低版本不该强制" }
            require(AutoUpdate.checkForced(null, true, "0.1.0-beta.1") == null) { "高于最低版本不该强制" }
            require(AutoUpdate.checkForced(null, true, "0.1.0-dev.69") == null && AutoUpdate.forced == null) { "dev 包（同核心）不该被 alpha 最低版本锁死" }
            // 发布说明里的最低版本高于清单
            val rel = Updater.Release("win-v0.1.0-alpha.10", "0.1.0-alpha.10", true, "最低支持版本: 0.1.0-alpha.10", "p", emptyList())
            val byNotes = AutoUpdate.checkForced(rel, true, "0.1.0-alpha.9") ?: error("发布说明里的最低版本应生效")
            require(byNotes.min == "0.1.0-alpha.10" && byNotes.rel?.version == "0.1.0-alpha.10") { "发布说明强制不对：$byNotes" }
            return "ok；低于 / 等于 / 高于、离线不拦、跳过无效、说明行；dev vs alpha / beta / rc / 正式 ${newer.size} 组、dev 不被 alpha 最低版本锁死、min=0.1.0 时强制"
        } finally {
            AutoUpdate.feedProbe = oldProbe; AutoUpdate.testForced(null); AutoUpdate.testSkip(oldSkip)
        }
    }

    /** 12-17 软件内反馈：本机模拟后台（按字节读请求）覆盖 JSON / multipart / 201 / 413 / 429 / 网络错误 / 未启用 / 本地检查 */
    private fun feedbackTest(): String {
        val r0 = DeskBeacon.requests
        if (!DeskBeacon.enabled) {
            val d = DeskBeacon.sendFeedback("未启用测试", null)
            require(!d.ok && d.err == "disabled" && DeskBeacon.requests == r0 && !DeskBeacon.feedbackEnabled()) { "未启用时不该发请求：$d" }
        }
        data class Req(val line: String, val headers: List<String>, val body: ByteArray)
        val got = java.util.concurrent.CopyOnWriteArrayList<Req>()
        var reply = 201 to """{"ok":true}"""
        val ss = java.net.ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        Thread({
            runCatching {
                while (true) ss.accept().use { c ->
                    c.soTimeout = 5000
                    val ins = java.io.BufferedInputStream(c.getInputStream())
                    fun line(): String? { val b = java.io.ByteArrayOutputStream(); while (true) { val x = ins.read(); if (x < 0) return if (b.size() == 0) null else b.toString(Charsets.UTF_8); if (x == '\n'.code) break; if (x != '\r'.code) b.write(x) }; return b.toString(Charsets.UTF_8) }
                    val first = line() ?: return@use
                    val hs = ArrayList<String>(); var len = 0
                    while (true) { val h = line() ?: break; if (h.isEmpty()) break; hs += h; if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(':').trim().toInt() }
                    val body = ByteArray(len); var o = 0; while (o < len) { val k = ins.read(body, o, len - o); if (k < 0) break; o += k }
                    got += Req(first, hs, body)
                    val (code, resp) = reply
                    val rb = resp.toByteArray()
                    c.getOutputStream().write(("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${rb.size}\r\nConnection: close\r\n\r\n").toByteArray() + rb)
                }
            }
        }, "feedback-mock").apply { isDaemon = true; start() }
        val oldA = DeskBeacon.analytics
        DeskBeacon.testOverride = Triple("http://127.0.0.1:${ss.localPort}", "selftest", "k")
        val tmp = File.createTempFile("mm-fb-", ".png").apply { writeBytes(ByteArray(3000) { (it % 251).toByte() }); deleteOnExit() }
        try {
            require(DeskBeacon.feedbackCheck("a", emptyList()) == "content_length" && DeskBeacon.feedbackCheck("a".repeat(2001), emptyList()) == "content_length" && DeskBeacon.feedbackCheck("好的", emptyList()) == null) { "字数检查不对" }
            require(DeskBeacon.feedbackCheck("问题描述", List(6) { tmp }) == "too_many_files") { "附件数检查不对" }
            require(DeskBeacon.feedbackMeta(mapOf("a" to 1, "b" to 2, "c" to 3, "d" to 4)).length() <= 10) { "meta 超过 10 项" }
            // JSON：统计关 → 不带 iid
            DeskBeacon.enableAnalytics(false)
            val j = DeskBeacon.sendFeedback("连不上电脑，测试中文", "qq 123")
            val rj = got.last()
            val bj = org.json.JSONObject(String(rj.body, Charsets.UTF_8))
            require(j.ok && j.code == 201 && rj.line.startsWith("POST /v1/selftest/feedback") && rj.headers.any { it.equals("X-Client-Key: k", true) } && rj.headers.any { it.lowercase().startsWith("content-type: application/json") }) { "JSON 请求不对：$j ${rj.line} ${rj.headers}" }
            require(bj.getString("content") == "连不上电脑，测试中文" && bj.getInt("ver") == 0 && bj.getString("contact") == "qq 123" && !bj.has("iid") &&
                bj.getJSONObject("meta").let { m -> m.getString("vn") == BuildInfo.VERSION && m.getString("plat") == "windows" && m.getString("ch") == "windows" && m.has("os") }) { "JSON 内容不对：$bj" }
            // multipart：统计开 → 带 iid；文件字节原样
            DeskBeacon.enableAnalytics(true)
            val m = DeskBeacon.sendFeedback("带截图的反馈", null, listOf(tmp))
            val rm = got.last(); val raw = String(rm.body, Charsets.ISO_8859_1)
            val ct = rm.headers.first { it.lowercase().startsWith("content-type:") }
            require(m.ok && ct.contains("multipart/form-data; boundary=")) { "multipart 请求不对：$m $ct" }
            val bnd = ct.substringAfter("boundary=").trim()
            val u8 = { x: String -> String(x.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1) }
            require(raw.contains("name=\"content\"\r\n\r\n" + u8("带截图的反馈")) && raw.contains("name=\"ver\"\r\n\r\n0\r\n") && raw.contains("name=\"iid\"\r\n\r\n${DeskBeacon.installId}") &&
                raw.contains("name=\"file\"; filename=\"${tmp.name}\"") && raw.contains("Content-Type: image/png") && raw.trimEnd().endsWith("--$bnd--") && !raw.contains("name=\"contact\"")) { "multipart 字段不对" }
            val fileStart = raw.indexOf("\r\n\r\n", raw.indexOf("filename=")) + 4
            require(rm.body.copyOfRange(fileStart, fileStart + 3000).contentEquals(tmp.readBytes())) { "附件字节不对" }
            // 413 / 429 / 其它错误
            reply = 413 to """{"error":"file_too_large"}"""
            val e413 = DeskBeacon.sendFeedback("太大的反馈", null, listOf(tmp))
            require(!e413.ok && e413.err == "file_too_large (413)" && FeedbackUi.errorCode(e413.err) == "too_large") { "413 不对：$e413" }
            reply = 429 to ""
            val e429 = DeskBeacon.sendFeedback("太频繁的反馈")
            require(!e429.ok && e429.err == "429" && FeedbackUi.errorCode(e429.err) == "too_frequent") { "429 不对：$e429" }
            // 12-17 fb405：405（空响应体 / 带 error 字段）→ 弹窗引导去腾讯频道；1405 / 4050 之类不算
            reply = 405 to ""
            val e405 = DeskBeacon.sendFeedback("405 的反馈")
            require(!e405.ok && e405.err == "405" && FeedbackUi.is405(e405.err) && FeedbackUi.errorCode(e405.err) == "svc405" && FeedbackUi.errorText(e405.err).contains("405")) { "405 不对：$e405" }
            reply = 405 to """{"error":"method_not_allowed"}"""
            val e405b = DeskBeacon.sendFeedback("405 带 error 的反馈", null, listOf(tmp))
            require(!e405b.ok && e405b.err == "method_not_allowed (405)" && FeedbackUi.is405(e405b.err)) { "405（multipart、带 error）不对：$e405b" }
            require(!FeedbackUi.is405("1405") && !FeedbackUi.is405("4050") && !FeedbackUi.is405(null) && !FeedbackUi.is405("network") && FeedbackUi.is405("HTTP 405")) { "405 匹配规则不对" }
            require(QqChannel.WEB.startsWith("https://pd.qq.com/qqweb/qunpro/share?") && QqChannel.WEB.contains("inviteCode=2ShAXwM1bvp") && !QqChannel.WEB.contains("0u1o5c1sow") && QqChannel.NO == "MicMask001") { "频道链接不对" }
            reply = 200 to "{}"
            require(!DeskBeacon.sendFeedback("200 不算成功").ok) { "只有 201 算成功" }
            // 网络错误
            val dead = java.net.ServerSocket(0).let { val p = it.localPort; it.close(); p }
            DeskBeacon.testOverride = Triple("http://127.0.0.1:$dead", "selftest", "k")
            val en = DeskBeacon.sendFeedback("网络错误的反馈")
            require(!en.ok && en.err == "network" && FeedbackUi.errorCode(en.err) == "network") { "网络错误不对：$en" }
            require(FeedbackUi.errorCode("disabled") == "disabled") { "未启用分类不对" }
            return "ok；JSON / multipart（${rm.body.size} B）/ 201 / 413 / 429 / 405（两种形态 → 引导腾讯频道）/ 200 / 网络错误"
        } finally {
            DeskBeacon.enableAnalytics(oldA); DeskBeacon.testOverride = null; runCatching { ss.close() }; cleanBeaconFiles(); tmp.delete()
        }
    }

    /** 本机模拟 Beacon 后台：handler(请求行, 请求体, 请求头) → (状态码, 响应体)；返回端口与关闭函数 */
    private fun mockBeacon(handler: (String, String, List<String>) -> Pair<Int, String>): Pair<Int, () -> Unit> {
        val ss = java.net.ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        Thread({
            runCatching {
                while (true) {
                    ss.accept().use { c ->
                        c.soTimeout = 3000
                        val inp = c.getInputStream().bufferedReader(Charsets.UTF_8)
                        val first = inp.readLine() ?: return@use
                        var len = 0
                        val hs = ArrayList<String>()
                        while (true) { val h = inp.readLine() ?: break; if (h.isEmpty()) break; hs += h; if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(':').trim().toInt() }
                        val body = if (len > 0) CharArray(len).also { var o = 0; while (o < len) { val k = inp.read(it, o, len - o); if (k < 0) break; o += k } }.concatToString() else ""
                        val (code, resp) = runCatching { handler(first, body, hs) }.getOrElse { 500 to "{}" }
                        val rb = resp.toByteArray()
                        c.getOutputStream().write(("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${rb.size}\r\nConnection: close\r\n\r\n").toByteArray() + rb)
                    }
                }
            }
        }, "beacon-mock2").apply { isDaemon = true; start() }
        return ss.localPort to { try { ss.close() } catch (_: Exception) {} }
    }

    private fun cleanBeaconFiles() { runCatching { File(Settings.dir, "beacon_config.json").delete(); File(Settings.dir, "beacon_queue.json").delete() } }

    /**
     * 赞助身份（照手机 BeaconHub）：模拟后台 config 带签名的 sponsor（自测密钥签，内容含 appId + 本机 installId）→ isSponsor、推荐位隐藏；
     * 签名对不上 / 别的设备 / 已过期 → 不算赞助；订单号绑定各结果码；config iid、下单 custom_order_id、绑定 iid 三处是同一个设备 ID。
     */
    private fun sponsorTest(): String {
        val iid = DeskBeacon.installId
        require(Regex("^[A-Za-z0-9_-]{16,64}$").matches(iid)) { "安装 ID 格式不对（服务端 IID_RE 不认）：$iid" }
        val kp = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        fun sign(app: String, id: String, until: Long, iat: Long): String {
            val s = java.security.Signature.getInstance("SHA256withECDSAinP1363Format"); s.initSign(kp.private)
            s.update("beacon-sponsor-v1\n$app\n$id\n$until\n$iat".toByteArray(Charsets.UTF_8))
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.sign())
        }
        val until = System.currentTimeMillis() + 30L * 86_400_000L
        val iat = System.currentTimeMillis()
        var sponsor: String? = null
        val reqs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val slots = """"slots":[{"id":7,"position":"about","title":"Ad"},{"id":8,"position":"home_bottom","title":"Ad2"}]"""
        val (port, close) = mockBeacon { first, body, hs ->
            reqs += "$first $body ${hs.filter { it.lowercase().startsWith("if-none-match") }}"
            when {
                first.contains("/config") -> 200 to ("{" + slots + (sponsor?.let { ",\"sponsor\":$it" } ?: "") + "}")
                first.contains("/sponsors/bind") -> {
                    val o = org.json.JSONObject(body).optString("order_no")
                    when {
                        o.startsWith("OK") -> 200 to """{"ok":true,"until":$until,"evicted":1,"max_devices":3}"""
                        o.startsWith("NF") -> 404 to """{"error":"not_found"}"""
                        o.startsWith("LIM") -> 409 to """{"error":"limit","quota":3,"window_days":30,"next_at":${until}}"""
                        o.startsWith("RL") -> 429 to """{"error":"rate_limited"}"""
                        o.startsWith("EXP") -> 410 to """{"error":"expired","expire":1}"""
                        o.startsWith("NC") -> 503 to """{"error":"not_configured"}"""
                        else -> 400 to """{"error":"bad_request"}"""
                    }
                }
                else -> 200 to """{"ok":true}"""
            }
        }
        DeskBeacon.testOverride = Triple("http://127.0.0.1:$port", "selftest", "k")
        DeskBeacon.testSponsorKey = java.util.Base64.getEncoder().encodeToString(kp.public.encoded)
        try {
            DeskBeacon.testResetConfig(); Settings.set("beacon_etag", "")
            // 1 未赞助：推荐位显示
            DeskBeacon.fetchConfig()
            require(!DeskBeacon.isSponsor && DeskBeacon.slot("about")?.id == 7L) { "未赞助时推荐位应显示" }
            val cfgReq = reqs.first { it.contains("/config") }
            require(cfgReq.contains("iid=$iid")) { "config 请求里的 iid 不是本机安装 ID：$cfgReq" }
            // 2 赞助（签名对本机）：推荐位全部隐藏
            sponsor = """{"until":$until,"iat":$iat,"sig":"${sign("selftest", iid, until, iat)}"}"""
            DeskBeacon.fetchConfig()
            require(DeskBeacon.isSponsor && DeskBeacon.sponsorUntil == until) { "带有效签名的 sponsor 没识别为赞助者" }
            require(DeskBeacon.slot("about") == null && DeskBeacon.slot("home_bottom") == null) { "赞助者仍显示推荐位" }
            // 3 签名给别的设备 / 被改过 / 已过期 → 不算
            sponsor = """{"until":$until,"iat":$iat,"sig":"${sign("selftest", "OtherDevice0123456789", until, iat)}"}"""
            DeskBeacon.fetchConfig(); require(!DeskBeacon.isSponsor && DeskBeacon.slot("about") != null) { "别的设备的签名被当成本机赞助" }
            sponsor = """{"until":${until + 1},"iat":$iat,"sig":"${sign("selftest", iid, until, iat)}"}"""
            DeskBeacon.fetchConfig(); require(!DeskBeacon.isSponsor) { "改过到期时间的签名被接受" }
            val past = System.currentTimeMillis() - 1000
            sponsor = """{"until":$past,"iat":$iat,"sig":"${sign("selftest", iid, past, iat)}"}"""
            DeskBeacon.fetchConfig(); require(!DeskBeacon.isSponsor) { "已过期的赞助仍生效" }
            // 4 订单号绑定：成功后去掉 ETag 重拉 config；各错误码
            sponsor = null; DeskBeacon.fetchConfig()
            Settings.set("beacon_etag", "\"stale\"")
            val n0 = reqs.size
            sponsor = """{"until":$until,"iat":$iat,"sig":"${sign("selftest", iid, until, iat)}"}"""
            val ok = DeskBeacon.bindSponsor(" OK2026112900001 ")
            require(ok.code == "ok" && ok.until == until && ok.evicted == 1 && ok.maxDevices == 3) { "绑定成功解析不对：$ok" }
            val bindReq = reqs.drop(n0).first { it.contains("/sponsors/bind") }
            require(bindReq.contains("\"iid\":\"$iid\"") && bindReq.contains("\"order_no\":\"OK2026112900001\"")) { "绑定请求体不对：$bindReq" }
            val refetch = reqs.drop(n0).firstOrNull { it.contains("/config") } ?: error("绑定成功后没重拉 config")
            require(!refetch.contains("stale")) { "绑定后重拉 config 仍带旧 ETag：$refetch" }
            require(DeskBeacon.isSponsor && DeskBeacon.slot("about") == null) { "绑定成功后推荐位没隐藏" }
            val codes = listOf("NF1", "LIM1", "RL1", "EXP1", "NC1", "BAD1").map { DeskBeacon.bindSponsor(it) }
            require(codes.map { it.code } == listOf("not_found", "limit", "rate_limited", "expired", "not_configured", "bad_request")) { "错误码映射不对：${codes.map { it.code }}" }
            require(codes[1].nextAt == until) { "limit 的 next_at 没解析" }
            val msgs = (codes + ok).map { bindMessage(it) }
            require(msgs.all { it.isNotBlank() } && msgs.last().contains("已关联") || I18n.english) { "提示文案不对：$msgs" }
            // 5 设备 ID 一致：下单链接 custom_order_id=<appId>:<installId>
            val u = DeskBeacon.donateUrl("plan123")
            val custom = java.net.URLDecoder.decode(u.substringAfter("custom_order_id="), "UTF-8")
            require(custom == "selftest:$iid" && u.contains("plan_id=plan123&product_type=0")) { "下单链接不对：$u" }
            // 6 后台不可达 → network
            val (deadPort, deadClose) = mockBeacon { _, _, _ -> 200 to "{}" }; deadClose()
            DeskBeacon.testOverride = Triple("http://127.0.0.1:$deadPort", "selftest", "k")
            val net = DeskBeacon.bindSponsor("OK1"); require(net.code == "network") { "不可达应为 network：$net" }
            return "设备 ID ${iid.take(6)}…（${iid.length} 位）；config iid / custom_order_id / 绑定 iid 一致；签名赞助 → 推荐位隐藏（about、home_bottom）；别的设备 / 改过 / 过期签名不生效；绑定 ok（重拉 config、无旧 ETag）+ 6 个错误码 + network"
        } finally {
            close(); DeskBeacon.testOverride = null; DeskBeacon.testSponsorKey = null; DeskBeacon.testResetConfig(); Settings.set("beacon_etag", ""); cleanBeaconFiles()
        }
    }

    /** 基础统计：同意过说明、统计开关关 → 只报手机 ESSENTIAL 的 5 种事件（os 只报 Windows、dev 空、不带 osv/arch）；ack/mute 等非基础事件不报；没同意 → 什么都不报 */
    private fun essentialTest(): String {
        val got = java.util.concurrent.CopyOnWriteArrayList<String>()
        val (port, close) = mockBeacon { first, body, _ -> if (first.contains("/events")) got += body; 200 to "{}" }
        val oldA = DeskBeacon.analytics; val oldC = DeskBeacon.consentVer
        DeskBeacon.testOverride = Triple("http://127.0.0.1:$port", "selftest", "k")
        val ess = listOf("\$launch", "\$notice_view", "\$notice_click", "\$slot_view", "\$slot_click")
        val nonEss = listOf("\$notice_ack", "\$notice_mute", "link_rx_start", "\$crash")
        fun names(): List<String> = got.flatMap { b -> org.json.JSONObject(b).getJSONArray("ev").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("n") } } }
        fun trackAll() {
            DeskBeacon.track("\$launch")
            DeskBeacon.track("\$notice_view", mapOf("notice" to 1)); DeskBeacon.track("\$notice_click", mapOf("notice" to 1, "button" to "b"))
            DeskBeacon.track("\$notice_ack", mapOf("notice" to 1)); DeskBeacon.track("\$notice_mute", mapOf("notice" to 1))
            DeskBeacon.track("\$slot_view", mapOf("slot" to 1, "pos" to "about")); DeskBeacon.track("\$slot_click", mapOf("slot" to 1, "pos" to "about"))
            DeskBeacon.track("link_rx_start"); DeskBeacon.track("\$crash", mapOf("cls" to "X"))
        }
        try {
            require(DeskBeacon.ESSENTIAL == ess.toSet()) { "ESSENTIAL 与手机 SDK 不一致：${DeskBeacon.ESSENTIAL}" }
            // 1) 没同意：什么都不报
            DeskBeacon.enableAnalytics(false); DeskBeacon.testSetConsent(0)
            trackAll(); DeskBeacon.flush()
            require(got.isEmpty()) { "没同意说明时上报了：$got" }
            // 2) 统计开时排进带 osv/arch 的 $launch，然后关统计 → 上报时应去掉 osv/arch
            DeskBeacon.testSetConsent(DeskBeacon.CONSENT_VERSION)
            DeskBeacon.enableAnalytics(true); DeskBeacon.track("\$launch", mapOf("osv" to "10.0", "arch" to "amd64"))
            DeskBeacon.enableAnalytics(false)
            // 3) 已同意 + 统计关：只报 ESSENTIAL
            trackAll(); DeskBeacon.flush()
            val n = names(); val all = got.joinToString("\n")
            for (e in ess) require(e in n) { "统计关时基础事件 $e 没上报：$n" }
            for (e in nonEss) require(e !in n) { "统计关时上报了非基础事件 $e：$n" }
            require(got.all { org.json.JSONObject(it).let { o -> o.optString("os") == "Windows" && o.optString("dev") == "" } }) { "只有基础统计时不应带系统版本/机型：$all" }
            require(!all.contains("\"osv\"") && !all.contains("\"arch\"")) { "只有基础统计时事件里不应带 osv/arch：$all" }
            // 4) 统计开：非基础事件也报，且带 Windows 版本
            got.clear(); DeskBeacon.enableAnalytics(true)
            trackAll(); DeskBeacon.flush()
            val n2 = names()
            for (e in ess + nonEss) require(e in n2) { "统计开时 $e 没上报：$n2" }
            require(got.all { org.json.JSONObject(it).optString("os").startsWith("Windows") }) { "统计开时应带 Windows 版本：$got" }
            return "未同意：0 条；已同意 + 统计关：报 ${ess.joinToString("/")}（os 只报 Windows、dev 空、无 osv/arch），不报 ${nonEss.joinToString("/")}；统计开：全部上报"
        } finally {
            close(); DeskBeacon.testSetConsent(oldC); DeskBeacon.enableAnalytics(oldA); DeskBeacon.testOverride = null; DeskBeacon.testResetConfig(); cleanBeaconFiles()
        }
    }

    /** 用户反馈：首次启动同意框点「确定」没反应。模拟后台不可达（config 拉不到），渲染真实 BeaconOverlays，点确定后框要在下一帧消失，且不依赖 configRev */
    private fun consentOfflineTest(dir: File): String {
        val oldA = DeskBeacon.analytics; val oldC = Settings.getInt("beacon_consent", 0)
        val (deadPort, deadClose) = mockBeacon { _, _, _ -> 200 to "{}" }; deadClose()
        DeskBeacon.testOverride = Triple("http://127.0.0.1:$deadPort", "selftest", "k")
        DeskBeacon.testResetConfig(); DeskBeacon.testSetConsent(0)
        val scene = ImageComposeScene(900, 600, Density(1f)) {
            MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) { Box(Modifier.fillMaxSize()) { BeaconOverlays() } }
        }
        try {
            DeskBeacon.fetchConfig()
            require(DeskBeacon.configFailed && DeskBeacon.config == null) { "模拟不可达失败" }
            var t = 0L
            fun frames(n: Int): org.jetbrains.skia.Image { var img = scene.render(t); repeat(n) { t += 16_000_000L; img = scene.render(t) }; return img }
            val before = frames(3)
            require(OverlayProbe.consent) { "后台不可达时同意框没显示" }
            before.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes?.let { File(dir, "smoke-consent-before.png").writeBytes(it) }
            val rev0 = DeskBeacon.configRev
            DeskBeacon.acceptConsent(false)   // 「确定」按钮的 onClick
            val after = frames(2)
            after.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes?.let { File(dir, "smoke-consent-after.png").writeBytes(it) }
            require(DeskBeacon.configRev == rev0) { "测试无效：configRev 变了" }
            require(!OverlayProbe.consent) { "点确定后同意框没消失（configRev 未变、后台不可达）" }
            return "后台不可达：同意框显示 → 点确定后下一帧消失（configRev 未变）；截图 smoke-consent-before/after.png"
        } finally {
            scene.close()
            Settings.setInt("beacon_consent", oldC); DeskBeacon.testSetConsent(oldC); DeskBeacon.enableAnalytics(oldA)
            DeskBeacon.testOverride = null; DeskBeacon.testResetConfig(); cleanBeaconFiles()
        }
    }

    /** 新版本弹窗：空闲时显示；传音中（自动检查发现的）不显示、手动的照常显示；有别的弹框时排队；「跳过此版本」后关闭并记住。截图 smoke-update-dialog-{zh,en}[-dark].png */
    private fun updateDialogTest(dir: File): String {
        val busy = androidx.compose.runtime.mutableStateOf(false)
        val blocked = androidx.compose.runtime.mutableStateOf(false)
        val oldProbe = AutoUpdate.busyProbe; val oldSkip = Settings.get("upd_skip")
        AutoUpdate.busyProbe = { busy.value }
        val rel = Updater.Release("win-v9.9.9-alpha.1", "9.9.9-alpha.1", true, "### 新功能\n- **自动检查更新**：启动后台检查\n" + (1..40).joinToString("\n") { "- 第 $it 条说明" }, "https://github.com/Taocrypt/MicMask/releases", 
            listOf(Updater.Asset("MicMask-9.9.9-alpha.1-windows-x64.msi", "https://example.invalid/x.msi", 1)))
        val darkMode = androidx.compose.runtime.mutableStateOf(false)
        val oldLang = I18n.lang
        val scene = ImageComposeScene(900, 640, Density(1f)) {
            val m = if (darkMode.value) ColorSchemeMode.Dark else ColorSchemeMode.Light
            MiuixTheme(controller = remember(m) { ThemeController(m) }) { Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) { UpdateOverlay(blocked.value) } }
        }
        try {
            var t = 0L
            fun frames(n: Int = 2): org.jetbrains.skia.Image { var img = scene.render(t); repeat(n) { t += 16_000_000L; img = scene.render(t) }; return img }
            fun shot(name: String) = frames(3).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes?.let { File(dir, name).writeBytes(it) }
            AutoUpdate.testPrompt(rel, manual = false)
            I18n.set(1); frames(3)
            require(UpdateProbe.shown) { "空闲时自动检查发现的新版本没弹窗" }
            // 中英文 × 浅色 / 深色截图；按钮排法：中文应一行三个（与原来一致），英文放不下时改两行，均不折行
            val rows = StringBuilder()
            for ((lang, tag) in listOf(1 to "zh", 2 to "en")) for (dk in listOf(false, true)) {
                I18n.set(lang); darkMode.value = dk
                shot("smoke-update-dialog-$tag" + (if (dk) "-dark" else "") + ".png")
                require(UpdateProbe.shown) { "切换语言 / 主题后弹窗消失" }
                require(UpdateProbe.buttonRows in 1..3) { "按钮排法未记录" }
                if (lang == 1) require(UpdateProbe.buttonRows == 1) { "中文下按钮应一行三个，实际排法 ${UpdateProbe.buttonRows}（${UpdateProbe.buttonInfo}）" }
                rows.append("$tag${if (dk) "-dark" else ""}=${UpdateProbe.buttonRows}" + (if (!dk) "（${UpdateProbe.buttonInfo}）" else "") + " ")
            }
            I18n.set(oldLang); darkMode.value = false; frames()
            busy.value = true; frames()
            require(!UpdateProbe.shown) { "传音中不应弹自动检查的更新" }
            require(AutoUpdate.badge) { "传音中应在「关于」显示红点" }
            busy.value = false; frames()
            require(UpdateProbe.shown) { "传音停了应补弹" }
            blocked.value = true; frames()
            require(!UpdateProbe.shown) { "有公告 / 同意框时应排队" }
            blocked.value = false
            busy.value = true; AutoUpdate.testPrompt(rel, manual = true); frames()
            require(UpdateProbe.shown) { "手动检查不受传音影响" }
            AutoUpdate.skip(); frames()
            require(!UpdateProbe.shown && AutoUpdate.skipped == rel.version && !AutoUpdate.badge) { "跳过此版本后弹窗应关闭、红点消失" }
            return "空闲弹 / 传音中延后 + 红点 / 空闲补弹 / 排队 / 手动不受影响 / 跳过 均正确；按钮排法 ${rows.trim()}；截图 smoke-update-dialog-{zh,en}[-dark].png"
        } finally {
            scene.close()
            I18n.set(oldLang)
            AutoUpdate.busyProbe = oldProbe; AutoUpdate.testPrompt(null); AutoUpdate.testSkip(oldSkip)
        }
    }

    /** 双向：模拟新版手机连上电脑「接收」并声明也想收，电脑「发送」到同一台手机时复用这条会话（不另开连接），手机能收到声音 */
    private fun duplexReuse(): String {
        val oldKey = DeskLink.inputKey
        DeskLink.startReceive()
        val got = AtomicInteger()
        var phone: MmSession? = null
        try {
            require(DeskLink.rxOn) { "接收没开起来：${DeskLink.rxStatus}" }
            phone = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(MmCrypto.random(16), "selftest-duplex", "android", MmLink.CAP_SEND or MmLink.CAP_RECV), DeskLink.code, true,
                object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { got.incrementAndGet() } })
            Thread.sleep(600)
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", MmLink.DEFAULT_PORT, "selftest-duplex", "000000".replace("0", "1"))
            val end = System.currentTimeMillis() + 5000
            while (got.get() < 50 && System.currentTimeMillis() < end) Thread.sleep(50)
            require(got.get() >= 50) { "手机在同一条会话上只收到 ${got.get()} 帧；${DeskLink.txStatus} ${DeskLink.txError}" }
            require(DeskLink.duplex) { "界面没显示双向" }
            DeskLink.stopSend()
            Thread.sleep(300)
            require(!phone.closed) { "停止发送把接收会话也关了：${phone.closeReason}" }
            return "复用接收会话双向：手机收到 ${got.get()} 帧；停止发送后接收会话仍在"
        } finally {
            DeskLink.stopSend(); phone?.close(); DeskLink.stopReceive(remember = false); DeskLink.setInput(oldKey)
            SavedDevices.list.filter { it.name == "selftest-duplex" }.forEach { SavedDevices.remove(it.id) }
            Thread.sleep(500)
        }
    }

    /**
     * 输入通道 = 手机麦克风时回传给同一台手机（alpha.6 之后的版本不再阻断，只提示；alpha.3–alpha.6 是硬阻断）：
     *  ① 发送复用来源手机的接收会话 → 照常回传、标记 relaySame；② 另开一条连接到同一台手机（设备 ID 相同）→ 照常回传、标记；
     *  ③ 发给另一台设备 → 正常转发、不标记，「已发」电平取转发的音频（不是 −120）。
     */
    private fun relayLoop(): String {
        val oldKey = DeskLink.inputKey
        val idA = MmCrypto.random(16)
        val codeA = "135791"
        val gotA = AtomicInteger(); val gotB = AtomicInteger()
        var phone: MmSession? = null
        var feeder: Thread? = null
        val srvA = MmLinkServer(linkPort(), MmLinkConfig(idA, "selftest-relayA", "android", MmLink.CAP_RECV), { codeA },
            { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { gotA.incrementAndGet() } } }, {})
        val srvB = MmLinkServer(linkPort(), MmLinkConfig(MmCrypto.random(16), "selftest-relayB", "android", MmLink.CAP_RECV), { codeA },
            { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { gotB.incrementAndGet() } } }, {})
        srvA.start(); srvB.start()
        DeskLink.startReceive()
        val r = ArrayList<String>()
        fun waitFor(ms: Long, c: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (!c() && System.currentTimeMillis() < end) Thread.sleep(50); return c() }
        try {
            require(DeskLink.rxOn) { "接收没开起来：${DeskLink.rxStatus}" }
            // 手机 A：往电脑「接收」发声音（双向能力，便于测①）
            phone = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(idA, "selftest-relayA", "android", MmLink.CAP_SEND or MmLink.CAP_RECV), DeskLink.code, true,
                object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { gotA.incrementAndGet() } })
            val ph = phone
            feeder = Thread({ val f = ShortArray(MmLink.FRAME) { (6000 * Math.sin(it / 8.0)).toInt().toShort() }; try { while (!ph.closed) { ph.sendPcm(f); Thread.sleep(10) } } catch (_: InterruptedException) {} }, "relay-feed").apply { isDaemon = true; start() }
            Thread.sleep(600)
            DeskLink.setInput("phone")
            // ① 复用同一条会话
            DeskLink.startSend("127.0.0.1", MmLink.DEFAULT_PORT, "selftest-relayA", DeskLink.code)
            require(waitFor(5000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "①没连上：${DeskLink.txError}" }
            require(waitFor(3000) { DeskLink.relaySame }) { "①复用来源会话时没标记「同一台手机」" }
            val a0 = gotA.get(); Thread.sleep(1000)
            require(gotA.get() - a0 >= 30) { "①没有回传给来源手机：1 秒 ${gotA.get() - a0} 帧（alpha.6 之后应照常回传）" }
            r += "①复用会话：照常回传，1 秒 ${gotA.get() - a0} 帧"
            DeskLink.stopSend(); Thread.sleep(300)
            // ② 另开连接到同一台手机（同设备 ID 的另一个端口）：手机 A 的接收会话改成只发不收，电脑就会另开连接
            feeder.interrupt(); ph.close(); Thread.sleep(300)
            val ph2 = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(idA, "selftest-relayA", "android", MmLink.CAP_SEND), DeskLink.code, true, object : MmSessionListener {})
            phone = ph2
            feeder = Thread({ val f = ShortArray(MmLink.FRAME) { (6000 * Math.sin(it / 8.0)).toInt().toShort() }; try { while (!ph2.closed) { ph2.sendPcm(f); Thread.sleep(10) } } catch (_: InterruptedException) {} }, "relay-feed2").apply { isDaemon = true; start() }
            Thread.sleep(600)
            DeskLink.startSend("127.0.0.1", srvA.boundPort, "selftest-relayA2", codeA)
            require(waitFor(9000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "②没连上：${DeskLink.txError}" }
            require(waitFor(3000) { DeskLink.relaySame }) { "②另开连接到同一手机时没标记「同一台手机」" }
            val a1 = gotA.get(); Thread.sleep(1000)
            require(gotA.get() - a1 >= 30) { "②没有回传给来源手机：1 秒 ${gotA.get() - a1} 帧" }
            r += "②另开连接：照常回传，1 秒 ${gotA.get() - a1} 帧"
            DeskLink.stopSend(); Thread.sleep(300)
            // ③ 发给另一台设备：正常转发，电平非静音
            DeskLink.relayLevel.drain()
            DeskLink.startSend("127.0.0.1", srvB.boundPort, "selftest-relayB", codeA)
            require(waitFor(5000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "③没连上：${DeskLink.txError}" }
            require(waitFor(4000) { gotB.get() >= 50 }) { "③另一台设备只收到 ${gotB.get()} 帧" }
            require(!DeskLink.relaySame) { "③误判为同一台手机" }
            val (avg, pk) = DeskLink.relayLevel.drain()
            require(pk > -40f) { "③转发电平 $pk dBFS（应是转发的正弦）" }
            r += "③转发到另一台：收到 ${gotB.get()} 帧，转发电平 平均 ${"%.1f".format(avg)} / 峰值 ${"%.1f".format(pk)} dBFS"
            return r.joinToString("；")
        } finally {
            DeskLink.stopSend(); feeder?.interrupt(); phone?.close(); DeskLink.stopReceive(remember = false); DeskLink.setInput(oldKey)
            srvA.stop(); srvB.stop()
            SavedDevices.list.filter { it.name.startsWith("selftest-relay") }.forEach { SavedDevices.remove(it.id) }
            Thread.sleep(500)
        }
    }

    /**
     * 12-18 selfloop（连线）：手机 A 往电脑「接收」发声音；「请手机代为变声」开着。
     *  ① 输入 = 手机麦克风，另开连接发给 A（同设备 ID）：A 收到的意图从头到尾都不带 CAP_VC_REQ，界面标自回环，照常回传原声；
     *  ② 输入 = 电脑本机声源（测试正弦），发给 A：意图带 CAP_VC_REQ（照旧代为变声）；
     *  ③ 输入 = 手机麦克风，发给另一台 B：意图带 CAP_VC_REQ（不是自回环）。
     */
    private fun selfLoopVc(): String {
        val oldKey = DeskLink.inputKey; val oldVc = DeskLink.vcReq
        val idA = MmCrypto.random(16)
        val code = "246802"
        val vcSeenA = java.util.concurrent.atomic.AtomicBoolean(false); val capsA = AtomicInteger()
        val vcSeenB = java.util.concurrent.atomic.AtomicBoolean(false); val capsB = AtomicInteger()
        val gotA = AtomicInteger()
        fun lst(seen: java.util.concurrent.atomic.AtomicBoolean, n: AtomicInteger, got: AtomicInteger?) = object : MmSessionListener {
            override fun onPcm(s: MmSession, pcm: ShortArray) { got?.incrementAndGet() }
            override fun onCaps(s: MmSession, peer: MmCaps) { n.incrementAndGet(); if (peer.vcReq) seen.set(true) }
        }
        val srvA = MmLinkServer(linkPort(), MmLinkConfig(idA, "selftest-loopA", "android", MmLink.CAP_RECV or MmLink.CAP_VC_NODE), { code }, { lst(vcSeenA, capsA, gotA) }, {})
        val srvB = MmLinkServer(linkPort(), MmLinkConfig(MmCrypto.random(16), "selftest-loopB", "android", MmLink.CAP_RECV or MmLink.CAP_VC_NODE), { code }, { lst(vcSeenB, capsB, null) }, {})
        srvA.start(); srvB.start()
        DeskLink.startReceive()
        var phone: MmSession? = null; var feeder: Thread? = null
        val r = ArrayList<String>()
        fun waitFor(ms: Long, c: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (!c() && System.currentTimeMillis() < end) Thread.sleep(50); return c() }
        try {
            require(DeskLink.rxOn) { "接收没开起来：${DeskLink.rxStatus}" }
            // 手机 A 只发（电脑会另开连接，与用户日志一致）
            val ph = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(idA, "selftest-loopA", "android", MmLink.CAP_SEND), DeskLink.code, true, object : MmSessionListener {})
            phone = ph
            feeder = Thread({ val f = ShortArray(MmLink.FRAME) { (6000 * Math.sin(it / 8.0)).toInt().toShort() }; try { while (!ph.closed) { ph.sendPcm(f); Thread.sleep(10) } } catch (_: InterruptedException) {} }, "loop-feed").apply { isDaemon = true; start() }
            Thread.sleep(600)
            DeskLink.changeVcReq(true)
            DeskLink.setInput("phone")
            // ①（从设备列表点 = 带已保存设备 ID；USB 下地址都是 127.0.0.1，只按 ID 认）
            DeskLink.startSend("127.0.0.1", srvA.boundPort, "selftest-loopA", code, savedId = DeskLink.hex(idA))
            require(waitFor(9000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "①没连上：${DeskLink.txError}" }
            require(waitFor(3000) { capsA.get() > 0 && DeskLink.txSelfLoop }) { "①没判出自回环（caps ${capsA.get()}，selfLoop=${DeskLink.txSelfLoop}）" }
            val a0 = gotA.get(); Thread.sleep(1000)
            require(!vcSeenA.get()) { "①发给来源手机时意图带了 CAP_VC_REQ（会被代为变声）" }
            require(!DeskLink.txVc() && DeskLink.vcReq) { "①应只是这次不请，开关保留" }
            require(gotA.get() - a0 >= 30) { "①没有回传原声：1 秒 ${gotA.get() - a0} 帧" }
            r += "①手机A→手机A：意图无 CAP_VC_REQ（收到 CAPS ${capsA.get()} 次），回传原声 1 秒 ${gotA.get() - a0} 帧"
            DeskLink.stopSend(); Thread.sleep(400)
            // ②
            vcSeenA.set(false)
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", srvA.boundPort, "selftest-loopA", code)
            require(waitFor(9000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "②没连上：${DeskLink.txError}" }
            require(waitFor(3000) { vcSeenA.get() }) { "②电脑本机声源发给手机应照旧请代为变声" }
            require(!DeskLink.txSelfLoop && DeskLink.txVc()) { "②误判自回环" }
            r += "②电脑声源→手机A：意图带 CAP_VC_REQ"
            DeskLink.stopSend(); Thread.sleep(400)
            // ③
            DeskLink.setInput("phone")
            DeskLink.startSend("127.0.0.1", srvB.boundPort, "selftest-loopB", code)
            require(waitFor(9000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "③没连上：${DeskLink.txError}" }
            require(waitFor(3000) { vcSeenB.get() }) { "③手机A→手机B 应照旧请代为变声" }
            require(!DeskLink.txSelfLoop) { "③误判自回环" }
            r += "③手机A→手机B：意图带 CAP_VC_REQ"
            DeskLink.stopSend(); Thread.sleep(400)
            // ④ 手填地址（不带设备 ID）发给手机 A：连上前猜不出，握手后按真实设备 ID 改成不请代为变声
            DeskLink.startSend("127.0.0.1", srvA.boundPort, "selftest-loopA", code)
            require(waitFor(9000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "④没连上：${DeskLink.txError}" }
            require(waitFor(3000) { DeskLink.txSelfLoop && !DeskLink.txVc() }) { "④握手后没改成自回环" }
            val ses4 = srvA.sessions().lastOrNull()
            require(waitFor(3000) { srvA.sessions().lastOrNull()?.peerCaps?.vcReq == false }) { "④手机 A 最后收到的意图仍带 CAP_VC_REQ：${ses4?.peerCaps}" }
            r += "④手填地址→手机A：握手后撤掉 CAP_VC_REQ"
            return r.joinToString("；")
        } finally {
            DeskLink.stopSend(); feeder?.interrupt(); phone?.close(); DeskLink.stopReceive(remember = false)
            if (DeskLink.vcReq != oldVc) DeskLink.changeVcReq(oldVc)
            if (DeskLink.rxOn) DeskLink.stopReceive(remember = false)
            DeskLink.setInput(oldKey)
            srvA.stop(); srvB.stop()
            SavedDevices.list.filter { it.name.startsWith("selftest-loop") }.forEach { SavedDevices.remove(it.id) }
            Thread.sleep(500)
        }
    }

    /** reg query 输出样例（三个录音端点：内置麦、蓝牙耳机、USB 麦克风=默认） */
    private val REG_SAMPLE = """
HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{aaaa}
    DeviceState    REG_DWORD    0x1
    Role:0    REG_BINARY    E8070B00040014000A0000000000E803

HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{aaaa}\Properties
    {a45c254e-df1c-4efd-8020-67d146a850e0},2    REG_SZ    Microphone
    {b3f8fa53-0004-438e-9003-51a46e139bfc},6    REG_SZ    Realtek(R) Audio
    {1da5d803-d492-4edd-8c23-e0c0ffee7f0e},0    REG_DWORD    0x4
    {b3f8fa53-0004-438e-9003-51a46e139bfc},2    REG_SZ    {1}.HDAUDIO\FUNC_01&VEN_10EC

HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{bbbb}
    DeviceState    REG_DWORD    0x1

HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{bbbb}\Properties
    {a45c254e-df1c-4efd-8020-67d146a850e0},2    REG_SZ    Headset
    {b3f8fa53-0004-438e-9003-51a46e139bfc},6    REG_SZ    AirPods Pro Hands-Free
    {1da5d803-d492-4edd-8c23-e0c0ffee7f0e},0    REG_DWORD    0x5
    {b3f8fa53-0004-438e-9003-51a46e139bfc},2    REG_SZ    {2}.\\?\BTHHFENUM#{0000111e}

HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{cccc}
    DeviceState    REG_DWORD    0x1
    Role:0    REG_BINARY    EA070B00060018000C0000000000E803

HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{cccc}\Properties
    {a45c254e-df1c-4efd-8020-67d146a850e0},2    REG_SZ    Microphone
    {b3f8fa53-0004-438e-9003-51a46e139bfc},6    REG_SZ    USB Audio Device
    {1da5d803-d492-4edd-8c23-e0c0ffee7f0e},0    REG_DWORD    0x4
    {b3f8fa53-0004-438e-9003-51a46e139bfc},2    REG_SZ    {1}.USB\VID_0D8C&PID_0014

HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture\{0.0.1.00000000}.{dddd}
    DeviceState    REG_DWORD    0x4
""".trimIndent()

    // ================================================================ 协议修订 2（12-09）电脑端自测（不调 tr()）

    /** 协议修订 2 界面离屏渲染（中 / 英）：手机音色三种状态 + 确认、多台接收列表、立体声开关；存 smoke-proto2-{zh,en}.png */
    private fun renderProto2(dir: File): String {
        val oldMulti = DeskLink.rxMulti; val oldTx = DeskLink.stereoTx; val oldLang = I18n.lang
        val items = listOf(com.taocrypt.micmask.link.MmVoiceItem("a", "Atri", 1), com.taocrypt.micmask.link.MmVoiceItem("b", "Hutao"), com.taocrypt.micmask.link.MmVoiceItem("c", "Nahida"))
        val res = ArrayList<String>()
        dir.mkdirs()
        try {
            DeskLink.changeRxMulti(true); DeskLink.changeStereoTx(true)
            val lv = AudioIO.Level().apply { observe(ShortArray(480) { (8000 * Math.sin(it / 5.0)).toInt().toShort() }) }
            DeskLink.setTestUi(mapOf(
                "k1" to PhoneVoice("k1", "Pixel 8", 2, items, "a", "Atri", VI.ST_LIVE, msg = ""),
                "k2" to PhoneVoice("k2", "Xiaomi 14", 2, items, "b", "Hutao", VI.ST_NODE, confirm = "c"),
                "k3" to PhoneVoice("k3", "Galaxy S21", 1),
                "k4" to PhoneVoice("k4", "Redmi Note", 0)),
                listOf(DeskLink.RxRow("k1", "Pixel 8", "Loss 0.0% · jitter 2.1 ms · buffer 40/40 ms · Opus", 0f, false, true, lv),
                    DeskLink.RxRow("k2", "Xiaomi 14", "Loss 0.3% · jitter 5.0 ms · buffer 60/60 ms · PCM stereo", -3f, true, false, lv)))
            for (lang in listOf(1, 2)) {
                I18n.set(lang)
                val scene = ImageComposeScene(560, 1500, Density(1f)) {
                    MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.Light) }) {
                        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) {
                            PhoneVoiceBlock(listOf("k1", "k2", "k3", "k4")); MultiRxBlock(); StereoRxRow(); StereoTxRows(false)
                        }
                    }
                }
                try {
                    var img = scene.render(0); for (i in 1..5) img = scene.render(i * 16_000_000L)
                    val bmp = org.jetbrains.skia.Bitmap.makeFromImage(img)
                    var dark = 0
                    for (y in 0 until bmp.height step 4) for (x in 0 until bmp.width step 4) { val c = bmp.getColor(x, y); if (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF) < 300) dark++ }
                    val name = if (lang == 1) "zh" else "en"
                    img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes?.let { File(dir, "smoke-proto2-$name.png").writeBytes(it) }
                    require(dark > 50) { "协议修订 2 界面（lang=$lang）几乎没画出东西：$dark" }
                    res += "$name 深色点 $dark"
                } finally { scene.close() }
            }
        } finally { DeskLink.setTestUi(null, null); DeskLink.changeRxMulti(oldMulti); DeskLink.changeStereoTx(oldTx); I18n.set(oldLang) }
        return res.joinToString("；") + "；PNG smoke-proto2-{zh,en}.png"
    }

    /** Goertzel：[x] 中 [f] Hz 的能量（[ch] 声道交错时取第 [c] 声道） */
    private fun tone(x: ShortArray, f: Double, ch: Int = 1, c: Int = 0): Double {
        val n = x.size / ch; val w = 2 * Math.PI * f / MmLink.SR; val k = 2 * Math.cos(w)
        var s1 = 0.0; var s2 = 0.0
        for (i in 0 until n) { val s0 = x[i * ch + c] + k * s1 - s2; s2 = s1; s1 = s0 }
        return s1 * s1 + s2 * s2 - k * s1 * s2
    }
    private fun waitUntil(ms: Long, c: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (!c() && System.currentTimeMillis() < end) Thread.sleep(30); return c() }

    /** B9a 混音纯函数：软限幅（≤ −1 dBFS 原样、单调、不超 32767）、三路正弦混音频谱三个峰、淡出、两路满幅限幅不回绕 */
    private fun mixMath(): String {
        val t = MixMath.THRESH
        require(MixMath.softLimit(t) == t && MixMath.softLimit(-1000) == -1000) { "−1 dBFS 以内应原样" }
        var prev = -1
        for (x in t..200_000 step 97) { val y = MixMath.softLimit(x); require(y >= prev && y <= 32767) { "softLimit($x)=$y 不单调或超限" }; prev = y; require(MixMath.softLimit(-x) == -y) { "不对称" } }
        val n = 4800
        fun sine(f: Double, a: Int) = ShortArray(n) { (a * Math.sin(2 * Math.PI * f * it / MmLink.SR)).toInt().toShort() }
        val a = sine(300.0, 6000); val b = sine(700.0, 6000); val c = sine(1500.0, 6000)
        val out = ShortArray(n)
        val lim = MixMath.mix(listOf(a, b, c), floatArrayOf(1f, 1f, 1f), BooleanArray(3), out, n, 1)
        require(lim == 0) { "正常音量不该限幅（$lim）" }
        val e = listOf(300.0, 700.0, 1500.0).map { tone(out, it) }; val off = tone(out, 1100.0)
        require(e.all { it > off * 1000 }) { "混音后三个峰不明显：$e vs $off" }
        // 静音一路（增益 0）
        MixMath.mix(listOf(a, b), floatArrayOf(1f, 0f), BooleanArray(2), out.also { }, n, 1)
        require(tone(out, 700.0) < tone(out, 300.0) / 1e6) { "增益 0 的一路没静音" }
        // 淡出：最后一个样本接近 0
        val dc = ShortArray(480) { 20000 }; val o2 = ShortArray(480)
        MixMath.mix(listOf(dc), floatArrayOf(1f), booleanArrayOf(true), o2, 480, 1)
        require(o2[0] > 19000 && o2[479] < 200) { "淡出不对：首 ${o2[0]} 尾 ${o2[479]}" }
        // 两路满幅相加：限幅、不回绕
        val big = ShortArray(480) { 30000 }; val o3 = ShortArray(480)
        val l3 = MixMath.mix(listOf(big, big), floatArrayOf(1f, 1f), BooleanArray(2), o3, 480, 1)
        require(l3 == 480 && o3.all { it in t..32767 }) { "满幅相加限幅不对：$l3 ${o3[0]}" }
        return "softLimit 单调对称、三峰混音 0 限幅、静音 / 淡出 / 满幅限幅（${o3[0]}）正确"
    }

    /** B9b：DeskPlayout 单声道 / 立体声切换、readCh 复制与 (L+R)/2，漂移裁剪后左右不错位（共享 MmPlayoutN） */
    private fun playoutStereo(): String {
        val pb = DeskPlayout(); pb.jitterMs = 5f
        val st = ShortArray(960) { if (it % 2 == 0) 1000 else -3000 }
        val o = ShortArray(960)
        repeat(20) { pb.writeCh(st, 2) }
        require(pb.stereo && pb.srcChannels == 2) { "写立体声后没进双声道" }
        var ok = 0
        // 起播 2 ms 淡入：左右按同一比例，右 = −3 × 左
        repeat(10) { if (pb.readCh(o, 480, 2) == 480) { ok++; for (i in 0 until 480) require(kotlin.math.abs(o[2 * i + 1] + 3 * o[2 * i]) <= 3) { "L/R 错位 i=$i ${o[2 * i]}/${o[2 * i + 1]}" } } }
        require(ok > 0 && o[400] == 1000.toShort() && o[401] == (-3000).toShort()) { "立体声读出不对：${o[400]}/${o[401]}" }
        pb.readCh(o, 480, 1)
        require(o[200] == ((1000 - 3000) / 2).toShort()) { "立体声读成单声道应为 (L+R)/2，实际 ${o[200]}" }
        // 回到单声道：旧路径；双声道读法复制到两个声道
        val mono = ShortArray(480) { 1234 }
        repeat(20) { pb.write(mono) }
        require(!pb.stereo) { "写单声道后没回到单声道" }
        var dup = false
        repeat(10) { if (pb.readCh(o, 480, 2) == 480) dup = o[100] == 1234.toShort() && o[101] == 1234.toShort() }
        require(dup) { "单声道读成双声道应复制到两个声道" }
        // 漂移：对方时钟快 1%，120 秒，左右始终不错位
        val p2 = DeskPlayout(); p2.jitterMs = 10f
        var frames = 0L; var bad = 0
        val f = ShortArray(960); var ph = 0L
        for (i in 0 until 12_000) {
            repeat(if (i % 100 == 0) 2 else 1) { for (k in 0 until 480) { val v = (3000 * Math.sin(ph * 0.05)).toInt().toShort(); f[2 * k] = v; f[2 * k + 1] = (-v).toShort(); ph++ }; p2.writeCh(f, 2) }
            if (p2.readCh(o, 480, 2) == 480) { frames++; for (k in 0 until 480) if (o[2 * k] + o[2 * k + 1] !in -2..2) bad++ }
        }
        require(bad == 0) { "漂移裁剪后左右错位 $bad 个样本" }
        require(p2.trimmedMs in 600..2400) { "立体声漂移裁剪 ${p2.trimmedMs} ms（期望约 1200）" }
        return "单↔立体声切换、复制 / (L+R)/2 正确；1% 漂移 120 秒：裁剪 ${p2.trimmedMs} ms、左右错位 0、水位 ${p2.sizeMs()} ms"
    }

    /** 模拟手机（接收 + 发送，可选音色控制）的服务端 */
    private class FakePhone(val name: String, extra: Int, val rxPref: Int = MmLink.CODEC_OPUS, var allowVoice: Boolean = false, val stereoRx: Boolean = false, platform: String = "android") {
        val id = MmCrypto.random(16)
        val got = AtomicInteger(); val gotCh2 = AtomicInteger()
        @Volatile var lastCodec = -1
        @Volatile var ses: MmSession? = null
        val voiceReqs = AtomicInteger()
        @Volatile var state = 0
        @Volatile var cur = "v1"
        val items = listOf(com.taocrypt.micmask.link.MmVoiceItem("v1", "音色一", 1), com.taocrypt.micmask.link.MmVoiceItem("v2", "音色二"), com.taocrypt.micmask.link.MmVoiceItem("v3", "音色三"))
        val lastStereo = java.util.concurrent.atomic.AtomicReference<ShortArray?>()
        val code = "975310"
        val srv: MmLinkServer
        init {
            srv = MmLinkServer(0, MmLinkConfig(id, name, platform, MmLink.CAP_RECV or MmLink.CAP_SEND, rxPref, extraCaps = extra or (if (stereoRx) MmLink.CAP_STEREO_RX else 0),
                dynCaps = { if (allowVoice) MmLink.CAP_VOICE_CTL else 0 }, voiceCtlAllowed = { allowVoice }), { code },
                { object : MmSessionListener {
                    override fun onPcm(s: MmSession, pcm: ShortArray) { got.incrementAndGet(); lastCodec = s.rxCodec }
                    override fun onPcmCh(s: MmSession, pcm: ShortArray, ch: Int) { gotCh2.incrementAndGet(); lastCodec = s.rxCodec; lastStereo.set(pcm.copyOf()) }
                    override fun onVoiceReq(s: MmSession, req: com.taocrypt.micmask.link.MmVoiceReq) {
                        voiceReqs.incrementAndGet()
                        when (req.op) {
                            com.taocrypt.micmask.link.MmVoiceReq.OP_SWITCH -> {
                                if (items.none { it.id == req.id }) { s.sendVoiceInfo(VI(VI.KIND_REPLY, req.reqId, VI.R_NO_SUCH, state)); return }
                                s.sendVoiceInfo(VI(VI.KIND_REPLY, req.reqId, VI.R_STARTED, state))
                                Thread({ Thread.sleep(120); cur = req.id; s.sendVoiceInfo(VI(VI.KIND_PUSH, 0, VI.R_OK, state, cur, items.first { it.id == cur }.label)) }, "fake-switch").apply { isDaemon = true }.start()
                            }
                            else -> s.sendVoiceInfo(VI(VI.KIND_REPLY, req.reqId, VI.R_OK, state, cur, items.first { it.id == cur }.label, items))
                        }
                    }
                } }, { s -> ses = s })
            srv.start()
        }
        val port get() = srv.boundPort
        val key get() = DeskLink.hex(id)
        fun stop() { srv.stop(); SavedDevices.remove(key) }
    }

    /** A11：电脑发送固定 Opus（会话锁）、接收偏好 PCM；模拟手机跟随 → 手机发 PCM、电脑发 Opus；手机重发 CAPS 后电脑仍 Opus；接收中改接收编码 → 手机当场换 */
    private fun codecSplit(): String {
        val oldKey = DeskLink.inputKey; val oldMode = DeskLink.codecMode; val oldRx = DeskLink.rxCodecPref
        val ph = FakePhone("selftest-split", 0, rxPref = MmLink.CODEC_PCM16)
        var feeder: Thread? = null
        try {
            DeskLink.setRxCodec(1)            // 接收 PCM
            DeskLink.setCodec(1)              // 发送固定 Opus
            DeskLink.startReceive()
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", ph.port, "selftest-split", ph.code)
            require(waitUntil(5000) { ph.ses?.peerCaps != null && ph.got.get() > 20 }) { "模拟手机没收到电脑的声音：${DeskLink.txError}" }
            val s = ph.ses!!
            feeder = Thread({ val f = ShortArray(MmLink.FRAME) { (4000 * Math.sin(it / 7.0)).toInt().toShort() }; try { while (!s.closed) { s.sendPcm(f); Thread.sleep(10) } } catch (_: InterruptedException) {} }, "split-feed").apply { isDaemon = true; start() }
            require(waitUntil(3000) { ph.lastCodec == MmLink.CODEC_OPUS }) { "电脑固定 Opus，手机收到编码 ${ph.lastCodec}" }
            require(waitUntil(3000) { s.txCodec == MmLink.CODEC_PCM16 }) { "电脑接收偏好 PCM，手机发送编码 ${s.txCodec}" }
            // 手机改自己的接收偏好（重发 CAPS，偏好 Opus → PCM 以外的值）：电脑发送仍是锁定的 Opus（12-08 遗留 / 探针 T4 的反面）
            s.setRxPrefer(MmLink.CODEC_OPUS); Thread.sleep(400); s.setRxPrefer(MmLink.CODEC_PCM16); Thread.sleep(600)
            val before = ph.lastCodec
            require(before == MmLink.CODEC_OPUS) { "手机重发能力后电脑发送被改成 $before（会话锁没生效）" }
            // 接收中改接收编码 → Opus：手机当场改
            DeskLink.setRxCodec(0)
            require(waitUntil(3000) { s.txCodec == MmLink.CODEC_OPUS }) { "接收中改接收编码为 Opus，手机仍发 ${s.txCodec}" }
            // 发送中改发送编码 → 固定 PCM：立即生效
            DeskLink.setCodec(2)
            require(waitUntil(3000) { ph.lastCodec == MmLink.CODEC_PCM16 }) { "发送中改固定 PCM，手机收到 ${ph.lastCodec}" }
            // 改回跟随：跟手机的接收偏好（PCM）
            DeskLink.setCodec(0)
            require(waitUntil(2000) { ph.lastCodec == MmLink.CODEC_PCM16 }) { "跟随手机（偏好 PCM），收到 ${ph.lastCodec}" }
            return "电脑→手机 Opus（锁定）/ 手机→电脑 PCM（跟随电脑接收偏好）；手机重发能力后仍 Opus；接收中改 Opus 手机当场换；发送中改固定 PCM 立即生效；手机拒收 ${s.rxRejected}"
        } finally {
            feeder?.interrupt(); DeskLink.stopSend(); ph.stop(); DeskLink.stopReceive(remember = false)
            DeskLink.setInput(oldKey); DeskLink.setCodec(oldMode); DeskLink.setRxCodec(oldRx)
            Thread.sleep(400)
        }
    }

    /** E8：手机没允许 → 「未允许」、拿不到列表；打开（重发 CAPS）→ 取到列表；切换成功（回应 1 + 推送）；未知音色 → 3；1.5 秒内再切 → 太频繁；「为对方变声」在跑 → 先确认 */
    private fun voiceCtl(): String {
        val oldKey = DeskLink.inputKey
        val ph = FakePhone("selftest-voice", MmLink.CAP_VOICE, allowVoice = false)
        try {
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", ph.port, "selftest-voice", ph.code)
            require(waitUntil(5000) { DeskLink.phoneVoices[ph.key] != null }) { "连上后没有手机音色状态：${DeskLink.txError}" }
            val k = ph.key
            require(waitUntil(1000) { DeskLink.phoneVoices[k]?.level == 1 }) { "手机没允许时应是「未允许」，实际 ${DeskLink.phoneVoices[k]}" }
            Thread.sleep(300)
            require(ph.voiceReqs.get() == 0 && DeskLink.phoneVoices[k]!!.items.isEmpty()) { "未允许时不应发请求 / 拿到列表" }
            ph.allowVoice = true; ph.ses!!.resendCaps()
            require(waitUntil(3000) { DeskLink.phoneVoices[k]?.items?.size == 3 }) { "允许后没取到列表：${DeskLink.phoneVoices[k]}" }
            require(DeskLink.phoneVoices[k]!!.cur == "v1") { "当前音色不对" }
            require(DeskLink.pickVoice(k, "v2")) { "切换没发出" }
            require(waitUntil(3000) { DeskLink.phoneVoices[k]?.let { it.cur == "v2" && it.pending.isEmpty() } == true }) { "切换没完成：${DeskLink.phoneVoices[k]}" }
            Thread.sleep(1600)
            DeskLink.pickVoice(k, "no-such")
            require(waitUntil(2000) { DeskLink.phoneVoices[k]?.let { it.msgErr && it.pending.isEmpty() } == true }) { "未知音色没报错" }
            DeskLink.pickVoice(k, "v3")   // 1.5 秒内第二次：共享层回「太频繁」
            require(waitUntil(2000) { DeskLink.phoneVoices[k]?.let { it.msgErr && it.pending.isEmpty() && it.cur == "v2" } == true }) { "太频繁没拒绝：${DeskLink.phoneVoices[k]}" }
            // 为对方变声在跑：先确认
            Thread.sleep(1600)
            ph.state = com.taocrypt.micmask.link.MmVoiceInfo.ST_NODE; ph.ses!!.sendVoiceInfo(com.taocrypt.micmask.link.MmVoiceInfo(1, 0, 0, ph.state, ph.cur, "音色二"))
            require(waitUntil(2000) { (DeskLink.phoneVoices[k]?.state ?: 0) and com.taocrypt.micmask.link.MmVoiceInfo.ST_NODE != 0 }) { "没收到节点状态" }
            val n0 = ph.voiceReqs.get()
            require(!DeskLink.pickVoice(k, "v3") && DeskLink.phoneVoices[k]!!.confirm == "v3" && ph.voiceReqs.get() == n0) { "节点在跑时没先要确认" }
            require(DeskLink.pickVoice(k, "v3", confirmed = true)) { "确认后没发出" }
            require(waitUntil(3000) { DeskLink.phoneVoices[k]?.cur == "v3" }) { "确认后没切换" }
            // 手机再关掉开关：回到「未允许」
            ph.allowVoice = false; ph.ses!!.resendCaps()
            require(waitUntil(2000) { DeskLink.phoneVoices[k]?.level == 1 && DeskLink.phoneVoices[k]!!.items.isEmpty() }) { "关掉开关后没回到未允许" }
            return "未允许→不发请求；允许后取到 3 个音色；切换 v2 成功；未知音色报错；1.5 s 内再切被拒；节点在跑先确认再切 v3；关掉开关回到未允许；手机共收到请求 ${ph.voiceReqs.get()} 个"
        } finally { DeskLink.stopSend(); ph.stop(); DeskLink.setInput(oldKey); Thread.sleep(300) }
    }

    /** E8：旧版手机（不声明 CAP_VOICE）→ 「版本较旧」，0 条音色请求；非 android 对端不显示 */
    private fun voiceCtlOld(): String {
        val oldKey = DeskLink.inputKey
        val ph = FakePhone("selftest-voice-old", 0, allowVoice = true)
        val pc = FakePhone("selftest-voice-pc", MmLink.CAP_VOICE, allowVoice = true, platform = "windows")
        try {
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", ph.port, "selftest-voice-old", ph.code)
            require(waitUntil(5000) { DeskLink.phoneVoices[ph.key]?.level == 0 }) { "旧版手机应显示版本较旧：${DeskLink.phoneVoices[ph.key]} ${DeskLink.txError}" }
            require(!DeskLink.pickVoice(ph.key, "v2")) { "旧版手机不应能切换" }
            Thread.sleep(500)
            require(ph.voiceReqs.get() == 0) { "向旧版手机发了 ${ph.voiceReqs.get()} 条音色请求" }
            DeskLink.stopSend(); Thread.sleep(300)
            require(DeskLink.phoneVoices[ph.key] == null) { "断开后状态没清掉" }
            DeskLink.startSend("127.0.0.1", pc.port, "selftest-voice-pc", pc.code)
            require(waitUntil(4000) { DeskLink.txPhase == DeskLink.TxPhase.ON }) { "连不上模拟电脑" }
            Thread.sleep(600)
            require(DeskLink.phoneVoices[pc.key] == null && pc.voiceReqs.get() == 0) { "对端是电脑时不应显示 / 请求手机音色" }
            return "旧版手机：版本较旧、0 条请求、断开后清掉；对端是电脑：不显示、0 条请求"
        } finally { DeskLink.stopSend(); ph.stop(); pc.stop(); DeskLink.setInput(oldKey); Thread.sleep(300) }
    }

    /** B9a：多台同时接收（上限 3）：3 台同时在混音、各自有声；第 4 台被拒（「接收端已满」）且不踢旧的；同一设备重连替换不占名额；关掉后回到单台接管 */
    private fun multiRx(): String {
        val oldMulti = DeskLink.rxMulti; val oldMax = DeskLink.rxMax
        val phones = ArrayList<MmSession>(); val feeders = ArrayList<Thread>()
        fun phone(id: ByteArray, name: String, f: Double): MmSession {
            val s = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(id, name, "android", MmLink.CAP_SEND), DeskLink.code, true, object : MmSessionListener {})
            phones += s
            feeders += Thread({ var ph = 0.0; val fr = ShortArray(MmLink.FRAME); try { while (!s.closed) { for (i in fr.indices) { fr[i] = (5000 * Math.sin(ph)).toInt().toShort(); ph += 2 * Math.PI * f / MmLink.SR }; s.sendPcm(fr); Thread.sleep(10) } } catch (_: InterruptedException) {} }, "multi-feed").apply { isDaemon = true; start() }
            return s
        }
        try {
            DeskLink.changeRxMax(3); DeskLink.changeRxMulti(true)
            DeskLink.startReceive()
            require(DeskLink.rxOn && DeskLink.rxMultiActive) { "多台接收没开起来：${DeskLink.rxStatus}" }
            val ids = List(4) { MmCrypto.random(16) }
            val a = phone(ids[0], "selftest-mA", 300.0); val b = phone(ids[1], "selftest-mB", 700.0); val c = phone(ids[2], "selftest-mC", 1500.0)
            require(waitUntil(4000) { DeskLink.mixer.list().size == 3 }) { "3 台没都进混音：${DeskLink.mixer.list().map { it.ses.peerName }}" }
            require(waitUntil(3000) { DeskLink.mixer.list().all { it.buf.size() > 0 || it.buf.underruns > 0 || it.level.peakDb > -60f } }) { "有手机的声音没进它的通道" }
            // 第 4 台：被拒，旧的不受影响
            val d = runCatching { phone(ids[3], "selftest-mD", 2500.0) }.getOrNull()
            require(d == null || waitUntil(3000) { d.closed }) { "第 4 台没被拒" }
            require(d == null || d.closeReason.contains("接收端已满")) { "第 4 台的原因不对：${d?.closeReason}" }
            require(!a.closed && !b.closed && !c.closed) { "满员时踢了已在用的" }
            require(waitUntil(2000) { DeskLink.rxFullNote.isNotEmpty() }) { "界面没提示满员" }
            // 同一设备重连：替换旧会话，不占两个名额
            val a2 = phone(ids[0], "selftest-mA", 300.0)
            require(waitUntil(3000) { a.closed && !a2.closed }) { "同一设备重连没替换旧会话（a.closed=${a.closed} a2.closed=${a2.closed} ${a2.closeReason}）" }
            require(waitUntil(2000) { DeskLink.mixer.list().size == 3 }) { "同一设备重连后混音里有 ${DeskLink.mixer.list().size} 台" }
            // 每台一行
            require(waitUntil(2500) { DeskLink.rxRows.size == 3 }) { "界面列表 ${DeskLink.rxRows.size} 行" }
            // 关掉多台：只留最近接入的那台
            DeskLink.changeRxMulti(false)
            require(waitUntil(3000) { phones.count { !it.closed } == 1 && !a2.closed }) { "关掉多台后应只留最近的一台，实际活着 ${phones.count { !it.closed }}" }
            return "3 台同时混音（各自缓冲有声）；第 4 台被拒「${d?.closeReason ?: "连接阶段被断开"}」、旧的不受影响；同一设备重连替换（仍 3 台）；关掉多台只留最近一台；混音限幅 ${DeskLink.mixer.limited}"
        } finally {
            feeders.forEach { it.interrupt() }; phones.forEach { runCatching { it.close("自测结束") } }
            DeskLink.stopReceive(remember = false); DeskLink.changeRxMulti(oldMulti); DeskLink.changeRxMax(oldMax)
            Thread.sleep(500)
        }
    }

    /** B9b：电脑立体声发送（左 440 / 右 880）→ 声明 CAP_STEREO_RX 的对端左右分离；对端发立体声给电脑接收 → 电脑按双声道收 */
    private fun stereoLoop(): String {
        val oldKey = DeskLink.inputKey; val oldTx = DeskLink.stereoTx
        val peer = FakePhone("selftest-stereo-pc", 0, stereoRx = true, platform = "windows")
        try {
            DeskLink.changeStereoTx(true)
            DeskLink.setInput("test:sine-stereo")
            DeskLink.startSend("127.0.0.1", peer.port, "selftest-stereo-pc", peer.code)
            require(waitUntil(5000) { peer.gotCh2.get() > 50 }) { "对端没收到立体声帧（单声道 ${peer.got.get()}，立体声 ${peer.gotCh2.get()}）：${DeskLink.txError}" }
            val st = peer.lastStereo.get()!!
            val l440 = tone(st, 440.0, 2, 0); val l880 = tone(st, 880.0, 2, 0); val r440 = tone(st, 440.0, 2, 1); val r880 = tone(st, 880.0, 2, 1)
            val sepL = 10 * Math.log10(l440 / l880.coerceAtLeast(1e-9)); val sepR = 10 * Math.log10(r880 / r440.coerceAtLeast(1e-9))
            require(sepL > 10 && sepR > 10) { "左右没分开：左 440/880 = ${"%.1f".format(sepL)} dB，右 880/440 = ${"%.1f".format(sepR)} dB" }
            DeskLink.stopSend(); Thread.sleep(300)
            // 反方向：对端（新版电脑）发立体声给本机接收
            DeskLink.startReceive()
            val tx = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(MmCrypto.random(16), "selftest-stereo-tx", "windows", MmLink.CAP_SEND), DeskLink.code, true, object : MmSessionListener {})
            try {
                require(waitUntil(2000) { tx.peerStereoRx }) { "本机接收没声明 CAP_STEREO_RX" }
                val f = ShortArray(960) { if (it % 2 == 0) 3000 else -3000 }
                repeat(60) { tx.sendPcmCh(f, 0, f.size, 2); Thread.sleep(10) }
                require(waitUntil(2000) { DeskLink.playBuf.stereo }) { "本机接收没按立体声写缓冲" }
            } finally { tx.close("自测结束") }
            return "电脑→对端 立体声 ${peer.gotCh2.get()} 帧（Opus ${DeskLink.stereoKbps} kbps），左 440/880 ${"%.1f".format(sepL)} dB、右 880/440 ${"%.1f".format(sepR)} dB；对端→电脑 立体声进双声道缓冲"
        } finally { DeskLink.stopSend(); peer.stop(); DeskLink.stopReceive(remember = false); DeskLink.changeStereoTx(oldTx); DeskLink.setInput(oldKey); Thread.sleep(300) }
    }

    /** B9b：对端不声明 CAP_STEREO_RX（旧版 / 手机）→ 电脑立体声发送自动按单声道发，对端 0 拒收 */
    private fun stereoOldPeer(): String {
        val oldKey = DeskLink.inputKey; val oldTx = DeskLink.stereoTx
        val peer = FakePhone("selftest-stereo-old", 0, stereoRx = false)
        try {
            DeskLink.changeStereoTx(true)
            DeskLink.setInput("test:sine-stereo")
            DeskLink.startSend("127.0.0.1", peer.port, "selftest-stereo-old", peer.code)
            require(waitUntil(5000) { peer.got.get() > 50 }) { "对端没收到声音：${DeskLink.txError}" }
            require(peer.gotCh2.get() == 0) { "对端没声明立体声却收到 ${peer.gotCh2.get()} 帧立体声" }
            require(peer.ses!!.rxRejected == 0L) { "对端拒收 ${peer.ses!!.rxRejected}" }
            return "对端不声明立体声：收到单声道 ${peer.got.get()} 帧、立体声 0、拒收 0"
        } finally { DeskLink.stopSend(); peer.stop(); DeskLink.changeStereoTx(oldTx); DeskLink.setInput(oldKey); Thread.sleep(300) }
    }

}

/** 内存测量：工作集 / 私有字节（Windows 用 PowerShell Get-Process，Linux 读 /proc），以及 JVM 堆 / 非堆 / Metaspace / 线程数 */
object MemProbe {
    private val isWin = System.getProperty("os.name").lowercase().contains("win")

    fun header(): String {
        val rt = java.lang.management.ManagementFactory.getRuntimeMXBean()
        val flags = rt.inputArguments.filter { it.startsWith("-X") || it.startsWith("-Dskiko") || it.startsWith("-Dsun.java2d") }
        val gcs = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().joinToString(",") { it.name }
        return "MEM  flags=[${flags.joinToString(" ")}] gc=[$gcs] skiko.renderApi=${System.getProperty("skiko.renderApi") ?: "默认"} maxHeap=${Runtime.getRuntime().maxMemory() / 1048576} MB"
    }

    private fun os(): Pair<Double, Double> = runCatching {
        val pid = ProcessHandle.current().pid()
        if (isWin) {
            val p = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command", "\$p=Get-Process -Id $pid; '{0} {1}' -f \$p.WorkingSet64,\$p.PrivateMemorySize64").redirectErrorStream(true).start()
            val t = p.inputStream.bufferedReader().readText().trim().lines().last().split(' ')
            p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            t[0].toDouble() / 1048576 to t[1].toDouble() / 1048576
        } else {
            val m = java.io.File("/proc/self/status").readLines().associate { it.substringBefore(':') to it.substringAfter(':').trim() }
            fun kb(k: String) = (m[k]?.substringBefore(' ')?.toDoubleOrNull() ?: -1024.0) / 1024
            kb("VmRSS") to kb("RssAnon")
        }
    }.getOrDefault(-1.0 to -1.0)

    fun line(stage: String): String {
        val mx = java.lang.management.ManagementFactory.getMemoryMXBean()
        val h = mx.heapMemoryUsage; val nh = mx.nonHeapMemoryUsage
        val meta = java.lang.management.ManagementFactory.getMemoryPoolMXBeans().firstOrNull { it.name == "Metaspace" }?.usage?.used ?: -1
        val th = Thread.activeCount()
        val (ws, priv) = os()
        fun mb(b: Long) = "%.1f".format(b / 1048576.0)
        return "MEM  %-28s ws=%.1f MB  private=%.1f MB  heap=%s/%s MB  nonheap=%s MB  metaspace=%s MB  threads=%d  render=%s".format(
            stage, ws, priv, mb(h.used), mb(h.committed), mb(nh.committed), mb(meta), th, Ui.renderApi)
    }
}

/** 自测里的「收发 10 秒」：模拟手机 → 电脑接收（Opus），同时电脑（合成正弦音源）→ 模拟手机接收；都走本机回环 */
object SmokeTraffic {
    fun run(ms: Long): String {
        val oldKey = DeskLink.inputKey
        DeskLink.startReceive()
        val got = java.util.concurrent.atomic.AtomicInteger()
        val phoneRx = MmLinkServer(47311, MmLinkConfig(MmCrypto.random(16), "selftest-phone-rx", "android", MmLink.CAP_RECV), { "135790" },
            { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { got.incrementAndGet() } } }, {})
        phoneRx.start()
        var phone: MmSession? = null
        val run = java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            Thread.sleep(300)
            phone = MmLinkClient.connect("127.0.0.1", MmLink.DEFAULT_PORT, MmLinkConfig(MmCrypto.random(16), "selftest-phone-tx", "android", MmLink.CAP_SEND), DeskLink.code, false, object : MmSessionListener {})
            val ph = phone
            Thread({
                val f = ShortArray(MmLink.FRAME); var p = 0.0; var next = System.nanoTime()
                while (run.get()) {
                    for (i in f.indices) { f[i] = (5000 * Math.sin(p)).toInt().toShort(); p += 2 * Math.PI * 300 / MmLink.SR }
                    ph.sendPcm(f); next += 10_000_000L
                    val w = next - System.nanoTime(); if (w > 0) Thread.sleep(w / 1_000_000, (w % 1_000_000).toInt())
                }
            }, "smoke-phone").apply { isDaemon = true; start() }
            DeskLink.setInput("test:sine")
            DeskLink.startSend("127.0.0.1", 47311, "selftest", "135790")
            Thread.sleep(ms)
            val rx = DeskLink.rxStats
            return "电脑接收：$rx ｜ 电脑发送：${DeskLink.txStats} ｜ 模拟手机收到 ${got.get()} 帧"
        } finally {
            run.set(false)
            DeskLink.stopSend(); phone?.close(); phoneRx.stop(); DeskLink.stopReceive()
            DeskLink.setInput(oldKey)
            SavedDevices.list.filter { it.name.startsWith("selftest-") }.forEach { SavedDevices.remove(it.id) }
        }
    }

}
