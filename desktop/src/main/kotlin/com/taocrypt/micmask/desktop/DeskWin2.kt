package com.taocrypt.micmask.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File

/*
 * 12-09 电脑端优化第二批（未真机）里的系统小功能与纯函数：
 *  - CodeStore / Dpapi（D5）：配对码用 Windows DPAPI（当前用户）加密保存，兼容读旧明文并迁移；
 *  - KnownFolder（D4）：真实桌面路径（OneDrive 桌面备份时不是 %USERPROFILE%\Desktop）；
 *  - DarkTitle（C5）：深色主题时把系统标题栏也改成深色（DWM 属性）；
 *  - Throttle / TrayNotify（A10）：窗口在托盘时断线 / 被接管 / 设备回退发系统通知，同类 1 分钟内只发一次；
 *  - TrayLevel（C6）：托盘图标角标颜色；
 *  - SettingsBackup（E4）：设置备份与恢复（白名单，不含安装 ID、本机设备 ID、配对码）；
 *  - DevName / UsbRule / EndpointList（B1 / B6 / A12）：设备名比较、USB 场景下的同设备判断、mm_list_endpoints 解析。
 * 纯函数不调 tr()，自测覆盖。
 */

private val onWin = System.getProperty("os.name").startsWith("Windows")

// ================================================================ D5：配对码加密保存（DPAPI，当前用户）

object Dpapi {
    @Structure.FieldOrder("cbData", "pbData")
    open class Blob : Structure() {
        @JvmField var cbData = 0
        @JvmField var pbData: Pointer? = null
    }

    @Suppress("FunctionName")
    private interface Crypt32 : Library {
        fun CryptProtectData(dataIn: Blob, desc: com.sun.jna.WString?, entropy: Blob?, reserved: Pointer?, prompt: Pointer?, flags: Int, dataOut: Blob): Boolean
        fun CryptUnprotectData(dataIn: Blob, desc: PointerByReference?, entropy: Blob?, reserved: Pointer?, prompt: Pointer?, flags: Int, dataOut: Blob): Boolean
    }
    @Suppress("FunctionName")
    private interface K32 : Library { fun LocalFree(p: Pointer?): Pointer? }

    private val c32: Crypt32? by lazy { if (!onWin) null else runCatching { Native.load("crypt32", Crypt32::class.java) }.getOrNull() }
    private val k32: K32? by lazy { if (!onWin) null else runCatching { Native.load("kernel32", K32::class.java) }.getOrNull() }
    private const val UI_FORBIDDEN = 1
    /** 附加熵：同一用户下别的程序用 DPAPI 也解不开 MicMask 的配对码 */
    private val ENTROPY = "MicMask-desktop-pairing-v1".toByteArray(Charsets.UTF_8)

    private fun blob(b: ByteArray): Blob = Blob().apply { val m = Memory(maxOf(1, b.size).toLong()); m.write(0, b, 0, b.size); cbData = b.size; pbData = m }

    fun protect(plain: ByteArray): ByteArray? {
        val c = c32 ?: return null
        val out = Blob()
        if (!runCatching { c.CryptProtectData(blob(plain), null, blob(ENTROPY), null, null, UI_FORBIDDEN, out) }.getOrDefault(false)) return null
        return try { out.pbData?.getByteArray(0, out.cbData) } finally { k32?.LocalFree(out.pbData) }
    }

    fun unprotect(enc: ByteArray): ByteArray? {
        val c = c32 ?: return null
        val out = Blob()
        if (!runCatching { c.CryptUnprotectData(blob(enc), null, blob(ENTROPY), null, null, UI_FORBIDDEN, out) }.getOrDefault(false)) return null
        return try { out.pbData?.getByteArray(0, out.cbData) } finally { k32?.LocalFree(out.pbData) }
    }
}

/**
 * 配对码在设置文件里的存法：Windows 上存成 "dpapi:" + Base64（DPAPI 当前用户 + 附加熵），别的机器 / 别的用户拷走设置文件也解不开；
 * 旧版本存的明文照样能读（[decode] 原样返回），调用方读到明文后写回一次即迁移。DPAPI 不可用（非 Windows / 调用失败）时退回明文。
 * 解不开（设置文件从别的电脑 / 别的用户拷来）返回空串：已保存设备显示「需要重新输入配对码」，本机配对码重新生成。
 */
