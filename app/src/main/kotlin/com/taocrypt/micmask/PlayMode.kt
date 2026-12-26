package com.taocrypt.micmask

/**
 * 播放器卡片的「播放模式」按钮（循环 + 随机合成一个，纯逻辑，JVM 单测 PlayModeTest）。
 * 点一下依次：列表循环、单曲循环、随机播放、顺序播放（不循环），再回到列表循环。
 * - 抓取播放：模式由播放器的 repeat / shuffle 组合换算（androidx 约定：repeat 0 关 / 1 单曲 / 2 全部 / 3 分组，shuffle 0 关 / 1 全部 / 2 分组）；
 *   点击发对应的 SET_REPEAT_MODE + SET_SHUFFLE_MODE 组合。
 * - 导入文件：只有伴奏循环方式（[AccLoop]），没有随机，跳过「随机播放」一档：列表循环 = REPEAT_ALL、单曲循环 = REPEAT_ONE、顺序播放 = ONE（播完停止）。
 */
object PlayMode {
    const val UNKNOWN = -1
    const val LIST = 0; const val ONE = 1; const val SHUFFLE = 2; const val SEQ = 3

    /** 会话的 repeat / shuffle（-1 = 读不到）换算成模式；两个都读不到 = [UNKNOWN] */
    fun fromSession(repeat: Int, shuffle: Int): Int = when {
        repeat < 0 && shuffle < 0 -> UNKNOWN
        shuffle >= 1 -> SHUFFLE
        repeat == 1 -> ONE
        repeat == 2 || repeat == 3 -> LIST
        repeat == 0 -> SEQ
        else -> UNKNOWN   // 只读到 shuffle = 0、repeat 读不到：拿不准是哪一档
    }

    /** 模式对应要发的 (repeat, shuffle) */
    fun toSession(m: Int): Pair<Int, Int> = when (m) {
        ONE -> 1 to 0
        SHUFFLE -> 2 to 1
        SEQ -> 0 to 0
        else -> 2 to 0
    }

    /** 下一档；[shuffle] = false 时跳过随机播放（导入文件）；当前不知道时从列表循环开始 */
    fun next(m: Int, shuffle: Boolean = true): Int = when (m) {
        LIST -> ONE
        ONE -> if (shuffle) SHUFFLE else SEQ
        SHUFFLE -> SEQ
        SEQ -> LIST
        else -> LIST
    }

    fun fromAcc(loop: Int): Int = when (loop) { AccLoop.REPEAT_ALL -> LIST; AccLoop.REPEAT_ONE -> ONE; else -> SEQ }
    fun toAcc(m: Int): Int = when (m) { LIST -> AccLoop.REPEAT_ALL; ONE -> AccLoop.REPEAT_ONE; else -> AccLoop.ONE }
    /** 导入文件：伴奏循环方式的下一档（列表循环、单曲循环、播完停止） */
    fun nextAcc(loop: Int): Int = toAcc(next(fromAcc(loop), shuffle = false))
}
