package com.taocrypt.micmask.desktop

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.util.concurrent.CountDownLatch

/** X11 global hotkeys. Wayland (including XWayland) is deliberately unsupported. */
internal object LinuxHotkeyBackend {
    private const val KEY_PRESS = 2
    private const val KEY_RELEASE = 3
    private const val CONTROL_MASK = 1 shl 2
    private const val SHIFT_MASK = 1 shl 0
    private const val LOCK_MASK = 1 shl 1
    private const val MOD1_MASK = 1 shl 3
    private const val MOD2_MASK = 1 shl 4
    private const val MOD4_MASK = 1 shl 6
    private const val GRAB_MODE_ASYNC = 1
    private const val XK_F1 = 0xffbeL

    @Suppress("FunctionName")
    private interface X11 : Library {
        fun XOpenDisplay(name: String?): Pointer?
        fun XCloseDisplay(display: Pointer?): Int
        fun XDefaultRootWindow(display: Pointer?): NativeLong
        fun XKeysymToKeycode(display: Pointer?, keysym: NativeLong): Int
        fun XGrabKey(display: Pointer?, keycode: Int, modifiers: Int, grabWindow: NativeLong, ownerEvents: Boolean, pointerMode: Int, keyboardMode: Int)
        fun XUngrabKey(display: Pointer?, keycode: Int, modifiers: Int, grabWindow: NativeLong)
        fun XNextEvent(display: Pointer?, event: Pointer?)
        fun XPending(display: Pointer?): Int
        fun XFlush(display: Pointer?)
        fun XSync(display: Pointer?, discard: Boolean)
        fun XSetErrorHandler(handler: ErrorHandler?): Pointer?
    }

    private fun interface ErrorHandler : Callback { fun invoke(display: Pointer?, error: Pointer?): Int }

    @Structure.FieldOrder("type", "serial", "sendEvent", "display", "window", "root", "subwindow", "time", "x", "y", "xRoot", "yRoot", "state", "keycode", "sameScreen")
    private class KeyEvent(pointer: Pointer) : Structure(pointer) {
        @JvmField var type = 0
        @JvmField var serial = NativeLong()
        @JvmField var sendEvent = 0
        @JvmField var display: Pointer? = null
        @JvmField var window = NativeLong()
        @JvmField var root = NativeLong()
        @JvmField var subwindow = NativeLong()
        @JvmField var time = NativeLong()
        @JvmField var x = 0
        @JvmField var y = 0
        @JvmField var xRoot = 0
        @JvmField var yRoot = 0
        @JvmField var state = 0
        @JvmField var keycode = 0
        @JvmField var sameScreen = 0
    }

    private data class Grab(val action: Hotkeys.Action, val keycode: Int, val modifiers: Int)
    private val x11: X11? by lazy { runCatching { Native.load("X11", X11::class.java) }.getOrNull() }
    private val lock = Any()
    @Volatile private var display: Pointer? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var grabs = emptyList<Grab>()
    @Volatile private var stopping = false
    @Volatile private var grabError = false
    private val errorHandler = ErrorHandler { _, _ -> grabError = true; 0 }
    private var getCombo: (() -> Map<Hotkeys.Action, Hotkeys.Combo?>)? = null
    private var onPress: ((Hotkeys.Action) -> Unit)? = null
    private var onRelease: (() -> Unit)? = null
    private var report: ((Map<Hotkeys.Action, String>) -> Unit)? = null

    fun start(
        combos: () -> Map<Hotkeys.Action, Hotkeys.Combo?>,
        press: (Hotkeys.Action) -> Unit,
        release: () -> Unit,
        status: (Map<Hotkeys.Action, String>) -> Unit,
    ) {
        if (!DesktopPlatform.isLinux) return
        synchronized(lock) {
            getCombo = combos; onPress = press; onRelease = release; report = status
            if (thread != null) return
            val unsupported = waylandOrHeadlessFailure()
            if (unsupported != null) { publishFailure(unsupported); return }
            val api = x11 ?: run { publishFailure("x11_library_unavailable"); return }
            val ready = CountDownLatch(1)
            stopping = false
            thread = Thread({ runLoop(api, ready) }, "mm-hotkey-x11").apply { isDaemon = true; start() }
            ready.await()
        }
    }

    fun reload() {
        if (!DesktopPlatform.isLinux) return
        synchronized(lock) {
            val d = display
            if (d == null) { if (thread == null) start(getCombo ?: return, onPress ?: return, onRelease ?: return, report ?: return); return }
            ungrab(d)
            register(d)
            x11?.XFlush(d)
        }
    }

    fun stop() {
        val oldThread: Thread?
        synchronized(lock) {
            stopping = true
            val d = display
            if (d != null) { ungrab(d); x11?.XFlush(d) }
            oldThread = thread
            oldThread?.interrupt()
        }
        if (oldThread != null && oldThread !== Thread.currentThread()) runCatching { oldThread.join(500) }
    }