object CodeStore {
    const val PREFIX = "dpapi:"
    const val SECRET_PREFIX = "secret-service:"

    /** 存储串 → 配对码（纯函数部分：明文原样、空串为空；加密的交给 [unwrap]） */
    fun decode(stored: String, unwrap: (ByteArray) -> ByteArray? = Dpapi::unprotect): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PREFIX)) return stored
        val raw = runCatching { java.util.Base64.getDecoder().decode(stored.removePrefix(PREFIX)) }.getOrNull() ?: return ""
        return unwrap(raw)?.toString(Charsets.UTF_8) ?: ""
    }

    fun encode(code: String, wrap: (ByteArray) -> ByteArray? = Dpapi::protect): String {
        if (code.isEmpty()) return ""
        val enc = wrap(code.toByteArray(Charsets.UTF_8)) ?: return code
        return PREFIX + java.util.Base64.getEncoder().encodeToString(enc)
    }

    /** OS-aware persistence. Linux stores the value only in Secret Service and writes a non-secret reference. */
    fun encodeForSystem(code: String, key: String): String = when {
        code.isEmpty() -> ""
        DesktopPlatform.isLinux -> if (LinuxSecretService.store(key, code)) SECRET_PREFIX else ""
        else -> encode(code)
    }

    fun decodeForSystem(stored: String, key: String): String = when {
        stored.isEmpty() -> ""
        stored.startsWith(SECRET_PREFIX) -> LinuxSecretService.lookup(key) ?: ""
        DesktopPlatform.isLinux && stored.startsWith(PREFIX) -> ""
        else -> decode(stored)
    }

    /** Stored value is legacy plaintext and should be migrated when possible. */
    fun isPlain(stored: String) = stored.isNotEmpty() && !stored.startsWith(PREFIX) && !stored.startsWith(SECRET_PREFIX)
}

// ================================================================ D4：真实桌面路径

object KnownFolder {
    @Structure.FieldOrder("data1", "data2", "data3", "data4")
    class Guid : Structure() {
        @JvmField var data1 = 0
        @JvmField var data2: Short = 0
        @JvmField var data3: Short = 0
        @JvmField var data4 = ByteArray(8)
    }

    @Suppress("FunctionName")
    private interface Shell32 : Library { fun SHGetKnownFolderPath(id: Guid, flags: Int, token: Pointer?, path: PointerByReference): Int }
    @Suppress("FunctionName")
    private interface Ole32 : Library { fun CoTaskMemFree(p: Pointer?) }

    /** "B4BFCC3A-DB2C-424C-B029-7FE99A87C641" → GUID 结构（纯函数部分在 [guidParts]） */
    fun guidParts(s: String): Triple<Int, Pair<Short, Short>, ByteArray> {
        val h = s.replace("-", "").replace("{", "").replace("}", "")
        require(h.length == 32) { "GUID 长度不对：$s" }
        val d4 = ByteArray(8) { i -> h.substring(16 + i * 2, 18 + i * 2).toInt(16).toByte() }
        return Triple(h.substring(0, 8).toLong(16).toInt(), h.substring(8, 12).toInt(16).toShort() to h.substring(12, 16).toInt(16).toShort(), d4)
    }

    const val DESKTOP = "B4BFCC3A-DB2C-424C-B029-7FE99A87C641"

    /** SHGetKnownFolderPath(FOLDERID_Desktop)：开了 OneDrive「桌面备份」时是 %OneDrive%\Desktop；失败返回 null */
    fun desktop(): File? {
        if (!onWin) return null
        return runCatching {
            val sh = Native.load("shell32", Shell32::class.java); val ole = Native.load("ole32", Ole32::class.java)
            val (d1, d23, d4) = guidParts(DESKTOP)
            val g = Guid().apply { data1 = d1; data2 = d23.first; data3 = d23.second; data4 = d4 }
            val ref = PointerByReference()
            val hr = sh.SHGetKnownFolderPath(g, 0, null, ref)
            val p = ref.value
            try { if (hr != 0 || p == null) null else File(p.getWideString(0)) } finally { if (p != null) ole.CoTaskMemFree(p) }
        }.getOrNull()?.takeIf { it.isDirectory }
    }
}

