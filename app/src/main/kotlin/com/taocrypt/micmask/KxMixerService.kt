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
        setFocusable(false)
        mode = m; prefs.edit().putInt("km_mode", m).apply()
        build()
    }

    /** 按当前模式重建面板（紧凑态 / 机架页各用皮肤里的一个布局；皮肤没有 rack 布局时用内置默认皮肤的） */
    private fun build() {
        val r = root ?: return
        skinView?.let { mqPaused.clear(); mqPaused.addAll(it.marqueePaused) }
        panel?.let { r.removeView(it) }; panel = null; skinView = null; video = null; search = null
        val rs = res
        ball?.visibility = if (mode == BALL || rs == null) View.VISIBLE else View.GONE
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
            if (mode == RACK) {
                val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
                col.addView(searchBar(scale), android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38f * scale)))
                col.addView(sv, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                sv.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) setFocusable(false); false }
                pn.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            } else pn.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            r.addView(pn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            panel = pn; skinView = sv
            clamp()
        }
        applyPlaying()
    }

    /**
     * 悬浮窗默认 FLAG_NOT_FOCUSABLE（不抢其他 App 的输入法与返回键）；点搜索框时临时去掉以弹出输入法，
     * 失焦（点列表 / 按返回 / 输入法「完成」）或收起时恢复。
     */
    private fun setFocusable(on: Boolean) {
        val r = root ?: return
        val want = if (on) lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() else lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        if (!on) search?.let { et -> imm?.hideSoftInputFromWindow(et.windowToken, 0); et.clearFocus() }
        if (want != lp.flags) { lp.flags = want; runCatching { wm.updateViewLayout(r, lp) } }
        if (on) search?.let { et -> et.requestFocus(); et.post { imm?.showSoftInput(et, 0) } }
    }

    /** 展开页顶部的搜索框：即时过滤插件（类型名 / 实例名 / 中英类别名 / 拼音首字母） */
    private fun searchBar(scale: Float): View {
        val bar = FrameLayout(this)
        bar.setPadding(dp(8f * scale), dp(6f * scale), dp(8f * scale), 0)
        val et = android.widget.EditText(this).apply {
            setText(query); setSelection(query.length)
            hint = tr("搜索插件（名称 / 类别 / 拼音首字母）")
            textSize = 13f * scale; setSingleLine(); setTextColor(0xFFFFFFFF.toInt()); setHintTextColor(0x80FFFFFF.toInt())
            background = GradientDrawable().apply { cornerRadius = dp(8f * scale).toFloat(); setColor(0x26FFFFFF) }
            setPadding(dp(30f * scale), 0, dp(30f * scale), 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            isFocusableInTouchMode = true
            setOnTouchListener { v, e -> if (e.actionMasked == MotionEvent.ACTION_UP && !v.hasFocus()) { setFocusable(true) }; false }
            setOnEditorActionListener { _, _, _ -> setFocusable(false); true }
            setOnKeyListener { _, k, e -> if (k == android.view.KeyEvent.KEYCODE_BACK && e.action == android.view.KeyEvent.ACTION_UP) { setFocusable(false); true } else false }
            setOnFocusChangeListener { _, f -> if (!f) setFocusable(false) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { query = e?.toString().orEmpty(); restoreOpen = -1; skinView?.invalidate() }
            })
        }
        search = et
        bar.addView(et, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 放大镜（自绘）与清空按钮
        bar.addView(IconView("@search"), FrameLayout.LayoutParams(dp(28f * scale), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
        bar.addView(IconView("@clear").apply { setOnClickListener { et.setText("") } }, FrameLayout.LayoutParams(dp(28f * scale), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        return bar
    }
    /** 小图标视图（SkinIcons 自绘；@clear 画成 ×） */
    private inner class IconView(val name: String) : View(this@KxMixerService) {
        private val pnt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeCap = android.graphics.Paint.Cap.ROUND; color = 0xB3FFFFFF.toInt() }
        override fun onDraw(c: android.graphics.Canvas) {
            val r = android.graphics.RectF(0f, 0f, width.toFloat(), height.toFloat())
            if (name == "@clear") { if (query.isEmpty()) return; val d = minOf(width, height) * 0.18f; pnt.strokeWidth = d / 2.5f
                c.drawLine(r.centerX() - d, r.centerY() - d, r.centerX() + d, r.centerY() + d, pnt); c.drawLine(r.centerX() - d, r.centerY() + d, r.centerX() + d, r.centerY() - d, pnt) }
            else com.taocrypt.micmask.skin.SkinIcons.draw(c, name, r, 0xB3FFFFFF.toInt(), frac = 0.55f)
        }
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
            if (st != null && (st.kxRev != lastRev || st.kxCur != lastCur || st.kxOn != lastOn)) { lastRev = st.kxRev; lastCur = st.kxCur; lastOn = st.kxOn }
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
            val shown = r.slots.filter { q.isEmpty() || com.taocrypt.micmask.kx.KxSearch.matches(it, q) { t -> tr(t) } }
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
                if (!isFolded) s.paramDefs.forEachIndexed { i, p -> if (p.name != "保留" && p.max > p.min) pv(s, i)?.let { out += SkinView.Row.Param(it) } }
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
