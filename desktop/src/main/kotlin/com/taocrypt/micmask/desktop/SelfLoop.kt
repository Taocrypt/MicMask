package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.link.MmLink

/**
 * 12-18 selfloop（用户 22:38「手机没开变声，电脑收到的却是变声后的声音」，日志实测；**未真机**）。
 *
 * 读码确认的原因：输入通道 =「手机麦克风」（把接收到的手机原声转发出去）、发送目标又是同一台手机，且「请手机代为变声」开着时，
 * 发送意图带 CAP_VC_REQ → 手机「为对方变声」把它自己的原声（电脑转发回去的）变声后在发送会话上回传；
 * 电脑去重（[RxDedup]）规则是「回传优先、丢弃同一台手机的普通接收」→ 手机自己的原声被丢，播放的是代为变声结果。
 * 与手机的变声开关、注入 / 虚拟声卡模式无关。
 *
 * 规则（纯逻辑，自测 self-loop 覆盖；不调 tr()）：
 *  1. 自回环 = 输入通道是手机麦克风，且声音来源手机与发送目标按设备 ID 是同一台（WLAN / USB 都算，USB 下地址都是 127.0.0.1，只认 ID）。
 *  2. 自回环时不请代为变声（意图去掉 CAP_VC_REQ，开关本身不改，换目标 / 换输入通道后照旧生效）；连接照常（回传原声，沿用
 *     「提示不阻断」的定案：手机麦 → 电脑 → 回同一台手机注入是支持的用法）。
 *  3. 去重「回传优先」只在回传是有意义的那一路时成立：输入是电脑本机声源（电脑麦克风 / 应用声音 / 系统混音 / 录音设备），
 *     或输入是手机麦克风但回传是**另一台**手机的代为变声结果；其余情况（输入是手机麦克风且没有有效的代为变声）普通接收优先，
 *     即继续播放手机自己的发送，回传那一路在手机自己的发送还在送时丢弃。
 */
object SelfLoop {
    /** 两个设备 ID（十六进制）是否同一台：都 ≥ 32 位时全等，否则比前 8 位（mDNS / 旧记录只有前缀）；任一为空 = 不同 */
    fun sameId(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty() || a.length < 8 || b.length < 8) return false
        return if (a.length >= 32 && b.length >= 32) a.equals(b, ignoreCase = true) else a.take(8).equals(b.take(8), ignoreCase = true)
    }

    /** 规则 1：输入通道 [inputKey] 是手机麦克风且来源 [srcId] 与目标 [targetId] 是同一台 */
    fun isLoop(inputKey: String, srcId: String?, targetId: String?): Boolean = inputKey == "phone" && sameId(srcId, targetId)

    /** 规则 2：实际是否请代为变声 */
    fun vcEffective(vcReq: Boolean, loop: Boolean): Boolean = vcReq && !loop

    /** 规则 2：发送意图（与 DeskLink.txIntentOf 相同的位，只是自回环时不带 CAP_VC_REQ） */
    fun intent(rx: Boolean, vcReq: Boolean, loop: Boolean): Int {
        val vc = vcEffective(vcReq, loop)
        return MmLink.CAP_SEND or (if (rx || vc) MmLink.CAP_RECV else 0) or (if (vc) MmLink.CAP_VC_REQ else 0)
    }

    /** 规则 3：去重时发送会话上的回传是否优先。[relay] = 输入通道是手机麦克风（转发中）；[vcEff] = 实际在请代为变声 */
    fun preferBack(relay: Boolean, vcEff: Boolean): Boolean = !relay || vcEff

    /**
     * 12-18 autoskip（用户 23:57 同意）：自动连接跳过「手机麦克风」的来源手机，免得电脑自己把手机原声发回同一台手机；
     * 手动连接照旧（提示不阻断，见规则 2）。[inputKey] 输入通道；[srcId] 正在转发的来源手机 ID；[savedId] 候选的已保存设备 ID。
     */
    fun autoSkip(inputKey: String, srcId: String?, savedId: String?): Boolean = isLoop(inputKey, srcId, savedId)
}

/** 12-18：音色 ID → 显示名（纯逻辑，自测 voice-label）：按 id 找 label，label 为空或找不到时用 id */
object VoiceLabel {
    fun of(items: List<Pair<String, String>>, id: String): String = items.firstOrNull { it.first == id }?.second?.ifBlank { null } ?: id
}
