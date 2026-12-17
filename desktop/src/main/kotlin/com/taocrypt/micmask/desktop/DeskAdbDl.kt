package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * 12-17（用户同意，未真机）：一键下载 adb（Android SDK Platform-Tools）。
 *  - 不随安装包附带 adb：只在用户点「一键下载」并在确认框里同意后，从 Google 官方地址 [URL] 下载，
 *    只取出 platform-tools/ 里的 adb.exe、AdbWinApi.dll、AdbWinUsbApi.dll，放到 %LOCALAPPDATA%\MicMask\platform-tools\。
 *  - 下载到临时文件（.part），完成后校验 zip 能解开、adb.exe 在里面，先解到临时目录，再整目录替换（旧目录先改名，换好再删；失败还原）。
 *  - 可取消；失败写明原因（界面保留「打开官方下载页」）。
 *  - 完成后 DeskAdb 立即重新探测（查找顺序：设置的 adb 路径 → 这里下载的 → PATH → SDK 目录），接收开着时重试映射（重置退避）。
 *  - 日志 tag「mm-adb」：开始 / 完成（版本、用时、大小）/ 失败原因 / 取消 / 删除各一行。
 *  - MicMask 退出时不 kill-server（现有逻辑本来就没有，按用户要求不新增）；卸载时选「删除设置和日志」会连这个目录一起删（uninstall-ask.ps1）。
 * 解压与替换是纯文件操作（[installFromZip]），自测 adb-dl-install 用本地造的 zip 覆盖，不联网。
 */
object AdbDownload {
    const val URL = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"
    /** 许可条款所在的官方页（确认框「查看条款」） */
    const val TERMS_URL = "https://developer.android.com/studio/releases/platform-tools"
    /** 要取出的文件（zip 里都在 platform-tools/ 下） */
    val FILES = listOf("adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll")
    /** 大小上限（防止下到奇怪的东西把盘写满）；实际约 7 MB */
    const val MAX_BYTES = 200L shl 20
    const val TAG = "mm-adb"

    /** %LOCALAPPDATA%\MicMask（与日志目录、单实例锁同一取法）\platform-tools */
    val dir: File get() = File(System.getenv("LOCALAPPDATA")?.let { File(it, "MicMask") } ?: File(System.getProperty("user.home"), ".micmask"), "platform-tools")
    val adbExe: File get() = File(dir, "adb.exe")
    fun installed(): Boolean = adbExe.isFile

    enum class Phase { IDLE, RUNNING, DONE, FAILED }
    /** 对话框是否打开（确认 / 进度 / 结果都在同一个对话框里） */
    var open by mutableStateOf(false)
    var phase by mutableStateOf(Phase.IDLE); private set
    var got by mutableStateOf(0L); private set
    var total by mutableStateOf(-1L); private set
    var message by mutableStateOf(""); private set
    /** 设置页显示用：已下载的版本文字（null = 没下载）；下载 / 删除后刷新 */
    var installedText by mutableStateOf<String?>(null); private set
    @Volatile private var cancelReq = false
    @Volatile private var worker: Thread? = null

    /** 打开确认框（入口：一键下载 / 重新下载）；正在下载时只把对话框重新显示出来 */
    fun request() {
        if (phase != Phase.RUNNING) { phase = Phase.IDLE; message = ""; got = 0; total = -1 }
        open = true
    }

    fun close() { if (phase != Phase.RUNNING) { open = false; if (phase != Phase.IDLE) phase = Phase.IDLE } else open = false }

    fun cancel() { if (phase == Phase.RUNNING) { cancelReq = true; worker?.interrupt() } }

    /** 用户在确认框里点了「同意并下载」 */
    fun start() {
        if (phase == Phase.RUNNING) return
        cancelReq = false; got = 0; total = -1; message = tr("正在连接 dl.google.com…"); phase = Phase.RUNNING
        worker = Thread({ runDownload() }, "mm-adb-dl").apply { isDaemon = true; start() }
    }

    class Cancelled : Exception("cancelled")

