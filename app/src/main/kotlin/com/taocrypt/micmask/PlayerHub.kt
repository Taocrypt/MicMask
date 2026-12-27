package com.taocrypt.micmask

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import com.taocrypt.micmask.inject.MediaCmd
import com.taocrypt.micmask.inject.MediaNow
import com.taocrypt.micmask.inject.MediaQueue
import com.taocrypt.micmask.inject.MicInjector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * 伴奏播放器卡片的数据源（App 进程；状态都在这里的 StateFlow，不进 UiState 构造）。
 *
 * - 抓取播放：[acquire] 期间（界面可见），以及伴奏来源为抓取且正在变声时（[background]，后台也读，识别在打开伴奏页前完成），
 *   每秒经 TX_MIX op 13 读注入进程的当前播放（[MicInjector.mediaNow]），封面 / 队列只在变化时传；Binder 调用不持任何界面会等的锁；
 *   结果在 [cap]。车载 / 蓝牙歌词由 [CarLyric] 从 TITLE / ARTIST / ALBUM / 副标题的变化里识别，或用会话扩展键直接给的歌词。控制 [ctl] 走 TX_MIX op 12。
 * - 导入文件：元数据（标题 / 歌手 / 专辑 / 封面 / 内嵌或同目录歌词）在导入时由 [AccMeta.capture] 读出存到 files/acc/<id>.*，[AccMeta.get] 取。
 * - 歌词：[track] 告诉它当前曲目，按「手动选的 .lrc → 车载歌词（抓取）→ 内嵌 / 同目录 .lrc（导入）→ 在线 LRCLIB（默认关）」解析，结果在 [lyrics]。
 *   在线请求只在 App 进程、[onlineOn] 打开时发（标题、歌手、专辑、时长发给 lrclib.net），结果缓存在 files/lyrics/。
 */
object PlayerHub {
    /**
     * [carLyric] / [carLines] / [carSeq]：车载歌词（逐句，[carSeq] 每来一句 +1）；[extLyrics] = 会话扩展键给的整篇带时间轴歌词；
     * [realTitle] / [realArtist] = 去掉车载歌词后的真实歌名 / 歌手；[mode] = 播放模式（[PlayMode]，读不到时为上次发出的，再没有 = UNKNOWN），[modeReal] = 是读到的真实模式
     */
    class Cap(val now: MediaNow?, val art: Bitmap?, val queue: MediaQueue?, val old: Boolean, val connected: Boolean,
              val carLyric: Boolean, val carLines: List<String>, val realTitle: String, val at: Long,
              val realArtist: String = "", val carSeq: Int = 0, val extLyrics: Lyrics? = null, val mode: Int = PlayMode.UNKNOWN, val modeReal: Boolean = false,
              /** [realTitle] 已按车载歌词规则定好（可能为空 = 拿不到真歌名，只显示歌手），界面不要再回退到原始 TITLE */
              val titleFixed: Boolean = false,
              /** 播放模式怎么切（[PlayCap.NONE] 不支持 = 按钮置灰 / [PlayCap.STD] / [PlayCap.CUSTOM]）；[modeDeaf] = 发过标准命令播放器没响应 */
              val modeKind: Int = PlayCap.NONE, val modeDeaf: Boolean = false)

    class TrackRef(val src: Int, val id: String, val title: String, val artist: String, val album: String, val durMs: Long, val accId: String = "") {
        val key: String get() = LyricStore.key(title, artist)
        /** 歌词状态的键：来源（1 抓取 / 2 导入）+ 曲目标识（包名 / 导入项 id）+ 歌名歌手；界面只显示键与当前曲目相同的歌词 */
        val stateKey: String get() = "$src|$id|$key|$accId"
    }
    /** 歌词来源 */
    const val L_NONE = 0; const val L_MANUAL = 1; const val L_CAR = 2; const val L_EMBED = 3; const val L_ONLINE = 4
    class LyricState(val key: String, val lyrics: Lyrics?, val source: Int, val loading: Boolean, val note: String)

    private val _cap = MutableStateFlow<Cap?>(null)
    val cap: StateFlow<Cap?> = _cap
    private val _lyrics = MutableStateFlow(LyricState("", null, L_NONE, false, ""))
    val lyrics: StateFlow<LyricState> = _lyrics
    private val _onlineOn = MutableStateFlow(false)
    val onlineOn: StateFlow<Boolean> = _onlineOn

