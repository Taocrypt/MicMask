package com.taocrypt.micmask

/**
 * 阶段 B12：「分离人声和伴奏」开关的状态（不可用就置灰）。纯函数，单测见 SepSwitchTest。
 *  - 模型没就绪：主开关、「另存人声和伴奏」都显示关并置灰，下方显示「下载模型」「导入模型文件」；运行时不分离；
 *  - 模型就绪：主开关可点，显示已存的选择；另存只在主开关开着时可点；
 *  - 已存为开但模型没了（删了 / 校验不过）：显示关并置灰，并把已存的选择改成关（[storedAfter]），所以之后重新下载好也不会自己打开。
 */
object SepSwitch {
    class State(val checked: Boolean, val enabled: Boolean, val keepChecked: Boolean, val keepEnabled: Boolean, val showGetModel: Boolean)

    fun of(stored: Boolean, keepStored: Boolean, ready: Boolean, busy: Boolean): State {
        val on = stored && ready
        return State(checked = on, enabled = ready && !busy, keepChecked = keepStored && on, keepEnabled = on && !busy, showGetModel = !ready)
    }

    /** 运行时真的分离：已选开且模型就绪 */
    fun effective(stored: Boolean, ready: Boolean): Boolean = stored && ready

    /** 模型就绪状态变化后应存的选择：模型不在了就存成关；模型变成就绪不改（不自动打开） */
    fun storedAfter(stored: Boolean, ready: Boolean): Boolean = stored && ready

    /** 点开关：模型没就绪时不接受打开 */
    fun accept(want: Boolean, ready: Boolean): Boolean = want && ready
}
