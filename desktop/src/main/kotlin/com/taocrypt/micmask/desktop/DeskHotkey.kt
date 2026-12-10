package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure

/**
 * B7（12-09 第二批，未真机）：全局快捷键——切换接收静音、切换发送静音、按住说话。默认都不绑定，设置里按键录入。
 * 用 Win32 RegisterHotKey（系统级热键，不是键盘钩子，反作弊软件一般不在意）：独立线程注册并跑消息循环收 WM_HOTKEY。
 * 按住说话：RegisterHotKey 只报「按下」，按下后用 GetAsyncKeyState 每 20 ms 看主键是否松开（松开即停止发送声音）。
 * 绑定了「按住说话」且注册成功时，发送平时静音，只有按住才发出声音（静音 = 发静音帧，连接不断）。
 * 组合键格式（设置里存的字符串）："Ctrl+Alt+M"、"Shift+F9"、"F8"：主键限 A–Z、0–9、F1–F12；字母 / 数字必须带 Ctrl / Alt / Shift / Win 之一。
 * 纯函数（parse / format / fromAwt）不调 tr()，自测覆盖。
 */
object Hotkeys {
    const val MOD_ALT = 1; const val MOD_CTRL = 2; const val MOD_SHIFT = 4; const val MOD_WIN = 8
    private const val MOD_NOREPEAT = 0x4000
    private const val WM_HOTKEY = 0x0312
    private const val WM_APP_RELOAD = 0x8001

    data class Combo(val mods: Int, val vk: Int)

    enum class Action(val key: String) { RX_MUTE("hk_rx_mute"), TX_MUTE("hk_tx_mute"), PTT("hk_ptt") }

    // ---------------------------------------------------------------- 纯函数

    private fun keyName(vk: Int): String? = when (vk) {
        in 0x41..0x5A -> vk.toChar().toString()
        in 0x30..0x39 -> vk.toChar().toString()
        in 0x70..0x7B -> "F" + (vk - 0x6F)
        else -> null
    }

    fun format(c: Combo): String = buildList {
        if (c.mods and MOD_CTRL != 0) add("Ctrl"); if (c.mods and MOD_ALT != 0) add("Alt")
        if (c.mods and MOD_SHIFT != 0) add("Shift"); if (c.mods and MOD_WIN != 0) add("Win")
        add(keyName(c.vk) ?: "?")
    }.joinToString("+")

    /** 字符串 → 组合键；不合法返回 null */
    fun parse(s: String): Combo? {
        val t = s.split('+').map { it.trim() }.filter { it.isNotEmpty() }
        if (t.isEmpty()) return null
        var mods = 0
        for (m in t.dropLast(1)) mods = mods or when (m.lowercase()) { "ctrl", "control" -> MOD_CTRL; "alt" -> MOD_ALT; "shift" -> MOD_SHIFT; "win", "meta" -> MOD_WIN; else -> return null }
        val k = t.last().uppercase()
        val vk = when {
            k.length == 1 && k[0] in 'A'..'Z' -> k[0].code
            k.length == 1 && k[0] in '0'..'9' -> k[0].code
            k.startsWith("F") && k.drop(1).toIntOrNull() in 1..12 -> 0x6F + k.drop(1).toInt()
            else -> return null
        }
        return valid(Combo(mods, vk))
    }

    private fun valid(c: Combo): Combo? = if (keyName(c.vk) == null || (c.vk !in 0x70..0x7B && c.mods == 0)) null else c

    /**
     * 窗口里录入：AWT 键码（与 Windows 虚拟键码在 A–Z、0–9、F1–F12 上相同）+ 修饰键 → 组合键；
     * 只按了修饰键、或按了不支持的键返回 null（继续等）。
     */
    fun fromAwt(keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean, win: Boolean): Combo? =
        valid(Combo((if (ctrl) MOD_CTRL else 0) or (if (alt) MOD_ALT else 0) or (if (shift) MOD_SHIFT else 0) or (if (win) MOD_WIN else 0), keyCode))

    // ---------------------------------------------------------------- 设置与状态

    fun get(a: Action): Combo? = parse(Settings.get(a.key))
    fun set(a: Action, c: Combo?) {
        Settings.set(a.key, c?.let { format(it) } ?: "")
        DeskLog.i("系统", "快捷键「${a.name}」${c?.let { "设为 ${format(it)}" } ?: "清除"}")
        reload()
    }

    /** 各动作注册失败的原因（界面显示）：被别的程序占用 / 不支持 */
    var failed by mutableStateOf(mapOf<Action, String>()); private set
    /** 按住说话已绑定且注册成功 */
    @Volatile var pttActive = false; private set
    /** 按住说话：主键正按着 */
    @Volatile var pttHeld = false; private set
    var pttHeldUi by mutableStateOf(false); private set

    // ---------------------------------------------------------------- Win32

    @Structure.FieldOrder("hWnd", "message", "wParam", "lParam", "time", "ptX", "ptY", "lPrivate")
    class Msg : Structure() {
        @JvmField var hWnd: Pointer? = null; @JvmField var message = 0; @JvmField var wParam = 0L; @JvmField var lParam = 0L
        @JvmField var time = 0; @JvmField var ptX = 0; @JvmField var ptY = 0; @JvmField var lPrivate = 0
    }

