/*
 * MicMask — GPL-3.0-or-later
 *
 * 外放回音（「回音互传」：两台都外放、两人同时开麦 → 对方的声音被本机麦克风收进去，再变声送回，
 * 每绕一圈多变一次调、越来越尖）的判定逻辑。只放纯逻辑（不依赖 android.*），便于单测；
 * 读设备 / 播放配置、改增益、写日志都在 InjectorService 里。
 *
 *  - [EchoPolicy.outKind]：AudioDeviceInfo 类型 → 扬声器 / 听筒 / 有线 / 蓝牙 / USB（日志与判定用）
 *  - [EchoPolicy.sysAecBypass]：录音源 7 只有系统 AcousticEchoCanceler 真正建成并 enabled 时才旁路软件 AEC3
 *    （vivo Android 16 实测系统 AEC 创建失败 status −1、已开=null，以前仍按「源 7 已有系统回声消除」旁路）
 *  - [EchoPolicy.agcMaxDb]：外放时自动增益上限 +6 dB（回声会和人声一起被放大），其他输出仍 +30 dB
 *  - [EchoHint]：外放 + 目标持续录音 + 有其他应用在播放 → 每次变声会话最多提示一次
 *  - [FocusGateFallback]：外放时声纹聚焦多次因算力不足降级 → 已录声纹门限的声纹时改用声纹门限
 */
package com.taocrypt.micmask.inject

object EchoPolicy {
    /** 外放时自动增益上限（dB） */
    const val AGC_MAX_SPEAKER_DB = 6f
    /** 其他输出（耳机等）自动增益上限（dB），与 SoftAgc 原默认一致 */
    const val AGC_MAX_DEFAULT_DB = 30f
    /** 提示条件（外放 + 目标在录 + 其他应用在播放）要连续成立这么多秒 */
    const val HINT_SUSTAIN_S = 8
    /** 外放时聚焦因算力不足降级这么多次（本次变声内）→ 改用声纹门限 */
    const val FOCUS_DROPS_FOR_GATE = 2

    // AudioDeviceInfo.TYPE_*（数值，单测不依赖 android.jar）
    const val T_EARPIECE = 1
    const val T_SPEAKER = 2
    const val T_WIRED_HEADSET = 3
    const val T_WIRED_HEADPHONES = 4
    const val T_BT_SCO = 7
    const val T_BT_A2DP = 8
    const val T_USB_DEVICE = 11
    const val T_USB_ACCESSORY = 12
    const val T_USB_HEADSET = 22
    const val T_HEARING_AID = 23
    const val T_SPEAKER_SAFE = 24
    const val T_BLE_HEADSET = 26
    const val T_BLE_SPEAKER = 27
    const val T_BLE_BROADCAST = 30
    /** AudioPlaybackConfiguration.PLAYER_STATE_STARTED */
    const val PLAYER_STARTED = 2

    enum class Out(val label: String) { SPEAKER("扬声器"), EARPIECE("听筒"), WIRED("有线"), BT("蓝牙"), USB("USB"), OTHER("其他"), UNKNOWN("未知") }

    fun outKind(type: Int): Out = when (type) {
        T_SPEAKER, T_SPEAKER_SAFE -> Out.SPEAKER
        T_EARPIECE -> Out.EARPIECE
        T_WIRED_HEADSET, T_WIRED_HEADPHONES -> Out.WIRED
        T_BT_SCO, T_BT_A2DP, T_HEARING_AID, T_BLE_HEADSET, T_BLE_SPEAKER, T_BLE_BROADCAST -> Out.BT
        T_USB_DEVICE, T_USB_ACCESSORY, T_USB_HEADSET -> Out.USB
        else -> Out.OTHER
    }

    /**
     * 没有实际路由可读时（没开耳返、不在通话模式）按已连接的输出设备推断：蓝牙 > USB > 有线 > 扬声器
     * （与系统默认媒体路由的优先级一致；读不到设备列表 → 未知）
     */
    fun guessFromConnected(types: Collection<Int>): Out {
        if (types.isEmpty()) return Out.UNKNOWN
        val k = types.map(::outKind).toSet()
        return when {
            Out.BT in k -> Out.BT
            Out.USB in k -> Out.USB
            Out.WIRED in k -> Out.WIRED
            Out.SPEAKER in k -> Out.SPEAKER
            Out.EARPIECE in k -> Out.EARPIECE
            else -> Out.OTHER
        }
    }

    /** 录音源 7（VOICE_COMMUNICATION）且系统 AEC 已建成并 enabled → 旁路软件 AEC3；否则软件 AEC3 照常 */
    fun sysAecBypass(source: Int, sysAecOn: Boolean): Boolean = source == 7 && sysAecOn

    fun agcMaxDb(out: Out): Float = if (out == Out.SPEAKER) AGC_MAX_SPEAKER_DB else AGC_MAX_DEFAULT_DB

    /** 一条播放配置算不算「其他应用在播放」：已开始播放、普通应用 uid（≥ 10000）、不是我们自己 */
    fun isOtherPlayer(uid: Int, state: Int, mine: Set<Int>): Boolean = state == PLAYER_STARTED && uid >= 10000 && uid !in mine
}

/** 外放回音提示：每秒 [step] 一次，条件连续成立 [EchoPolicy.HINT_SUSTAIN_S] 秒返回 true（每次变声最多一次） */
class EchoHint(private val sustainS: Int = EchoPolicy.HINT_SUSTAIN_S) {
    var fired = false; private set
    private var sec = 0
    fun reset() { fired = false; sec = 0 }
    fun step(speaker: Boolean, targetRecording: Boolean, otherPlaying: Boolean): Boolean {
        if (fired) return false
        sec = if (speaker && targetRecording && otherPlaying) sec + 1 else 0
        if (sec >= sustainS) { fired = true; return true }
        return false
    }
}

/**
 * 外放时声纹聚焦算力不足的退路：聚焦在本次变声里因跟不上实时降级（已注册 → 就近人声 / 旁路）达到
 * [EchoPolicy.FOCUS_DROPS_FOR_GATE] 次，且仍在外放 → 已录声纹门限的声纹则改用声纹门限（[Act.TO_GATE]），
 * 没录则只记一次（[Act.NO_PRINT]），不改；不再外放或聚焦被关 → 还原（[Act.RESTORE]）。耳机用户不受影响。
 */
class FocusGateFallback(private val drops: Int = EchoPolicy.FOCUS_DROPS_FOR_GATE) {
    enum class Act { NONE, TO_GATE, NO_PRINT, RESTORE }
    var active = false; private set
    private var noPrintSaid = false
    fun reset() { active = false; noPrintSaid = false }
    fun step(speaker: Boolean, focusOn: Boolean, perfDrops: Int, gateReady: Boolean): Act {
        if (active) {
            if (!speaker || !focusOn) { active = false; return Act.RESTORE }
            return Act.NONE
        }
        if (!speaker || !focusOn || perfDrops < drops) return Act.NONE
        if (gateReady) { active = true; return Act.TO_GATE }
        if (!noPrintSaid) { noPrintSaid = true; return Act.NO_PRINT }
        return Act.NONE
    }
}
