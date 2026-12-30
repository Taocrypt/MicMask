package com.taocrypt.micmask.inject

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.KeyEvent
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method

/**
 * 注入进程里的「当前播放」读取与控制（TX_MIX op 12 / 13，见 [MediaNow]）。
 *
 * 注入进程是 app_process 起的 shell 进程，没走 ActivityThread 的 SystemServiceRegistry 初始化，
 * MediaFrameworkInitializer.getMediaServiceManager() 为 null（API 31+）：Context 级 MediaSessionManager、
 * AudioManager.dispatchMediaKeyEvent（内部 MediaSessionLegacyHelper → MediaSessionManager）都会空指针。所以：
 *  1. [initFramework]：进程启动时补调 MediaFrameworkInitializer.setMediaServiceManager(MediaServiceManager())（仅当为 null）；
 *  2. 会话：先直接调 ServiceManager.getService("media_session") 的 ISessionManager.getSessions(null, userId 0) 拿 Token，自己 new MediaController
 *     （shell 有 MEDIA_CONTENT_CONTROL，AOSP enforceMediaPermissions 先查这个权限，ComponentName 传 null 不走通知监听校验）；
 *     失败再试 MediaSessionManager.getActiveSessions(null)；都不行就解析 `dumpsys media_session`（[DumpSess]，只有标题 / 歌手 / 专辑 / 状态 / 位置）；
 *     循环 / 随机当前模式经 androidx 兼容会话的额外 Binder 读（[CompatSess]），会话元数据里名字含 lyric 的扩展键原样带回（车载歌词）；
 *  3. 媒体键兜底（没有会话时）：AudioManager.dispatchMediaKeyEvent → ISessionManager.dispatchMediaKeyEvent →
 *     `cmd media_session dispatch …` → `input keyevent …`。
 * 每条路径首次成功 / 首次失败各记一次日志（[OnceLog]）。
 * 选会话：排除本 App；优先正在播放的；再按 [prefer]（App 上次显示的包名，保证「看到哪个就控制哪个」）；否则取列表第一个（系统按最近活跃排序）。
 * 封面缩到 [MediaNow.ART_PX] 以内转 JPEG，按「包名 + 标题 + 歌手 + 专辑 + 时长 + 原图尺寸」缓存，变了才重新压缩、App 已有同一张时不再回传。
 */
class MediaPeek(private val ctx: () -> Context?, private val am: () -> AudioManager?, private val sh: (String) -> String, private val log: (Char, String) -> Unit) {
    private var artKey = ""; private var artHash = 0; private var artJpeg: ByteArray? = null
    private val once = OnceLog(log)
    /** 每个播放器的能力诊断行（变了才记、限频）与控制命令日志（限频） */
    private val capLog = CapLog(); private val ctlLog = CapLog(perMin = 20)
    @Volatile private var inited = false

    private fun ensureInit() {
        if (inited) return
        inited = true
        initFramework(log)
    }

    /** ServiceManager.getService("media_session") → ISessionManager（失败 null） */
    private fun sessionManager(): Any? {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "media_session") as? IBinder ?: return null
        return Class.forName("android.media.session.ISessionManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)
    }

    private fun overloads(o: Any, name: String): List<Pair<Method, List<String>>> =
        o.javaClass.methods.filter { it.name == name }.map { it to it.parameterTypes.map { t -> t.simpleName } }

    /**
     * 当前活动媒体会话（拿不到 = 空表）；InjectorService 的续播 / 播放器状态也用这里。
     * 先直接调 ISessionManager.getSessions（ph-1603 vivo A14 实测可用）；它失败才试 Context 级 MediaSessionManager.getActiveSessions
     * （同一份日志里补设 MediaServiceManager 后它仍空指针，原因未查清，见 [initFramework]；放在第二条避免每秒先失败一次）。
     */
    fun controllers(): List<MediaController> {
        ensureInit()
        val c = ctx() ?: return emptyList()
        val b = runCatching {
            val sm = sessionManager() ?: error("拿不到 media_session 服务")
            val (m, args) = MediaSig.choose(overloads(sm, "getSessions")) { MediaSig.sessionsArgs(it, 0) } ?: error("getSessions 签名不认识：" + overloads(sm, "getSessions").joinToString { it.second.toString() })
            @Suppress("UNCHECKED_CAST")
            val tokens = (m.invoke(sm, *args.toTypedArray()) as? List<MediaSession.Token>).orEmpty()
            tokens.mapNotNull { t -> runCatching { MediaController(c, t) }.getOrNull() }
        }
        val err = b.exceptionOrNull()
        if (err == null) { once.note("ism", true, "播放器卡片：会话读取走 ISessionManager.getSessions（${b.getOrThrow().size} 个会话）"); return b.getOrThrow() }
        once.note("ism", false, "播放器卡片：ISessionManager.getSessions 失败（${(err as? java.lang.reflect.InvocationTargetException)?.targetException?.message ?: err.message ?: err.javaClass.simpleName}），改试 MediaSessionManager.getActiveSessions")
        val a = runCatching {
            val msm = c.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: error("getSystemService 返回 null")
            msm.getActiveSessions(null)
        }
        if (a.isSuccess) { once.note("msm", true, "播放器卡片：会话读取走 MediaSessionManager.getActiveSessions"); return a.getOrThrow() }
        once.note("msm", false, "播放器卡片：MediaSessionManager.getActiveSessions 也不可用（${a.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }}），改为解析 dumpsys media_session（只有标题 / 歌手 / 专辑 / 状态 / 位置）")
        return emptyList()
    }