// ================================================================ C5：深色标题栏

object DarkTitle {
    @Suppress("FunctionName")
    private interface Dwm : Library { fun DwmSetWindowAttribute(hwnd: Pointer, attr: Int, value: IntByReference, size: Int): Int }
    @Suppress("FunctionName")
    private interface U32 : Library { fun SetWindowPos(hwnd: Pointer, after: Pointer?, x: Int, y: Int, cx: Int, cy: Int, flags: Int): Boolean }
    private val dwm: Dwm? by lazy { if (!onWin) null else runCatching { Native.load("dwmapi", Dwm::class.java) }.getOrNull() }
    private val u32: U32? by lazy { if (!onWin) null else runCatching { Native.load("user32", U32::class.java) }.getOrNull() }
    @Volatile private var last: Boolean? = null
    @Volatile private var lastWin: java.lang.ref.WeakReference<java.awt.Window>? = null

    /** 外观设置（0 跟随系统 / 1 浅色 / 2 深色）→ miuix 主题模式名（纯函数） */
    fun modeName(theme: Int) = when (theme) { 1 -> "Light"; 2 -> "Dark"; else -> "System" }

    /**
     * DWMWA_USE_IMMERSIVE_DARK_MODE：Windows 10 20H1+ / 11 是 20，Windows 10 1809–1909 是 19（先试 20，失败试 19）；
     * 改完用 SWP_FRAMECHANGED 让非客户区重画（Windows 10 不重画就要等下一次激活）。失败只记日志。
     */
    fun apply(w: java.awt.Window, dark: Boolean) {
        val d = dwm ?: return
        if (last == dark && lastWin?.get() === w) return
        runCatching {
            val h = Native.getWindowPointer(w) ?: return
            val v = IntByReference(if (dark) 1 else 0)
            var hr = d.DwmSetWindowAttribute(h, 20, v, 4)
            if (hr != 0) hr = d.DwmSetWindowAttribute(h, 19, v, 4)
            u32?.SetWindowPos(h, null, 0, 0, 0, 0, 0x0001 or 0x0002 or 0x0004 or 0x0010 or 0x0020)   // NOSIZE|NOMOVE|NOZORDER|NOACTIVATE|FRAMECHANGED
            if (last != dark) DeskLog.i("系统", "标题栏 ${if (dark) "深色" else "浅色"}（DWM hr=0x${Integer.toHexString(hr)}）")
            last = dark; lastWin = java.lang.ref.WeakReference(w)
        }.onFailure { DeskLog.w("系统", "设置标题栏颜色失败：${it.message}") }
    }
}

// ================================================================ A10：托盘时的系统通知

/** 同一类事件 [windowMs] 内只放行一次（纯逻辑，自测覆盖） */
class Throttle(private val windowMs: Long = 60_000) {
    private val last = HashMap<String, Long>()
    @Synchronized fun allow(kind: String, now: Long = System.currentTimeMillis()): Boolean {
        val t = last[kind]
        if (t != null && now - t < windowMs) return false
        last[kind] = now; return true
    }
}

object TrayNotify {
    private val th = Throttle()
    var enabled: Boolean
        get() = Settings.getBool("tray_notify", true)
        set(v) { Settings.setBool("tray_notify", v) }

    /** 窗口在托盘（隐藏）且开着通知时发一条；kind 相同的 1 分钟内合并 */
    fun event(kind: String, msg: String) {
        DeskLog.i("系统", "托盘通知候选［$kind］$msg")
        if (Ui.windowShown || !Ui.trayOk || !enabled) return
        if (!th.allow(kind)) return
        AppTray.notify("MicMask", msg)
    }
}

// ================================================================ C6：托盘图标状态

