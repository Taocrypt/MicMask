package com.taocrypt.micmask

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

/**
 * 模型仓库「音色试听」播放器：MediaPlayer，媒体音量（USAGE_MEDIA），只在本机外放 / 耳机里响，不进变声链路、不送麦。
 * 不申请音频焦点（与音效包的页面试听 SoundPreview 一样），所以变声进行中也能播，不会打断注入或通话。
 * 同一时间只有一条：play 前先 stop。只在主线程调用。
 */
object VoicePreviewPlayer {
    private var mp: MediaPlayer? = null
    private var gen = 0

    /** 播放 [f]；播完回调 [onEnd]，出错回调 [onError]（被 stop / 新的 play 打断的不回调） */
    fun play(f: File, onEnd: () -> Unit, onError: (String) -> Unit) {
        stop()
        val my = ++gen
        val p = MediaPlayer()
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            p.setDataSource(f.absolutePath)
            p.setOnCompletionListener { if (gen == my) { stop(); onEnd() } }
            p.setOnErrorListener { _, what, extra -> if (gen == my) { stop(); onError("MediaPlayer $what/$extra") }; true }
            p.prepare()
            mp = p
            p.start()
        } catch (t: Throwable) {
            runCatching { p.release() }
            if (mp === p) mp = null
            throw t
        }
    }

    /** 当前位置 / 总时长（ms），没在播返回 null */
    fun position(): Pair<Int, Int>? = mp?.let { p -> runCatching { p.currentPosition to p.duration }.getOrNull() }

    fun stop() {
        gen++
        mp?.let { p -> runCatching { p.stop() }; runCatching { p.release() } }
        mp = null
    }
}
