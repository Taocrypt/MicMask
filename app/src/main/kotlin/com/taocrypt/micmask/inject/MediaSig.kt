package com.taocrypt.micmask.inject

/**
 * 播放器卡片：注入进程（app_process，shell）直接调 ISessionManager 时的方法签名选择与兜底命令（纯逻辑，JVM 单测可跑）。
 *
 * AOSP ISessionManager.aidl（android11 → android16-release 读码一致）：
 *  - List<MediaSession.Token> getSessions(in ComponentName compName, int userId)
 *  - void dispatchMediaKeyEvent(String packageName, boolean asSystemService, in KeyEvent keyEvent, boolean needWakeLock)
 * android8.x 的 dispatchMediaKeyEvent 是 (KeyEvent keyEvent, boolean needWakeLock)。厂商可能改签名，所以按参数类型逐个匹配，认不出的不调。
 */
object MediaSig {
    const val SHELL_PKG = "com.android.shell"
    /** 参数里 KeyEvent 的占位（真正的 KeyEvent 由调用方替换） */
    val KEY = Any()

    /** getSessions 的实参；[types] = 参数类型简单名。认不出返回 null */
    fun sessionsArgs(types: List<String>, userId: Int = 0): List<Any?>? = when (types) {
        listOf("ComponentName", "int") -> listOf(null, userId)
        listOf("ComponentName", "int", "String") -> listOf(null, userId, SHELL_PKG)
        listOf("ComponentName") -> listOf(null)
        else -> null
    }

    /** dispatchMediaKeyEvent 的实参（KeyEvent 位置放 [KEY]，[pkg] = 调用方包名，shell 下为 com.android.shell）；认不出返回 null */
    fun keyArgs(types: List<String>, pkg: String = SHELL_PKG): List<Any?>? = when (types) {
        listOf("String", "boolean", "KeyEvent", "boolean") -> listOf(pkg, false, KEY, false)
        listOf("KeyEvent", "boolean") -> listOf(KEY, false)
        listOf("String", "KeyEvent", "boolean") -> listOf(pkg, KEY, false)
        else -> null
    }

    /** 多个同名重载时取第一个认得出的（按 [pick] 的顺序） */
    fun <M> choose(cands: List<Pair<M, List<String>>>, pick: (List<String>) -> List<Any?>?): Pair<M, List<Any?>>? {
        for ((m, t) in cands) { val a = pick(t) ?: continue; return m to a }
        return null
    }

    /** `cmd media_session dispatch` 的键名（AOSP MediaShellCommand）；不是媒体键命令返回 null */
    fun dispatchName(cmd: Int): String? = when (cmd) {
        MediaCmd.TOGGLE -> "play-pause"; MediaCmd.NEXT -> "next"; MediaCmd.PREV -> "previous"
        MediaCmd.PLAY -> "play"; MediaCmd.PAUSE -> "pause"; else -> null
    }

    /** KeyEvent 键码（`input keyevent` 与 dispatchMediaKeyEvent 共用） */
    fun keyCode(cmd: Int): Int = when (cmd) {
        MediaCmd.TOGGLE -> 85; MediaCmd.NEXT -> 87; MediaCmd.PREV -> 88; MediaCmd.PLAY -> 126; MediaCmd.PAUSE -> 127; else -> 0
    }

    /** shell 命令输出算不算失败（cmd / input 成功时一般没有输出） */
    fun shFailed(out: String): Boolean = out.startsWith("ERR ") || out.contains("Error", true) || out.contains("Exception") ||
        out.contains("Unknown", true) || out.contains("not found", true) || out.contains("Usage", true)
}

/** 每条路径「首次成功 / 首次失败」各记一次日志，之后同一结果不再记（不刷屏） */
class OnceLog(private val log: (Char, String) -> Unit) {
    private val seen = HashSet<String>()
    fun note(path: String, ok: Boolean, msg: String) {
        val k = path + if (ok) "+" else "-"
        val first = synchronized(seen) { seen.add(k) }
        if (first) log(if (ok) 'I' else 'W', msg)
    }
}
