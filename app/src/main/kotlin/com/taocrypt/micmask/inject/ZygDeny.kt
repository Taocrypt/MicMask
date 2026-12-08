/*
 * MicMask — GPL-3.0-or-later
 *
 * 进程内供音（模块 Zygisk）关键系统进程硬拒绝名单。与模块 loader（tools/magisk-module/native/loader.cpp 的 kDenyExact / kDenyPrefix）保持一致：
 * loader 不管白名单写了什么都不在这些进程里加载；App 这边在白名单界面里不列出它们（已选的标红提示），写 targets.txt 时也剔除。
 * 理由：进程内供音会把代码加载进目标进程并 hook 录音读取，一旦在常驻系统进程里崩溃，就是卡开机 / 回不到桌面 /
 * RescueParty 连续重启后进恢复模式提示「恢复出厂设置」。这些进程本来也不是要变声的录音应用。
 *
 * 纯逻辑（不依赖 Android、不调 tr()），附 JVM 单测 ZygDenyTest。
 */
package com.taocrypt.micmask.inject

object ZygDeny {
    /** 精确匹配（包名或进程名）→ 理由（日志 / 文档用，中文，不进界面翻译） */
    val EXACT: Map<String, String> = linkedMapOf(
        "android" to "框架包（uid 1000）",
        "com.android.systemui" to "状态栏 / 锁屏 / 导航：崩溃循环会触发 RescueParty 重启并进恢复模式",
        "com.android.settings" to "系统设置：出问题时要能打开",
        "com.android.phone" to "电话 / 基带服务",
        "com.android.server.telecom" to "通话管理",
        "com.android.permissioncontroller" to "权限弹窗（开机首屏与授权依赖）",
        "com.google.android.permissioncontroller" to "权限弹窗（GMS 版）",
        "com.android.networkstack" to "网络栈常驻进程",
        "com.google.android.networkstack" to "网络栈常驻进程（GMS 版）",
        "com.android.bluetooth" to "蓝牙常驻进程",
        "com.android.nfc" to "NFC 常驻进程",
        "com.android.se" to "安全元件常驻进程",
        "com.google.android.gsf" to "Google 服务框架（常驻）",
        "com.android.vending" to "Play 商店（GMS 常驻依赖）",
        // 桌面：崩溃循环 = 回不到桌面；界面另按本机所有 HOME 应用动态过滤（homePkgs）
        "com.android.launcher" to "桌面", "com.android.launcher2" to "桌面", "com.android.launcher3" to "桌面",
        "com.google.android.apps.nexuslauncher" to "桌面（Pixel）", "com.miui.home" to "桌面（小米）",
        "com.mi.android.globallauncher" to "桌面（小米国际）", "com.oppo.launcher" to "桌面（OPPO）",
        "com.coloros.launcher" to "桌面（ColorOS）", "net.oneplus.launcher" to "桌面（一加）",
        "com.bbk.launcher2" to "桌面（vivo）", "com.huawei.android.launcher" to "桌面（华为）",
        "com.hihonor.android.launcher" to "桌面（荣耀）", "com.sec.android.app.launcher" to "桌面（三星）",
        "com.transsion.hilauncher" to "桌面（传音）", "com.zui.launcher" to "桌面（联想 ZUI）",
        "com.meizu.flyme.launcher" to "桌面（魅族）",
    )

    /** 前缀匹配（含该包的所有进程） */
    val PREFIX: Map<String, String> = linkedMapOf(
        "com.google.android.gms" to "Google Play 服务及其所有进程（.persistent / .unstable 等）",
        "com.google.process." to "GMS 共享进程（gapps / location 等）",
        "com.android.providers." to "系统内容提供者（媒体库、设置、通讯录…），各应用都依赖",
        "android.process." to "android.process.acore / android.process.media",
    )

    /** 本机所有桌面（HOME）应用的包名：App 启动时查一次填进来（界面过滤与写白名单都用） */
    @Volatile var homePkgs: Set<String> = emptySet()

    /** [name] 是包名或进程名（a.b.c / a.b.c:remote）；不在白名单里加载的关键系统进程 → true */
    fun isCritical(name: String, home: Set<String> = homePkgs): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        val base = n.substringBefore(':')
        if (base in EXACT || n in EXACT || base in home) return true
        return PREFIX.keys.any { base.startsWith(it) }
    }

    /** 关键系统进程的理由；不是 → null */
    fun reason(name: String, home: Set<String> = homePkgs): String? {
        val base = name.trim().substringBefore(':')
        EXACT[base]?.let { return it }
        PREFIX.entries.firstOrNull { base.startsWith(it.key) }?.let { return it.value }
        return if (base in home) "桌面（本机 HOME 应用）" else null
    }

    /** 写进 targets.txt 前剔除关键系统进程 */
    fun allowed(pkgs: Collection<String>, home: Set<String> = homePkgs): List<String> = pkgs.filter { !isCritical(it, home) }

    /** 已选里被拒绝的（界面提示用） */
    fun rejected(pkgs: Collection<String>, home: Set<String> = homePkgs): List<String> = pkgs.filter { isCritical(it, home) }
}
