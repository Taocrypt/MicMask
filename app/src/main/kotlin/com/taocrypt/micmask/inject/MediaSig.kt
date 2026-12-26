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

/**
 * 读会话的第三条路：解析 `dumpsys media_session` 文本（AOSP MediaSessionRecord.dump，android11 → 16 读码格式一致）。
 * 每个会话一段：`ownerPid=…`、`package=…`、`active=…`、`state=PlaybackState {state=3, position=…, …, speed=…, updated=…, actions=…, …}`、
 * `metadata: size=N, description=标题, 副标题, 描述`（MediaMetadata.getDescription：有 DISPLAY_TITLE 时是显示标题 / 副标题 / 描述，否则多为 标题, 歌手, 专辑）。
 * 拿不到时长、封面、队列、Token（控制只能发媒体键）。纯逻辑，JVM 单测 MediaSigTest。
 */
object DumpSess {
    class Sess(val pkg: String, val active: Boolean, val state: Int, val posMs: Long, val speed: Float, val updated: Long, val actions: Long,
               val title: String, val artist: String, val album: String)

    private val ST = Regex("""\bstate=(\d+)""")
    private val POS = Regex("""\bposition=(-?\d+)""")
    private val SPD = Regex("""\bspeed=(-?[\d.]+)""")
    private val UPD = Regex("""\bupdated=(\d+)""")
    private val ACT = Regex("""\bactions=(\d+)""")

    fun parse(text: String): List<Sess> {
        val out = ArrayList<Sess>()
        var pkg: String? = null; var active = false; var state = 0; var pos = -1L; var speed = 1f; var upd = 0L; var act = 0L
        var t = ""; var a = ""; var al = ""
        fun flush() { pkg?.let { out += Sess(it, active, state, pos, speed, upd, act, t, a, al) }; pkg = null; active = false; state = 0; pos = -1; speed = 1f; upd = 0; act = 0; t = ""; a = ""; al = "" }
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            when {
                l.startsWith("ownerPid=") -> flush()
                l.startsWith("package=") && pkg == null -> pkg = l.removePrefix("package=").trim()
                l.startsWith("active=") -> active = l.removePrefix("active=").trim() == "true"
                l.startsWith("state=PlaybackState") -> {
                    val body = l.substringAfter('{', "")
                    state = ST.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    pos = POS.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                    speed = SPD.find(body)?.groupValues?.get(1)?.toFloatOrNull() ?: 1f
                    upd = UPD.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    act = ACT.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                }
                l.startsWith("metadata:") && l.contains("description=") -> {
                    val d = l.substringAfter("description=")
                    val parts = d.split(", ").map { if (it == "null") "" else it }
                    when {
                        parts.size <= 1 -> t = parts.firstOrNull().orEmpty()
                        parts.size == 2 -> { t = parts[0]; a = parts[1] }
                        parts.size == 3 -> { t = parts[0]; a = parts[1]; al = parts[2] }
                        // 标题里自己带「, 」：拿不准怎么切，整串去掉末尾两段当标题
                        else -> { t = parts.dropLast(2).joinToString(", "); a = parts[parts.size - 2]; al = parts.last() }
                    }
                }
            }
        }
        flush()
        return out
    }

    /** 选会话：排除 [self]；正在播放的优先（再按 [prefer]），然后 [prefer]、活动的、第一个 */
    fun pick(all: List<Sess>, prefer: String, self: String): Sess? {
        val c = all.filter { it.pkg != self }
        if (c.isEmpty()) return null
        val playing = c.filter { it.state == 3 }
        return playing.firstOrNull { it.pkg == prefer } ?: playing.firstOrNull() ?: c.firstOrNull { it.pkg == prefer } ?: c.firstOrNull { it.active } ?: c.first()
    }
}

/** androidx MediaSessionCompat 的额外 Binder（IMediaSession）：循环 / 随机当前模式只在这里能读（androidx.media 1.7.0 读码） */
object CompatSess {
    const val CMD_GET_EXTRA_BINDER = "android.support.v4.media.session.command.GET_EXTRA_BINDER"
    const val KEY_EXTRA_BINDER = "android.support.v4.media.session.EXTRA_BINDER"
    const val DESCRIPTOR = "android.support.v4.media.session.IMediaSession"
    /** IMediaSession$Stub.TRANSACTION_getRepeatMode / getShuffleMode（javap 核对 media-1.7.0.aar） */
    const val TX_GET_REPEAT = 37
    const val TX_GET_SHUFFLE = 47
}
