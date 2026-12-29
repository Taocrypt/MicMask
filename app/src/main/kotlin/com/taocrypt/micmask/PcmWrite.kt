package com.taocrypt.micmask

/**
 * 把一块 PCM 完整写进流式音轨（[TtsStreamPlayer] 用；抽成不依赖 Android 的小函数，便于单测）。
 *
 * 2026-12-29 vivo V2329A 日志每次合成都有一条 `TtsStreamPlayer write=0`，原因：
 * AudioTrack 不在播放状态（还没 play()、或被暂停）时，即使传 WRITE_BLOCKING，原生层也改成非阻塞
 * （AudioTrack::obtainBuffer 里 `if (mState != STATE_ACTIVE) requested = &ClientProxy::kNonBlocking`），
 * 缓冲一满就返回 0。旧代码在 play() 之前把 400 ms 预缓冲整块写进去，而缓冲只有最小值的 2 倍（远小于 400 ms），
 * 写满后得到 0 就 break，这一块剩下的全丢了 —— GSV 一段整块送来时丢掉的几乎是整个第一段。
 *
 * 现在：返回 0 时，音轨不在播放就先 play() 再写；在播放就稍等再写（缓冲满、等播放头追上）；
 * 只有 [cancelled]（用户停止）才放弃。返回负数（音轨失效等）或在播放状态下连续 [stallTimeoutMs] 写不进去才放弃这一块，
 * 交给 [onProblem] 记一条带音轨状态的日志。
 */
object PcmWrite {
    interface Sink {
        /** 同 AudioTrack.write(float[], off, len, WRITE_BLOCKING)：写入的样本数，0 = 没写进去，负数 = 错误码 */
        fun write(buf: FloatArray, off: Int, len: Int): Int
        val playing: Boolean
        fun play()
        /** 给日志用的音轨状态 */
        fun describe(): String
    }

    const val RETRY_SLEEP_MS = 5L
    const val STALL_TIMEOUT_MS = 5000L

    /** @return 实际写入的样本数（被取消或放弃时小于 len） */
    fun writeFully(
        sink: Sink, buf: FloatArray, off0: Int = 0, len: Int = buf.size - off0,
        cancelled: () -> Boolean,
        onProblem: (String) -> Unit,
        onZero: () -> Unit = {},
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        stallTimeoutMs: Long = STALL_TIMEOUT_MS,
    ): Int {
        var off = off0
        val end = off0 + len
        var waited = 0L
        var playTries = 0
        while (off < end && !cancelled()) {
            val n = sink.write(buf, off, end - off)
            if (n > 0) { off += n; waited = 0; continue }
            if (n < 0) { onProblem("write=$n，放弃本块剩余 ${end - off} 样本；${sink.describe()}"); break }
            // n == 0：缓冲已满
            onZero()
            if (!sink.playing) {
                // 不在播放时写入是非阻塞的，不开播缓冲永远不会腾出来
                if (playTries++ < 3) { sink.play(); continue }
            }
            if (waited >= stallTimeoutMs) {
                onProblem("write=0 持续 ${waited} ms，放弃本块剩余 ${end - off} 样本；${sink.describe()}")
                break
            }
            sleep(RETRY_SLEEP_MS); waited += RETRY_SLEEP_MS
        }
        return off - off0
    }
}