    private fun runDownload() {
        val t0 = System.currentTimeMillis()
        val base = dir.parentFile.apply { mkdirs() }
        val part = File(base, "platform-tools-download.zip.part")
        DeskLog.i(TAG, "开始下载 Platform-Tools：$URL → ${dir.path}（临时文件 ${part.name}）")
        try {
            download(part)
            message = tr("正在校验并解压…")
            val ver = installFromZip(part, dir, log = { DeskLog.i(TAG, it) })
            val size = part.length()
            runCatching { part.delete() }
            refreshInstalled()
            val vt = installedText ?: ver
            DeskLog.i(TAG, "下载完成：${vt ?: "版本未知"}，用时 ${(System.currentTimeMillis() - t0) / 100 / 10.0} s，下载 ${"%.1f".format(size / 1048576.0)} MB（$size B），放到 ${dir.path}")
            message = tr("已下载 {0}，正在重新检测 USB 手机", vt ?: "adb")
            phase = Phase.DONE
            DeskAdb.retryAfterDownload()
        } catch (t: Throwable) {
            runCatching { part.delete() }
            if (t is Cancelled || cancelReq) {
                DeskLog.i(TAG, "下载已取消（已下 ${got} B，用时 ${(System.currentTimeMillis() - t0) / 1000} s）")
                message = tr("已取消"); phase = Phase.FAILED
            } else {
                val why = reason(t)
                DeskLog.w(TAG, "下载失败（用时 ${(System.currentTimeMillis() - t0) / 1000} s，已下 ${got} B）：$why")
                message = tr("下载失败：{0}", why); phase = Phase.FAILED
            }
        } finally { worker = null }
    }

    /** 失败原因（给人看的一句；异常类型原样保留，日志里好查） */
    private fun reason(t: Throwable): String = when (t) {
        is java.net.UnknownHostException -> tr("找不到服务器 {0}（没联网或 DNS 被拦）", t.message ?: "dl.google.com")
        is java.net.SocketTimeoutException -> tr("连接超时（网络太慢或被拦截）")
        is java.net.ConnectException -> tr("连不上服务器：{0}", t.message ?: "")
        is javax.net.ssl.SSLException -> tr("HTTPS 握手失败（可能被代理 / 安全软件拦截）：{0}", t.message ?: "")
        else -> "${t.javaClass.simpleName}: ${t.message ?: ""}"
    }

    private fun download(part: File) {
        var c: HttpURLConnection? = null
        try {
            c = URL(URL).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 30_000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
            val code = c.responseCode
            if (code != 200) throw IllegalStateException(tr("服务器返回 HTTP {0}", code))
            total = c.contentLengthLong
            if (total > MAX_BYTES) throw IllegalStateException(tr("文件大小异常（{0} MB）", total shr 20))
            c.inputStream.use { inp ->
                part.outputStream().use { out ->
                    val b = ByteArray(64 * 1024); var n = 0L; var lastUi = 0L
                    while (true) {
                        if (cancelReq) throw Cancelled()
                        val r = inp.read(b); if (r < 0) break
                        out.write(b, 0, r); n += r
                        if (n > MAX_BYTES) throw IllegalStateException(tr("文件大小异常（超过 {0} MB）", MAX_BYTES shr 20))
                        val now = System.currentTimeMillis()
                        if (now - lastUi > 100) { lastUi = now; got = n; message = progressText(n, total) }
                    }
                    got = n
                }
            }
            if (total > 0 && got != total) throw IllegalStateException(tr("下载不完整（{0} / {1} B）", got, total))
        } catch (t: java.io.InterruptedIOException) {
            if (cancelReq) throw Cancelled() else throw t
        } finally { c?.disconnect() }
    }

    fun progressText(n: Long, tot: Long) = if (tot > 0) tr("正在下载：{0} / {1} MB", "%.1f".format(n / 1048576.0), "%.1f".format(tot / 1048576.0)) else tr("正在下载：{0} MB", "%.1f".format(n / 1048576.0))