object TrayLevel {
    const val IDLE = 0; const val ACTIVE = 1; const val WAIT = 2; const val ERROR = 3

    /** 灰 = 空闲、绿 = 收或发中、黄 = 等待 / 连接中、红 = 出错或静音中（纯函数） */
    fun of(rxOn: Boolean, rxPeer: Boolean, txOn: Boolean, txConnecting: Boolean, error: Boolean, muted: Boolean): Int = when {
        muted || error -> ERROR
        (rxOn && rxPeer) || (txOn && !txConnecting) -> ACTIVE
        rxOn || txConnecting -> WAIT
        else -> IDLE
    }

    fun color(level: Int): java.awt.Color? = when (level) {
        ACTIVE -> java.awt.Color(0x2E, 0xB8, 0x4F)
        WAIT -> java.awt.Color(0xF2, 0xA9, 0x00)
        ERROR -> java.awt.Color(0xE5, 0x39, 0x35)
        else -> null
    }

    private val cache = HashMap<Int, java.awt.Image>()

    /** 原图标右下角加一个带白边的圆点（空闲不加）；结果缓存 */
    @Synchronized fun icon(base: java.awt.image.BufferedImage, level: Int): java.awt.Image = cache.getOrPut(level) {
        val c = color(level) ?: return@getOrPut base
        val n = 64
        val img = java.awt.image.BufferedImage(n, n, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(base, 0, 0, n, n, null)
        val d = 30; val x = n - d; val y = n - d
        g.color = java.awt.Color.WHITE; g.fillOval(x - 3, y - 3, d + 3, d + 3)
        g.color = c; g.fillOval(x, y, d - 3, d - 3)
        g.dispose(); img
    }
}

// ================================================================ E4：设置备份与恢复

object SettingsBackup {
    /** 备份 / 恢复的设置项（白名单）：不含安装 ID（赞助绑定）、本机设备 ID、本机配对码、窗口位置、统计同意、Tailscale 同意等 */
    val KEYS = setOf(
        "adb_path", "close_action", "dev_name", "gain_db", "graph_nodes", "in_key", "mon_dev", "out_dev", "render_api", "ts_control", "tx_host",
        "upd_channel", "upd_mirrors", "upd_mode", "agc", "app_exclude", "auto_connect", "mon_on", "native_audio", "plain_tunnel", "rx_restore",
        "tray_release", "upd_auto", "usb_auto", "vc_req", "lang", "mon_src", "rx_codec", "tx_codec",
        "rx_vol_db", "opus_kbps", "lat_mode", "tray_notify", "hk_rx_mute", "hk_tx_mute", "hk_ptt", "theme", "export_dir",
    )
    const val SAVED = "saved_devs"
    const val MAGIC = "micmask_desktop_backup"

    /** 挑出要备份的项（纯函数）：白名单 + 已保存设备（去掉配对码） */
    fun filter(all: Map<String, String>, withSaved: Boolean = true): Map<String, String> {
        val r = java.util.TreeMap<String, String>()
        for ((k, v) in all) if (k in KEYS) r[k] = v
        if (withSaved) all[SAVED]?.let { s -> stripCodes(s)?.let { r[SAVED] = it } }
        return r
    }

    /** 已保存设备 JSON 去掉配对码（纯函数）；解析失败返回 null */
    fun stripCodes(json: String): String? = runCatching {
        val a = org.json.JSONArray(json)
        for (i in 0 until a.length()) a.optJSONObject(i)?.put("code", "")
        a.toString()
    }.getOrNull()

    /** 写备份文件（properties 格式，带标记行） */
    fun write(f: File, all: Map<String, String>) {
        val p = java.util.Properties()
        p.setProperty(MAGIC, "1")
        p.setProperty("backup_version", BuildInfo.VERSION)
        filter(all).forEach { (k, v) -> p.setProperty(k, v) }
        f.outputStream().use { p.store(it, "MicMask desktop settings backup") }
    }

