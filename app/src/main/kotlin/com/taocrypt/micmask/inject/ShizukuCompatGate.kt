package com.taocrypt.micmask.inject

/**
 * 第三方「Shizuku 兼容版」的识别与记忆（vivo V2196A Android 15 实测：启动器 com.adblanhe.cjd.shizukucompat.server.UserServiceStarter
 * 把注入进程的 binder 交给服务端后，在 sendBinder 里读 Bundle 抛 BadParcelableException:
 * ClassNotFoundException moe.shizuku.api.BinderContainer，随即 System.exit(1)，注入进程连上后约 30~90 ms 就没了，
 * App 报「传模型失败：调用失败」，反复点开始 13 次都一样）。
 *
 * 这个异常发生在兼容版自己的启动器代码里（它读 Bundle 用的类加载器找不到这个类），注入进程这边改不了：
 * Parcel 解 Parcelable 用的是 Bundle 自己的类加载器，不看线程 contextClassLoader（读码推断）。
 * 能绕开的办法是不走它的用户服务：用 Shizuku 的 newProcess 自启 app_process 跑 ShellMain（已有的「自启注入进程」路径，
 * binder 经 ShellBinderProvider 交回），完全不经过兼容版的 UserServiceStarter。
 *
 * 阶段：
 *  - 第一次识别到 → [Check.SELF]：之后在 Shizuku 模式下改用自启注入进程；
 *  - 自启也没交回 binder → [Check.BLOCKED]：点开始直接弹说明，不再启动注入；
 *  - 钥匙（设备指纹 | 授权模式 | App 版本号 | 官方 Shizuku 管理器的安装戳）任何一段变了 → 清除（[Check.CLEARED]），下次重新检测。
 *    换装官方 Shizuku 会改变安装戳；重新授权 Shizuku、「重置换源」也会清除。
 * 纯逻辑，不依赖 Android；存取复用 [ShellRouteGate.Store]（App 里是主配置 prefs 的一个字符串，值为 "<阶段>:<钥匙>"）。
 */
object ShizukuCompatGate {
    /** prefs 键 */
    const val PREF = "shizuku_compat"
    /** 手册「常见问题」里对应小节的标题（不含 ###）；App 用 Md.slug 算锚点跳过去，改标题要两边一起改 */
    const val MANUAL_HEADING = "提示「当前 Shizuku 不是官方版」"
    /** 官方 Shizuku 管理器包名（RikkaApps） */
    const val OFFICIAL_PKG = "moe.shizuku.privileged.api"

    enum class Check { NONE, SELF, BLOCKED, CLEARED }

    private val cnfRe = Regex("ClassNotFoundException[^\\n]*moe\\.shizuku\\.api\\.BinderContainer")

    /** 注入进程死亡时抓到的 shell 侧 logcat / stdout-stderr 尾部里有没有兼容版的特征 */
    fun isCompatDeath(text: String?): Boolean =
        text != null && (text.contains("shizukucompat", ignoreCase = true) || cnfRe.containsMatchIn(text))

    /** 只有 Shizuku 模式走它的用户服务（ROOT / 系统权限模式不经过 Shizuku 的启动器）；进程内供音不影响，不算进钥匙 */
    fun mode(priv: Boolean, root: Boolean): String = ShellRouteGate.mode(priv, root, false)

    fun gated(mode: String): Boolean = mode == "shizuku"

    fun key(device: String, mode: String, versionCode: Int, managerStamp: String): String =
        ShellRouteGate.key(device, mode, versionCode) + "|" + managerStamp.replace('|', '_')

    private const val SELF = "self"
    private const val BLOCK = "block"

    private fun parse(v: String): Pair<String, String>? {
        val i = v.indexOf(':')
        if (i <= 0) return null
        val st = v.substring(0, i)
        return if (st == SELF || st == BLOCK) st to v.substring(i + 1) else null
    }

    private fun modeOf(key: String) = key.split('|').getOrElse(1) { "" }

    /**
     * 当前钥匙下的阶段：一致 → SELF / BLOCKED；有记录但钥匙变了（或记录坏了）→ 清除并返回 CLEARED；没记录 → NONE。
     * 非 Shizuku 模式：有记录同样清除（模式变了），但永远不返回 SELF / BLOCKED。
     */
    fun check(s: ShellRouteGate.Store, key: String): Check {
        val v = s.get() ?: return Check.NONE
        val p = parse(v)
        if (p != null && p.second == key && gated(modeOf(key))) return if (p.first == BLOCK) Check.BLOCKED else Check.SELF
        s.set(null)
        return Check.CLEARED
    }

    /**
     * 经 Shizuku 用户服务启动的注入进程带着兼容版特征死了：没记录 → 记成 SELF（下次改用自启），返回 SELF；
     * 已是 SELF / BLOCKED → 不变，返回原阶段；非 Shizuku 模式 → 不记，返回 NONE。
     */
    fun onCompatDeath(s: ShellRouteGate.Store, key: String): Check {
        if (!gated(modeOf(key))) return Check.NONE
        return when (val c = check(s, key)) {
            Check.SELF, Check.BLOCKED -> c
            else -> { s.set("$SELF:$key"); Check.SELF }
        }
    }

    /** SELF 阶段下自启也没交回 binder → 记成 BLOCKED，返回 true；其他阶段不动，返回 false */
    fun onSelfFailed(s: ShellRouteGate.Store, key: String): Boolean {
        if (check(s, key) != Check.SELF) return false
        s.set("$BLOCK:$key")
        return true
    }

    /** 自启交回了 binder：BLOCKED（自启超时后才迟到交回）→ 改回 SELF，返回 true；其他阶段不动，返回 false */
    fun onSelfOk(s: ShellRouteGate.Store, key: String): Boolean {
        if (check(s, key) != Check.BLOCKED) return false
        s.set("$SELF:$key")
        return true
    }

    fun clear(s: ShellRouteGate.Store) { s.set(null) }
}