    /**
     * 从 [zip] 取出 platform-tools/ 下的 [FILES]，装到 [dest]（纯文件操作，自测覆盖；不调 tr）。
     * 1. zip 能打开、platform-tools/adb.exe 在且非空，否则抛异常、[dest] 不动；
     * 2. 解到同级临时目录 dest.new-<时间>；
     * 3. 旧 [dest] 改名为 dest.old-<时间>（改不动时调 [onBusy]（如让旧 adb 退出）再试一次），临时目录改名为 [dest]，删旧目录；中途失败把旧目录改回来。
     * 返回 zip 里 source.properties 的 Pkg.Revision（取不到 null）。
     */
    fun installFromZip(zip: File, dest: File, log: (String) -> Unit = {}, onBusy: (File) -> Unit = ::stopOldAdb): String? {
        var rev: String? = null
        val parent = dest.absoluteFile.parentFile.apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val tmp = File(parent, dest.name + ".new-$stamp")
        val old = File(parent, dest.name + ".old-$stamp")
        try {
            ZipFile(zip).use { z ->
                val adb = z.getEntry("platform-tools/adb.exe") ?: throw IllegalStateException("zip 里没有 platform-tools/adb.exe")
                if (adb.isDirectory || adb.size == 0L) throw IllegalStateException("zip 里的 adb.exe 是空的")
                z.getEntry("platform-tools/source.properties")?.let { e ->
                    rev = z.getInputStream(e).bufferedReader().readLines().firstOrNull { it.startsWith("Pkg.Revision") }?.substringAfter('=')?.trim()
                }
                tmp.mkdirs()
                for (name in FILES) {
                    val e = z.getEntry("platform-tools/$name")
                    if (e == null) { log("zip 里没有 platform-tools/$name，跳过"); continue }
                    val f = File(tmp, name)
                    z.getInputStream(e).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                    if (e.size >= 0 && f.length() != e.size) throw IllegalStateException("解压 $name 大小不对（${f.length()} / ${e.size}）")
                }
            }
            if (!File(tmp, "adb.exe").isFile) throw IllegalStateException("解压后没有 adb.exe")
            // 原子替换：整目录改名（同一卷内 rename）
            if (dest.exists()) {
                if (!moveDir(dest, old)) { onBusy(dest); Thread.sleep(800); if (!moveDir(dest, old)) throw IllegalStateException("旧的 ${dest.path} 正在使用（adb 还在运行？），无法替换") }
            }
            if (!moveDir(tmp, dest)) {
                if (old.exists()) moveDir(old, dest)
                throw IllegalStateException("无法把新文件放到 ${dest.path}")
            }
            if (old.exists()) old.deleteRecursively()
            return rev
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    private fun moveDir(a: File, b: File): Boolean = runCatching { Files.move(a.toPath(), b.toPath(), StandardCopyOption.ATOMIC_MOVE); true }.getOrDefault(false)

    /**
     * 目录被占用（adb server 正是从这里启动的）时：只结束路径就是这个目录里 adb.exe 的进程（不动别的 adb），
     * 用的是 ProcessHandle，不跑 kill-server（kill-server 会杀掉别的程序拉起的 server）。
     */
    fun stopOldAdb(d: File) {
        val exe = runCatching { File(d, "adb.exe").canonicalPath }.getOrNull() ?: return
        ProcessHandle.allProcesses().filter { p -> p.info().command().orElse("").equals(exe, true) }.forEach { p ->
            DeskLog.i(TAG, "结束从 ${d.path} 启动的 adb（PID ${p.pid()}），以便替换 / 删除")
            runCatching { p.destroy() }
        }
    }

    /** 读已下载 adb 的版本（`adb version`：adb 版本 + Platform-Tools 版本），刷新 [installedText] */
    fun refreshInstalled() {
        installedText = if (!installed()) null else runCatching {
            val out = execCapture(listOf(adbExe.path, "version"), 5).second
            describe(out) ?: "adb"
        }.getOrDefault("adb")
    }

    /** 纯函数（自测）：从 `adb version` 输出拼「Platform-Tools 35.0.2（adb 1.0.41）」；都取不到 null */
    fun describe(out: String): String? {
        val a = DeskAdb.parseVersion(out)?.let { "${it.first}.${it.second}.${it.third}" }
        val pt = Regex("""(?m)^Version (\S+)""").find(out)?.groupValues?.get(1)?.substringBefore('-')
        return when {
            pt != null && a != null -> "Platform-Tools $pt（adb $a）"
            a != null -> "adb $a"
            pt != null -> "Platform-Tools $pt"
            else -> null
        }
    }

    /** 设置页「删除」：先结束从这里启动的 adb，再删目录；之后 DeskAdb 重新探测 */
    fun delete(): Boolean {
        if (phase == Phase.RUNNING) return false
        val d = dir
        if (!d.exists()) { refreshInstalled(); return true }
        var ok = d.deleteRecursively()
        if (!ok) { stopOldAdb(d); Thread.sleep(800); ok = d.deleteRecursively() }
        DeskLog.i(TAG, "删除已下载的 Platform-Tools（${d.path}）：${if (ok) "成功" else "失败（文件被占用？）"}")
        refreshInstalled()
        DeskAdb.pathChanged()
        return ok
    }
}
