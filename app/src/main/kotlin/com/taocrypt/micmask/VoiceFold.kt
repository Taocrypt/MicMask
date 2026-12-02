package com.taocrypt.micmask

/**
 * 本地音色过多时折叠（纯逻辑，便于单测）。
 *
 * 阈值：超过 [FOLD_ABOVE] = 8 个才折叠，折叠后显示前 [SHOW] = 6 个 +「展开全部」。
 * - 一张音色卡片约 72 dp（含间距），手机一屏除去顶部状态卡和「本地音色」标题，大约放得下 6 张；
 *   再多就把下面的「导入模型」和「模型仓库」挤出首屏，所以折叠后留 6 个。
 * - 7、8 个时只多 1–2 张，折起来反而多点一下，不划算；所以 9 个起才折叠，且至少藏起 3 个。
 * - 选中的音色排在 6 个之后时，把它换到第 6 位一起显示（不改实际顺序），保证当前音色始终看得见。
 * - 置顶的音色本来就排在最前，自然在显示范围里。
 */
object VoiceFold {
    const val FOLD_ABOVE = 8
    const val SHOW = 6

    fun folds(total: Int): Boolean = total > FOLD_ABOVE

    /** 折叠时要显示的音色（顺序与 [all] 一致）；不折叠 / 已展开时返回 [all] */
    fun <T> visible(all: List<T>, selected: T?, expanded: Boolean): List<T> {
        if (expanded || !folds(all.size)) return all
        val head = all.take(SHOW)
        if (selected == null || selected in head || selected !in all) return head
        return all.take(SHOW - 1) + selected
    }

    /**
     * 拖动排序：显示列表里的（原位置, 新位置）→ 完整列表里的（原位置, 新位置）；显示列表是完整列表的子序列。
     * 往下拖到「补显示的选中音色」那一格时，落在它前面一个可见音色的位置（不会一下跳到很靠后的实际位置）。
     */
    fun <T> fullMove(all: List<T>, shown: List<T>, from: Int, to: Int): Pair<Int, Int> {
        val f = shown.getOrNull(from)?.let { all.indexOf(it) } ?: return -1 to -1
        var t = shown.getOrNull(to)?.let { all.indexOf(it) } ?: return -1 to -1
        val injected = shown.size >= 2 && to == shown.lastIndex && all.indexOf(shown.last()) != shown.lastIndex
        if (injected && to > from) t = all.indexOf(shown[to - 1])
        return f to t
    }
}
