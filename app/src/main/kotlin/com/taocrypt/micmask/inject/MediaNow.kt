package com.taocrypt.micmask.inject

/**
 * 伴奏「抓取播放」的播放器卡片：注入进程（uid 2000，shell 持有 MEDIA_CONTENT_CONTROL）读到的当前媒体会话快照，经 TX_MIX op 13 回传给 App。
 * 控制走 TX_MIX op 12（[MediaCmd]）。纯数据 + 线格式，读写两侧共用；[window] 等纯逻辑 JVM 单测可跑。
 *
 * 线格式（op 13 应答，MIX_MAGIC 之后）：int 版本(1)、int 有会话(0/1)；有会话时依次：
 *  String pkg、title、artist、album、albumArtist、displayTitle、displaySubtitle；long durMs；int state；long posMs；float speed；long posAt（elapsedRealtime）；
 *  long actions；int 自定义动作数 + 每项 (String action, String name)；int artHash + （artHash 与 App 已有的不同且有封面时）int len + bytes，否则 int -1；
 *  int queueHash + （与 App 已有的不同时）String queueTitle、long activeId、int n、每项 (long id, String title, String sub)，否则 int -1。
 *  版本 2 起再追加：int repeat（androidx 约定：-1 读不到 / 0 不循环 / 1 单曲 / 2 全部 / 3 分组）、int shuffle（-1 读不到 / 0 关 / 1 全部 / 2 分组）、
 *  String lyric（会话元数据里名字含 lyric 的扩展键的内容，没有 = 空）、int via（[VIA_API] 经会话 API / [VIA_DUMP] 解析 dumpsys media_session 文本）。
 * 旧注入进程不认识 op 13：应答只有 MIX_MAGIC（dataAvail = 0）→ App 判为「不支持，需重启变声服务」。
 */
data class MediaAction(val action: String, val name: String)
data class MediaQItem(val id: Long, val title: String, val sub: String)

class MediaNow(
    val pkg: String, val title: String, val artist: String, val album: String, val albumArtist: String,
    val displayTitle: String, val displaySubtitle: String,
    val durMs: Long, val state: Int, val posMs: Long, val speed: Float, val posAt: Long, val actions: Long,
    val custom: List<MediaAction>,
    val artHash: Int, /** 本次带回来的封面 JPEG（null = 与上次相同或没有封面，看 [artHash]） */ val art: ByteArray?,
    val queueHash: Int, /** null = 与上次相同（看 [queueHash]） */ val queue: MediaQueue?,
    val repeat: Int = -1, val shuffle: Int = -1, val lyric: String = "", val via: Int = VIA_API,
) {
    val playing: Boolean get() = state == STATE_PLAYING || state == STATE_BUFFERING
    /** 按 elapsedRealtime [now] 插值的当前位置（毫秒）；位置未知 = -1 */
    fun posNow(now: Long): Long {
        if (posMs < 0) return -1
        val p = if (state == STATE_PLAYING && posAt > 0) posMs + ((now - posAt) * speed).toLong() else posMs
        return if (durMs > 0) p.coerceIn(0, durMs) else p.coerceAtLeast(0)
    }
    fun can(a: Long) = actions and a != 0L

    companion object {
        const val VERSION = 2
        /** 快照来源：经媒体会话 API（可控制、有封面 / 队列）；解析 dumpsys 文本（只有标题 / 歌手 / 专辑 / 状态 / 位置，控制只能发媒体键） */
        const val VIA_API = 1; const val VIA_DUMP = 2
        // 与 android.media.session.PlaybackState 相同的取值（纯 Kotlin 侧不依赖框架）
        const val STATE_PAUSED = 2; const val STATE_PLAYING = 3; const val STATE_BUFFERING = 6
        const val A_PREV = 16L; const val A_NEXT = 32L; const val A_SEEK = 256L; const val A_QUEUE = 4096L
        /** 队列最多回传当前项前后各这么多条 */
        const val QUEUE_SIDE = 50
        const val ART_PX = 256

        /** 队列窗口：以当前项为中心前后各 [side] 条，共 2×side+1 条（靠近两端时整体平移补足；当前项找不到时取开头） */
        fun <T> window(items: List<T>, activeIdx: Int, side: Int = QUEUE_SIDE): List<T> {
            val n = side * 2 + 1
            if (items.size <= n) return items
            val from = if (activeIdx < 0) 0 else (activeIdx - side).coerceIn(0, items.size - n)
            return items.subList(from, from + n)
        }
    }
}

class MediaQueue(val title: String, val activeId: Long, val items: List<MediaQItem>)

/** TX_MIX op 12 的命令号 */
object MediaCmd {
    const val PREV = 1; const val PLAY = 2; const val PAUSE = 3; const val NEXT = 4; const val TOGGLE = 5
    /** 参数 long = 毫秒 */
    const val SEEK = 6
    /** 参数 long = 队列项 id */
    const val QUEUE = 7
    /** 参数 String = 自定义动作 action */
    const val CUSTOM = 8
    /** 参数 long = 循环模式（androidx MediaSessionCompat：0 关 / 1 单曲 / 2 全部），经 compat 约定的自定义动作发送 */
    const val REPEAT = 9
    /** 参数 long = 随机（0 关 / 1 全部） */
    const val SHUFFLE = 10
    // 应答：1 = 经媒体会话；2 = 无会话，退回系统媒体键；0 = 失败
    const val VIA_SESSION = 1; const val VIA_KEY = 2; const val VIA_FAIL = 0
    /** androidx MediaSessionCompat 的前向兼容自定义动作（MediaControllerCompat.TransportControls.setRepeatMode / setShuffleMode 就是这样发的） */
    const val COMPAT_SET_REPEAT = "android.support.v4.media.session.action.SET_REPEAT_MODE"
    const val COMPAT_ARG_REPEAT = "android.support.v4.media.session.action.ARGUMENT_REPEAT_MODE"
    const val COMPAT_SET_SHUFFLE = "android.support.v4.media.session.action.SET_SHUFFLE_MODE"
    const val COMPAT_ARG_SHUFFLE = "android.support.v4.media.session.action.ARGUMENT_SHUFFLE_MODE"
}