    private fun runLoop(api: X11, ready: CountDownLatch) {
        val d = runCatching { api.XOpenDisplay(null) }.getOrNull()
        if (d == null) { publishFailure("x11_display_unavailable"); ready.countDown(); synchronized(lock) { thread = null }; return }
        // Publish before the start() caller (which owns lock while waiting) is released.
        display = d
        ready.countDown()
        register(d)
        val event = Memory(192)
        try {
            while (!stopping && !Thread.currentThread().isInterrupted) {
                if (api.XPending(d) == 0) { Thread.sleep(10); continue }
                api.XNextEvent(d, event)
                if (stopping) break
                val key = KeyEvent(event); key.read()
                when (key.type) {
                    KEY_PRESS -> grabs.firstOrNull { it.keycode == key.keycode && modifiersMatch(it.modifiers, key.state) }?.let { onPress?.invoke(it.action) }
                    KEY_RELEASE -> if (grabs.any { it.action == Hotkeys.Action.PTT && it.keycode == key.keycode }) onRelease?.invoke()
                }
            }
        } catch (_: Throwable) {
            if (!stopping) publishFailure("x11_event_loop_stopped")
        } finally {
            synchronized(lock) { ungrab(d); api.XCloseDisplay(d); display = null; thread = null; grabs = emptyList() }
        }
    }

    private fun register(d: Pointer) {
        val api = x11 ?: return
        ungrab(d)
        api.XSetErrorHandler(errorHandler)
        val result = ArrayList<Grab>()
        val failures = LinkedHashMap<Hotkeys.Action, String>()
        val seen = HashSet<Pair<Int, Int>>()
        val root = api.XDefaultRootWindow(d)
        for (action in Hotkeys.Action.entries) {
            val combo = getCombo?.invoke()?.get(action) ?: continue
            val keycode = api.XKeysymToKeycode(d, NativeLong(keysym(combo.vk))).also { if (it == 0) failures[action] = "unsupported_key" }
            if (keycode == 0) continue
            if (!seen.add(keycode to xModifiers(combo.mods))) { failures[action] = "dup"; continue }
            val base = xModifiers(combo.mods)
            for (variant in modifierVariants(base)) api.XGrabKey(d, keycode, variant, root, false, GRAB_MODE_ASYNC, GRAB_MODE_ASYNC)
            api.XSync(d, false)
            if (grabError) {
                modifierVariants(base).forEach { api.XUngrabKey(d, keycode, it, root) }
                api.XSync(d, false)
                failures[action] = "busy"
            } else result += Grab(action, keycode, base)
            grabError = false
        }
        api.XSync(d, false)
        grabs = result
        for (action in Hotkeys.Action.entries) if (getCombo?.invoke()?.get(action) != null && result.none { it.action == action } && action !in failures) failures[action] = "busy or unsupported"
        report?.invoke(failures)
    }

    private fun ungrab(d: Pointer) {
        val api = x11 ?: return
        val root = api.XDefaultRootWindow(d)
        grabs.forEach { grab -> modifierVariants(grab.modifiers).forEach { api.XUngrabKey(d, grab.keycode, it, root) } }
        grabs = emptyList()
    }

    private fun publishFailure(reason: String) {
        val configured = getCombo?.invoke().orEmpty().filterValues { it != null }.keys.associateWith { reason }
        report?.invoke(configured)
    }

    private fun waylandOrHeadlessFailure(): String? {
        if (!System.getenv("DISPLAY").isNullOrBlank() && (System.getenv("WAYLAND_DISPLAY").isNullOrBlank() && System.getenv("XDG_SESSION_TYPE")?.lowercase() != "wayland")) return null
        return if (!System.getenv("DISPLAY").isNullOrBlank()) "unsupported_wayland" else "headless"
    }

    private fun modifiersMatch(grab: Int, state: Int): Boolean = state and (CONTROL_MASK or SHIFT_MASK or MOD1_MASK or MOD4_MASK) == grab
    private fun xModifiers(mods: Int): Int = (if (mods and Hotkeys.MOD_CTRL != 0) CONTROL_MASK else 0) or (if (mods and Hotkeys.MOD_SHIFT != 0) SHIFT_MASK else 0) or (if (mods and Hotkeys.MOD_WIN != 0) MOD4_MASK else 0) or (if (mods and Hotkeys.MOD_ALT != 0) MOD1_MASK else 0)
    private fun modifierVariants(base: Int): IntArray = intArrayOf(base, base or LOCK_MASK, base or MOD2_MASK, base or LOCK_MASK or MOD2_MASK)
    private fun keysym(vk: Int): Long = when (vk) { in 0x41..0x5a, in 0x30..0x39 -> vk.toLong(); in 0x70..0x7b -> XK_F1 + vk - 0x70; else -> 0L }
}
