package com.taocrypt.micmask

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import com.taocrypt.micmask.inject.MicInjector
import com.taocrypt.micmask.kx.KxRack
import com.taocrypt.micmask.kx.KxUi
import com.taocrypt.micmask.skin.SkinParam
import com.taocrypt.micmask.skin.SkinRes
import com.taocrypt.micmask.skin.SkinStore
import com.taocrypt.micmask.skin.SkinVideo
import com.taocrypt.micmask.skin.SkinView
import kotlin.math.abs
import kotlin.math.log10

/**
 * kX 机架悬浮调音台（参照 [LiveFloatService] 的悬浮窗做法，权限判断用 OverlayPerm）：
 * 小球 → 紧凑态（总开关、切换机架、几个主参数、电平）→ 展开机架页（逐插件参数）；外观由 .mkxs 皮肤决定（默认内置皮肤）。
 * 空白处或小球可拖动，可锁定位置；收成小球、熄屏时暂停所有动图 / 视频与电平轮询。
 * 操作经 MainViewModel.current（与变声悬浮窗一致；App 进程不在时提示打开 App）。
 */
class KxMixerService : Service() {
    companion object {
        @Volatile var running = false; private set
        fun toggle(ctx: Context, on: Boolean) {
            runCatching { ctx.startService(Intent(ctx, KxMixerService::class.java).setAction(if (on) "show" else "hide")) }.onFailure { L.w("KxMixerService：${it.message}") }
        }
        private const val BALL = 0; private const val COMPACT = 1; private const val RACK = 2
        val SKIN_KEYS = setOf("skin_cur", "skin_lowpower", "km_scale")
    }

    private val h = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private var root: FrameLayout? = null
    private var ball: View? = null
    private var panel: FrameLayout? = null
    private var skinView: SkinView? = null
    private var video: SkinVideo? = null
    private var res: SkinRes? = null
    private var mode = BALL
    private var locked = false
    private var screenOn = true
    private val poll = HandlerThread("kx-mixer-poll").apply { start() }
    private val ph = Handler(poll.looper)
    @Volatile private var meterIn = 0f
    @Volatile private var meterOut = 0f
    @Volatile private var loadPct = 0f
    private var lastRev = -1; private var lastCur = ""; private var lastOn = false

