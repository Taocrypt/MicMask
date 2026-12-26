package com.taocrypt.micmask.inject

import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import android.view.KeyEvent
import java.io.ByteArrayOutputStream

/**
 * 注入进程里的「当前播放」读取与控制（TX_MIX op 12 / 13，见 [MediaNow]）。
 * 会话来自 MediaSessionManager.getActiveSessions(null)（shell 有 MEDIA_CONTENT_CONTROL 才拿得到，[controllers] 由 InjectorService 提供）。
 * 选会话：排除本 App；优先正在播放的；再按 [prefer]（App 上次显示的包名，保证「看到哪个就控制哪个」）；否则取列表第一个（系统按最近活跃排序）。
 * 没有会话时控制退回 AudioManager.dispatchMediaKeyEvent（公开 API，不需额外权限；系统把媒体键派给当前媒体按键会话）。
 * 封面缩到 [MediaNow.ART_PX] 以内转 JPEG，按「包名 + 标题 + 歌手 + 专辑 + 时长 + 原图尺寸」缓存，变了才重新压缩、App 已有同一张时不再回传。
 */
class MediaPeek(private val controllers: () -> List<MediaController>, private val am: () -> AudioManager?, private val log: (Char, String) -> Unit) {
    private var artKey = ""; private var artHash = 0; private var artJpeg: ByteArray? = null

    fun pick(prefer: String): MediaController? {
        val all = controllers().filter { it.packageName != SELF }
        if (all.isEmpty()) return null
        val playing = all.filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        return playing.firstOrNull { it.packageName == prefer } ?: playing.firstOrNull() ?: all.firstOrNull { it.packageName == prefer } ?: all.first()
    }

