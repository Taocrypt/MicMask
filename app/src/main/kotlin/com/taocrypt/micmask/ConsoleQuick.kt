package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ConsoleMix
import com.taocrypt.micmask.inject.FxChain
import com.taocrypt.micmask.inject.MixMeter

/**
 * test17：调音台快捷开关与信息行（声卡页调音台卡与调音台悬浮窗共用，口径一致）。
 *
 * 快捷开关都映射到已有功能，不新造状态：
 *  - 虚拟声卡 = 声卡模式（liveMode 2）在运行；点 = [MainViewModel.startMode] (2)（在跑就停，其他模式在跑就切过来）。
 *  - 耳返 = [UiState.liveMonitor]；点 = [MainViewModel.requestLiveMonitor]（外放时 App 内弹确认、悬浮窗 4 秒内再点确认，同变声悬浮窗）。
 *  - 降噪 = [UiState.liveAec]（通话录音源回声消除 + 降噪，同变声悬浮窗「降噪」；变声中切换会重启一次）。
 *  - 音效包：test19 起不再映射「音效」通道静音（test17 的推断有误）。点 = 跳到调音台的「音效包」页（悬浮窗第三页签「音效」、
 *    App 卡里的「音效包」区块，见 [ConsoleSfx]）；有音效正在送麦时高亮。
 *  - 回荡 = 人声回音（延迟回声，复用效果链现有的回声 FxChain.P_ECHO / P_ECHO_FB / P_ECHO_MS，见 [ConsoleEcho]）；test19 起不再改混响
 *    （test17 当成混响是理解错了）。开 = 按「回荡程度」（Prefs cm_echo_amt，默认 50 %）写湿声与反馈、延迟限 120–250 ms；关 = 回声湿声置 0。
 *    作用于当前变声模式那一页的效果（普通变声改普通页，其余改声卡页）。调音台卡 / 悬浮窗里开着时可调程度（同说话闪避）。
 *  - 闪避 = 调音台「说话闪避」（ConsoleMix.P_DUCK）。
 *
 * 信息行：当前模式 · 链路延迟（与悬浮 kX 调音台同一组 latencyParts，同一算法）· 伴奏对齐延后（MixMeter.delayMs）。
 */
object ConsoleQuick {
    const val Q_VSC = 0
    const val Q_MON = 1
    const val Q_NR = 2
    const val Q_SFX = 3
    const val Q_REV = 4
    const val Q_DUCK = 5

    class Item(val id: Int, val label: String, val on: Boolean)

    /** 回荡作用的那一页效果：普通变声 = 1，其余（声卡 / AI 后期跟声卡）= 2 */
    fun revMode(st: UiState): Int = if (st.liveMode == 1) 1 else 2
    private fun revList(st: UiState): List<Float> = if (revMode(st) == 1) st.fx else st.fxCard
    fun echoOn(st: UiState): Boolean = ConsoleEcho.on(revList(st))

    fun items(st: UiState): List<Item> = listOf(
        Item(Q_VSC, tr("虚拟声卡"), st.liveOn && st.liveMode == 2),
        Item(Q_MON, tr("耳返"), st.liveMonitor),
        Item(Q_NR, tr("降噪"), st.liveAec),
        Item(Q_SFX, tr("音效包"), ConsoleSfx.quickOn(st.sounds, st.sfxPlaying)),
        Item(Q_REV, tr("回荡"), echoOn(st)),
        Item(Q_DUCK, tr("闪避"), (st.mix.getOrNull(ConsoleMix.P_DUCK) ?: 0f) > 0.5f),
    )

    /** [openSfx]：「音效包」键 = 打开调音台的音效包页（悬浮窗切页签 / App 卡展开区块），由调用方给 */
    fun toggle(vm: MainViewModel, id: Int, fromFloat: Boolean, openSfx: () -> Unit = {}) {
        val st = vm.state.value
        when (id) {
            Q_VSC -> vm.startMode(2)
            Q_MON -> vm.requestLiveMonitor(!st.liveMonitor, fromFloat = fromFloat)
            Q_NR -> vm.toggleLiveAecAnywhere()
            Q_SFX -> openSfx()
            Q_REV -> setEcho(vm, !echoOn(st))
            Q_DUCK -> vm.setMix(ConsoleMix.P_DUCK, if ((st.mix.getOrNull(ConsoleMix.P_DUCK) ?: 0f) > 0.5f) 0f else 1f)
        }
        L.i("调音台快捷开关 $id（${if (fromFloat) "悬浮窗" else "App"}）")
    }

    fun echoAmt(vm: MainViewModel): Float =
        ConsoleEcho.amt(Prefs.main(vm.getApplication<android.app.Application>()).getFloat(ConsoleEcho.AMT_KEY, ConsoleEcho.DEFAULT))

    /** 回荡开 / 关：只动回声三项（关只把湿声置 0），不碰混响 */
    fun setEcho(vm: MainViewModel, on: Boolean) {
        val st = vm.state.value
        val mode = revMode(st)
        for ((i, v) in ConsoleEcho.params(on, echoAmt(vm), revList(st))) vm.setFx(mode, i, v)
    }

    /** 调「回荡程度」：存 Prefs；开着就立即生效（关着只记下，下次打开用） */
    fun setEchoAmt(vm: MainViewModel, a: Float) {
        val v = ConsoleEcho.amt(a)
        Prefs.main(vm.getApplication<android.app.Application>()).edit().putFloat(ConsoleEcho.AMT_KEY, v).apply()
        if (echoOn(vm.state.value)) setEcho(vm, true)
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

    /**
     * test18：调音台电平读不到（meter == null）时的状态文字，按 [com.taocrypt.micmask.inject.MicInjector.lastMixErr] 区分：
     * 连接中 / 读取失败（重试中）/ 真·旧版本（收到应答但 magic 不对）。
     */
    fun meterNullText(): String = when (com.taocrypt.micmask.inject.MicInjector.lastMixErr) {
        com.taocrypt.micmask.inject.MicInjector.MIX_OLD -> tr("注入服务版本过旧，调音台不可用")
        com.taocrypt.micmask.inject.MicInjector.MIX_FAIL -> tr("调音台读取失败，正在重试")
        else -> tr("注入服务连接中…")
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
