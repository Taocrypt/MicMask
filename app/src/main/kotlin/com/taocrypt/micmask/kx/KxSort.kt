package com.taocrypt.micmask.kx

/**
 * 悬浮调音台插件列表排序（按机架记在 km_sort_<机架 id>）：0 = 默认顺序（机架加载顺序）、1 = 插件名正序、2 = 插件名倒序。
 * 点排序按钮按 0 → 1 → 2 → 0 循环。名称比较用 Collator（中文按当前语言规则），名称相同按加载顺序稳定。
 */
object KxSort {
    const val DEFAULT = 0; const val ASC = 1; const val DESC = 2
    fun next(m: Int) = (m.coerceIn(DEFAULT, DESC) + 1) % 3
    fun <T> apply(list: List<T>, mode: Int, cmp: Comparator<String>, name: (T) -> String): List<T> = when (mode) {
        ASC -> list.sortedWith { a, b -> cmp.compare(name(a), name(b)) }
        DESC -> list.sortedWith { a, b -> cmp.compare(name(b), name(a)) }
        else -> list
    }
    /** 「全部折叠 / 全部展开」合并按钮：可折叠的插件全部展开时（一个都没折）显示「全部折叠」，否则显示「全部展开」 */
    fun foldAllNext(foldable: Collection<Int>, folded: Set<Int>): Boolean = foldable.none { it in folded }
}
