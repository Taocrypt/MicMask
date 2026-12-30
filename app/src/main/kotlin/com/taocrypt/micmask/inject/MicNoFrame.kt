package com.taocrypt.micmask.inject

/**
 * fb-0612（联想小新 Pad 2020，移植 Android 15）：录音打开后一帧都读不到时怎么换源。
 *
 * 那台机器的录音源 6（VOICE_RECOGNITION）走 HAL 的 DSPG-record 用例，start 后永远不出帧（Frames read 0），
 * 旧逻辑只会按原源重建、计数 60 s 窗口重置，永不报错也不换源 → 全程无声。
 *
 * 规则（只在「打开后 [FIRST_FRAME_TIMEOUT_MS] 内一帧都没读到」时才走到这里，正常机型不触发）：
 * - 当前是源 6（开局无障碍录音 / 方案换到源 6）→ 立即退回原录音源（原源无效或也是 6 时用 7），本会话不再用源 6；
 * - 其它源：同一源连续 2 次打开都没帧 → 按 [FALLBACK]（7 → 1 → 5 → 0）换下一个没试过的源；全部试完 → 失败停止；
 * - 计数只在真正读到数据时（[onData]）清零，不随时间窗口重置。
 */
object MicNoFrame {
    const val FIRST_FRAME_TIMEOUT_MS = 1500L
    const val SRC_A11Y = 6
    val FALLBACK = intArrayOf(7, 1, 5, 0)

    enum class Kind { RETRY, REVERT_SRC6, SWITCH, FAIL }
    data class Act(val kind: Kind, val src: Int, val tried: List<Int>)

    /** 机型记忆用的键：Build.BOARD / Build.HARDWARE / ro.board.platform（不用型号 / 厂商：有的 ROM 伪装成别的机型） */
    fun boardKey(board: String?, hardware: String?, platform: String?): String =
        listOf(board, hardware, platform).joinToString("|") { (it ?: "").trim().lowercase().ifEmpty { "?" } }

    /** 记忆文件（一行一个键，键后可跟说明）里有没有这个键 */
    fun known(text: String?, key: String): Boolean =
        text?.lineSequence()?.any { it.trim().substringBefore(' ') == key } == true

    class Tracker {
        private var lastSrc = -1
        private var sameFails = 0
        /** 已经试过（或已安排去试）的源，只在读到数据时清空 */
        val tried = LinkedHashSet<Int>()
        var src6Dead = false

        /** 这次打开的录音读到了数据：计数清零 */
        fun onData() { lastSrc = -1; sameFails = 0; tried.clear() }

        /**
         * 录音源 [src] 这次打开后一帧都没读到。[origSrc] = 改源 6 之前的原录音源（-1 = 不知道）。
         */
        fun onNoFrame(src: Int, origSrc: Int): Act {
            if (src == SRC_A11Y) {
                src6Dead = true
                tried += SRC_A11Y
                val back = if (origSrc >= 0 && origSrc != SRC_A11Y) origSrc else FALLBACK[0]
                tried += back
                lastSrc = back; sameFails = 0
                return Act(Kind.REVERT_SRC6, back, tried.toList())
            }
            if (src == lastSrc) sameFails++ else { lastSrc = src; sameFails = 1 }
            if (sameFails < 2) return Act(Kind.RETRY, src, tried.toList())
            tried += src
            val next = FALLBACK.firstOrNull { it != src && it !in tried && !(src6Dead && it == SRC_A11Y) }
                ?: return Act(Kind.FAIL, src, tried.toList())
            tried += next
            lastSrc = next; sameFails = 0
            return Act(Kind.SWITCH, next, tried.toList())
        }
    }
}
