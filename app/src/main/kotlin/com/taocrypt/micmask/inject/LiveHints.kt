package com.taocrypt.micmask.inject

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * batch31：注入进程经 status 报回的几条界面提示（App 进程，静态 StateFlow；按规则不往 UiState 构造里加字段）。
 * - [H.nsOff]：用户要的是通话录音（源 7，「降噪模式」），实际用了别的录音源（开局无障碍录音源 6 / 避开共用输入），系统降噪效果没挂上（fb-1239 B）；
 * - [H.kxLift]：kX 机架在静音段把底噪抬高的 dB（0 = 不提示，判定见 kx/KxNoiseLift，fb-1239 D）；
 * - [H.kxMute]：batch32 A（fb-1415），kX 输入有声而输出连续 2 窗低于 −90 dBFS 时的 输入 / 输出峰值（整数 dB，-999 = 数字静音；null = 不提示，判定见 kx/KxMute）。
 * 变声停止时清零（MicInjector.clearFxAutoOff）。
 */
object LiveHints {
    /** r303b：[btZero] = 蓝牙麦在目标录音时连续 8 s 全 0；[btShare] = 蓝牙源 7 与目标共用通话录音可能串音（状态字段 bthint=，见 BtHintField）。都附一键「改用机身麦」 */
    data class H(val nsOff: Boolean = false, val kxLift: Int = 0, val kxMute: Pair<Int, Int>? = null, val btZero: Boolean = false, val btShare: Boolean = false)
    private val _s = MutableStateFlow(H())
    val state: StateFlow<H> = _s.asStateFlow()
    fun set(h: H) { if (_s.value != h) _s.value = h }
    fun clear() = set(H())
    /** r303b：用户点了「改用机身麦」→ 先撤掉两条蓝牙一键提示（注入进程收到新输入通道后也会撤） */
    fun clearBt() = set(_s.value.copy(btZero = false, btShare = false))
}

/**
 * batch33（追加）：系统降噪没生效（[LiveHints.H.nsOff]）时提示什么。纯逻辑，单测 NsOffHintTest。
 * - AI 变声（mode 0）：一律提示打开 AI 页「高级」里的「输入降噪」——清理卡在模型之后，噪声已经被模型唱出来，后期选不选声卡卡片都一样；输入降噪已开则不提示；
 * - 虚拟声卡（mode 2）：提示用「清理」卡；
 * - 其他：不提示。
 */
object NsOffHint {
    const val NONE = 0; const val CLEAN_CARD = 1; const val AI_DN_IN = 2
    fun pick(mode: Int, aiDnIn: Boolean): Int = when (mode) { 2 -> CLEAN_CARD; 0 -> if (aiDnIn) NONE else AI_DN_IN; else -> NONE }
    /** 注入进程日志的后半句：[ai] = 本次在跑 AI 变声，[dnIn] = AI 输入降噪已开 */
    fun logTail(ai: Boolean, dnIn: Boolean): String = when {
        !ai -> "；系统降噪没生效，界面提示改用「清理」卡"
        dnIn -> "；系统降噪没生效，AI 输入降噪已开，界面不提示"
        else -> "；系统降噪没生效，界面提示打开 AI 页「高级」里的「输入降噪」（清理卡在模型之后，不提示它）"
    }
}