    @Volatile private var users = 0
    /** 伴奏来源为抓取且正在变声：没人看也每秒读（[background]） */
    @Volatile private var bg = false
    @Volatile private var thread: Thread? = null
    @Volatile private var prefer = ""
    private var artHash = 0; private var art: Bitmap? = null
    private var qHash = 0; private var queue: MediaQueue? = null
    private val car = CarLyric { L.i("播放器卡片：$it") }
    /** 上次收到非空快照（有标题 / 歌手 / 专辑）的时间（防抖用） */
    private var contentAt = 0L
    private lateinit var app: Context

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext; _onlineOn.value = Prefs.main(app).getBoolean(K_ONLINE, false)
        // 车载歌词字段记忆（包名=字段），跨进程保留：重开 App 后同一播放器变 1 次就进入歌词模式
        runCatching { Prefs.main(app).getString(K_CAR_HINT, "").orEmpty().split(';').forEach { e -> val k = e.substringBefore('=', ""); val f = e.substringAfter('=', "").toIntOrNull(); if (k.isNotEmpty() && f != null) car.hint[k] = f } }
    }
    private var hintSaved = ""
    private fun saveHint() {
        val s = car.hint.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }
        if (s != hintSaved && ::app.isInitialized) { hintSaved = s; Prefs.main(app).edit().putString(K_CAR_HINT, s).apply() }
    }

    fun setOnline(on: Boolean) { _onlineOn.value = on; Prefs.main(app).edit().putBoolean(K_ONLINE, on).apply(); cur?.let { resolve(it, true) } }

    /** 界面可见时 acquire / 离开时 release；有人在看或 [background] 打开时轮询。这把锁里只改计数 / 起线程，不做 Binder（主线程调用不会被卡） */
    @Synchronized fun acquire(ctx: Context) {
        init(ctx); users++
        startLocked("界面可见")
    }
    @Synchronized fun release() { users = (users - 1).coerceAtLeast(0) }

    /**
     * 伴奏来源为抓取且正在变声（MainViewModel 按 UiState 的 accSrc / liveOn 调用）：后台每秒读一次，车载歌词识别在用户打开伴奏页 / 播放器卡之前完成。
     * 开销：每秒一次 TX_MIX op 13（封面 / 队列只在变化时传、变化时才解码），没人看时不做别的。
     */
    @Synchronized fun background(ctx: Context, on: Boolean) {
        init(ctx)
        if (bg == on) return
        bg = on
        if (on) startLocked("抓取来源 + 变声中（后台）")
    }

    private fun startLocked(why: String) {
        if (thread?.isAlive == true) return
        L.i("播放器卡片：开始每秒读当前播放（$why；界面 $users 处、后台 ${if (bg) "开" else "关"}）")
        thread = Thread({ loop() }, "player-hub").apply { isDaemon = true; start() }
    }

    private fun loop() {
        var n = 0L
        while (true) {
            // 退出判断与 acquire / background 同一把锁：避免「刚判定没人看要退出」时 acquire 看到线程还活着就不再起新线程
            // 没人看、后台也关了：清掉快照与防抖状态，下次打开（或换回抓取来源）不先显示上一次的旧内容
            synchronized(this) {
                if (users <= 0 && !bg) {
                    thread = null; _cap.value = null; apiAt = 0L
                    L.i("播放器卡片：停止读当前播放（界面都已关闭、后台已关：不是抓取来源或没在变声；本次共读 $n 次）")
                    return
                }
            }
            pollOnce(); n++
            try { Thread.sleep(1000) } catch (_: InterruptedException) {
                synchronized(this) { thread = null }
                L.i("播放器卡片：停止读当前播放（线程被中断；本次共读 $n 次）")
                return
            }
        }
    }

    /** 上一次经会话 API 读到快照的时间与包名（防抖用） */
    private var apiAt = 0L; private var apiPkg = ""

    /** 处理快照用的锁（只在内存里算，不做 Binder）；轮询线程与控制线程各自发 Binder，结果按发出顺序处理，过期的丢掉 */
    private val pollLock = Any()
    private val reqSeq = java.util.concurrent.atomic.AtomicLong()
    private var doneSeq = 0L

    private fun pollOnce() {
        if (src >= 0 && src != 1) return   // 已切到别的来源：抓取轮询不再写快照（线程在没人看、后台关后自己退出）
        val seq = reqSeq.incrementAndGet()
        val r = MicInjector.mediaNow(prefer, artHash, qHash)   // Binder：不持锁
        synchronized(pollLock) {
            if (seq <= doneSeq) return   // 更晚发出的那次已经先处理了
            doneSeq = seq
            if (src >= 0 && src != 1) return
            apply(r, SystemClock.elapsedRealtime())
        }
    }

    private fun apply(r: MicInjector.MediaRes, now: Long) {
        when (r) {
            is MicInjector.MediaRes.None -> _cap.value = Cap(null, null, null, false, false, false, emptyList(), "", now)
            is MicInjector.MediaRes.Old -> _cap.value = Cap(null, null, null, true, true, false, emptyList(), "", now)
            is MicInjector.MediaRes.Ok -> {
                val m = r.now
                // 防抖：刚经会话 API 读到过（3 s 内），这一帧偶尔读不到会话（getSessions 一时返回空），先保持上一帧，连续 3 s 读不到才显示「没有媒体」
                if (m == null) { if (now - apiAt < 3000 && _cap.value?.now != null) return; _cap.value = Cap(null, null, null, false, true, false, emptyList(), "", now); return }
                // 同理，这一帧掉到 dumpsys 兜底（没有时长 / 封面 / 队列，标题可能是显示标题）：5 s 内经会话 API 读到过就丢掉这一帧，
                // 免得时长、歌名、歌词来源和进度条在两条路之间来回跳（实测 ph-0433：同一秒 getSessions 0 个会话后落到 dumpsys）
                // cd1c4f1 真机：悬浮窗歌词仍在三行与单行间跳，暂停再播放能恢复 → 别的包名的 dumpsys 帧（如 telecom）30 s 内同样丢掉；
                // 全空的一帧（标题 / 歌手 / 专辑都没有，如荣耀云音乐空会话、telecom）10 s 内保持上一帧，不让歌名行和歌词区来回换
                if (m.via == MediaNow.VIA_DUMP && _cap.value?.now != null && (now - apiAt < 5000 || (m.pkg != apiPkg && now - apiAt < 30_000))) return
                val blank = m.title.isBlank() && m.artist.isBlank() && m.album.isBlank()
                if (blank && _cap.value?.now != null && now - contentAt < 10_000) return
                if (!blank) contentAt = now
                if (m.via != MediaNow.VIA_DUMP) { apiAt = now; apiPkg = m.pkg }
                prefer = m.pkg
                if (m.artHash == 0) { art = null; artHash = 0 }
                else if (m.art != null) { art = runCatching { BitmapFactory.decodeByteArray(m.art, 0, m.art.size) }.getOrNull(); artHash = m.artHash }
                if (m.queueHash == 0) { queue = null; qHash = 0 } else if (m.queue != null) { queue = m.queue; qHash = m.queueHash }
                val qa = queue?.activeId ?: -1L
                val qt = queue?.items?.firstOrNull { it.id == qa }?.title.orEmpty()
                val inp = CarLyric.In(m.pkg, m.title, m.artist, m.album, m.displayTitle, m.displaySubtitle, m.durMs, m.playing, qa, qt, now)
                // 扩展歌词键：多行且有时间轴 = 整篇歌词（按进度跟随）；单行 = 当前句（逐句）；没有就从字段变化里猜
                var ext: Lyrics? = null
                val lyr = if (m.lyric.isNotBlank() && m.lyric.contains('\n')) { ext = extParse(m.lyric); car.feed(inp) && ext == null }
                    else if (m.lyric.isNotBlank()) car.external(m.lyric.trim(), inp) else car.feed(inp)
                // 整篇歌词粘滞：同一首歌里某一帧扩展键没带歌词，沿用这首歌上次的整篇歌词，不在「整篇歌词」和「没有歌词 / 车载」之间来回换
                val sk = m.pkg + "|" + qa + "|" + (m.durMs / 2000) + "|" + m.title
                if (ext != null) { extKeepKey = sk; extKeep = ext } else if (sk == extKeepKey && !lyr) ext = extKeep
                saveHint()
                val (mode, modeReal, kind) = modeOf(m, now)
                _cap.value = Cap(m, art, queue, false, true, lyr, ArrayList(car.lines), if (ext != null) m.title else car.realTitle, now,
                    realArtist = if (ext != null) m.artist else car.realArtist, carSeq = car.seq, extLyrics = ext, mode = mode, modeReal = modeReal,
                    titleFixed = ext == null && car.titleFixed, modeKind = kind, modeDeaf = deaf.containsKey(m.pkg))
            }
        }
    }

    private val ctlExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "player-ctl").apply { isDaemon = true } }
    /** 抓取播放的控制（后台线程发 Binder，不卡界面）；结果 MediaCmd.VIA_* 记日志，-1 = 注入服务不支持 / 没在变声 */
    fun ctl(cmd: Int, arg: Long = 0L, s: String = "") {
        ctlExec.execute {
            val r = MicInjector.mediaCtl(prefer, cmd, arg, s)
            if (r != MediaCmd.VIA_SESSION) L.i("播放器卡片：控制 $cmd → ${when (r) { MediaCmd.VIA_KEY -> "系统媒体键"; -1 -> "注入服务不支持或没在变声"; else -> if (cmd >= MediaCmd.SEEK) "失败（拖动进度 / 切队列 / 循环 / 随机 / 自定义动作需要读到媒体会话，读不到时不支持）" else "失败（媒体会话与各级媒体键兜底都没成功，详见注入端日志）" }}")
            try { Thread.sleep(250) } catch (_: InterruptedException) {}
            pollOnce()
        }
    }

    private var extKeepKey = ""; private var extKeep: Lyrics? = null
    private var extText = ""; private var extLyr: Lyrics? = null
    /** 扩展键整篇歌词：同一段文字只解析一次（每秒轮询不重复创建对象） */
    private fun extParse(t: String): Lyrics? { if (t != extText) { extText = t; extLyr = Lrc.parse(t).takeIf { !it.isEmpty } }; return extLyr }

    /** 读不到真实模式的播放器：上次发出的播放模式（按包名） */
    private val sentMode = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** 发了标准命令、等回读校验的：包名 → (发出的模式, 发出时间, 发出前回读的 repeat / shuffle) */
    private class Pending(val mode: Int, val at: Long, val rep: Int, val shf: Int)
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Pending>()
    /** 发了标准命令回读没变的播放器：包名 → 当时的 actions（actions 变了再给一次机会；App 进程内有效） */
    private val deaf = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 这一帧的播放模式（显示用）、是否读到的真实模式、切换方式。在 pollLock 里调用。
     * 标准方式：发出后 [PlayCap.VERIFY_MS] 内回读变成发出的模式 = 生效；没变就先显示发出的模式（不在回读到旧值时立刻跳回），
     * 超时仍没变 = 播放器不响应（记 W，按钮置灰并提示）。回读一直是 0 / 0 且没声明支持的不算真实模式（androidx 默认值）。
     */
    private fun modeOf(m: MediaNow, now: Long): Triple<Int, Boolean, Int> {
        deaf[m.pkg]?.let { if (it != m.actions) { deaf.remove(m.pkg); L.i("播放器卡片：${m.pkg} 声明的动作变了（0x${java.lang.Long.toHexString(m.actions)}），播放模式再允许试一次") } }
        val kind = PlayCap.kind(m.actions, m.custom, m.repeat, m.shuffle, deaf.containsKey(m.pkg))
        val real = PlayMode.fromSession(m.repeat, m.shuffle)
        if (kind == PlayCap.CUSTOM) {
            val a = PlayCap.modeAction(m.custom)
            val lm = if (a != null) PlayCap.modeFromLabel(a.name) else PlayMode.UNKNOWN
            return Triple(lm, lm != PlayMode.UNKNOWN, kind)
        }
        if (kind == PlayCap.NONE) return Triple(PlayMode.UNKNOWN, false, kind)
        val p = pending[m.pkg]
        if (p != null) {
            if (real == p.mode) {
                pending.remove(m.pkg); sentMode.remove(m.pkg)
                L.i("播放器卡片：${m.pkg} 播放模式已切到 ${PlayMode.label(p.mode)}（回读 循环 ${m.repeat}、随机 ${m.shuffle}，${now - p.at} ms）")
            } else if (now - p.at >= PlayCap.VERIFY_MS) {
                pending.remove(m.pkg)
                val noRead = m.repeat < 0 && m.shuffle < 0
                if (noRead) {
                    // 读不到模式（没有 androidx 额外 Binder）：没法校验，显示上次发出的
                    L.i("播放器卡片：${m.pkg} 播放模式已发 ${PlayMode.label(p.mode)}，这个播放器读不到当前模式，无法回读校验")
                } else if (m.repeat == p.rep && m.shuffle == p.shf) {
                    deaf[m.pkg] = m.actions; sentMode.remove(m.pkg)
                    L.w("播放器卡片：${m.pkg} 已发 SET_REPEAT_MODE / SET_SHUFFLE_MODE（${PlayMode.label(p.mode)}），${now - p.at} ms 后回读仍是 循环 ${m.repeat}、随机 ${m.shuffle}（动作 0x${java.lang.Long.toHexString(m.actions)}）：播放器不响应，播放模式按钮置灰")
                    return Triple(PlayMode.UNKNOWN, false, PlayCap.NONE)
                } else L.i("播放器卡片：${m.pkg} 播放模式发的是 ${PlayMode.label(p.mode)}，回读变成 循环 ${m.repeat}、随机 ${m.shuffle}（播放器按自己的档位处理）")
            } else return Triple(p.mode, false, kind)   // 等回读：先显示发出的模式
        }
        val readable = real != PlayMode.UNKNOWN && (m.actions and (PlayCap.A_SET_REPEAT or PlayCap.A_SET_SHUFFLE or PlayCap.A_SET_SHUFFLE_OLD) != 0L || m.repeat > 0 || m.shuffle > 0)
        if (readable) { sentMode.remove(m.pkg); return Triple(real, true, kind) }
        return Triple(sentMode[m.pkg] ?: real, false, kind)
    }

    /**
     * 抓取播放：播放模式切到下一档。标准方式发 SET_REPEAT_MODE + SET_SHUFFLE_MODE 组合（列表循环、单曲循环、随机播放、顺序播放）并回读校验；
     * 自定义动作方式发播放器自己的模式动作（它切到自己的下一档）；不支持的不发（按钮已置灰）。
     */
    fun cycleMode() {
        val c = _cap.value ?: return
        val n = c.now ?: return
        when (c.modeKind) {
            PlayCap.CUSTOM -> {
                val a = PlayCap.modeAction(n.custom) ?: return
                L.i("播放器卡片：${n.pkg} 播放模式走播放器自己的自定义动作 ${a.action}「${a.name}」")
                ctl(MediaCmd.CUSTOM, 0L, a.action)
            }
            PlayCap.STD -> {
                val next = PlayMode.next(c.mode, PlayCap.stdShuffle(n.actions, n.shuffle))
                val (rep, shf) = PlayMode.toSession(next)
                sentMode[n.pkg] = next
                pending[n.pkg] = Pending(next, SystemClock.elapsedRealtime(), n.repeat, n.shuffle)
                _cap.value = Cap(c.now, c.art, c.queue, c.old, c.connected, c.carLyric, c.carLines, c.realTitle, c.at, c.realArtist, c.carSeq, c.extLyrics, next, false, c.titleFixed, c.modeKind, c.modeDeaf)
                ctl(MediaCmd.REPEAT, rep.toLong()); ctl(MediaCmd.SHUFFLE, shf.toLong())
            }
            else -> L.i("播放器卡片：${n.pkg} 没有提供播放模式控制，未发送")
        }
    }

    // ---- 歌词 ----
    @Volatile private var cur: TrackRef? = null
    /** 当前伴奏来源（1 抓取 / 2 导入，0 关）：只有这个来源的曲目能写歌词状态；切换来源时立即清空歌词、曲目与抓取快照 */
    @Volatile private var src = -1

    /** App 卡与悬浮窗每次刷新时告诉当前伴奏来源（UiState.accSrc） */
    fun source(s: Int) {   // 主线程调用，不拿 PlayerHub 的锁（轮询持锁做 Binder 时不卡界面）
        if (s == src) return
        src = s
        cur = null
        _lyrics.value = LyricState("", null, L_NONE, false, "")
        if (s != 1) { _cap.value = null; apiAt = 0L; extKeepKey = ""; extKeep = null }
    }
    private val resolving = HashSet<String>()

    /** 当前曲目（卡片每次重组 / 悬浮窗刷新时调用；同一首不重复解析） */
    fun track(t: TrackRef?, carLines: Boolean = false, ext: Lyrics? = null) {
        if (!::app.isInitialized) return
        // 不是当前来源的曲目不写（切换来源的瞬间旧界面最后一次重组 / 刷新的调用）
        if (t != null && src >= 0 && t.src != src) return
        if (t == null || (t.title.isBlank() && t.accId.isEmpty())) { cur = null; if (_lyrics.value.key.isNotEmpty()) _lyrics.value = LyricState("", null, L_NONE, false, ""); return }
        val k = t.stateKey
        val same = cur?.stateKey == k
        cur = t
        val v = _lyrics.value
        val carSrc = carLines || ext != null
        if (same && v.key == k && (v.source == L_MANUAL || (carSrc == (v.source == L_CAR) && (ext == null || v.lyrics === ext)))) return
        if (ext != null) {
            // 播放器在会话里给了整篇带时间轴的歌词：手动选过 .lrc 的仍以手动的为准
            val man = LyricStore.manual(app, t.title, t.artist)
            _lyrics.value = if (man != null) LyricState(k, man, L_MANUAL, false, "") else LyricState(k, ext, L_CAR, false, "")
            return
        }
        if (carLines) {
            // 车载歌词：手动选过 .lrc 的仍以手动的为准
            val man = LyricStore.manual(app, t.title, t.artist)
            _lyrics.value = if (man != null) LyricState(k, man, L_MANUAL, false, "") else LyricState(k, null, L_CAR, false, "")
            return
        }
        resolve(t, false)
    }

    private fun resolve(t: TrackRef, force: Boolean) {
        val k = t.stateKey
        LyricStore.manual(app, t.title, t.artist)?.let { _lyrics.value = LyricState(k, it, L_MANUAL, false, ""); return }
        if (t.accId.isNotEmpty()) AccMeta.lyrics(app, t.accId)?.let { _lyrics.value = LyricState(k, it, L_EMBED, false, ""); return }
        LyricStore.online(app, t.title, t.artist)?.let { _lyrics.value = LyricState(k, it, L_ONLINE, false, ""); return }
        if (!_onlineOn.value || t.title.isBlank()) { _lyrics.value = LyricState(k, null, L_NONE, false, ""); return }
        if (!force && LyricStore.recentMiss(app, t.title, t.artist)) { _lyrics.value = LyricState(k, null, L_NONE, false, tr("在线没有找到这首歌的歌词")); return }
        synchronized(resolving) { if (!resolving.add(k)) return }
        _lyrics.value = LyricState(k, null, L_NONE, true, "")
        Thread({
            val r = runCatching { LrcLib.find(t.title, t.artist, t.album, t.durMs) }
            synchronized(resolving) { resolving.remove(k) }
            val text = r.getOrNull()
            if (text != null) LyricStore.saveOnline(app, t.title, t.artist, text) else if (r.isSuccess) LyricStore.markMiss(app, t.title, t.artist)
            val c = cur
            // 异步结果回来时仍须是同一来源、同一首，否则丢弃（切了来源 / 换了歌）
            if (c != null && c.stateKey == k) _lyrics.value = when {
                text != null -> LyricState(k, Lrc.parse(text), L_ONLINE, false, "")
                r.isFailure -> LyricState(k, null, L_NONE, false, tr("在线查找歌词失败：{0}", r.exceptionOrNull()?.message ?: "?"))
                else -> LyricState(k, null, L_NONE, false, tr("在线没有找到这首歌的歌词"))
            }
        }, "lrclib").apply { isDaemon = true; start() }
    }

    /** 用户为当前曲目选了一个 .lrc（SAF）：按「歌名 + 歌手」记住 */
    fun pickLrc(ctx: Context, uri: Uri): String? {
        val t = cur ?: return tr("没有正在播放的曲目")
        val text = runCatching { ctx.contentResolver.openInputStream(uri)?.use { LyricStore.decode(it.readBytes().let { b -> if (b.size > (2 shl 20)) b.copyOf(2 shl 20) else b }) } }.getOrNull()
            ?: return tr("读不了这个文件")
        val l = Lrc.parse(text)
        if (l.isEmpty) return tr("这个文件里没有歌词")
        LyricStore.saveManual(ctx, t.title, t.artist, text)
        _lyrics.value = LyricState(t.stateKey, l, L_MANUAL, false, "")
        return null
    }
    /** 取消手动选的 .lrc */
    fun clearManual(ctx: Context) { val t = cur ?: return; LyricStore.clearManual(ctx, t.title, t.artist); resolve(t, false) }

    private const val K_ONLINE = "lyric_online"
    private const val K_CAR_HINT = "car_lyric_hint"
}

