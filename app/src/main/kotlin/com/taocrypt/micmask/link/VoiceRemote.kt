package com.taocrypt.micmask.link

/*
 * 远程切换音色（协议修订 2，E8）的手机端判定：纯 Kotlin，不依赖 Android、不调 tr()，便于 JVM 单测。
 * 不属于两端共享的协议六件套（电脑端不需要它）。共享层（MmSession）已先做了：会话已交换 CAPS、本机开关（允许 / 拒绝）、每会话 1.5 s 限速；
 * 这里再按整机状态判一次（多条连接同时来请求时也只认一个）。
 */
object VoiceRemote {
    /**
     * 「切换到 [id]」这一请求现在的结果码（[MmVoiceInfo.R_*]）：
     *  未允许 → R_DENIED；界面没就绪 / 没音色 → R_UNAVAILABLE；不存在 → R_NO_SUCH；与当前相同 → R_OK（不切）；
     *  正在切换 / 测速 / 后台试线程 → R_BUSY；距上次远程切换不到 [MmVoiceInfo.SWITCH_MIN_MS] → R_TOO_FAST；其余 → R_STARTED（可以开始切）。
     */
    fun gateSwitch(id: String, allowed: Boolean, ready: Boolean, voices: Collection<String>, current: String, busy: Boolean, lastSwitchMs: Long, nowMs: Long): Int = when {
        !allowed -> MmVoiceInfo.R_DENIED
        !ready || voices.isEmpty() -> MmVoiceInfo.R_UNAVAILABLE
        id !in voices -> MmVoiceInfo.R_NO_SUCH
        id == current -> MmVoiceInfo.R_OK
        busy -> MmVoiceInfo.R_BUSY
        lastSwitchMs > 0 && nowMs - lastSwitchMs < MmVoiceInfo.SWITCH_MIN_MS -> MmVoiceInfo.R_TOO_FAST
        else -> MmVoiceInfo.R_STARTED
    }

    /** 列表项的 vflags */
    fun itemFlags(id: String, builtin: Boolean, hasCfg: Boolean, current: String): Int =
        (if (builtin) MmVoiceInfo.VF_BUILTIN else 0) or (if (hasCfg) MmVoiceInfo.VF_CFG else 0) or (if (id == current) MmVoiceInfo.VF_CURRENT else 0)

    /** state 位：AI 实时变声在跑（热切换）/「为对方变声」节点在跑（切换会重启节点、重载模型） */
    fun stateBits(live: Boolean, node: Boolean): Int = (if (live) MmVoiceInfo.ST_LIVE else 0) or (if (node) MmVoiceInfo.ST_NODE else 0)

    /** 结果码的中文说明（只用于日志，界面文案由显示端自己出） */
    fun resultText(r: Int): String = when (r) {
        MmVoiceInfo.R_OK -> "成功"
        MmVoiceInfo.R_STARTED -> "已开始切换"
        MmVoiceInfo.R_DENIED -> "本机未允许"
        MmVoiceInfo.R_NO_SUCH -> "没有这个音色"
        MmVoiceInfo.R_BUSY -> "忙"
        MmVoiceInfo.R_FAILED -> "失败（保留原音色）"
        MmVoiceInfo.R_TOO_FAST -> "太频繁"
        MmVoiceInfo.R_UNAVAILABLE -> "暂不可用（界面未就绪或没有音色）"
        else -> "未知($r)"
    }
}
