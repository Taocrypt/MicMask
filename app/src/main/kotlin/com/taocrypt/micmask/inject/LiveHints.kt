package com.taocrypt.micmask.inject

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * batch31：注入进程经 status 报回的几条界面提示（App 进程，静态 StateFlow；按规则不往 UiState 构造里加字段）。
 * - [H.nsOff]：用户要的是通话录音（源 7，「降噪模式」），实际用了别的录音源（开局无障碍录音源 6 / 避开共用输入），系统降噪效果没挂上（fb-1239 B）；
 * - [H.kxLift]：kX 机架在静音段把底噪抬高的 dB（0 = 不提示，判定见 kx/KxNoiseLift，fb-1239 D）。
 * 变声停止时清零（MicInjector.clearFxAutoOff）。
 */
object LiveHints {
    data class H(val nsOff: Boolean = false, val kxLift: Int = 0)
    private val _s = MutableStateFlow(H())
    val state: StateFlow<H> = _s.asStateFlow()
    fun set(h: H) { if (_s.value != h) _s.value = h }
    fun clear() = set(H())
}