/** 歌词缓存：files/lyrics/<key>.m.lrc（手动选的）、<key>.o.lrc（在线结果）、<key>.miss（在线没找到的时间） */
object LyricStore {
    fun key(title: String, artist: String): String {
        val md = MessageDigest.getInstance("SHA-1").digest((title.trim().lowercase() + "\u0001" + artist.trim().lowercase()).toByteArray())
        return md.take(10).joinToString("") { "%02x".format(it) }
    }
    private fun dir(ctx: Context) = File(ctx.filesDir, "lyrics").apply { mkdirs() }
    private fun f(ctx: Context, t: String, a: String, ext: String) = File(dir(ctx), key(t, a) + ext)
    fun manual(ctx: Context, t: String, a: String): Lyrics? = read(f(ctx, t, a, ".m.lrc"))
    fun online(ctx: Context, t: String, a: String): Lyrics? = read(f(ctx, t, a, ".o.lrc"))
    fun saveManual(ctx: Context, t: String, a: String, text: String) = f(ctx, t, a, ".m.lrc").writeText(text)
    fun clearManual(ctx: Context, t: String, a: String) { f(ctx, t, a, ".m.lrc").delete() }
    fun saveOnline(ctx: Context, t: String, a: String, text: String) { f(ctx, t, a, ".o.lrc").writeText(text); f(ctx, t, a, ".miss").delete() }
    fun markMiss(ctx: Context, t: String, a: String) = f(ctx, t, a, ".miss").writeText(System.currentTimeMillis().toString())
    /** 一天内查过没找到就不再查（用户关掉再打开在线查找时强制重查） */
    fun recentMiss(ctx: Context, t: String, a: String): Boolean =
        runCatching { System.currentTimeMillis() - f(ctx, t, a, ".miss").readText().toLong() < 24 * 3600_000L }.getOrDefault(false)
    private fun read(f: File): Lyrics? = if (!f.isFile) null else runCatching { Lrc.parse(f.readText()) }.getOrNull()?.takeIf { !it.isEmpty }
    /** 文本解码：UTF-8（含 BOM）/ UTF-16（BOM）；UTF-8 解不通时按 GB18030（不少中文 .lrc 是 GBK） */
    fun decode(b: ByteArray): String {
        if (b.size >= 2 && (b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() || b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte())) return String(b, Charsets.UTF_16)
        val dec = Charsets.UTF_8.newDecoder()
        return runCatching { dec.decode(java.nio.ByteBuffer.wrap(b)).toString() }.getOrElse { String(b, charset("GB18030")) }.removePrefix("\uFEFF")
    }
}

