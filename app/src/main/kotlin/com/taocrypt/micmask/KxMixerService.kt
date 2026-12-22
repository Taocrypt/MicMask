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
    /** 上次 build 时摆的是小方块还是面板（切换时才改窗口位置） */
    private var lastPlaced = -1
    private var locked = false
    private var screenOn = true
    private val poll = HandlerThread("kx-mixer-poll").apply { start() }
    private val ph = Handler(poll.looper)
    @Volatile private var meterIn = 0f
    @Volatile private var meterOut = 0f
    @Volatile private var loadPct = 0f
    /** 约 1 s 刷新一次的显示值（负载窗口平均 / 峰值、端到端延迟各项），避免数字乱跳；电平表仍按 80 ms 轮询 */
    @Volatile private var meterRaw: FloatArray? = null
    private var shownLoad = -1f; private var shownPeak = -1f; private var shownLat: FloatArray? = null; private var shownBypass = false
    private var shownT = 0L
    /** 展开页：搜索词、本套机架的折叠集合（记在 Prefs km_fold_<机架 id>）、正在显示「恢复」菜单的插件 */
    private var query = ""
    private var folded: MutableSet<Int> = HashSet(); private var foldRack = ""
    private var restoreOpen = -1
    private val mqPaused = HashSet<String>()
    private var search: android.widget.EditText? = null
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
        // 搜索时窗口可聚焦且 WATCH_OUTSIDE_TOUCH：点窗外收起输入法并恢复 NOT_FOCUSABLE
        r.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_OUTSIDE && imeOn) setFocusable(false); false }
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

    /**
     * test10：收起后是贴边的侧边圆角方块（只有朝屏幕内侧的两个角是圆角，外侧贴边），自绘图标（三道横线 = 调音台）。
     * 拖动时跟手，松手后约 180 ms 动画吸附到最近的左 / 右边缘，不会停在屏幕中间；上下位置避开状态栏 / 导航栏，
     * 与边记在 km_ball_side（0 左 1 右）/ km_ball_y，与展开面板的位置（km_x / km_y）分开记。
     * 样式：皮肤 styles.types.ball 可覆盖（color / gradient / stroke / shadow / radius / iconColor / image / states.normal|pressed / size [宽, 高] / opacity）。
     */
    private var ballSide = 0
    private var ballAnim: android.animation.ValueAnimator? = null
    private fun ballStyle(): com.taocrypt.micmask.skin.SkinStyle {
        val def = com.taocrypt.micmask.skin.SkinStyle(color = 0xE61C1C1E.toInt(), radius = 12f, stroke = com.taocrypt.micmask.skin.SkinStroke(1f, 0x33FFFFFF),
            iconColor = 0xFFFFFFFF.toInt(), size = floatArrayOf(26f, 56f))
        return res?.loaded?.r?.styles?.types?.get("ball")?.over(def) ?: def
    }
    private fun ballW() = dp((ballStyle().size?.getOrNull(0) ?: 26f).coerceIn(16f, 64f))
    private fun ballH() = dp((ballStyle().size?.getOrNull(1) ?: 56f).coerceIn(24f, 120f))
    private inner class BallView : View(this@KxMixerService) {
        var pressedNow = false
        private val fillP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val strokeP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE }
        private val path = android.graphics.Path()
        private val rf = android.graphics.RectF()
        override fun onDraw(c: android.graphics.Canvas) {
            val y = ballStyle(); val d = resources.displayMetrics.density
            val op = y.opacity ?: 1f
            fun al(col: Int) = ((((col ushr 24) * op).toInt().coerceIn(0, 255)) shl 24) or (col and 0xFFFFFF)
            rf.set(0f, 0f, width.toFloat(), height.toFloat())
            val rad = ((y.radius ?: 12f) * d).coerceAtMost(minOf(width, height) / 2f)
            // 贴左边 → 右侧两角圆；贴右边 → 左侧两角圆
            val rr = if (ballSide == 0) floatArrayOf(0f, 0f, rad, rad, rad, rad, 0f, 0f) else floatArrayOf(rad, rad, 0f, 0f, 0f, 0f, rad, rad)
            path.reset(); path.addRoundRect(rf, rr, android.graphics.Path.Direction.CW)
            val img = y.states?.get(if (pressedNow) "pressed" else "normal") ?: y.states?.get("normal") ?: y.image
            val im = img?.let { res?.image(it.path) }
            if (im != null) {
                c.save(); c.clipPath(path)
                com.taocrypt.micmask.skin.SkinDraw.image(c, im, img.slice, rf, fillP.apply { shader = null; alpha = (op * 255).toInt() }, d)
                c.restore()
            } else {
                y.shadow?.let { sh -> fillP.setShadowLayer(sh.blur * d, sh.dx * d, sh.dy * d, sh.color) } ?: fillP.clearShadowLayer()
                val g = y.gradient
                fillP.shader = if (g != null && g.colors.size >= 2) {
                    if (g.type == "radial") android.graphics.RadialGradient(rf.centerX(), rf.centerY(), maxOf(rf.width(), rf.height()) / 2f, g.colors.map { al(it) }.toIntArray(), null, android.graphics.Shader.TileMode.CLAMP)
                    else { val a = Math.toRadians(g.angle.toDouble()); val dx = (Math.cos(a) * rf.width() / 2).toFloat(); val dy = (Math.sin(a) * rf.height() / 2).toFloat()
                        android.graphics.LinearGradient(rf.centerX() - dx, rf.centerY() - dy, rf.centerX() + dx, rf.centerY() + dy, g.colors.map { al(it) }.toIntArray(), null, android.graphics.Shader.TileMode.CLAMP) }
                } else null
                fillP.color = al(y.color ?: 0xE61C1C1E.toInt())
                c.drawPath(path, fillP); fillP.shader = null
                if (pressedNow) { fillP.color = 0x33FFFFFF; c.drawPath(path, fillP) }
                y.stroke?.let { sk -> strokeP.strokeWidth = sk.width * d; strokeP.color = al(sk.color); c.drawPath(path, strokeP) }
                // 自绘图标：三道长短不一的横线（调音台推子意象），偏向屏幕内侧
                strokeP.strokeWidth = 2f * d; strokeP.strokeCap = android.graphics.Paint.Cap.ROUND; strokeP.color = al(y.iconColor ?: y.textColor ?: 0xFFFFFFFF.toInt())
                val cx = rf.centerX() + (if (ballSide == 0) 1f else -1f) * d; val w = minOf(rf.width() * 0.5f, 10f * d)
                val lens = floatArrayOf(1f, 0.6f, 0.85f)
                for (k in 0..2) { val yy = rf.centerY() + (k - 1) * 6f * d; val l = w * lens[k]; c.drawLine(cx - l / 2, yy, cx + l / 2, yy, strokeP) }
                strokeP.strokeCap = android.graphics.Paint.Cap.BUTT
            }
        }
    }

    private fun makeBall(): View = BallView().apply {
        layoutParams = FrameLayout.LayoutParams(ballW(), ballH())
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var longFired = false
        val longRun = Runnable { longFired = true; runCatching { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }; vm()?.setKxMixer(false) ?: toggle(applicationContext, false) }
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { ballAnim?.cancel(); sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false; longFired = false; pressedNow = true; invalidate()
                    h.postDelayed(longRun, android.view.ViewConfiguration.getLongPressTimeout().toLong()) }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && abs(e.rawX - sx) + abs(e.rawY - sy) > dp(6f)) { moved = true; h.removeCallbacks(longRun) }
                    if (moved && !locked) { lp.x = ox + (e.rawX - sx).toInt(); lp.y = clampBallY(oy + (e.rawY - sy).toInt()); root?.let { r -> runCatching { wm.updateViewLayout(r, lp) } } }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    h.removeCallbacks(longRun); pressedNow = false; invalidate()
                    if (!longFired && !moved && e.actionMasked == MotionEvent.ACTION_UP) setMode(COMPACT)
                    else if (moved && !locked) snapBall(true)
                }
            }
            true
        }
    }
    /** 状态栏 / 导航栏占的上下边距 */
    private fun barInsets(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val i = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            return i.top to i.bottom
        }
        val sb = resources.getIdentifier("status_bar_height", "dimen", "android").takeIf { it != 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(24f)
        val nb = resources.getIdentifier("navigation_bar_height", "dimen", "android").takeIf { it != 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(48f)
        return sb to nb
    }
    private fun clampBallY(y: Int): Int { val (_, sh) = screen(); val (t, b) = barInsets(); return y.coerceIn(t, maxOf(t, sh - b - ballH())) }
    /** 吸附到最近的左 / 右边缘；[anim] 时 180 ms 减速动画；吸附完记住边与上下位置 */
    private fun snapBall(anim: Boolean) {
        val r = root ?: return
        val (sw, _) = screen(); val w = ballW()
        val side = if (lp.x + w / 2 < sw / 2) 0 else 1
        val tx = if (side == 0) 0 else sw - w
        val ty = clampBallY(lp.y)
        if (side != ballSide) { ballSide = side; ball?.invalidate() }
        val save = { prefs.edit().putInt("km_ball_side", ballSide).putInt("km_ball_y", lp.y).apply() }
        ballAnim?.cancel()
        if (!anim || tx == lp.x) { lp.x = tx; lp.y = ty; runCatching { wm.updateViewLayout(r, lp) }; save(); return }
        val x0 = lp.x; val y0 = lp.y
        ballAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { va -> val f = va.animatedValue as Float; lp.x = (x0 + (tx - x0) * f).toInt(); lp.y = (y0 + (ty - y0) * f).toInt(); root?.let { rr -> runCatching { wm.updateViewLayout(rr, lp) } } }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { save() } })
            start()
        }
    }
    /** 进入小方块态：按记住的边 / 高度摆好；离开时摆回面板位置 */
    private fun placeBall() {
        ballSide = prefs.getInt("km_ball_side", 0).coerceIn(0, 1)
        val (sw, _) = screen()
        ball?.layoutParams = FrameLayout.LayoutParams(ballW(), ballH())
        lp.x = if (ballSide == 0) 0 else sw - ballW()
        lp.y = clampBallY(prefs.getInt("km_ball_y", prefs.getInt("km_y", dp(260f))))
        ball?.invalidate()
    }
    private fun placePanel() { lp.x = prefs.getInt("km_x", dp(8f)); lp.y = prefs.getInt("km_y", dp(260f)) }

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
        setFocusable(false)
        mode = m; prefs.edit().putInt("km_mode", m).apply()
        build()
    }

    /** 按当前模式重建面板（紧凑态 / 机架页各用皮肤里的一个布局；皮肤没有 rack 布局时用内置默认皮肤的） */
    private fun build() {
        val r = root ?: return
        if (imeOn) setFocusable(false)   // 重建会换掉 EditText：先收起输入法、恢复 NOT_FOCUSABLE
        skinView?.let { mqPaused.clear(); mqPaused.addAll(it.marqueePaused) }
        panel?.let { r.removeView(it) }; panel = null; skinView = null; video = null; search = null
        val rs = res
        ball?.visibility = if (mode == BALL || rs == null) View.VISIBLE else View.GONE
        if (mode == BALL || rs == null) placeBall() else if (lastPlaced == BALL) placePanel()
        lastPlaced = if (mode == BALL || rs == null) BALL else mode
        runCatching { wm.updateViewLayout(r, lp) }
        if (mode != BALL && rs != null) {
            val key = if (mode == RACK) "rack" else "compact"
            val (lay, useRes) = rs.loaded.r.layouts[key]?.let { it to rs } ?: run {
                val b = SkinStore.builtin(applicationContext); (b.r.layouts[key] ?: b.r.layouts.getValue("compact")) to SkinRes(b, b.r.styles.types, true)
            }
            val scale = prefs.getFloat("km_scale", 1f).coerceIn(0.7f, 1.6f)
            val sv = SkinView(this, useRes, lay, host, scale)
            sv.marqueePaused = mqPaused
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
            if (mode == RACK) {
                // test10：搜索 / 排序工具条放进面板内部（盖在皮肤列表区域顶部，列表让出这条的高度），不再浮在面板外
                val lb = android.graphics.RectF()
                if (sv.listBounds(lb)) {
                    val bh = dp(34f * scale)
                    sv.listTopInset = bh.toFloat()
                    pn.addView(searchBar(scale), FrameLayout.LayoutParams(lb.width().toInt(), bh).apply { leftMargin = lb.left.toInt(); topMargin = lb.top.toInt() })
                }
                sv.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN && imeOn) setFocusable(false); false }
            }
            r.addView(pn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            panel = pn; skinView = sv
            clamp()
        }
        applyPlaying()
    }

    /**
     * 悬浮窗默认 FLAG_NOT_FOCUSABLE（不抢其他 App 的输入法与返回键）；点搜索框时临时去掉（同时去掉 ALT_FOCUSABLE_IM，
     * 加 NOT_TOUCH_MODAL + WATCH_OUTSIDE_TOUCH 免得挡住底下 App，softInputMode=adjustPan|stateVisible），
     * 等窗口真拿到焦点再 showSoftInput（0 / 80 / 200 / 400 ms 重试，最后一次 SHOW_FORCED 兜底）。
     * 失焦（点列表 / 点窗外 / 按返回 / 输入法「完成」）或收起时 hide 并恢复。用 [imeOn] 记状态而不是 hasFocus：
     * clearFocus 在触摸模式下会把焦点又塞回第一个可聚焦的 EditText，hasFocus 判据会让第二次点击不再弹键盘。
     */
    private var imeOn = false
    private fun setFocusable(on: Boolean) {
        val r = root ?: return
        val F = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE; val A = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val M = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL; val O = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        val et = search
        if (!on) {
            h.removeCallbacks(imeRetry)
            if (et != null) { imm?.hideSoftInputFromWindow(et.windowToken, 0); et.clearFocus() }
        }
        imeOn = on && et != null
        val want = if (imeOn) (lp.flags and (F or A).inv()) or M or O else (lp.flags or F) and (M or O).inv()
        val sim = if (imeOn) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                  else WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        if (want != lp.flags || sim != lp.softInputMode) { lp.flags = want; lp.softInputMode = sim; runCatching { wm.updateViewLayout(r, lp) } }
        if (imeOn && et != null) { et.requestFocus(); imeTry = 0; h.removeCallbacks(imeRetry); h.post(imeRetry) }
    }
    private var imeTry = 0
    private val imeRetry = object : Runnable {
        override fun run() {
            val et = search ?: return
            if (!imeOn) return
            val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java) ?: return
            if (!et.isFocused) et.requestFocus()
            val last = imeTry >= 3
            val ok = et.hasWindowFocus() && imm.showSoftInput(et, if (last) @Suppress("DEPRECATION") android.view.inputmethod.InputMethodManager.SHOW_FORCED else android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            if (!ok && last && android.os.Build.VERSION.SDK_INT >= 30) et.windowInsetsController?.show(android.view.WindowInsets.Type.ime())
            if (!ok && !last) { imeTry++; h.postDelayed(this, longArrayOf(80, 200, 400)[imeTry - 1]) }
        }
    }

    /** 展开页搜索是否展开（收起时只剩放大镜按钮；有搜索词时总是展开） */
    private var searchOpen = false
    /** 排序：0 = 机架加载顺序，1 = 名称正序，2 = 名称倒序；按机架记在 km_sort_<机架 id> */
    private fun sortMode(): Int = prefs.getInt("km_sort_" + (vm()?.state?.value?.kxCur.orEmpty()), 0).coerceIn(0, 2)
    private fun setSortMode(m: Int) { prefs.edit().putInt("km_sort_" + (vm()?.state?.value?.kxCur.orEmpty()), m).apply() }

    /**
     * 展开页面板内的工具条：[放大镜：展开 / 收起搜索] [搜索框 + ×（展开时）] [排序：默认 → 名称正序 → 倒序]。
     * 搜索框即时过滤插件（类型名 / 实例名 / 中英类别名 / 拼音首字母）。样式可由皮肤 styles.types.search 覆盖（color / stroke / radius / textColor / fontSize / iconColor）。
     */
    private fun searchBar(scale: Float): View {
        val def = com.taocrypt.micmask.skin.SkinStyle(color = 0xF2202428.toInt(), radius = 8f, stroke = com.taocrypt.micmask.skin.SkinStroke(1f, 0x59FFFFFF),
            textColor = 0xFFFFFFFF.toInt(), iconColor = 0xE6FFFFFF.toInt(), fontSize = 13f)
        val sy = res?.loaded?.r?.styles?.types?.get("search")?.over(def) ?: def
        val ic = sy.iconColor ?: 0xE6FFFFFF.toInt()
        if (query.isNotEmpty()) searchOpen = true
        val bar = FrameLayout(this)
        bar.setPadding(dp(4f * scale), dp(3f * scale), dp(4f * scale), dp(3f * scale))
        val btn = dp(30f * scale)
        val et = object : android.widget.EditText(this) {
            // 输入法开着时返回键先到这里（setOnKeyListener 收不到）：收起输入法并恢复 NOT_FOCUSABLE
            override fun onKeyPreIme(k: Int, e: android.view.KeyEvent): Boolean {
                if (k == android.view.KeyEvent.KEYCODE_BACK && e.action == android.view.KeyEvent.ACTION_UP && imeOn) { setFocusable(false); return true }
                return super.onKeyPreIme(k, e)
            }
        }.apply {
            setText(query); setSelection(query.length)
            hint = tr("搜索插件（名称 / 类别 / 拼音首字母）")
            textSize = (sy.fontSize ?: 13f) * scale; setSingleLine(); setTextColor(sy.textColor ?: 0xFFFFFFFF.toInt())
            setHintTextColor(((sy.textColor ?: 0xFFFFFFFF.toInt()) and 0xFFFFFF) or 0xB3000000.toInt())
            // 不透明深底 + 细描边：任何皮肤背景上都看得清（test9 的 15% 白太透）
            background = GradientDrawable().apply { cornerRadius = dp((sy.radius ?: 8f) * scale).toFloat(); setColor(sy.color ?: 0xF2202428.toInt())
                sy.stroke?.let { setStroke(dp(it.width).coerceAtLeast(1), it.color) } }
            setPadding(dp(8f * scale), 0, dp(28f * scale), 0)
            gravity = Gravity.CENTER_VERTICAL
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isFocusableInTouchMode = true
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_UP && !imeOn) setFocusable(true); false }
            setOnEditorActionListener { _, _, _ -> setFocusable(false); true }
            setOnKeyListener { _, k, e -> if (k == android.view.KeyEvent.KEYCODE_BACK && e.action == android.view.KeyEvent.ACTION_UP) { setFocusable(false); true } else false }
            setOnFocusChangeListener { _, f -> if (!f && imeOn) setFocusable(false) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { query = e?.toString().orEmpty(); restoreOpen = -1; skinView?.invalidate() }
            })
        }
        search = et
        val field = FrameLayout(this)
        field.addView(et, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        field.addView(IconView("@clear", ic).apply { setOnClickListener { et.setText("") } }, FrameLayout.LayoutParams(dp(28f * scale), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        val sort = IconView("@sort", ic).apply {
            contentDescription = tr("排序")
            setOnClickListener { setSortMode((sortMode() + 1) % 3); invalidate(); skinView?.invalidate()
                runCatching { android.widget.Toast.makeText(this@KxMixerService, when (sortMode()) { 1 -> tr("按名称正序"); 2 -> tr("按名称倒序"); else -> tr("机架加载顺序") }, android.widget.Toast.LENGTH_SHORT).show() } }
        }
        val toggle = IconView("@search", ic).apply { contentDescription = tr("搜索") }
        fun apply() {
            field.visibility = if (searchOpen) View.VISIBLE else View.GONE
            toggle.active = searchOpen; toggle.invalidate()
        }
        toggle.setOnClickListener {
            searchOpen = !searchOpen
            if (!searchOpen) { setFocusable(false); if (query.isNotEmpty()) et.setText("") }
            apply()
            if (searchOpen) setFocusable(true)
        }
        bar.addView(toggle, FrameLayout.LayoutParams(btn, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
        bar.addView(field, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { leftMargin = btn + dp(2f); rightMargin = btn + dp(2f) })
        bar.addView(sort, FrameLayout.LayoutParams(btn, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        apply()
        return bar
    }
    /** 小图标按钮（SkinIcons 自绘；@clear 画成 ×；@sort 按当前排序画三态：默认 = 三道等长线、正序 = 由短到长 + ↓、倒序 = 由长到短 + ↑）。[active] 时画浅色圆底 */
    private inner class IconView(val name: String, val color: Int = 0xE6FFFFFF.toInt()) : View(this@KxMixerService) {
        var active = false
        private val pnt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeCap = android.graphics.Paint.Cap.ROUND; this.color = color }
        private val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.color = 0x33FFFFFF }
        init { isClickable = true }
        override fun onDraw(c: android.graphics.Canvas) {
            val r = android.graphics.RectF(0f, 0f, width.toFloat(), height.toFloat())
            val sq = minOf(width, height) * 0.9f
            if (active || isPressed) c.drawRoundRect(r.centerX() - sq / 2, r.centerY() - sq / 2, r.centerX() + sq / 2, r.centerY() + sq / 2, sq / 4, sq / 4, bg)
            when (name) {
                "@clear" -> { if (query.isEmpty()) return; val d = minOf(width, height) * 0.18f; pnt.strokeWidth = d / 2.5f
                    c.drawLine(r.centerX() - d, r.centerY() - d, r.centerX() + d, r.centerY() + d, pnt); c.drawLine(r.centerX() - d, r.centerY() + d, r.centerX() + d, r.centerY() - d, pnt) }
                "@sort" -> {
                    val m = sortMode(); val u = minOf(width, height) / 24f; pnt.strokeWidth = 1.8f * u
                    val x0 = r.centerX() - 8f * u
                    val lens = when (m) { 1 -> floatArrayOf(5f, 8f, 11f); 2 -> floatArrayOf(11f, 8f, 5f); else -> floatArrayOf(10f, 10f, 10f) }
                    for (k in 0..2) { val yy = r.centerY() + (k - 1) * 5f * u; c.drawLine(x0, yy, x0 + lens[k] * u, yy, pnt) }
                    if (m != 0) {   // 右侧箭头：正序 ↓、倒序 ↑
                        val ax = r.centerX() + 7f * u; val top = r.centerY() - 6f * u; val bot = r.centerY() + 6f * u
                        c.drawLine(ax, top, ax, bot, pnt)
                        if (m == 1) { c.drawLine(ax - 3f * u, bot - 3f * u, ax, bot, pnt); c.drawLine(ax + 3f * u, bot - 3f * u, ax, bot, pnt) }
                        else { c.drawLine(ax - 3f * u, top + 3f * u, ax, top, pnt); c.drawLine(ax + 3f * u, top + 3f * u, ax, top, pnt) }
                    }
                }
                else -> com.taocrypt.micmask.skin.SkinIcons.draw(c, name, r, color, frac = 0.55f)
            }
        }
        override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
    }

    private fun foldSet(): MutableSet<Int> {
        val id = vm()?.state?.value?.kxCur.orEmpty()
        if (id != foldRack) { foldRack = id; folded = prefs.getString("km_fold_$id", "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toHashSet(); restoreOpen = -1 }
        return folded
    }
    private fun saveFold() { prefs.edit().putString("km_fold_$foldRack", folded.joinToString(",")).apply() }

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
            if (st != null && (st.kxRev != lastRev || st.kxCur != lastCur || st.kxOn != lastOn)) { lastRev = st.kxRev; lastCur = st.kxCur; lastOn = st.kxOn; pinsRack = "\u0000" }   // 声卡页改了固定参数也会 +kxRev → 重读
            ph.post {
                val m = runCatching { MicInjector.kxMeter() }.getOrNull()
                if (m != null) { meterIn = m[0]; meterOut = m[1]; loadPct = m[2] } else { meterIn = 0f; meterOut = 0f; loadPct = 0f }
                meterRaw = m
                val now = android.os.SystemClock.uptimeMillis()
                if (now - shownT >= 1000L) {
                    shownT = now
                    shownLoad = m?.getOrNull(3)?.takeIf { it >= 0f } ?: m?.getOrNull(2) ?: -1f
                    shownPeak = m?.getOrNull(4) ?: -1f
                    shownBypass = (m?.getOrNull(5) ?: 0f) >= 1f
                    shownLat = m?.takeIf { it.size >= 11 }?.copyOfRange(6, 11)
                }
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
            is SkinParam.Main -> com.taocrypt.micmask.kx.KxPins.resolve(r, pins()).getOrNull(p.n)?.let { it.slot to it.idx }
        }
    }
    // ———— test10：首页（紧凑态）旋钮固定参数 ————
    private fun rackId() = vm()?.state?.value?.kxCur.orEmpty()
    private var pinsRack = "\u0000"; private var pinsCache: Array<Pair<Int, Int>?> = arrayOfNulls(4)
    private fun pins(): Array<Pair<Int, Int>?> { val id = rackId(); if (id != pinsRack) { pinsRack = id; pinsCache = com.taocrypt.micmask.kx.KxPins.get(prefs, id) }; return pinsCache }
    private fun savePins(p: Array<Pair<Int, Int>?>) { pinsCache = p; com.taocrypt.micmask.kx.KxPins.put(prefs, pinsRack, p); skinView?.invalidate() }
    /** 展开页：正在为首页第几个旋钮挑参数（-1 = 没有；从首页长按旋钮进来） */
    private var pinTarget = -1
    /** 展开页：正在显示「固定」菜单的参数（"pgm:idx"） */
    private var pinMenu: String? = null
    private fun toast(t: String) = runCatching { android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_SHORT).show() }
    private fun pinName(r: KxRack, pg: Int, ix: Int): String = r.slot(pg)?.let { s -> s.paramDefs.getOrNull(ix)?.let { KxUi.label(it.name) { t, a -> tr(t, *a) } + "（" + s.name + "）" } } ?: "?"
    private fun pinTo(pos: Int, pg: Int, ix: Int) {
        val p = pins().copyOf()
        for (i in p.indices) if (p[i]?.first == pg && p[i]?.second == ix) p[i] = null
        p[pos] = pg to ix; savePins(p); pinMenu = null; pinTarget = -1
        toast(tr("已固定到首页第 {0} 个旋钮", pos + 1))
    }

    private fun db01(x: Float): Float = if (x <= 1e-6f) 0f else ((20 * log10(x) + 60) / 60).coerceIn(0f, 1f)

    private val host = object : SkinView.Host {
        override fun param(p: SkinParam): SkinView.PV? = ref(p)?.let { (s, i) -> pv(s, i) }
        /** 首页旋钮长按 → 进展开页，顶部出「为第 N 个旋钮选参数」提示，长按任一参数即替换；可在提示里取消固定 */
        override fun longPressParam(p: SkinParam): Boolean {
            if (p !is SkinParam.Main || p.n !in 0 until com.taocrypt.micmask.kx.KxPins.N || rack() == null) return false
            pinTarget = p.n; pinMenu = null; query = ""; searchOpen = false
            setMode(RACK); skinView?.invalidate()
            return true
        }
        override fun longPressRow(row: SkinView.Row): Boolean {
            val k = (row as? SkinView.Row.Param)?.key ?: return false
            val (pg, ix) = k.split(':').let { (it[0].toIntOrNull() ?: return false) to (it[1].toIntOrNull() ?: return false) }
            if (pinTarget >= 0) { pinTo(pinTarget, pg, ix); return true }
            pinMenu = if (pinMenu == k) null else k
            skinView?.invalidate(); return true
        }
        override fun actionOn(a: String): Boolean? = when (a) { "kx.on" -> vm()?.state?.value?.kxOn == true; "mixer.lock" -> locked; else -> null }
        override fun act(a: String) {
            val vm = vm()
            when (a) {
                "kx.on" -> if (vm == null || vm.state.value.kxCur.isEmpty()) openApp() else vm.setKxOn(!vm.state.value.kxOn)
                "kx.next" -> vm?.stepKx(1)
                "kx.prev" -> vm?.stepKx(-1)
                "mixer.collapse" -> { setFocusable(false); setMode(BALL) }
                "mixer.expand" -> setMode(COMPACT)
                "mixer.rack" -> setMode(if (mode == RACK) COMPACT else RACK)
                "mixer.lock" -> { locked = !locked; prefs.edit().putBoolean("km_lock", locked).apply() }
                "mixer.app" -> openApp()
            }
            h.postDelayed({ skinView?.invalidate() }, 150)
        }
        override fun meter(m: String): Float = when (m) {
            "in" -> db01(meterIn); "out" -> db01(meterOut); "kx.load" -> ((if (shownLoad >= 0f) shownLoad else loadPct) / 100f).coerceIn(0f, 1f)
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
                    shownBypass || (st.fxAutoOff and com.taocrypt.micmask.inject.OverrunGuard.BIT_KX != 0) -> "⚠ " + tr("处理超时，已自动旁路（关掉总开关再打开可重试）")
                    else -> listOf(loadText(), latencyText()).filter { it.isNotEmpty() }.joinToString(" · ").let { tr("运行中") + if (it.isEmpty()) "" else " · $it" }
                }
                "kx.latency" -> latencyText()
                "kx.load" -> loadText()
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
            val fs = foldSet()
            val q = query.trim()
            val shown0 = r.slots.filter { q.isEmpty() || com.taocrypt.micmask.kx.KxSearch.matches(it, q) { t -> tr(t) } }
            // test10：排序（默认 = 机架加载顺序；名称按当前语言的显示名，中文按 Collator 排）
            val coll = java.text.Collator.getInstance(java.util.Locale.getDefault())
            val shown = when (sortMode()) { 1 -> shown0.sortedWith { a, b -> coll.compare(a.name, b.name) }; 2 -> shown0.sortedWith { a, b -> coll.compare(b.name, a.name) }; else -> shown0 }
            val pn = pins()
            if (pinTarget >= 0) {
                val cur = com.taocrypt.micmask.kx.KxPins.resolve(r, pn).getOrNull(pinTarget)
                out += SkinView.Row.Title(tr("为首页第 {0} 个旋钮选参数", pinTarget + 1), tr("长按下面任一参数") + (cur?.let { " · " + tr("当前：{0}", pinName(r, it.slot.pgm, it.idx)) } ?: ""), null, null, key = "pin-target")
                out += SkinView.Row.Actions(listOf(
                    SkinView.Act(tr("取消固定"), pn.getOrNull(pinTarget) != null) { val p = pn.copyOf(); p[pinTarget] = null; savePins(p); toast(tr("已取消固定（该位置自动选参数）")); pinTarget = -1; skinView?.invalidate() },
                    SkinView.Act(tr("完成"), true) { pinTarget = -1; skinView?.invalidate() },
                ))
            }
            // 顶部一行：全部折叠 / 全部展开 / 整套恢复导入值
            out += SkinView.Row.Actions(listOf(
                SkinView.Act(tr("全部折叠"), q.isEmpty() && fs.size < r.slots.size) { fs.clear(); r.slots.forEach { fs += it.pgm }; saveFold(); skinView?.invalidate() },
                SkinView.Act(tr("全部展开"), q.isEmpty() && fs.isNotEmpty()) { fs.clear(); saveFold(); skinView?.invalidate() },
                SkinView.Act(tr("整套恢复导入值"), r.slots.any { !it.isImported() }) { vm()?.restoreKx(null, false); skinView?.invalidate() },
            ))
            if (shown.isEmpty()) out += SkinView.Row.Title(tr("没有匹配「{0}」的插件", q), "", null, null)
            for (s in shown) {
                val kind = when (KxUi.tailKind(s)) { KxUi.TAIL_REVERB -> tr("混响"); KxUi.TAIL_ECHO -> tr("回声"); else -> "" }
                val sub = listOf(kind, when (s.status) { KxRack.APPROX -> tr("近似"); KxRack.SKIP -> tr("跳过"); else -> "" }).filter { it.isNotEmpty() }.joinToString(" · ")
                // 搜索时匹配到的插件自动展开（不改记住的折叠状态）
                val isFolded = q.isEmpty() && s.pgm in fs
                val hasParams = s.paramDefs.any { it.name != "保留" && it.max > it.min }
                // 目标值只算一次：setKxMode 在 kx-ui 线程里异步改同一个 slot.mode，旧写法点完后再按 s.mode 取反一次，
                // 若后台先跑完就会把界面状态翻回「运行」，下一次点击变成「旁路 → 旁路」不下发命令（看起来像旁路没生效）。
                out += SkinView.Row.Title(s.name, sub, if (s.status == KxRack.SKIP) null else s.mode == 0,
                    if (s.status == KxRack.SKIP) null else ({ val m = if (s.mode == 0) 1 else 0; s.mode = m; vm()?.setKxMode(s.pgm, m); skinView?.invalidate() }),
                    folded = if (hasParams && q.isEmpty()) isFolded else null,
                    fold = if (hasParams && q.isEmpty()) ({ if (!fs.remove(s.pgm)) fs += s.pgm; saveFold(); skinView?.invalidate() }) else null,
                    restore = if (hasParams && s.status != KxRack.SKIP) ({ restoreOpen = if (restoreOpen == s.pgm) -1 else s.pgm; skinView?.invalidate() }) else null,
                    key = s.pgm.toString())
                if (restoreOpen == s.pgm) out += SkinView.Row.Actions(listOf(
                    SkinView.Act(tr("恢复导入值"), !s.isImported()) { vm()?.restoreKx(s.pgm, false); restoreOpen = -1; skinView?.invalidate() },
                    SkinView.Act(if (s.defaults == null) tr("无插件默认值") else tr("恢复插件默认值"), s.defaults != null && !s.isDefault()) { vm()?.restoreKx(s.pgm, true); restoreOpen = -1; skinView?.invalidate() },
                ))
                if (!isFolded) s.paramDefs.forEachIndexed { i, p -> if (p.name != "保留" && p.max > p.min) pv(s, i)?.let { v ->
                    val key = "${s.pgm}:$i"
                    val at = com.taocrypt.micmask.kx.KxPins.indexOf(pn, s.pgm, i)
                    out += SkinView.Row.Param(v, if (com.taocrypt.micmask.kx.KxPins.pinnable(s, i)) key else null, at)
                    if (pinMenu == key) out += pinMenuRows(r, pn, s.pgm, i, at)
                } }
            }
            return out
        }
        /** 参数长按后的菜单：已固定 → 取消固定；有空位 → 固定到首页（第一个空位）；满了 → 选择替换第几个 */
        private fun pinMenuRows(r: KxRack, pn: Array<Pair<Int, Int>?>, pg: Int, ix: Int, at: Int): List<SkinView.Row> {
            val close = SkinView.Act(tr("取消"), true) { pinMenu = null; skinView?.invalidate() }
            if (at >= 0) return listOf(SkinView.Row.Actions(listOf(
                SkinView.Act(tr("取消固定"), true) { val p = pn.copyOf(); p[at] = null; savePins(p); pinMenu = null; toast(tr("已取消固定（该位置自动选参数）")) }, close)))
            val free = com.taocrypt.micmask.kx.KxPins.firstFree(pn)
            if (free >= 0) return listOf(SkinView.Row.Actions(listOf(SkinView.Act(tr("固定到首页"), true) { pinTo(free, pg, ix) }, close)))
            val names = (0 until com.taocrypt.micmask.kx.KxPins.N).joinToString(" · ") { i -> "${i + 1} " + pn[i]!!.let { pinName(r, it.first, it.second) } }
            return listOf(SkinView.Row.Title(tr("首页已固定满 4 个，选择替换哪一个"), names, null, null, key = "pin-full"),
                SkinView.Row.Actions((0 until com.taocrypt.micmask.kx.KxPins.N).map { i -> SkinView.Act(tr("替换 {0}", i + 1), true) { pinTo(i, pg, ix) } } + close))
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
    /** 负载：约 1 s 窗口平均（峰值） */
    private fun loadText(): String {
        if (shownLoad < 0f) return ""
        return if (shownPeak >= 0f) tr("负载 {0}%（峰 {1}%）", shownLoad.toInt(), shownPeak.toInt()) else tr("负载 {0}%", shownLoad.toInt())
    }
    /**
     * 端到端处理延迟：采集块（10 ms，配置值）+ 麦克风积压（实测）+ AI 块（约）+ kX 级（0 ms）+ 输出缓冲（实测）+ 采集硬件（约 10 ms）。
     * 含估算项时前缀「约」。旧注入进程没有这些数据时返回空。
     */
    private fun latencyText(): String {
        val l = shownLat ?: return ""
        if (l.any { it.isNaN() } || l[0] < 0f) return ""
        val total = l[0] + maxOf(0f, l[1]) + maxOf(0f, l[2]) + maxOf(0f, l[3]) + maxOf(0f, l[4])
        val est = l[2] > 0f || l[4] > 0f
        return tr("延迟 {0}{1} ms", if (est) tr("约 ") else "", total.toInt())
    }
    private fun fmtDb(v: Float) = (if (v >= 0) "+" else "") + String.format(java.util.Locale.ROOT, "%.1f", v)

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }
}
