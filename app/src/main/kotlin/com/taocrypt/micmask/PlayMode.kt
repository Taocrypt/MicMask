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

    /** 日志用的模式名（不进界面，不走 tr） */
    fun label(m: Int): String = when (m) { LIST -> "列表循环"; ONE -> "单曲循环"; SHUFFLE -> "随机播放"; SEQ -> "顺序播放"; else -> "未知" }

    fun fromAcc(loop: Int): Int = when (loop) { AccLoop.REPEAT_ALL -> LIST; AccLoop.REPEAT_ONE -> ONE; else -> SEQ }
    fun toAcc(m: Int): Int = when (m) { LIST -> AccLoop.REPEAT_ALL; ONE -> AccLoop.REPEAT_ONE; else -> AccLoop.ONE }
    /** 导入文件：伴奏循环方式的下一档（列表循环、单曲循环、播完停止） */
    fun nextAcc(loop: Int): Int = toAcc(next(fromAcc(loop), shuffle = false))
}

/**
 * 抓取播放：播放器能不能切播放模式 / 有没有播放列表（纯逻辑，JVM 单测 PlayModeTest）。
 *
 * 依据（androidx media 1.7.0 源码 MediaSessionCompat）：会话的 repeat / shuffle 是普通 int 字段，默认 0，只在播放器自己调
 * setRepeatMode / setShuffleMode 时才变；收到 SET_REPEAT_MODE / SET_SHUFFLE_MODE 兼容动作后转给 Callback.onSetRepeatMode / onSetShuffleMode，
 * 这两个默认空实现。所以「循环 0、随机 0」可能只是没人写过的默认值，不能当真实模式，也不能说明播放器会响应切换。
 * 播放器声明支持时会在 PlaybackState.actions 里带 [A_SET_REPEAT] / [A_SET_SHUFFLE]；没声明、回读也一直是 0 的，按不支持处理。
 * 国内播放器常把「播放模式」做成通知栏 / 车机用的自定义动作（PlaybackState.customActions），按动作名 / 显示名里的关键词认出来，点一次发一次（播放器自己切到它的下一档）。
 */
object PlayCap {
    /** PlaybackState.ACTION_SET_REPEAT_MODE / ACTION_SET_SHUFFLE_MODE（PlaybackStateCompat 同值） */
    const val A_SET_REPEAT = 1L shl 18
    const val A_SET_SHUFFLE = 1L shl 21
    /** 旧的 ACTION_SET_SHUFFLE_MODE_ENABLED（已废弃，仍有播放器只声明这个） */
    const val A_SET_SHUFFLE_OLD = 1L shl 19

    /** 播放模式怎么切：不支持 / 标准 SET_REPEAT_MODE + SET_SHUFFLE_MODE / 播放器自己的自定义动作 */
    const val NONE = 0; const val STD = 1; const val CUSTOM = 2

    private val MODE_KEYS = listOf("repeat", "loop", "shuffle", "playmode", "play_mode", "play mode", "cycle", "order", "循环", "随机", "顺序", "单曲", "模式")
    private val NOT_MODE = listOf("like", "love", "favor", "fav_", "collect", "收藏", "喜欢", "红心", "lyric", "歌词", "close", "exit", "关闭", "退出", "speed", "倍速", "timer", "定时", "dislike", "不喜欢")

    /** 自定义动作里认得出的播放模式动作（第一个）；认不出 = null */
    fun modeAction(custom: List<com.taocrypt.micmask.inject.MediaAction>): com.taocrypt.micmask.inject.MediaAction? = custom.firstOrNull { a ->
        val s = (a.action + " " + a.name).lowercase()
        MODE_KEYS.any { s.contains(it) } && NOT_MODE.none { s.contains(it) }
    }

    /** 自定义动作显示名里的模式（读得出时当作当前模式显示）；读不出 = [PlayMode.UNKNOWN] */
    fun modeFromLabel(name: String): Int {
        val s = name.lowercase()
        return when {
            s.contains("单曲") || s.contains("repeat one") || s.contains("repeat_one") || s.contains("single") -> PlayMode.ONE
            s.contains("随机") || s.contains("shuffle") || s.contains("random") -> PlayMode.SHUFFLE
            s.contains("顺序") || s.contains("sequence") || s.contains("in order") -> PlayMode.SEQ
            s.contains("列表循环") || s.contains("循环") || s.contains("repeat all") || s.contains("repeat_all") || s.contains("loop") -> PlayMode.LIST
            else -> PlayMode.UNKNOWN
        }
    }

    /**
     * 播放模式怎么切：声明了 [A_SET_REPEAT] / [A_SET_SHUFFLE]，或回读到非 0 的 repeat / shuffle（播放器确实在维护会话里的模式）= [STD]；
     * 否则自定义动作里认得出模式动作 = [CUSTOM]；都没有 = [NONE]。[deaf] = 这个播放器之前发了标准命令回读没变过。
     */
    fun kind(actions: Long, custom: List<com.taocrypt.micmask.inject.MediaAction>, repeat: Int, shuffle: Int, deaf: Boolean = false): Int {
        val std = !deaf && (actions and (A_SET_REPEAT or A_SET_SHUFFLE or A_SET_SHUFFLE_OLD) != 0L || repeat > 0 || shuffle > 0)
        return when {
            std -> STD
            modeAction(custom) != null -> CUSTOM
            else -> NONE
        }
    }

    /** 标准方式时切换要不要经过「随机播放」一档：声明了随机、或回读到随机开着；只声明了循环的跳过随机 */
    fun stdShuffle(actions: Long, shuffle: Int): Boolean =
        actions and (A_SET_SHUFFLE or A_SET_SHUFFLE_OLD) != 0L || shuffle > 0 || actions and A_SET_REPEAT == 0L

    /** 发了标准命令后多久回读还没变就判定播放器不响应（毫秒） */
    const val VERIFY_MS = 2500L
}