/** LRCLIB（https://lrclib.net，开放 API，无需密钥）：先 /api/get（标题 + 歌手 + 专辑 + 时长精确匹配），没有再 /api/search 按时长 ±3 s 挑一条；优先同步歌词 */
object LrcLib {
    private const val BASE = "https://lrclib.net"
    @Volatile private var retryAfter = 0L

    /** 返回 LRC / 纯文本歌词；没找到 null；网络错误 / 限流抛异常 */
    fun find(title: String, artist: String, album: String, durMs: Long): String? {
        if (System.currentTimeMillis() < retryAfter) throw java.io.IOException(tr("请求太频繁，稍后再试"))
        val sec = (durMs / 1000).toInt()
        if (artist.isNotBlank()) {
            val q = StringBuilder("/api/get?track_name=").append(enc(title)).append("&artist_name=").append(enc(artist))
            if (album.isNotBlank()) q.append("&album_name=").append(enc(album))
            if (sec in 1..3600) q.append("&duration=").append(sec)
            get(q.toString())?.let { pick(JSONObject(it))?.let { l -> return l } }
        }
        val q = StringBuilder("/api/search?track_name=").append(enc(title))
        if (artist.isNotBlank()) q.append("&artist_name=").append(enc(artist))
        val arr = org.json.JSONArray(get(q.toString()) ?: return null)
        var best: String? = null; var bestScore = Int.MAX_VALUE
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val l = pick(o) ?: continue
            val d = if (sec > 0) kotlin.math.abs(o.optDouble("duration", 0.0).toInt() - sec) else 0
            if (sec > 0 && d > 3) continue
            val score = d * 2 + if (o.optString("syncedLyrics", "").isNotBlank()) 0 else 1
            if (score < bestScore) { bestScore = score; best = l }
        }
        return best
    }
    private fun pick(o: JSONObject): String? {
        if (o.optBoolean("instrumental", false)) return null
        val s = o.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        return s ?: o.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
    }
    private fun enc(s: String) = URLEncoder.encode(s.trim(), "UTF-8")
    private fun get(path: String): String? {
        val c = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 15000
            setRequestProperty("User-Agent", "MicMask/${BuildConfig.VERSION_NAME} (https://github.com/Taocrypt/MicMask)")
        }
        try {
            val code = c.responseCode
            if (code == 404) return null
            if (code == 429 || code == 503) {
                val ra = c.getHeaderField("Retry-After")?.toLongOrNull() ?: 60L
                retryAfter = System.currentTimeMillis() + ra * 1000 + (ra * 300 * Math.random()).toLong()
                throw java.io.IOException(tr("请求太频繁，稍后再试"))
            }
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally { c.disconnect() }
    }
}

