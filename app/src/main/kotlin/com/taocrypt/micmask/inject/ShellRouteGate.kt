package com.taocrypt.micmask.inject

/**
 * 「当前 ROM 的 shell 没有 MODIFY_AUDIO_ROUTING 权限」的记忆（HUAWEI ADY-AL10 Android 12 实测：14 分钟里反复点开始失败 43 次）。
 *
 * 这种失败是 ROM 决定的（shell 的 uid 2000 没有音频路由权限，[InjectorService.arm] 注册不了 AudioPolicy），重试不会变好。
 * 第一次遇到时记下「设备指纹 | 授权模式 | App 版本号」；之后同一把钥匙下点开始直接弹说明、不再启动注入进程。
 * 钥匙任何一段变了（换授权模式、开关进程内供音、升级 App、系统升级换了指纹）记录就作废并清除，下次重新检测。
 * 纯逻辑，不依赖 Android，存取交给 [Store]（App 里是主配置 prefs 的一个字符串）。
 */
object ShellRouteGate {
    /** prefs 键 */
    const val PREF = "shell_noroute"
    /** 手册「常见问题」里对应小节的标题（不含 ###）；App 用 Md.slug 算锚点跳过去，改标题要两边一起改 */
    const val MANUAL_HEADING = "点开始提示「系统不允许 Shizuku / adb 注入麦克风」"

    interface Store {
        fun get(): String?
        fun set(v: String?)
    }

    enum class Check { NONE, BLOCKED, CLEARED }

    /** 注入服务返回的错误是不是「shell 没有音频路由权限」（服务端原文写死在 InjectorService.arm，不翻译） */
    fun isRoutingErr(err: String?): Boolean = err != null && err.contains("MODIFY_AUDIO_ROUTING")

    /**
     * 授权模式：priv / root / shizuku，开了进程内供音（不需要路由权限）再加 +shm。
     * 系统权限模式 App 自带路由权限，不会出这个错，也不拦。
     */
    fun mode(priv: Boolean, root: Boolean, shm: Boolean): String =
        (if (priv) "priv" else if (root) "root" else "shizuku") + (if (shm) "+shm" else "")

    fun key(device: String, mode: String, versionCode: Int): String = "${device.replace('|', '_')}|$mode|$versionCode"

    /** 这个模式会不会被拦（系统权限模式永远不拦） */
    fun gated(mode: String): Boolean = !mode.startsWith("priv")

    fun remember(s: Store, key: String) { s.set(key) }

    fun clear(s: Store) { s.set(null) }

    /**
     * 当前钥匙下是否已记住：一致 → BLOCKED；有记录但钥匙变了 → 清除并返回 CLEARED；没记录 → NONE。
     * 系统权限模式：有记录同样清除（模式变了），但永远不返回 BLOCKED。
     */
    fun check(s: Store, key: String): Check {
        val v = s.get() ?: return Check.NONE
        if (v == key && gated(key.split('|').getOrElse(1) { "" })) return Check.BLOCKED
        s.set(null)
        return Check.CLEARED
    }
}