    /** 读备份文件 → 要恢复的项（不是 MicMask 备份抛异常） */
    fun read(f: File): Map<String, String> {
        val p = java.util.Properties()
        f.inputStream().use { p.load(it) }
        require(p.getProperty(MAGIC) == "1") { "not a MicMask desktop backup" }
        return parse(p.stringPropertyNames().associateWith { p.getProperty(it) })
    }

    /** 恢复时只接受白名单里的项（纯函数）；已保存设备合并：保留本机已有设备的配对码 */
    fun parse(m: Map<String, String>): Map<String, String> = m.filterKeys { it in KEYS || it == SAVED }

    /** 合并已保存设备：备份里的设备覆盖同 ID 的（配对码沿用本机现有的），本机独有的保留（纯函数，输入输出都是 JSON） */
    fun mergeSaved(local: String, backup: String): String = runCatching {
        val l = org.json.JSONArray(local.ifBlank { "[]" }); val b = org.json.JSONArray(backup)
        val byId = LinkedHashMap<String, org.json.JSONObject>()
        for (i in 0 until l.length()) l.optJSONObject(i)?.let { byId[it.optString("id")] = it }
        for (i in 0 until b.length()) b.optJSONObject(i)?.let { o ->
            val id = o.optString("id"); if (id.isEmpty()) return@let
            val code = byId[id]?.optString("code").orEmpty()
            byId[id] = o.put("code", code)
        }
        org.json.JSONArray(byId.values.toList()).toString()
    }.getOrDefault(local)
}

// ================================================================ B1 / B6 / A12

object DevName {
    /**
     * 两个设备名是不是同一台（纯函数）：忽略大小写相等；或者较短的一个至少 24 个字符且是另一个的开头
     * （部分接口给的端点名会被截短，推断）。空串不和任何名字相同。
     */
    fun same(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        if (a.equals(b, ignoreCase = true)) return true
        val (s, l) = if (a.length <= b.length) a to b else b to a
        return s.length >= 24 && l.startsWith(s, ignoreCase = true)
    }

    /**
     * B6：耳返和「播放到」是不是同一台设备（纯函数）。"" = 系统默认，先解析成当前默认设备名再比；
     * 两边都是系统默认 → 同一台。[defaultRender] 拿不到（null）时只能按字面比。
     */
    fun monClash(rxOn: Boolean, monOut: String, playTo: String, defaultRender: String?): Boolean {
        if (!rxOn) return false
        if (monOut.isEmpty() && playTo.isEmpty()) return true
        val m = monOut.ifEmpty { defaultRender ?: "" }
        val p = playTo.ifEmpty { defaultRender ?: "" }
        return same(m, p)
    }
}

object UsbRule {
    fun isLoop(h: String) = h == "::1" || h == "0:0:0:0:0:0:0:1" || h.startsWith("127.")

    /**
     * A12：接收会话是不是要发送的那台设备（纯函数）。
     *  - 已保存设备：按协议设备 ID（前 8 位相同；完整 ID 时全等）认；
     *  - 回环地址（USB：所有手机经 adb reverse 都是 127.0.0.1）：只有 USB 映射的手机不超过 1 台时才按地址认，多台时必须按设备 ID；
     *  - 其它：地址相同即认。
     */
    fun sameDevice(savedId: String?, peerId: String, peerIp: String, host: String, usbCount: Int): Boolean {
        if (savedId != null && savedId.length >= 8 && peerId.startsWith(savedId.take(8)) && (savedId.length < 32 || peerId == savedId)) return true
        if (isLoop(host) && isLoop(peerIp)) return usbCount <= 1
        return peerIp == host
    }
}

object EndpointList {
    /** mm_list_endpoints 的输出（每行「是否默认\t名字」）→ (名字, 是否默认)（纯函数） */
    fun parse(txt: String): List<Pair<String, Boolean>> = txt.lineSequence().mapNotNull { l ->
        val i = l.indexOf('\t'); if (i <= 0) return@mapNotNull null
        val name = l.substring(i + 1).trim(); if (name.isEmpty()) return@mapNotNull null
        name to (l.substring(0, i).trim() == "1")
    }.toList()

    fun defaultOf(txt: String): String? = parse(txt).firstOrNull { it.second }?.first
}
