package com.taocrypt.micmask.desktop

/**
 * 12-19 ui/desktop-simple：传音页「② 用途」三问 → 设置的映射（纯逻辑，自测 purpose-map 覆盖；**不调 tr()**，文案在界面层按 [reason] 的代码取）。
 *
 * 用户场景（12-01 定）：四条路 手机→手机、手机→电脑、电脑→手机、电脑→电脑，每条路的麦克风可选任一端；电脑版只做桥接、不提供变声；
 * 耳返听「负责变声那台」的结果；最主要场景 = 电脑选「手机麦克风」+ 同时发送接收配对。手机→手机不经过电脑版（界面一句带过）。
 *
 * 三问：
 *  - 声音从哪来 [Src]：这台电脑的麦 / 对方的麦（手机或另一台电脑发过来）/ 某个程序的声音
 *  - 谁来变声 [Vc]：对方手机（手机自己发变声后的声音，或电脑「请手机代为变声」）/ 这台电脑上的变声软件（RVC 等）/ 不变声
 *  - 变好的声音去哪 [Dst]：这台电脑当麦克风（接收播放到虚拟声卡）/ 对方（手机注入 / 另一台电脑）
 *
 * 底层仍是原来的发送 / 接收机制（意图位 CAP_SEND / CAP_RECV / CAP_VC_REQ、双向复用 duplexCandidate、自回环 [SelfLoop]），
 * 这里只决定填什么：输入通道、请手机代为变声、播放到是否改成 VB-CABLE、这台电脑要不要主动连对方发送、耳返来源。
 * 填完这些开关仍在主界面、随时可手动改（改了场景高亮就消失），不互斥、不锁定。接收（让对方连进来）填成打开：默认一条双向连接，但可以单独关。
 */
object Purpose {
    enum class Src { PC_MIC, PEER_MIC, APP }
    enum class Vc { PEER, PC_APP, NONE }
    enum class Dst { PC, PEER }

    data class Use(val src: Src, val vc: Vc, val dst: Dst)

    /**
     * 选完后要设成的样子。
     * [input]：null 不改；"pcmic" 电脑麦克风；"phone" 手机麦克风（转发收到的声音）；"app" 要用户选一个程序（变声软件）；"app-or-sysmix" 程序或电脑播放的所有声音。
     * [vcReq] 请手机代为变声；[cable] 播放到改成 VB-CABLE（这台电脑当麦克风）；[tx] 这台电脑要主动连对方发送（false = 由对方连进来）；
     * [mon] 耳返来源（与 DeskLink.monSrcMode 相同：0 自动、1 收到的、2 发出的）。
     */
    data class Plan(val input: String?, val vcReq: Boolean, val cable: Boolean, val tx: Boolean, val mon: Int)

    /**
     * 12-19 00:17 用户修正（12-01 做过「四选一模式 / 三栏控制台」，把能同时开的拆成互斥、把电脑做处理置灰，结果更难用）：
     * 三问 / 常用组合**只是填充器**，不置灰、不锁定任何组合；少见或绕路的组合只给一行提示（提示不阻断），照样按最接近的做法填好。
     * 下面是提示代码（界面翻成一句话）；null = 没有要提示的。
     */
    const val R_LOCAL = "local"            // 声音不离开这台电脑：其实在变声 / 聊天软件里直接选设备就行
    const val R_VC_BACK = "vc-back-only"   // 手机替电脑变声后只传回电脑（手机不注入）：已按「变好的声音回这台电脑」填
    const val R_APP_IS_VC = "app-is-vc"    // 「某个程序」就当作变声软件：按程序抓它的输出发出去
    const val R_TWO_CABLES = "two-cables"  // 对方的麦 → 电脑变声软件 → 电脑当麦克风：变声软件要输出到第二根虚拟线，聊天软件选它
    const val R_PC_NO_VC = "pc-no-vc"      // 对方是电脑：电脑版不提供变声（对方电脑上的变声软件可以）

    /** 一行提示（不阻断）。[peerIsPc]：已连着的对方全是电脑（另一台 MicMask 电脑版）时 true */
    fun reason(u: Use, peerIsPc: Boolean = false): String? {
        if (u.vc == Vc.PEER && peerIsPc) return R_PC_NO_VC
        return when (u.src) {
            Src.PEER_MIC -> if (u.dst == Dst.PC && u.vc == Vc.PC_APP) R_TWO_CABLES else null
            Src.PC_MIC -> when {
                u.dst == Dst.PC && u.vc != Vc.PEER -> R_LOCAL
                u.dst == Dst.PEER && u.vc == Vc.PEER -> R_VC_BACK
                else -> null
            }
            Src.APP -> when {
                u.dst == Dst.PC && u.vc != Vc.PEER -> R_LOCAL
                u.dst == Dst.PEER && u.vc == Vc.PEER -> R_VC_BACK
                u.vc == Vc.PC_APP -> R_APP_IS_VC
                else -> null
            }
        }
    }