    /** op 13：[haveArt] / [haveQ] = App 已有的封面 / 队列哈希 */
    fun write(reply: Parcel, prefer: String, haveArt: Int, haveQ: Int) {
        reply.writeInt(MediaNow.VERSION)
        val mc = runCatching { pick(prefer) }.getOrNull()
        if (mc == null) { reply.writeInt(0); return }
        val md = runCatching { mc.metadata }.getOrNull()
        val ps = runCatching { mc.playbackState }.getOrNull()
        fun s(k: String) = runCatching { md?.getString(k) }.getOrNull().orEmpty()
        reply.writeInt(1)
        reply.writeString(mc.packageName)
        reply.writeString(s(MediaMetadata.METADATA_KEY_TITLE)); reply.writeString(s(MediaMetadata.METADATA_KEY_ARTIST)); reply.writeString(s(MediaMetadata.METADATA_KEY_ALBUM))
        reply.writeString(s(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)); reply.writeString(s(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)); reply.writeString(s(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE))
        val dur = runCatching { md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L }.getOrDefault(0L)
        reply.writeLong(dur)
        reply.writeInt(ps?.state ?: 0); reply.writeLong(ps?.position ?: -1L); reply.writeFloat(ps?.playbackSpeed ?: 1f); reply.writeLong(ps?.lastPositionUpdateTime ?: 0L)
        reply.writeLong(ps?.actions ?: 0L)
        val ca = runCatching { ps?.customActions.orEmpty() }.getOrDefault(emptyList()).take(12)
        reply.writeInt(ca.size); for (a in ca) { reply.writeString(a.action); reply.writeString(a.name?.toString().orEmpty()) }
        // 封面
        val bmp = runCatching { md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) }.getOrNull()
        val key = if (bmp == null) "" else "${mc.packageName}|${s(MediaMetadata.METADATA_KEY_TITLE)}|${s(MediaMetadata.METADATA_KEY_ARTIST)}|${s(MediaMetadata.METADATA_KEY_ALBUM)}|$dur|${bmp.width}x${bmp.height}"
        if (key != artKey) {
            artKey = key
            artJpeg = if (bmp == null) null else runCatching { jpeg(bmp) }.onFailure { log('W', "播放器卡片：封面压缩失败：${it.message}") }.getOrNull()
            artHash = if (artJpeg == null) 0 else key.hashCode().let { if (it == 0) 1 else it }
        }
        reply.writeInt(artHash)
        val a = artJpeg
        if (a != null && artHash != haveArt) { reply.writeInt(a.size); reply.writeByteArray(a) } else reply.writeInt(-1)
        // 队列
        val q = runCatching { mc.queue }.getOrNull()
        val active = ps?.activeQueueItemId ?: -1L
        val items = q.orEmpty().map { MediaQItem(it.queueId, it.description.title?.toString().orEmpty(), it.description.subtitle?.toString().orEmpty()) }
        val win = MediaNow.window(items, items.indexOfFirst { it.id == active })
        val qt = runCatching { mc.queueTitle?.toString() }.getOrNull().orEmpty()
        val qh = if (q == null) 0 else (qt.hashCode() * 31 + active.hashCode()) * 31 + win.hashCode().let { if (it == 0) 1 else it }
        reply.writeInt(qh)
        if (qh != haveQ && q != null) {
            reply.writeString(qt); reply.writeLong(active); reply.writeInt(win.size)
            for (it in win) { reply.writeLong(it.id); reply.writeString(it.title); reply.writeString(it.sub) }
        } else reply.writeInt(-1)
    }

    /** op 12：返回 [MediaCmd.VIA_SESSION] / [MediaCmd.VIA_KEY] / [MediaCmd.VIA_FAIL] */
    fun control(prefer: String, cmd: Int, arg: Long, sArg: String): Int {
        val mc = runCatching { pick(prefer) }.getOrNull()
        if (mc != null) {
            val ok = runCatching {
                val t = mc.transportControls
                when (cmd) {
                    MediaCmd.PREV -> t.skipToPrevious()
                    MediaCmd.NEXT -> t.skipToNext()
                    MediaCmd.PLAY -> t.play()
                    MediaCmd.PAUSE -> t.pause()
                    MediaCmd.TOGGLE -> if (mc.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
                    MediaCmd.SEEK -> t.seekTo(arg.coerceAtLeast(0))
                    MediaCmd.QUEUE -> t.skipToQueueItem(arg)
                    MediaCmd.CUSTOM -> t.sendCustomAction(sArg, null)
                    MediaCmd.REPEAT -> t.sendCustomAction(MediaCmd.COMPAT_SET_REPEAT, Bundle().apply { putInt(MediaCmd.COMPAT_ARG_REPEAT, arg.toInt()) })
                    MediaCmd.SHUFFLE -> t.sendCustomAction(MediaCmd.COMPAT_SET_SHUFFLE, Bundle().apply { putInt(MediaCmd.COMPAT_ARG_SHUFFLE, arg.toInt()) })
                    else -> return MediaCmd.VIA_FAIL
                }
            }.onFailure { log('W', "播放器卡片：${mc.packageName} 控制 $cmd 失败：${it.message}") }.isSuccess
            if (ok) return MediaCmd.VIA_SESSION
        }
        val code = when (cmd) {
            MediaCmd.PREV -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; MediaCmd.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaCmd.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY; MediaCmd.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE; MediaCmd.TOGGLE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            else -> return MediaCmd.VIA_FAIL
        }
        val m = am() ?: return MediaCmd.VIA_FAIL
        return runCatching {
            val t = SystemClock.uptimeMillis()
            m.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            m.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
            log('I', "播放器卡片：没有可用的媒体会话，改发系统媒体键 $code")
            MediaCmd.VIA_KEY
        }.getOrElse { log('W', "播放器卡片：发送媒体键失败：${it.message}"); MediaCmd.VIA_FAIL }
    }

    private fun jpeg(b: Bitmap): ByteArray {
        val px = MediaNow.ART_PX
        val sc = minOf(1f, px.toFloat() / maxOf(b.width, b.height, 1))
        val w = (b.width * sc).toInt().coerceAtLeast(1); val h = (b.height * sc).toInt().coerceAtLeast(1)
        val s = if (sc < 1f) Bitmap.createScaledBitmap(b, w, h, true) else b
        val o = ByteArrayOutputStream(32 * 1024)
        s.compress(Bitmap.CompressFormat.JPEG, 85, o)
        if (s !== b) s.recycle()
        return o.toByteArray()
    }

    companion object { const val SELF = "com.taocrypt.micmask" }
}
