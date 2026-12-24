package com.taocrypt.micmask.inject

/**
 * test19「防止伴奏被打断」：伴奏来源为「抓取」且开关开着时，让正在录音的目标 App（QQ / 微信 / 游戏开麦）的 TAKE_AUDIO_FOCUS 变成 ignore，
 * 它们开麦时申请音频焦点不再生效，音乐 App 收不到「焦点丢失」也就不会自动暂停（推断的原因；音乐 App 若是检测到录音而暂停则无效）。
 *
 * 由注入进程（shell uid 2000）执行 `cmd appops`；每个包改之前先读原值并记账，停止变声 / 关开关 / 切走抓取 / 注入进程退出时逐一还原
 * （原值 default 就设回 default，不用 `appops reset`，那会重置该包所有权限）。账本同时落盘（[FILE]），注入进程被强杀时
 * 由下一次的注入进程或 App 启动检查按记录还原，绝不遗留。系统电话 / 拨号等排除（[excluded]）。
 * 本文件是纯规则与记账（不碰 Android，JVM 单测 FocusGuardTest）。
 */
object FocusRules {
    const val OP = "TAKE_AUDIO_FOCUS"
    const val FILE = "focus_guard.txt"
    /** 目标停止录音后这么久仍没再开麦才还原（避免 QQ 等短暂断开又重开时反复改） */
    const val GRACE_MS = 15_000L
    private val PKG = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    val MODES = setOf("allow", "ignore", "deny", "default", "foreground")
    /** 系统电话 / 拨号 / 通话界面 / 系统界面与自己：不改 */
    val EXCLUDE = setOf(
        "android", "com.android.phone", "com.android.dialer", "com.google.android.dialer", "com.android.server.telecom", "com.android.incallui",
        "com.samsung.android.dialer", "com.samsung.android.incallui", "com.android.systemui", "com.android.bluetooth", "com.android.shell",
        "com.taocrypt.micmask",
    )

    fun validPkg(p: String) = PKG.matches(p) && p.length <= 200
    fun excluded(pkg: String): Boolean {
        val p = pkg.lowercase()
        return !validPkg(pkg) || pkg in EXCLUDE || p.contains("dialer") || p.contains("incallui") || p.contains("telecom") || p.endsWith(".phone")
    }

    fun getCmd(pkg: String) = "cmd appops get $pkg $OP 2>&1"
    fun setCmd(pkg: String, mode: String) = "cmd appops set $pkg $OP $mode 2>&1"

    /**
     * 解析 `cmd appops get <pkg> TAKE_AUDIO_FOCUS` 的输出：`TAKE_AUDIO_FOCUS: ignore; time=…` → ignore；
     * 「No operations.」（从没设置过）→ default；出错 / 认不出 → null（不改这个包）。
     */
    fun parseMode(out: String): String? {
        val t = out.trim()
        if (t.isEmpty() || t.startsWith("ERR") || t.contains("Error", ignoreCase = true) || t.contains("Unknown", ignoreCase = true) || t.contains("Exception")) return null
        if (t.contains("No operations", ignoreCase = true)) return "default"
        val m = Regex("$OP\\s*:\\s*([a-z]+)").find(t) ?: return null
        return m.groupValues[1].takeIf { it in MODES }
    }
}

/** 记账：哪些包被我们改成了 ignore、原值是什么、最后一次看到它在录音是什么时候 */
class FocusLedger {
    /** 包名 → 原值（按改的先后） */
    val orig = LinkedHashMap<String, String>()
    private val lastSeen = HashMap<String, Long>()

    class Plan(val set: List<String>, val restore: List<Pair<String, String>>) { val empty get() = set.isEmpty() && restore.isEmpty() }

    /**
     * [active] = 开关开 + 伴奏来源抓取 + 在变声；[recording] = 当前在录音的目标包名。
     * 不 active → 全部还原；active → 新开麦的（未排除、未记账）要改，停止录音超过 [FocusRules.GRACE_MS] 的还原。
     */
    fun plan(active: Boolean, recording: Collection<String>, now: Long): Plan {
        if (!active) return Plan(emptyList(), orig.map { it.key to it.value })
        val rec = recording.filter { !FocusRules.excluded(it) }.toSet()
        for (p in rec) lastSeen[p] = now
        val set = rec.filter { it !in orig }
        val restore = orig.filter { (p, _) -> p !in rec && now - (lastSeen[p] ?: 0L) > FocusRules.GRACE_MS }.map { it.key to it.value }
        return Plan(set, restore)
    }

    /** 已改成 ignore，原值 [mode] */
    fun applied(pkg: String, mode: String, now: Long) { orig[pkg] = mode; lastSeen[pkg] = now }
    fun restored(pkg: String) { orig.remove(pkg); lastSeen.remove(pkg) }

    /** 落盘：每行「包名<TAB>原值」 */
    fun serialize(): String = orig.entries.joinToString("\n") { "${it.key}\t${it.value}" }

    /** 读落盘记录（上次没还原完的）并入账本；已在账上的以账上原值为准。返回并入的个数 */
    fun merge(text: String): Int {
        var n = 0
        for ((p, m) in parse(text)) if (p !in orig) { orig[p] = m; n++ }
        return n
    }

    companion object {
        /** 解析落盘记录；坏行（包名 / 原值不合法）跳过 */
        fun parse(text: String): List<Pair<String, String>> = text.lines().mapNotNull { l ->
            val a = l.trim().split('\t')
            if (a.size == 2 && FocusRules.validPkg(a[0]) && a[1] in FocusRules.MODES) a[0] to a[1] else null
        }.distinctBy { it.first }
    }
}
