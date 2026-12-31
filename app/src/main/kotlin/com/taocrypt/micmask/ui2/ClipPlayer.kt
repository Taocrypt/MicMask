package com.taocrypt.micmask.ui2

import android.content.Context
import android.media.MediaPlayer
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.tr
import java.io.File

/**
 * 试听播放器的底层：真机用 [MediaClipEngine]（MediaPlayer），单测用假的（ClipPlayerTest）。
 * [start] 打开 [src]（file:// 或 content:// 的字符串）并从 [startMs] 开始播，播完在主线程回调 onDone(同一个 Handle)；打不开就抛异常。
 */
internal interface ClipEngine {
    interface Handle {
        fun position(): Int
        fun duration(): Int
        fun seekTo(ms: Int)
        fun release()
    }
    fun start(ctx: Context?, src: String, startMs: Int, onDone: (Handle) -> Unit): Handle
    /** 打不开时的提示（真机弹 Toast） */
    fun fail(ctx: Context?, t: Throwable) {}
}

/**
 * 阶段 B13（用户 12-23 16:02：试听时切到另一个文件，之前那条还在响、停不下来）：全 App 只有一个试听播放器 [app]。
 *
 * 读码确认的原因：B12 之前文件页、文字转语音页各 remember 一个 ClipPlayer（每页一个，不是每条一个），同一页里 play() 会先停上一个，
 * 所以不会两条同时响；问题出在 key 按「位置」取（输入固定 "src"、主结果固定 "res"），不带是哪个文件，而换输入（选择音频、历史输入、录音）、
 * 换结果（历史结果）、开始转换时都没停播放器：pickAudio / convert / useRecordingAsInput 先把 resultFile 置空、解码期间输入卡片只显示进度，
 * 唯一能停它的「停止」按钮跟着卡片一起消失，旧的那条就一直响到播完；新文件出来后按钮又按旧 key 显示成「停止」，进度条读的也是旧播放器。
 *
 * 现在：key 带上文件（[ClipKeys]），一个 key 只对应一条；开始新的一条前先停掉并释放上一条；页面上看不到的条目在播就停（[keepOnly]）；
 * 离开页面只停本页的（[stopIf] 按前缀，转场时新页面已开始播的不受影响）。
 */
internal class ClipPlayer(private val engine: ClipEngine) {
    var playingKey: String? by mutableStateOf(null)
        private set
    private var cur: ClipEngine.Handle? = null

    fun isPlaying(key: String) = playingKey == key

    /** 同一条再点 = 停；别的条 = 先停上一条再播这条 */
    fun toggle(ctx: Context?, key: String, src: String) { if (playingKey == key) stop() else play(ctx, key, src, 0) }
    fun toggle(ctx: Context?, key: String, file: File) = toggle(ctx, key, fileSrc(file))
    fun toggle(ctx: Context?, key: String, uri: android.net.Uri) = toggle(ctx, key, uriSrc(uri))

    /** 从 [startMs] 开始播（进度条没在播时拖动 / 点击：从那里开始播）；返回是否播起来了 */
    fun play(ctx: Context?, key: String, src: String, startMs: Int): Boolean {
        stop()
        val h = try {
            engine.start(ctx, src, startMs) { done -> finished(done) }
        } catch (t: Throwable) {
            engine.fail(ctx, t); return false
        }
        cur = h; playingKey = key
        return true
    }
    fun play(ctx: Context?, key: String, file: File, startMs: Int) = play(ctx, key, fileSrc(file), startMs)
    fun play(ctx: Context?, key: String, uri: android.net.Uri, startMs: Int) = play(ctx, key, uriSrc(uri), startMs)

    /** 播完：只认当前那条（换掉的旧播放器在 stop() 里已经释放过） */
    private fun finished(h: ClipEngine.Handle) {
        if (cur !== h) return
        cur = null; playingKey = null
        runCatching { h.release() }
    }