    // ---- androidx 兼容会话的循环 / 随机当前模式 ----
    private class Extra(val binder: IBinder?, val at: Long)
    private val extras = HashMap<MediaSession.Token, Extra>()

    /** 向会话要 androidx 的额外 Binder（MediaControllerCompat 也是这么要的）；最多等 300 ms，没有就 30 s 内不再要 */
    private fun extraBinder(mc: MediaController): IBinder? {
        val tok = mc.sessionToken
        val now = SystemClock.elapsedRealtime()
        synchronized(extras) { extras[tok]?.let { e -> if (e.binder?.isBinderAlive == true || (e.binder == null && now - e.at < 30_000)) return e.binder } }
        val latch = java.util.concurrent.CountDownLatch(1)
        var got: IBinder? = null
        runCatching {
            mc.sendCommand(CompatSess.CMD_GET_EXTRA_BINDER, null, object : android.os.ResultReceiver(null) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    got = runCatching { data?.classLoader = MediaPeek::class.java.classLoader; data?.getBinder(CompatSess.KEY_EXTRA_BINDER) }.getOrNull()
                    latch.countDown()
                }
            })
            latch.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        val b = got
        synchronized(extras) { if (extras.size > 16) extras.clear(); extras[tok] = Extra(b, now) }
        once.note("extra|${mc.packageName}", b != null, if (b != null) "播放器卡片：${mc.packageName} 是 androidx 兼容会话，循环 / 随机当前模式可读" else "播放器卡片：${mc.packageName} 没给 androidx 兼容会话的额外 Binder，循环 / 随机当前模式读不到（显示上次发出的）")
        return b
    }

    private fun txInt(b: IBinder, code: Int): Int {
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try {
            d.writeInterfaceToken(CompatSess.DESCRIPTOR)
            if (!b.transact(code, d, r, 0)) return -1
            r.readException()
            return r.readInt()
        } finally { d.recycle(); r.recycle() }
    }

    /** (repeat, shuffle)，读不到 -1 */
    private fun compatModes(mc: MediaController): Pair<Int, Int> {
        val b = runCatching { extraBinder(mc) }.getOrNull() ?: return -1 to -1
        val rep = runCatching { txInt(b, CompatSess.TX_GET_REPEAT) }.onFailure { once.note("rep|${mc.packageName}", false, "播放器卡片：${mc.packageName} 读循环模式失败：${it.message ?: it.javaClass.simpleName}") }.getOrDefault(-1)
        val shf = runCatching { txInt(b, CompatSess.TX_GET_SHUFFLE) }.onFailure { once.note("shf|${mc.packageName}", false, "播放器卡片：${mc.packageName} 读随机模式失败：${it.message ?: it.javaClass.simpleName}") }.getOrDefault(-1)
        return rep to shf
    }

    /** 会话元数据里名字含 lyric 的扩展键（各家私有；标准 MediaMetadata 没有歌词键）：返回 (键, 内容) */
    private fun lyricExt(md: MediaMetadata?): Pair<String, String>? {
        md ?: return null
        val keys = runCatching { md.keySet() }.getOrNull() ?: return null
        for (k in keys) {
            if (!k.contains("lyric", ignoreCase = true)) continue
            val v = runCatching { md.getText(k)?.toString() }.getOrNull() ?: runCatching { md.getString(k) }.getOrNull()
            if (!v.isNullOrBlank()) return k to v.take(64 * 1024)
        }
        return null
    }

    // ---- 第三条路：dumpsys media_session ----
    private var dumpAt = 0L; private var dumpCache: List<DumpSess.Sess> = emptyList()
    private fun dumpSessions(): List<DumpSess.Sess> {
        val now = SystemClock.elapsedRealtime()
        if (now - dumpAt < 2000) return dumpCache   // 进程开销大，最多 2 s 一次
        dumpAt = now
        val o = sh("dumpsys media_session 2>&1")
        val r = if (o.startsWith("ERR ")) emptyList() else DumpSess.parse(o)
        once.note("dump", r.isNotEmpty(), if (r.isNotEmpty()) "播放器卡片：会话读取走 dumpsys media_session（${r.size} 个会话，控制只能发媒体键）" else "播放器卡片：dumpsys media_session 也读不到会话：${o.take(160)}")
        dumpCache = r
        return r
    }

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
        if (mc == null) { writeDump(reply, prefer); return }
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
        // 版本 2：循环 / 随机当前模式、扩展歌词键、来源
        val (rep, shf) = compatModes(mc)
        val lx = lyricExt(md)
        reply.writeInt(rep); reply.writeInt(shf); reply.writeString(lx?.second.orEmpty()); reply.writeInt(MediaNow.VIA_API)
        val cpairs = ca.map { it.action to it.name?.toString().orEmpty() }
        val qn = q?.size ?: -1
        if (capLog.allow(mc.packageName, MediaCaps.sig(ps?.actions ?: 0L, cpairs, qn, rep, shf), SystemClock.elapsedRealtime()))
            log('I', MediaCaps.describe(mc.packageName, ps?.actions ?: 0L, cpairs, qn, active, rep, shf))
        if (lx != null) once.note("lyrkey|${mc.packageName}|${lx.first}", true, "播放器卡片：${mc.packageName} 元数据里有歌词扩展键 ${lx.first}（${if (lx.second.contains('\n')) "整篇" else "单句"}）")
        once.note("snap|${mc.packageName}", true, "播放器卡片：${mc.packageName} 首个快照：标题${if (s(MediaMetadata.METADATA_KEY_TITLE).isEmpty()) "无" else "有"}、歌手${if (s(MediaMetadata.METADATA_KEY_ARTIST).isEmpty()) "无" else "有"}、" +
            "时长 ${dur / 1000} s、状态 ${ps?.state ?: -1}、位置${if ((ps?.position ?: -1L) < 0) "无" else "有"}、封面${if (bmp == null) "无" else " ${bmp.width}x${bmp.height}"}、" +
            "队列 ${q?.size ?: -1} 项（当前 id ${active}）、循环 $rep、随机 $shf、动作 0x${java.lang.Long.toHexString(ps?.actions ?: 0L)}")
    }

    /** 会话 API 都读不到时：解析 dumpsys 文本写一份精简快照（没有时长 / 封面 / 队列） */
    private fun writeDump(reply: Parcel, prefer: String) {
        val d = runCatching { DumpSess.pick(dumpSessions(), prefer, SELF) }.getOrNull()
        if (d == null) { reply.writeInt(0); return }
        reply.writeInt(1)
        reply.writeString(d.pkg)
        reply.writeString(d.title); reply.writeString(d.artist); reply.writeString(d.album)
        reply.writeString(""); reply.writeString(""); reply.writeString("")
        reply.writeLong(0L)
        reply.writeInt(d.state); reply.writeLong(d.posMs); reply.writeFloat(d.speed); reply.writeLong(d.updated)
        reply.writeLong(d.actions)
        reply.writeInt(0)
        reply.writeInt(0); reply.writeInt(-1)   // 封面
        reply.writeInt(0); reply.writeInt(-1)   // 队列
        reply.writeInt(-1); reply.writeInt(-1); reply.writeString(""); reply.writeInt(MediaNow.VIA_DUMP)
        once.note("snapd|${d.pkg}", true, "播放器卡片：${d.pkg} 首个快照（dumpsys）：标题${if (d.title.isEmpty()) "无" else "有"}、歌手${if (d.artist.isEmpty()) "无" else "有"}、状态 ${d.state}、位置${if (d.posMs < 0) "无" else "有"}")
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
            if (ok && cmd >= MediaCmd.QUEUE && ctlLog.rate(SystemClock.elapsedRealtime())) log('I', "播放器卡片：${mc.packageName} 已发 " + when (cmd) {
                MediaCmd.QUEUE -> "切到队列项 id $arg（skipToQueueItem）"
                MediaCmd.CUSTOM -> "自定义动作 $sArg"
                MediaCmd.REPEAT -> "循环 $arg（兼容动作 SET_REPEAT_MODE）"
                MediaCmd.SHUFFLE -> "随机 $arg（兼容动作 SET_SHUFFLE_MODE）"
                else -> "命令 $cmd"
            } + "，声明的动作 0x${java.lang.Long.toHexString(runCatching { mc.playbackState?.actions ?: 0L }.getOrDefault(0L))}")
            if (ok) return MediaCmd.VIA_SESSION
        }
        // 以下只有媒体键类命令能兜底；拖动进度、切队列、循环 / 随机、自定义动作必须有会话
        val name = MediaSig.dispatchName(cmd)
        if (name == null) { once.note("nosess$cmd", false, "播放器卡片：读不到媒体会话，命令 $cmd（进度 / 队列 / 循环 / 随机 / 自定义动作）不支持"); return MediaCmd.VIA_FAIL }
        return if (sendKey(cmd, name)) MediaCmd.VIA_KEY else MediaCmd.VIA_FAIL
    }

    /** 没有会话时发媒体键：AudioManager → ISessionManager → cmd media_session → input keyevent，成功一条就停 */
    private fun sendKey(cmd: Int, name: String): Boolean {
        val code = MediaSig.keyCode(cmd)
        fun err(t: Throwable?) = ((t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t)?.let { it.message ?: it.javaClass.simpleName }.orEmpty()
        val r1 = runCatching {
            val m = am() ?: error("AudioManager 不可用")
            val t = SystemClock.uptimeMillis()
            m.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            m.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        }
        once.note("am", r1.isSuccess, if (r1.isSuccess) "播放器卡片：没有可用的媒体会话，媒体键走 AudioManager.dispatchMediaKeyEvent" else "播放器卡片：AudioManager.dispatchMediaKeyEvent 失败：${err(r1.exceptionOrNull())}")
        if (r1.isSuccess) return true
        val r2 = runCatching {
            val sm = sessionManager() ?: error("拿不到 media_session 服务")
            val pkg = ctx()?.opPackageName ?: MediaSig.SHELL_PKG
            val ov = overloads(sm, "dispatchMediaKeyEvent")
            val (m, args) = MediaSig.choose(ov) { MediaSig.keyArgs(it, pkg) } ?: error("dispatchMediaKeyEvent 签名不认识：" + ov.joinToString { it.second.toString() })
            val t = SystemClock.uptimeMillis()
            for (act in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val ke = KeyEvent(t, t, act, code, 0)
                m.invoke(sm, *args.map { if (it === MediaSig.KEY) ke else it }.toTypedArray())
            }
        }
        once.note("ismkey", r2.isSuccess, if (r2.isSuccess) "播放器卡片：媒体键走 ISessionManager.dispatchMediaKeyEvent" else "播放器卡片：ISessionManager.dispatchMediaKeyEvent 失败：${err(r2.exceptionOrNull())}")
        if (r2.isSuccess) return true
        val o3 = sh("cmd media_session dispatch $name 2>&1")
        val ok3 = !MediaSig.shFailed(o3)
        once.note("cmd", ok3, if (ok3) "播放器卡片：媒体键走 cmd media_session dispatch" else "播放器卡片：cmd media_session dispatch $name 失败：$o3")
        if (ok3) return true
        val o4 = sh("input keyevent $code 2>&1")
        val ok4 = !MediaSig.shFailed(o4)
        once.note("input", ok4, if (ok4) "播放器卡片：媒体键走 input keyevent" else "播放器卡片：input keyevent $code 失败：$o4")
        return ok4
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

    companion object {
        const val SELF = "com.taocrypt.micmask"

        /**
         * API 31+：shell 进程里 MediaFrameworkInitializer 的 MediaServiceManager 没人设置，补设一个（只在为 null 时；失败忽略）。
         * 在 App 进程（系统权限模式）里系统已设好，什么都不做。返回日志用的说明。
         * 注：ph-1603（vivo A14）补设后 getMediaServiceManager() 已非空，但 Context 级 MediaSessionManager 构造仍报同一个空指针（原因未查清，
         * 推断为厂商改动或读取的不是同一份静态字段），所以读会话改为 ISessionManager 优先；这里仍保留补设，AudioManager 媒体键兜底可能用得上。
         */
        fun initFramework(log: (Char, String) -> Unit): String {
            if (Build.VERSION.SDK_INT < 31) return "API ${Build.VERSION.SDK_INT} 不需要"
            val r = runCatching {
                runCatching {   // 反射隐藏 / 模块 SystemApi：先放开隐藏 API（shell 进程一般本来就不限制）
                    val vm = Class.forName("dalvik.system.VMRuntime")
                    vm.getMethod("setHiddenApiExemptions", Array<String>::class.java).invoke(vm.getMethod("getRuntime").invoke(null), arrayOf("L"))
                }
                val ini = Class.forName("android.media.MediaFrameworkInitializer")
                if (ini.getMethod("getMediaServiceManager").invoke(null) != null) return@runCatching "已初始化"
                val msmCls = Class.forName("android.media.MediaServiceManager")
                ini.getMethod("setMediaServiceManager", msmCls).invoke(null, msmCls.getConstructor().newInstance())
                "已补设 MediaServiceManager"
            }
            val msg = r.getOrElse { t -> "补设失败（${((t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t).let { it.message ?: it.javaClass.simpleName }}）" }
            log(if (r.isSuccess) 'I' else 'W', "播放器卡片：媒体框架初始化：$msg")
            return msg
        }
    }
}
