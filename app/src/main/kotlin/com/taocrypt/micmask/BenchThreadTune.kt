package com.taocrypt.micmask

/**
 * 性能测试（非天玑 / 27 版调度）的线程寻优。2.1.1 起主测速一结束就弹结果，线程寻优放到后台：
 * - [candidates]：在已选声码器下要试的「特征 / 合成」线程组（顺序与 alpha.31 相同）；
 * - 实例部分是后台寻优的状态：寻优期间点「开始变声」不和测速抢注入进程，而是请求停止寻优、
 *   等手上这一组测完再自动开始（[deferStart] → [finish] 返回 true）；
 * - 寻优只通过 MicInjector.liveBench 的参数临时指定线程，不改全局 tune 参数，半途开始变声也不会带着试验线程跑。
 */
class BenchThreadTune {
    companion object {
        /** alpha.31 起的候选顺序 */
        val ORDER: List<Pair<Int, Int>> = listOf(1 to 2, 2 to 2, 1 to 3, 2 to 3, 3 to 3, 3 to 4, 4 to 4, 2 to 4, 4 to 3)

        /** 两段合计线程不超过 [thLim]，跳过当前设置本身（它就是基线） */
        fun candidates(thLim: Int, curF: Int, curS: Int): List<Pair<Int, Int>> =
            ORDER.filter { (f, s) -> f + s <= thLim && !(f == curF && s == curS) }

        /** 寻优期间用户手动改过线程（设置里的值和开始寻优时不一样）→ 结果不覆盖用户的设置 */
        fun userChanged(startF: Int, startS: Int, nowF: Int, nowS: Int): Boolean = startF != nowF || startS != nowS
    }

    private val lock = Any()
    private var active = false
    private var cancelled = false
    private var pendingStart = false

    val isActive: Boolean get() = synchronized(lock) { active }

    /** 开始后台寻优；已有一轮在跑返回 false */
    fun begin(): Boolean = synchronized(lock) {
        if (active) false else { active = true; cancelled = false; pendingStart = false; true }
    }

    /** 用户要开始变声：正在寻优 → 请求停止并记下「结束后自动开始」，返回 true（调用方这次先不开始）；没在寻优返回 false */
    fun deferStart(): Boolean = synchronized(lock) {
        if (!active) false else { cancelled = true; pendingStart = true; true }
    }

    /** 只停止，不自动开始（如界面销毁） */
    fun cancel() = synchronized(lock) { if (active) cancelled = true }

    /** 寻优循环每组开始前问一次 */
    fun shouldStop(): Boolean = synchronized(lock) { cancelled }

    /** 寻优线程结束（正常 / 中断 / 出错都要调）；返回是否要补一次「开始变声」 */
    fun finish(): Boolean = synchronized(lock) {
        val p = pendingStart
        active = false; cancelled = false; pendingStart = false
        p
    }
}