    /** 已播（毫秒）；没在播为 0 */
    fun positionMs(): Int = runCatching { cur?.position() ?: 0 }.getOrDefault(0)
    /** 总长（毫秒）；没在播为 0 */
    fun durationMs(): Int = runCatching { cur?.duration() ?: 0 }.getOrDefault(0).coerceAtLeast(0)
    fun seekTo(ms: Int) { runCatching { cur?.seekTo(ms) } }

    fun stop() {
        val h = cur
        cur = null; playingKey = null
        if (h != null) runCatching { h.release() }
    }
    /** 正在播的 key 满足 [pred] 才停（离开页面时只停本页的） */
    fun stopIf(pred: (String) -> Boolean) { val k = playingKey ?: return; if (pred(k)) stop() }
    /** 正在播的是本页的（key 以 [prefix] 开头）但已经不在页面上（换了输入 / 结果、卡片收起）就停 */
    fun keepOnly(prefix: String, keys: Collection<String>) { val k = playingKey ?: return; if (k.startsWith(prefix) && k !in keys) stop() }

    companion object {
        /** 全 App 唯一的试听播放器（文件变声页、文字转语音页共用） */
        val app: ClipPlayer by lazy { ClipPlayer(MediaClipEngine) }
        fun fileSrc(f: File): String = "file://" + f.absolutePath
        /** file:// 用解码后的路径（Uri.toString 会把中文文件名转成 %xx，MediaPlayer 按路径打开会找不到） */
        fun uriSrc(u: android.net.Uri): String = if (u.scheme == "file") "file://" + u.path else u.toString()
    }
}

/** 试听 key：页面前缀 + 角色 + 文件，同一个文件同一个角色才算同一条 */
internal object ClipKeys {
    const val FILE = "file:"
    const val TTS = "tts:"
    fun fileInput(src: String) = "${FILE}src|$src"
    fun fileResult(f: File) = "${FILE}res|" + f.path
    fun ttsResult(f: File) = "${TTS}res|" + f.path
    fun ttsHist(f: File) = "${TTS}hist|" + f.name
    /** 新建音色对话框里的参考片段 */
    fun ttsRef(f: File) = "${TTS}ref|" + f.path
    /** GSV 自定义音色的参考录音 */
    /** 历史音源（[com.taocrypt.micmask.VoiceSourceStore]）的试听 */
    fun voiceSource(id: String) = "${TTS}src|" + id
    fun ttsVoice(id: String) = "${TTS}voice|" + id
}

/** 真机：MediaPlayer。全部在主线程调用（Compose 点击回调、播完回调都在主线程） */
internal object MediaClipEngine : ClipEngine {
    private class H(val p: MediaPlayer) : ClipEngine.Handle {
        override fun position() = p.currentPosition
        override fun duration() = p.duration
        override fun seekTo(ms: Int) = p.seekTo(ms)
        override fun release() { runCatching { p.stop() }; p.release() }
    }

    override fun start(ctx: Context?, src: String, startMs: Int, onDone: (ClipEngine.Handle) -> Unit): ClipEngine.Handle {
        val p = MediaPlayer()
        try {
            if (src.startsWith("file://")) p.setDataSource(src.removePrefix("file://"))
            else if (src.startsWith("/")) p.setDataSource(src)
            else p.setDataSource(ctx!!, android.net.Uri.parse(src))
            p.prepare()
            val h = H(p)
            p.setOnCompletionListener { onDone(h) }
            if (startMs > 0) p.seekTo(startMs.coerceAtMost(maxOf(0, p.duration - 50)))
            p.start()
            return h
        } catch (t: Throwable) {
            runCatching { p.release() }
            throw t
        }
    }

    override fun fail(ctx: Context?, t: Throwable) {
        if (ctx != null) Toast.makeText(ctx, tr("播放失败：{0}", t.message), Toast.LENGTH_SHORT).show()
    }
}