    /** 任何组合都给出一个计划（只填开关，不锁定）；有提示的组合按最接近的做法填 */
    fun plan(u: Use): Plan = when (u.src) {
        // 对方的麦：对方连进来（接收）；变声在对方手机上（手机自己发变声后的声音）或不变声
        Src.PEER_MIC -> when (u.dst) {
            // 电脑变声软件 → 这台电脑当麦克风：接收播放到 CABLE，变声软件自己输出到第二根虚拟线（提示 two-cables）
            Dst.PC -> Plan(input = null, vcReq = false, cable = true, tx = false, mon = if (u.vc == Vc.PC_APP) 0 else 1)
            // 回给对方（同一台或另一台）：对方手机变声 / 不变声 = 转发收到的声音（输入通道「手机麦克风」，12-01 最主要场景）；
            // 电脑变声软件 = 接收播放到 CABLE → 变声软件 → 输入通道「应用：变声软件」（或第二根虚拟线）发回去
            Dst.PEER -> if (u.vc == Vc.PC_APP) Plan(input = "app", vcReq = false, cable = true, tx = true, mon = 2)
                else Plan(input = "phone", vcReq = false, cable = true, tx = true, mon = 1)
        }
        // 这台电脑的麦
        Src.PC_MIC -> when {
            u.vc == Vc.PEER -> Plan(input = "pcmic", vcReq = true, cable = true, tx = true, mon = 1)        // 请手机代为变声（去对方也按回这台电脑填，提示 vc-back-only）
            u.dst == Dst.PEER && u.vc == Vc.PC_APP -> Plan(input = "app", vcReq = false, cable = false, tx = true, mon = 2)
            u.dst == Dst.PEER -> Plan(input = "pcmic", vcReq = false, cable = false, tx = true, mon = 2)
            else -> Plan(input = null, vcReq = false, cable = false, tx = false, mon = 0)                  // 本机到本机（提示 local），不改输入
        }
        // 某个程序的声音
        Src.APP -> when {
            u.vc == Vc.PEER -> Plan(input = "app-or-sysmix", vcReq = true, cable = true, tx = true, mon = 1)
            u.dst == Dst.PEER -> Plan(input = if (u.vc == Vc.PC_APP) "app" else "app-or-sysmix", vcReq = false, cable = false, tx = true, mon = 2)
            else -> Plan(input = null, vcReq = false, cable = false, tx = false, mon = 0)                  // 本机到本机（提示 local）
        }
    }

    /** 一键常用组合（界面顺序；第一个是用户点名的「手机麦 → 手机变声 → 电脑当麦克风」） */
    val PRESETS = listOf(
        Use(Src.PEER_MIC, Vc.PEER, Dst.PC),      // 手机当电脑麦克风（手机变声）
        Use(Src.APP, Vc.NONE, Dst.PEER),         // 电脑的声音发到手机
        Use(Src.PEER_MIC, Vc.PC_APP, Dst.PEER),  // 手机麦 → 电脑变声软件 → 回手机
        Use(Src.PC_MIC, Vc.PEER, Dst.PC),        // 电脑麦 → 手机变声 → 电脑当麦克风
    )

    /** 存设置用："src,vc,dst"（枚举序号）；解析失败返回 null */
    fun encode(u: Use): String = "${u.src.ordinal},${u.vc.ordinal},${u.dst.ordinal}"
    fun decode(s: String): Use? = runCatching {
        val p = s.split(',').map { it.trim().toInt() }
        if (p.size != 3) null else Use(Src.entries[p[0]], Vc.entries[p[1]], Dst.entries[p[2]])
    }.getOrNull()

    /** 输入通道 key 是否已满足计划里的 input（满足就不改，例如已选好的「应用：RVC」） */
    fun inputOk(planInput: String?, key: String): Boolean = when (planInput) {
        null -> true
        "app" -> key.startsWith("app:")
        "app-or-sysmix" -> key.startsWith("app:") || key == "sysmix"
        // 电脑麦：已选的任一录音设备都算（系统默认 / 耳机麦 / 某个录音设备），只有手机麦、程序声音、系统混音要改
        "pcmic" -> key == "pcmic" || key == "default" || key == "headset" || key.startsWith("dev:")
        else -> key == planInput
    }
}