/**
 * 导入伴奏的元数据（导入时读一次，存 files/acc/<id>.meta / <id>.jpg / <id>.lrc）：MediaMetadataRetriever 取标题 / 歌手 / 专辑 / 内嵌封面（缩到 256 px），
 * 内嵌歌词自己解析文件头（[EmbeddedLyrics]），没有就试同目录同名 .lrc（只在文件 Uri 或能直接打开同目录文档时成功）。
 */
object AccMeta {
    class Meta(val title: String, val artist: String, val album: String)
    private val cache = HashMap<String, Meta?>()
    private val artCache = HashMap<String, Bitmap?>()

    private fun dir(ctx: Context) = File(ctx.filesDir, "acc")
    fun capture(ctx: Context, id: String, uri: Uri, fileName: String) {
        val d = dir(ctx).apply { mkdirs() }
        val mmr = android.media.MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, uri)
            val o = JSONObject()
            o.put("title", mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty().trim())
            o.put("artist", (mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)).orEmpty().trim())
            o.put("album", mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty().trim())
            File(d, "$id.meta").writeText(o.toString())
            mmr.embeddedPicture?.let { pic ->
                val b = BitmapFactory.decodeByteArray(pic, 0, pic.size) ?: return@let
                val sc = minOf(1f, MediaNow.ART_PX.toFloat() / maxOf(b.width, b.height, 1))
                val s = if (sc < 1f) Bitmap.createScaledBitmap(b, (b.width * sc).toInt().coerceAtLeast(1), (b.height * sc).toInt().coerceAtLeast(1), true) else b
                File(d, "$id.jpg").outputStream().use { s.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            }
        } catch (e: Exception) { L.w("伴奏元数据读取失败（$fileName）：${e.message}") } finally { runCatching { mmr.release() } }
        // 歌词：内嵌（读文件头 8 MB）→ 同目录同名 .lrc
        val emb = runCatching { ctx.contentResolver.openInputStream(uri)?.use { s -> readUpTo(s, 8 shl 20) }?.let { EmbeddedLyrics.extract(it) } }.getOrNull()
        val lrc = emb ?: siblingLrc(ctx, uri, fileName)
        if (lrc != null && !Lrc.parse(lrc).isEmpty) File(d, "$id.lrc").writeText(lrc)
        synchronized(cache) { cache.remove(id); artCache.remove(id) }
    }
    private fun readUpTo(s: java.io.InputStream, max: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024); var n = 0
        while (n < max) { val r = s.read(buf, 0, minOf(buf.size, max - n)); if (r <= 0) break; o.write(buf, 0, r); n += r }
        return o.toByteArray()
    }
    private fun siblingLrc(ctx: Context, uri: Uri, fileName: String): String? {
        val base = fileName.substringBeforeLast('.', fileName)
        runCatching {
            if (uri.scheme == "file") { val f = File(File(uri.path!!).parentFile, "$base.lrc"); if (f.isFile) return LyricStore.decode(f.readBytes()) }
            if (android.provider.DocumentsContract.isDocumentUri(ctx, uri)) {
                val docId = android.provider.DocumentsContract.getDocumentId(uri)
                if (docId.contains('/')) {
                    val sib = docId.substringBeforeLast('/') + "/" + base + ".lrc"
                    val u = android.provider.DocumentsContract.buildDocumentUri(uri.authority, sib)
                    ctx.contentResolver.openInputStream(u)?.use { return LyricStore.decode(readUpTo(it, 2 shl 20)) }
                }
            }
        }
        return null
    }
    fun get(ctx: Context, id: String): Meta? = synchronized(cache) {
        cache.getOrPut(id) { runCatching { JSONObject(File(dir(ctx), "$id.meta").readText()).let { Meta(it.optString("title"), it.optString("artist"), it.optString("album")) } }.getOrNull() }
    }
    fun art(ctx: Context, id: String): Bitmap? = synchronized(artCache) {
        artCache.getOrPut(id) { File(dir(ctx), "$id.jpg").takeIf { it.isFile }?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() } }
    }
    fun lyrics(ctx: Context, id: String): Lyrics? = File(dir(ctx), "$id.lrc").takeIf { it.isFile }?.let { runCatching { Lrc.parse(it.readText()) }.getOrNull() }?.takeIf { !it.isEmpty }
    fun delete(ctx: Context, id: String) { for (e in listOf(".meta", ".jpg", ".lrc")) File(dir(ctx), id + e).delete(); synchronized(cache) { cache.remove(id) }; synchronized(artCache) { artCache.remove(id) } }
}