    @Suppress("FunctionName")
    private interface U32 : Library {
        fun RegisterHotKey(hWnd: Pointer?, id: Int, mods: Int, vk: Int): Boolean
        fun UnregisterHotKey(hWnd: Pointer?, id: Int): Boolean
        fun GetMessageW(msg: Msg, hWnd: Pointer?, min: Int, max: Int): Int
        fun PeekMessageW(msg: Msg, hWnd: Pointer?, min: Int, max: Int, remove: Int): Boolean
        fun PostThreadMessageW(tid: Int, msg: Int, w: Long, l: Long): Boolean
        fun GetAsyncKeyState(vk: Int): Short
    }
    @Suppress("FunctionName")
    private interface K32 : Library { fun GetCurrentThreadId(): Int }

    private val u32: U32? by lazy { if (!System.getProperty("os.name").startsWith("Windows")) null else runCatching { Native.load("user32", U32::class.java) }.getOrNull() }
    @Volatile private var tid = 0
    @Volatile private var thread: Thread? = null

    /** 启动热键线程（启动时调；什么都没绑定也起，之后绑定时 reload 即可） */
    @Synchronized fun start() {
        if (!DesktopPlatform.isWindows) {
            if (DesktopPlatform.isLinux) LinuxHotkeyBackend.start(
                combos = { Action.entries.associateWith(::get) },
                press = { a -> if (a == Action.PTT) onLinuxPttPress() else onHotkey(a) },
                release = { onLinuxPttRelease() },
                status = {
                    failed = it
                    val active = get(Action.PTT) != null && Action.PTT !in it
                    pttActive = active
                    if (!active) { pttHeld = false; pttHeldUi = false }
                },
            )
            return
        }
        val u = u32 ?: return
        if (thread != null) return
        val ready = java.util.concurrent.CountDownLatch(1)
        thread = Thread({
            val k = runCatching { Native.load("kernel32", K32::class.java) }.getOrNull()
            tid = k?.GetCurrentThreadId() ?: 0
            val msg = Msg()
            u.PeekMessageW(msg, null, 0, 0, 0)   // 建立本线程的消息队列，之后 PostThreadMessage 才送得到
            ready.countDown()
            registerAll(u)
            while (true) {
                val r = u.GetMessageW(msg, null, 0, 0)
                if (r <= 0) break
                when (msg.message) {
                    WM_HOTKEY -> runCatching { onHotkey(Action.entries.getOrNull(msg.wParam.toInt() - 1) ?: return@runCatching) }
                    WM_APP_RELOAD -> registerAll(u)
                }
            }
        }, "mm-hotkey").apply { isDaemon = true; start() }
        ready.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** 设置改了：让热键线程重新注册 */
    fun reload() {
        if (!DesktopPlatform.isWindows) { if (DesktopPlatform.isLinux) LinuxHotkeyBackend.reload(); return }
        val t = tid; val u = u32 ?: return; if (t != 0) u.PostThreadMessageW(t, WM_APP_RELOAD, 0, 0) else start()
    }

    /** Releases native grabs; used by embedders/tests that stop the desktop runtime. */
    fun stop() {
        if (DesktopPlatform.isLinux) {
            LinuxHotkeyBackend.stop()
            pttActive = false; pttHeld = false; pttHeldUi = false
        }
    }

    private fun registerAll(u: U32) {
        val fail = LinkedHashMap<Action, String>()
        var ptt = false
        val seen = HashSet<Combo>()
        for (a in Action.entries) {
            val id = a.ordinal + 1
            u.UnregisterHotKey(null, id)
            val c = get(a) ?: continue
            if (!seen.add(c)) { fail[a] = "dup"; continue }
            val ok = u.RegisterHotKey(null, id, c.mods or MOD_NOREPEAT, c.vk)
            if (!ok) { fail[a] = "busy"; DeskLog.w("系统", "快捷键 ${format(c)}（${a.name}）注册失败：可能被其他程序占用（错误 ${Native.getLastError()}）") }
            else { DeskLog.i("系统", "快捷键 ${format(c)} → ${a.name}"); if (a == Action.PTT) ptt = true }
        }
        pttActive = ptt
        if (!ptt) { pttHeld = false; pttHeldUi = false }
        failed = fail
    }

    private fun onHotkey(a: Action) {
        when (a) {
            Action.RX_MUTE -> DeskLink.toggleRxMute("快捷键")
            Action.TX_MUTE -> DeskLink.toggleTxMute("快捷键")
            Action.PTT -> {
                if (pttHeld) return
                val vk = get(Action.PTT)?.vk ?: return
                pttHeld = true; pttHeldUi = true
                DeskLog.i("传音", "按住说话：按下")
                Thread({
                    val u = u32
                    // 主键松开就停（最多 10 分钟，防止拿不到按键状态时一直开着）
                    val end = System.currentTimeMillis() + 600_000
                    while (u != null && System.currentTimeMillis() < end && (u.GetAsyncKeyState(vk).toInt() and 0x8000) != 0) Thread.sleep(20)
                    pttHeld = false; pttHeldUi = false
                    DeskLog.i("传音", "按住说话：松开")
                }, "mm-ptt").apply { isDaemon = true; start() }
            }
        }
    }

    private fun onLinuxPttPress() {
        if (pttHeld) return
        pttHeld = true
        pttHeldUi = true
        DeskLog.i("传音", "按住说话：按下")
    }

    private fun onLinuxPttRelease() {
        if (!pttHeld) return
        pttHeld = false
        pttHeldUi = false
        DeskLog.i("传音", "按住说话：松开")
    }
}
