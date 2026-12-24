package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ConsoleMix
import com.taocrypt.micmask.inject.MixMeter

/**
 * test17：调音台快捷开关与信息行（声卡页调音台卡与调音台悬浮窗共用，口径一致）。
 *
 * 快捷开关都映射到已有功能，不新造状态：
 *  - 虚拟声卡 = 声卡模式（liveMode 2）在运行；点 = [MainViewModel.startMode] (2)（在跑就停，其他模式在跑就切过来）。
 *  - 耳返 = [UiState.liveMonitor]；点 = [MainViewModel.requestLiveMonitor]（外放时 App 内弹确认、悬浮窗 4 秒内再点确认，同变声悬浮窗）。
 *  - 降噪 = [UiState.liveAec]（通话录音源回声消除 + 降噪，同变声悬浮窗「降噪」；变声中切换会重启一次）。
 *  - 音效包 = 调音台「音效」通道没有静音（ConsoleMix CH_SFX 的 M）。（推断：没有单独的「音效包总开关」，取调音台里管它的那一路）
 *  - 闪避 = 调音台「说话闪避」（ConsoleMix.P_DUCK）。
 *
 * 信息行：当前模式 · 链路延迟（与悬浮 kX 调音台同一组 latencyParts，同一算法）· 伴奏对齐延后（MixMeter.delayMs）。
 */
object ConsoleQuick {
    const val Q_VSC = 0
    const val Q_MON = 1
    const val Q_NR = 2
    const val Q_SFX = 3
    const val Q_DUCK = 5

    class Item(val id: Int, val label: String, val on: Boolean)

    fun items(st: UiState): List<Item> = listOf(
        Item(Q_VSC, tr("虚拟声卡"), st.liveOn && st.liveMode == 2),
        Item(Q_MON, tr("耳返"), st.liveMonitor),
        Item(Q_NR, tr("降噪"), st.liveAec),
        Item(Q_SFX, tr("音效包"), (st.mix.getOrNull(ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MUTE)) ?: 0f) <= 0.5f),
        Item(Q_DUCK, tr("闪避"), (st.mix.getOrNull(ConsoleMix.P_DUCK) ?: 0f) > 0.5f),
    )

    fun toggle(vm: MainViewModel, id: Int, fromFloat: Boolean) {
        val st = vm.state.value
        when (id) {
            Q_VSC -> vm.startMode(2)
            Q_MON -> vm.requestLiveMonitor(!st.liveMonitor, fromFloat = fromFloat)
            Q_NR -> vm.toggleLiveAecAnywhere()
            Q_SFX -> { val i = ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MUTE); vm.setMix(i, if ((st.mix.getOrNull(i) ?: 0f) > 0.5f) 0f else 1f) }
            Q_DUCK -> vm.setMix(ConsoleMix.P_DUCK, if ((st.mix.getOrNull(ConsoleMix.P_DUCK) ?: 0f) > 0.5f) 0f else 1f)
        }
        L.i("调音台快捷开关 $id（${if (fromFloat) "悬浮窗" else "App"}）")
    }

    fun modeText(st: UiState): String =
        if (!st.liveOn) tr("未开始变声") else listOf(tr("AI 变声"), tr("普通变声"), tr("虚拟声卡")).getOrElse(st.liveMode) { "" }

    /** 链路延迟（同悬浮 kX 调音台 latencyText：各项正值相加，含估算项加「约」）；没有数据时空串 */
    fun latText(l: FloatArray?): String {
        if (l == null || l.size < 5 || l.any { it.isNaN() } || l[0] < 0f) return ""
        val total = l[0] + maxOf(0f, l[1]) + maxOf(0f, l[2]) + maxOf(0f, l[3]) + maxOf(0f, l[4])
        val est = l[2] > 0f || l[4] > 0f
        return tr("延迟 {0}{1} ms", if (est) tr("约 ") else "", total.toInt())
    }

    /** 信息行：模式 · 链路延迟 · 伴奏延后 · 闪避中 */
    fun infoLine(st: UiState, lat: FloatArray?, mt: MixMeter?): String {
        val segs = mutableListOf(modeText(st))
        if (st.liveOn) {
            latText(lat).takeIf { it.isNotEmpty() }?.let { segs += it }
            if (st.accSrc != 0 && mt != null) segs += tr("伴奏 +{0} ms", mt.delayMs)
        }
        return segs.joinToString(" · ")
    }
}