    private val prefs get() = Prefs.main(applicationContext)
    private val prefL = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k != null && k in SKIN_KEYS) h.post { if (root != null) loadSkin() } }
    private val screenRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { screenOn = i?.action != Intent.ACTION_SCREEN_OFF; applyPlaying() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }   // 被系统重建：不自己弹出（打开 App 时按 km_on 恢复）
        I18n.init(applicationContext)
        if (intent.action == "hide") { prefs.edit().putBoolean("km_on", false).apply(); remove(); stopSelf(); return START_NOT_STICKY }
        if (root == null) {
            if (!FloatingPlayService.canDraw(this, "kX 悬浮调音台")) { stopSelf(); return START_NOT_STICKY }
            add()
        }
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() { remove(); running = false; poll.quitSafely(); super.onDestroy() }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun vm(): MainViewModel? = MainViewModel.current

    private fun add() {
        wm = getSystemService(WindowManager::class.java)
        val p = prefs
        lp = WindowManager.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_SPLIT_TOUCH,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = p.getInt("km_x", dp(8f)); y = p.getInt("km_y", dp(260f)) }
        locked = p.getBoolean("km_lock", false)
        mode = p.getInt("km_mode", COMPACT).coerceIn(BALL, RACK)
        val r = FrameLayout(this)
        root = r
        ball = makeBall()
        r.addView(ball)
        wm.addView(r, lp)
        p.registerOnSharedPreferenceChangeListener(prefL)
        runCatching { registerReceiver(screenRx, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }) }
        loadSkin()
        h.post(tick)
    }

    private fun remove() {
        h.removeCallbacks(tick); ph.removeCallbacksAndMessages(null)
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefL) }
        runCatching { unregisterReceiver(screenRx) }
        res?.setPlaying(false); res?.release(); res = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null; panel = null; skinView = null; video = null; ball = null
    }

    private fun makeBall(): View = FrameLayout(this).apply {
        val d = dp(44f)
        layoutParams = FrameLayout.LayoutParams(d, d)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xE61C1C1E.toInt()); setStroke(dp(2f), SkinView.ACCENT) }
        elevation = dp(6f).toFloat()
        addView(android.widget.TextView(this@KxMixerService).apply { text = "kX"; setTextColor(0xFFFFFFFF.toInt()); textSize = 13f; gravity = Gravity.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var longFired = false
        val longRun = Runnable { longFired = true; runCatching { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }; vm()?.setKxMixer(false) ?: toggle(applicationContext, false) }
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false; longFired = false; h.postDelayed(longRun, android.view.ViewConfiguration.getLongPressTimeout().toLong()) }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && abs(e.rawX - sx) + abs(e.rawY - sy) > dp(6f)) { moved = true; h.removeCallbacks(longRun) }
                    if (moved && !locked) move(ox + (e.rawX - sx).toInt(), oy + (e.rawY - sy).toInt())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    h.removeCallbacks(longRun)
                    if (!longFired && !moved && e.actionMasked == MotionEvent.ACTION_UP) setMode(COMPACT)
                    if (moved && !locked) savePos()
                }
            }
            true
        }
    }

    private fun screen(): Pair<Int, Int> = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() } else resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    private fun move(x: Int, y: Int) {
        val r = root ?: return
        val (sw, sh) = screen()
        val w = r.width.takeIf { it > 0 } ?: dp(44f); val hh = r.height.takeIf { it > 0 } ?: dp(44f)
        lp.x = x.coerceIn(-(w - dp(44f)).coerceAtLeast(0), maxOf(0, sw - dp(44f))); lp.y = y.coerceIn(0, maxOf(0, sh - minOf(hh, dp(60f))))
        runCatching { wm.updateViewLayout(r, lp) }
    }
    private fun savePos() { prefs.edit().putInt("km_x", lp.x).putInt("km_y", lp.y).apply() }
    /** 展开后整块收回屏内 */
    private fun clamp() {
        val r = root ?: return
        r.post {
            val (sw, sh) = screen()
            val nx = lp.x.coerceIn(0, maxOf(0, sw - r.width)); val ny = lp.y.coerceIn(0, maxOf(0, sh - r.height))
            if (nx != lp.x || ny != lp.y) { lp.x = nx; lp.y = ny; runCatching { wm.updateViewLayout(r, lp) } }
        }
    }

    // ———— 皮肤 ————
    private var loading = false
    private fun loadSkin() {
        if (loading) return
        loading = true
        Thread {
            val r = runCatching {
                val store = SkinStore(applicationContext)
                val l = store.load()
                SkinRes(l, SkinStore.builtin(applicationContext).r.styles.types, store.lowPower)
            }.onFailure { L.e("悬浮调音台：读取皮肤失败", it) }.getOrNull()
            h.post {
                loading = false
                if (root == null) { r?.release(); return@post }
                res?.setPlaying(false); res?.release()
                res = r
                r?.onFrame = { skinView?.invalidate() }
                build()
            }
        }.start()
    }

    private fun setMode(m: Int) {
        if (m == mode && (m == BALL || panel != null)) return
        mode = m; prefs.edit().putInt("km_mode", m).apply()
        build()
    }

    /** 按当前模式重建面板（紧凑态 / 机架页各用皮肤里的一个布局；皮肤没有 rack 布局时用内置默认皮肤的） */
    private fun build() {
        val r = root ?: return
        panel?.let { r.removeView(it) }; panel = null; skinView = null; video = null
        val rs = res
        ball?.visibility = if (mode == BALL || rs == null) View.VISIBLE else View.GONE
        if (mode != BALL && rs != null) {
            val key = if (mode == RACK) "rack" else "compact"
            val (lay, useRes) = rs.loaded.r.layouts[key]?.let { it to rs } ?: run {
                val b = SkinStore.builtin(applicationContext); (b.r.layouts[key] ?: b.r.layouts.getValue("compact")) to SkinRes(b, b.r.styles.types, true)
            }
            val scale = prefs.getFloat("km_scale", 1f).coerceIn(0.7f, 1.6f)
            val sv = SkinView(this, useRes, lay, host, scale)
            val pn = FrameLayout(this)
            val rad = (lay.bg?.style?.over(useRes.fallback("background"))?.radius ?: 14f) * resources.displayMetrics.density * scale
            pn.outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, rad) } }
            pn.clipToOutline = true
            lay.bg?.video?.let { path ->
                useRes.loaded.file(path)?.let { f ->
                    val v = SkinVideo(this, f, useRes.maxFps, SkinStore(applicationContext).lowPower)
                    video = v
                    pn.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            }
            pn.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            r.addView(pn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            panel = pn; skinView = sv
            clamp()
        }
        applyPlaying()
    }

    /** 可见（展开且亮屏）才播动画 / 视频、轮询电平 */
    private fun visibleNow() = root != null && mode != BALL && screenOn && panel != null
    private fun applyPlaying() {
        val on = visibleNow() && !SkinStore(applicationContext).lowPower
        res?.setPlaying(on)
        video?.setPlaying(on)
    }

    private val tick = object : Runnable { override fun run() {
        if (root == null) return
        if (visibleNow()) {
            val st = vm()?.state?.value
            if (st != null && (st.kxRev != lastRev || st.kxCur != lastCur || st.kxOn != lastOn)) { lastRev = st.kxRev; lastCur = st.kxCur; lastOn = st.kxOn }
            ph.post {
                val m = runCatching { MicInjector.kxMeter() }.getOrNull()
                if (m != null) { meterIn = m[0]; meterOut = m[1]; loadPct = m[2] } else { meterIn = 0f; meterOut = 0f; loadPct = 0f }
                h.post { skinView?.invalidate() }
            }
        }
        h.postDelayed(this, if (visibleNow()) 80 else 800)
    } }

    // ———— 皮肤控件的数据源 ————
    private fun rack(): KxRack? = vm()?.kxRack()
    private fun pv(slot: com.taocrypt.micmask.kx.KxSlot, idx: Int): SkinView.PV? {
        val p = slot.paramDefs.getOrNull(idx) ?: return null
        val v = slot.params.getOrElse(idx) { p.def }
        val sw = KxUi.isSwitch(p)
        return SkinView.PV(KxUi.label(p.name) { t, a -> tr(t, *a) }, KxUi.toPos(p, v), if (sw) (if (v != 0) tr("开") else tr("关")) else KxUi.value(p, v), sw, v != 0) { f ->
            val nv = KxUi.fromPos(p, f)
            if (idx in slot.params.indices && slot.params[idx] != nv) { slot.params[idx] = nv; vm()?.setKxParam(slot.pgm, idx, nv) }
            skinView?.invalidate()
        }
    }
    private fun ref(p: SkinParam): Pair<com.taocrypt.micmask.kx.KxSlot, Int>? {
        val r = rack() ?: return null
        return when (p) {
            is SkinParam.Slot -> r.slot(p.pgm)?.let { it to p.idx }
            is SkinParam.Main -> KxUi.mainParams(r).getOrNull(p.n)?.let { it.slot to it.idx }
        }
    }
    private fun db01(x: Float): Float = if (x <= 1e-6f) 0f else ((20 * log10(x) + 60) / 60).coerceIn(0f, 1f)

    private val host = object : SkinView.Host {
        override fun param(p: SkinParam): SkinView.PV? = ref(p)?.let { (s, i) -> pv(s, i) }
        override fun actionOn(a: String): Boolean? = when (a) { "kx.on" -> vm()?.state?.value?.kxOn == true; "mixer.lock" -> locked; else -> null }
        override fun act(a: String) {
            val vm = vm()
            when (a) {
                "kx.on" -> if (vm == null || vm.state.value.kxCur.isEmpty()) openApp() else vm.setKxOn(!vm.state.value.kxOn)
                "kx.next" -> vm?.stepKx(1)
                "kx.prev" -> vm?.stepKx(-1)
                "mixer.collapse" -> setMode(BALL)
                "mixer.expand" -> setMode(COMPACT)
                "mixer.rack" -> setMode(if (mode == RACK) COMPACT else RACK)
                "mixer.lock" -> { locked = !locked; prefs.edit().putBoolean("km_lock", locked).apply() }
                "mixer.app" -> openApp()
            }
            h.postDelayed({ skinView?.invalidate() }, 150)
        }
        override fun meter(m: String): Float = when (m) {
            "in" -> db01(meterIn); "out" -> db01(meterOut); "kx.load" -> (loadPct / 100f).coerceIn(0f, 1f)
            "kx.gain" -> vm()?.state?.value?.kxGainDb?.takeIf { !it.isNaN() }?.let { ((it + 24f) / 48f).coerceIn(0f, 1f) } ?: 0f
            else -> 0f
        }
        override fun text(v: String, p: SkinParam?): String {
            val st = vm()?.state?.value
            return when (v) {
                "rack.name" -> st?.kxRacks?.firstOrNull { it.id == st.kxCur }?.name ?: tr("未导入机架")
                "param.name" -> p?.let { ref(it) }?.let { (s, i) -> s.paramDefs.getOrNull(i)?.name?.let { n -> KxUi.label(n) { t, a -> tr(t, *a) } } }.orEmpty()
                "param.value" -> p?.let { param(it) }?.text.orEmpty()
                "kx.gain" -> st?.kxGainDb?.takeIf { !it.isNaN() }?.let { tr("估计增益 {0} dB", fmtDb(it)) }.orEmpty()
                "kx.state" -> when {
                    st == null -> tr("打开 App 后可用")
                    st.kxCur.isEmpty() -> tr("先在声卡页导入 .kx")
                    st.kxGainHigh -> "⚠ " + tr("增益过高（估计 {0} dB）", fmtDb(st.kxGainDb))
                    !st.kxOn -> tr("已关闭")
                    !MicInjector.liveOn || !(st.liveMode == 2 || (st.liveMode == 0 && st.aiPostFx == AiPostFx.CARD)) -> tr("声卡模式下生效")
                    else -> tr("运行中 · 负载 {0}%", loadPct.toInt())
                }
                else -> ""
            }
        }
        override fun builtinText(t: String): String = when (t) {
            "@lock" -> if (locked) tr("已锁定") else tr("锁定位置")
            "@rack" -> "☰"
            "@collapse" -> "–"
            "@compact" -> tr("收起")
            "@app" -> tr("打开 App")
            else -> t
        }
        override fun rows(): List<SkinView.Row> {
            val r = rack() ?: return listOf(SkinView.Row.Title(tr("先在声卡页导入 .kx"), "", null, null))
            val out = ArrayList<SkinView.Row>()
            for (s in r.slots) {
                val kind = when (KxUi.tailKind(s)) { KxUi.TAIL_REVERB -> tr("混响"); KxUi.TAIL_ECHO -> tr("回声"); else -> "" }
                val sub = listOf(kind, when (s.status) { KxRack.APPROX -> tr("近似"); KxRack.SKIP -> tr("跳过"); else -> "" }).filter { it.isNotEmpty() }.joinToString(" · ")
                // 目标值只算一次：setKxMode 在 kx-ui 线程里异步改同一个 slot.mode，旧写法点完后再按 s.mode 取反一次，
                // 若后台先跑完就会把界面状态翻回「运行」，下一次点击变成「旁路 → 旁路」不下发命令（看起来像旁路没生效）。
                out += SkinView.Row.Title(s.name, sub, if (s.status == KxRack.SKIP) null else s.mode == 0,
                    if (s.status == KxRack.SKIP) null else ({ val m = if (s.mode == 0) 1 else 0; s.mode = m; vm()?.setKxMode(s.pgm, m); skinView?.invalidate() }))
                s.paramDefs.forEachIndexed { i, p -> if (p.name != "保留" && p.max > p.min) pv(s, i)?.let { out += SkinView.Row.Param(it) } }
            }
            return out
        }
        private var dx0 = 0f; private var dy0 = 0f; private var x0 = 0; private var y0 = 0
        override fun drag(phase: Int, rawX: Float, rawY: Float) {
            if (locked) return
            when (phase) {
                0 -> { dx0 = rawX; dy0 = rawY; x0 = lp.x; y0 = lp.y }
                1 -> move(x0 + (rawX - dx0).toInt(), y0 + (rawY - dy0).toInt())
                else -> { clamp(); savePos() }
            }
        }
    }
    private fun fmtDb(v: Float) = (if (v >= 0) "+" else "") + String.format(java.util.Locale.ROOT, "%.1f", v)

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }
}
