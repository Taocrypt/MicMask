package com.taocrypt.micmask

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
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
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.taocrypt.micmask.inject.AccCapMode
import com.taocrypt.micmask.inject.AccCapPath
import com.taocrypt.micmask.inject.AccCapture
import com.taocrypt.micmask.inject.ConsoleMix
import com.taocrypt.micmask.inject.MixMeter
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * test14（用户 12-24）：调音台单独的悬浮窗（与 kX 悬浮面板 [KxMixerService] 互不影响，可同时开）。
 * 收起时是贴边的侧边方块（做法同 kX：只朝屏幕内侧两角圆、拖动后吸附左右边、上下避开系统栏），
 * 与 kX 区分：皮肤配色底色（默认青绿，test18 起随调音台皮肤换色，都不是深灰）+ 自绘「三根竖推子」图标（kX 是深灰底 + 横线），默认贴右边、位置分开记（cm_ball_side / cm_ball_y）。
 * 单击方块展开、长按方块关闭；展开面板：标题栏可拖动（cm_x / cm_y），两页——
 *  1. 主控：人声 / 音效·TTS / 伴奏三路通道条 + 发送 / 耳返总线（推子、电平、M 静音，双击推子复位），上方分段选「通道 / 送发送 / 送耳返」；
 *  2. 伴奏：来源（关 / 抓取 / 导入）、抓取状态与方式、导入列表（点一首切换）、⏮ 播放/暂停 ⏭、循环方式、进度、音量、对齐微调；
 *  3. 音效（test19）：音效包里导入的音效，卡片 / 列表两种视图（cm_sfx_view），点一项送麦、再点停止、长按只外放（同主变声悬浮窗），见 [ConsoleSfx]。
 * 操作都经 [MainViewModel.current]（与 kX 悬浮面板一致；App 进程不在时提示打开 App）。面板显示且亮屏时每 100 ms 轮询一次电平。
 * 纯 View 实现（不用 Compose，浮窗里不需要生命周期宿主）。
 */
class ConsoleFloatService : Service() {
    companion object {
        @Volatile var running = false; private set
        fun toggle(ctx: Context, on: Boolean) {
            runCatching { ctx.startService(Intent(ctx, ConsoleFloatService::class.java).setAction(if (on) "show" else "hide")) }.onFailure { L.w("ConsoleFloatService：${it.message}") }
        }
        /** test17：App 里换了调音台皮肤 → 在跑的悬浮窗重读并重画 */
        fun skinChanged(ctx: Context) {
            if (running) runCatching { ctx.startService(Intent(ctx, ConsoleFloatService::class.java).setAction("skin")) }
        }
        private const val HOT = 0xFFE5533D.toInt()
        private const val OK = 0xFF3DBF6E.toInt()
    }

    /**
     * test17：调音台皮肤（.mkxs，见 [com.taocrypt.micmask.skin.ConsoleSkin]）：方块底色 / 描边 / 图标（内置皮肤各不相同，都区别于 kX 的深灰）、强调色、面板底色等。
     * 当前皮肤 id 记在 Prefs cm_skin；App 内调音台卡或面板标题栏的皮肤键切换后 [applySkin] 重建面板。
     */
    private var sk = com.taocrypt.micmask.skin.ConsoleSkin.BUILTIN[0]
    private val BALL_COLOR get() = sk.ball
    private val ACCENT get() = sk.accent
    private val PANEL_BG get() = sk.panel
    private val TRACK get() = sk.track
    private val TXT get() = sk.text
    private val SUB get() = sk.sub
    private val ON_ACCENT get() = sk.onAccent
    /** test17：锁定（Prefs cm_locked）：面板标题栏与侧边方块都不能拖动，方块长按也不关闭（防误触）；控件照常可用 */
    private var locked = false
    @Volatile private var lat: FloatArray? = null
    private var latT = 0L

    private val h = Handler(Looper.getMainLooper())
    private val poll = HandlerThread("console-float-poll").apply { start() }
    private val ph = Handler(poll.looper)
    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private var root: FrameLayout? = null
    private var ball: BallView? = null
    private var panel: View? = null
    private var expanded = false
    private var page = 0
    /** 播放器卡片：悬浮窗停在伴奏页且抓取播放中时占用 PlayerHub 轮询 */
    private var hubHeld = false
    /** 主控页通道条改的是：0 通道推子、1 送发送、2 送耳返 */
    private var edit = 0
    private var ballSide = 1
    private var screenOn = true
    @Volatile private var meter: MixMeter? = null
    @Volatile private var meterAt = 0L
    private val prefs get() = Prefs.main(applicationContext)
    private val screenRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { screenOn = i?.action != Intent.ACTION_SCREEN_OFF; h.post { applyBgPlaying() } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        I18n.init(applicationContext)
        if (intent.action == "hide") { remove(); stopSelf(); return START_NOT_STICKY }
        if (intent.action == "skin") { if (root != null) applySkin(); return START_NOT_STICKY }
        if (root == null) {
            if (!FloatingPlayService.canDraw(this, "悬浮调音台")) { stopSelf(); return START_NOT_STICKY }
            add()
        }
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() { remove(); running = false; poll.quitSafely(); super.onDestroy() }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun vm(): MainViewModel? = MainViewModel.current
    private fun st(): UiState? = vm()?.state?.value
    /** test20：伴奏抓取使用须知（悬浮层对话框）：「我已了解」→ 记住并 [onOk]；取消 / 返回 = 不切换 */
    private fun capNotice(onOk: () -> Unit) {
        runCatching {
            val d = android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(AccCapNotice.title()).setMessage(AccCapNotice.text())
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("我已了解")) { _, _ -> AccCapNotice.ack(this); onOk() }
                .create()
            d.window?.setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            d.show()
        }.onFailure { L.w("伴奏抓取使用须知对话框打不开：${it.message}"); android.widget.Toast.makeText(this, tr("请先在 App 调音台里切换到「抓取播放」并确认使用须知"), android.widget.Toast.LENGTH_LONG).show() }
    }
    private fun needApp(): Boolean { if (vm() != null) return false; android.widget.Toast.makeText(this, tr("请先打开 MicMask"), android.widget.Toast.LENGTH_SHORT).show(); return true }

    private fun add() {
        wm = getSystemService(WindowManager::class.java)
        lp = WindowManager.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_SPLIT_TOUCH,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        page = ConsoleSfx.page(prefs.getInt(ConsoleSfx.PAGE_KEY, 0))
        sk = ConsoleSkins.store(applicationContext).load(prefs.getString("cm_skin", "").orEmpty())
        locked = prefs.getBoolean("cm_locked", false)
        val r = FrameLayout(this); root = r
        val b = BallView(); ball = b
        r.addView(b, FrameLayout.LayoutParams(dp(26f), dp(56f)))
        placeBall()
        wm.addView(r, lp)
        OverlayShy.listen(shyL); OverlayShy.apply(wm, r, lp)
        runCatching { registerReceiver(screenRx, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }) }
        h.post(tick)
    }
    private val shyL: () -> Unit = { if (root != null) OverlayShy.apply(wm, root, lp) }

    private fun remove() {
        if (hubHeld) { PlayerHub.release(); hubHeld = false }
        OverlayShy.unlisten(shyL)
        h.removeCallbacksAndMessages(null); ph.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenRx) }
        root?.let { runCatching { wm.removeView(it) } }
        root = null; ball = null; panel = null; bgVideo = null; bgLayer = null; releaseBg()
    }

    // ———— 侧边方块 ————
    private inner class BallView : View(this@ConsoleFloatService) {
        var pressedNow = false
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val path = android.graphics.Path(); private val rf = RectF()
        init {
            var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var longFired = false
            val longRun = Runnable { longFired = true; runCatching { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }; vm()?.setConsoleFloat(false) ?: toggle(applicationContext, false) }
            val lockedDown = { e: MotionEvent -> sx = e.rawX; sy = e.rawY; moved = false; longFired = false; pressedNow = true; invalidate() }
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (locked) lockedDown(e) else { ballAnim?.cancel(); sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false; longFired = false; pressedNow = true; invalidate()
                        h.postDelayed(longRun, android.view.ViewConfiguration.getLongPressTimeout().toLong()) }
                    MotionEvent.ACTION_MOVE -> if (locked) { if (abs(e.rawX - sx) + abs(e.rawY - sy) > dp(6f)) moved = true } else {
                        if (!moved && abs(e.rawX - sx) + abs(e.rawY - sy) > dp(6f)) { moved = true; h.removeCallbacks(longRun) }
                        if (moved) { lp.x = ox + (e.rawX - sx).toInt(); lp.y = clampBallY(oy + (e.rawY - sy).toInt()); update() }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        h.removeCallbacks(longRun); pressedNow = false; invalidate()
                        if (!longFired && !moved && e.actionMasked == MotionEvent.ACTION_UP) expand(true)
                        else if (moved && !locked) snapBall(true)
                    }
                }
                true
            }
        }
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            rf.set(0f, 0f, width.toFloat(), height.toFloat())
            val rad = 12f * d
            val rr = if (ballSide == 0) floatArrayOf(0f, 0f, rad, rad, rad, rad, 0f, 0f) else floatArrayOf(rad, rad, 0f, 0f, 0f, 0f, rad, rad)
            path.reset(); path.addRoundRect(rf, rr, android.graphics.Path.Direction.CW)
            fill.color = BALL_COLOR; c.drawPath(path, fill)
            if (pressedNow) { fill.color = 0x33FFFFFF; c.drawPath(path, fill) }
            line.strokeWidth = 1f * d; line.color = sk.ballStroke; c.drawPath(path, line)
            // 自绘图标：三根竖推子（竖线 + 不同高度的小横块），区别于 kX 方块的三道横线
            val cx = rf.centerX() + (if (ballSide == 0) 1f else -1f) * d
            line.strokeWidth = 1.6f * d; line.color = sk.ballIcon
            val top = rf.centerY() - 9f * d; val bot = rf.centerY() + 9f * d
            val knob = floatArrayOf(0.3f, 0.7f, 0.45f)
            for (k in 0..2) {
                val x = cx + (k - 1) * 5f * d
                c.drawLine(x, top, x, bot, line)
                val y = top + (bot - top) * knob[k]
                fill.color = sk.ballIcon; c.drawRoundRect(x - 2.2f * d, y - 1.5f * d, x + 2.2f * d, y + 1.5f * d, 1f * d, 1f * d, fill)
            }
        }
    }
    private var ballAnim: android.animation.ValueAnimator? = null
    private fun update() { root?.let { r -> runCatching { wm.updateViewLayout(r, lp) } } }
    private fun screen(): Pair<Int, Int> = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() } else resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    private fun barInsets(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val i = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            return i.top to i.bottom
        }
        return dp(24f) to dp(48f)
    }
    private fun clampBallY(y: Int): Int { val (_, sh) = screen(); val (t, b) = barInsets(); return y.coerceIn(t, maxOf(t, sh - b - dp(56f))) }
    private fun placeBall() {
        ballSide = prefs.getInt("cm_ball_side", 1).coerceIn(0, 1)
        val (sw, _) = screen()
        lp.x = if (ballSide == 0) 0 else sw - dp(26f)
        lp.y = clampBallY(prefs.getInt("cm_ball_y", dp(360f)))
        ball?.invalidate()
    }
    private fun snapBall(anim: Boolean) {
        val (sw, _) = screen(); val w = dp(26f)
        val side = if (lp.x + w / 2 < sw / 2) 0 else 1
        val tx = if (side == 0) 0 else sw - w
        val ty = clampBallY(lp.y)
        if (side != ballSide) { ballSide = side; ball?.invalidate() }
        val save = { prefs.edit().putInt("cm_ball_side", ballSide).putInt("cm_ball_y", lp.y).apply() }
        ballAnim?.cancel()
        if (!anim || tx == lp.x) { lp.x = tx; lp.y = ty; update(); save(); return }
        val x0 = lp.x; val y0 = lp.y
        ballAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { va -> val f = va.animatedValue as Float; lp.x = (x0 + (tx - x0) * f).toInt(); lp.y = (y0 + (ty - y0) * f).toInt(); update() }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { save() } })
            start()
        }
    }

    // ———— 面板 ————
    private fun expand(on: Boolean) {
        val r = root ?: return
        if (on == expanded) return
        expanded = on
        panel?.let { r.removeView(it) }; panel = null
        if (on) {
            ball?.visibility = View.GONE
            val p = buildPanel(); panel = p
            r.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            lp.x = prefs.getInt("cm_x", dp(12f)); lp.y = prefs.getInt("cm_y", dp(200f)); update()
            applyBgPlaying()
            r.post { val (sw, sh) = screen(); val nx = lp.x.coerceIn(0, maxOf(0, sw - r.width)); val ny = lp.y.coerceIn(0, maxOf(0, sh - r.height)); if (nx != lp.x || ny != lp.y) { lp.x = nx; lp.y = ny; update() } }
        } else {
            bgVideo = null; bgLayer = null; bgImg?.setPlaying(false)
            ball?.visibility = View.VISIBLE
            placeBall(); update()
        }
    }

    private val refreshers = ArrayList<() -> Unit>()
    private fun tv(text: String, size: Float = 12f, color: Int = TXT, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun chip(text: String, onClick: () -> Unit) = tv(text, 12f).apply {
        gravity = Gravity.CENTER; setPadding(dp(9f), dp(4f), dp(9f), dp(4f)); setOnClickListener { onClick() }
        background = GradientDrawable().apply { cornerRadius = dp(8f).toFloat(); setColor(TRACK) }
    }
    private fun setChipOn(v: TextView, on: Boolean) { (v.background as? GradientDrawable)?.setColor(if (on) ACCENT else TRACK); v.setTextColor(if (on) ON_ACCENT else TXT) }

    // ———— test19：面板背景（纯色 / 图片 / 动图 / MP4） ————
    /** 当前皮肤背景图解码结果（按皮肤 id 缓存，展开 / 收起不重解）；视频背景每次建面板新建 [SkinVideo] */
    private var bgImg: com.taocrypt.micmask.skin.SkinImage? = null
    private var bgImgKey = ""
    private var bgVideo: com.taocrypt.micmask.skin.SkinVideo? = null
    private var bgLayer: View? = null
    private fun bgKey() = if (sk.hasBg) "${sk.id}|${sk.bgName}|${sk.bgData!!.size}" else ""
    private fun lowPower() = prefs.getBoolean("skin_lowpower", false)
    private fun isMp4() = sk.bgName?.lowercase()?.endsWith(".mp4") == true
    /** 动态背景只在面板展开且亮屏时播放，收起 / 灭屏暂停（省电） */
    private fun applyBgPlaying() {
        val on = expanded && screenOn && panel != null
        bgVideo?.setPlaying(on); bgImg?.setPlaying(on)
    }
    private fun releaseBg() { bgImg?.release(); bgImg = null; bgImgKey = "" }
    private fun ensureBgImage() {
        val key = bgKey()
        if (!sk.hasBg || isMp4()) { if (bgImgKey != "") releaseBg(); return }
        if (key == bgImgKey) return
        releaseBg(); bgImgKey = key
        val data = sk.bgData!!; val name = sk.bgName!!; val lp0 = lowPower()
        ph.post {
            val img = com.taocrypt.micmask.skin.SkinImage.decode(data, "img/$name", 30, lp0)
            h.post {
                if (bgImgKey != key) { img?.release(); return@post }
                bgImg = img; img?.onFrame = { bgLayer?.invalidate() }
                bgLayer?.invalidate(); applyBgPlaying()
            }
        }
    }
    /** 背景层：图片按 cover 裁切 + 不透明度，最后盖暗化（视频时只画暗化，视频在下面一层）；不参与面板测量 */
    private inner class ConsoleBgLayer : com.taocrypt.micmask.skin.SkinBgFrame.BgLayer(this@ConsoleFloatService) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF()
        override fun onDraw(c: Canvas) {
            val img = bgImg
            if (img != null && !isMp4() && img.w > 0 && img.h > 0) {
                val r = com.taocrypt.micmask.skin.SkinGeom.fit(width.toFloat(), height.toFloat(), img.w.toFloat(), img.h.toFloat(), "cover")
                dst.set(r[0], r[1], r[2], r[3]); p.alpha = (sk.bgOpacity.coerceIn(0f, 1f) * 255).toInt()
                c.save(); c.clipRect(0f, 0f, width.toFloat(), height.toFloat()); img.draw(c, dst, p); c.restore()
            }
            if (sk.bgDim > 0.001f) c.drawColor(((sk.bgDim.coerceIn(0f, 1f) * 255).toInt() shl 24))
        }
    }

    /** 面板 = [SkinBgFrame]（底色 + 背景层 + 内容）；面板大小只由内容决定，背景（含 MP4）不会撑高面板 */
    private fun buildPanel(): View {
        val content = buildContent()
        val pn = com.taocrypt.micmask.skin.SkinBgFrame(this)
        val rad = dp(sk.radius).toFloat()
        bgVideo = null; bgLayer = null
        if (sk.hasBg) {
            pn.background = GradientDrawable().apply { cornerRadius = rad; setColor(PANEL_BG) }
            pn.outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, rad) } }
            pn.clipToOutline = true
            if (isMp4()) runCatching {
                val f = java.io.File(java.io.File(cacheDir, "console_bg").apply { mkdirs() }, sk.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".mp4")
                if (!f.isFile || f.length() != sk.bgData!!.size.toLong()) f.writeBytes(sk.bgData!!)
                val v = com.taocrypt.micmask.skin.SkinVideo(this, f, 30, lowPower(), "cover")
                v.alpha = sk.bgOpacity.coerceIn(0f, 1f)
                bgVideo = v; pn.addBg(v)
            }.onFailure { L.w("调音台视频背景失败：${it.message}") }
            val layer = ConsoleBgLayer(); bgLayer = layer; pn.addBg(layer)
            ensureBgImage()
            // 有背景时内容层只画描边（底色在最下面，图片在中间）
            content.background = GradientDrawable().apply { cornerRadius = rad; setColor(0); setStroke(dp(1f), sk.stroke) }
        } else releaseBg()
        // test21：内容外包一层 PopHost，长按回荡 / 闪避键弹出的小浮层叠在内容上（同一面板、同一 Window）
        val host = PopHost(); host.addView(content)
        popLayer?.let { host.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        pn.addView(host, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return pn
    }

    private fun buildContent(): View {
        refreshers.clear()
        buildPop()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(sk.radius).toFloat(); setColor(PANEL_BG); setStroke(dp(1f), sk.stroke) }
            setPadding(dp(10f), dp(8f), dp(10f), dp(10f))
        }
        // 标题栏：拖动移动面板；两页分段；收起
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = tv(tr("调音台"), 14f, TXT, bold = true)
        val pMain = chip(tr("主控")) { setPage(0) }
        val pAcc = chip(tr("伴奏")) { setPage(1) }
        val pSfx = chip(tr("音效")) { setPage(ConsoleSfx.PAGE_SFX) }
        for (c in listOf(pMain, pAcc, pSfx)) c.setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
        val min = chip("—") { expand(false) }
        // test17：锁定（防拖动 / 防误触，状态持久化）与皮肤（点一下换下一套）
        val lockB = HeadIcon("@lock", tr("锁定位置")) { setLocked(!locked) }
        val skinB = HeadIcon("@skin", tr("切换皮肤")) { nextSkin() }
        head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(lockB, LinearLayout.LayoutParams(dp(28f), dp(26f)).apply { leftMargin = dp(4f) })
        head.addView(skinB, LinearLayout.LayoutParams(dp(28f), dp(26f)).apply { leftMargin = dp(2f) })
        head.addView(pMain, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6f) })
        head.addView(pAcc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4f) })
        head.addView(pSfx, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4f) })
        head.addView(min, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) })
        dragBy(head)
        col.addView(head)
        val status = tv("", 11f, SUB).apply { setPadding(0, dp(4f), 0, dp(4f)) }
        col.addView(status)
        val body = FrameLayout(this)
        val main = mainPage(); val acc = accPage(); val sfx = sfxPage()
        body.addView(main); body.addView(acc); body.addView(sfx)
        col.addView(body, LinearLayout.LayoutParams(dp(292f), ViewGroup.LayoutParams.WRAP_CONTENT))
        val showPage = {
            main.visibility = if (page == 0) View.VISIBLE else View.GONE
            acc.visibility = if (page == 1) View.VISIBLE else View.GONE
            sfx.visibility = if (page == ConsoleSfx.PAGE_SFX) View.VISIBLE else View.GONE
            setChipOn(pMain, page == 0); setChipOn(pAcc, page == 1); setChipOn(pSfx, page == ConsoleSfx.PAGE_SFX)
        }
        pageApply = showPage; showPage()
        refreshers += {
            val s = st(); val mt = meter
            lockB.on = locked; lockB.invalidate()
            status.text = when {
                s == null -> tr("请先打开 MicMask")
                !s.liveOn -> tr("开始变声后生效；设置会保存")
                mt == null -> com.taocrypt.micmask.ConsoleQuick.meterNullText()
                else -> ConsoleQuick.infoLine(s, lat, mt)   // test17：模式 · 链路延迟 · 伴奏延后
            }
        }
        return col
    }
    private var pageApply: () -> Unit = {}
    private fun setLocked(v: Boolean) {
        locked = v; prefs.edit().putBoolean("cm_locked", v).apply()
        android.widget.Toast.makeText(this, if (v) tr("已锁定：面板和侧边方块不能拖动") else tr("已解锁"), android.widget.Toast.LENGTH_SHORT).show()
        refreshNow()
    }
    private fun nextSkin() {
        val all = ConsoleSkins.store(applicationContext).list()
        val i = all.indexOfFirst { it.id == sk.id }
        val n = all[(i + 1).mod(all.size)]
        prefs.edit().putString("cm_skin", if (n.id == com.taocrypt.micmask.skin.ConsoleSkin.DEFAULT_ID) "" else n.id).apply()
        applySkin()
        android.widget.Toast.makeText(this, tr("皮肤：{0}", ConsoleSkins.label(n)), android.widget.Toast.LENGTH_SHORT).show()
    }
    /** 重读当前皮肤并重画（方块 + 面板）；test18：方块底色 / 描边 / 图标都取皮肤，收起状态下也立即重绘 */
    private fun applySkin() {
        sk = ConsoleSkins.store(applicationContext).load(prefs.getString("cm_skin", "").orEmpty())
        ball?.let { it.invalidate(); if (!expanded) update() }
        val r = root ?: return
        if (expanded) { panel?.let { r.removeView(it) }; val p = buildPanel(); panel = p; r.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)); refreshNow(); applyBgPlaying() }
        else if (!sk.hasBg) releaseBg()
    }

    /** test17：标题栏小图标键（锁头复用 kX 皮肤的矢量图标 @lock；@skin = 自绘调色板） */
    private inner class HeadIcon(val name: String, desc: String, val onTap: () -> Unit) : View(this@ConsoleFloatService) {
        var on = false
        private val pt = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rf = RectF()
        init { contentDescription = desc; isClickable = true; setOnClickListener { onTap() } }
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            rf.set(0f, 0f, width.toFloat(), height.toFloat())
            pt.style = Paint.Style.FILL; pt.color = if (on) ACCENT else TRACK
            c.drawRoundRect(rf, 8f * d, 8f * d, pt)
            val fg = if (on) ON_ACCENT else TXT
            if (name == "@skin") {
                // 调色板：外圈 + 三个色点（强调色 / 方块色 / 文字色）
                pt.style = Paint.Style.STROKE; pt.strokeWidth = 1.4f * d; pt.color = fg
                val cx = rf.centerX(); val cy = rf.centerY(); val r = minOf(rf.width(), rf.height()) * 0.3f
                c.drawCircle(cx, cy, r, pt)
                pt.style = Paint.Style.FILL
                val dots = intArrayOf(ACCENT or 0xFF000000.toInt(), BALL_COLOR or 0xFF000000.toInt(), fg)
                for (k in 0..2) { val a = Math.toRadians(-90.0 + k * 120.0); pt.color = dots[k]; c.drawCircle(cx + (r * 0.5f * Math.cos(a)).toFloat(), cy + (r * 0.5f * Math.sin(a)).toFloat(), 1.8f * d, pt) }
            } else com.taocrypt.micmask.skin.SkinIcons.draw(c, name, rf, fg, on, 0.62f)
        }
    }
    private fun setPage(p: Int) { hidePop(); page = ConsoleSfx.page(p); prefs.edit().putInt(ConsoleSfx.PAGE_KEY, page).apply(); pageApply(); refreshNow() }

    private fun dragBy(v: View) {
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> if (!locked) {
                    if (!moved && abs(e.rawX - sx) + abs(e.rawY - sy) > dp(6f)) moved = true
                    if (moved) { val (sw, sh) = screen(); lp.x = (ox + (e.rawX - sx).toInt()).coerceIn(-dp(200f), sw - dp(60f)); lp.y = (oy + (e.rawY - sy).toInt()).coerceIn(0, sh - dp(60f)); update() }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (moved) prefs.edit().putInt("cm_x", lp.x).putInt("cm_y", lp.y).apply()
            }
            true
        }
    }

    // ———— test21：快捷键长按弹出的小浮层（回荡 / 说话闪避的调节项） ————
    /** 只按内容量大小；浮层（第 2 个起的子视图）按内容大小 EXACTLY 重量，不撑大面板 */
    private inner class PopHost : FrameLayout(this@ConsoleFloatService) {
        override fun onMeasure(ws: Int, hs: Int) {
            val c = getChildAt(0) ?: return super.onMeasure(ws, hs)
            measureChild(c, ws, hs)
            val w = View.resolveSize(c.measuredWidth, ws); val hh = View.resolveSize(c.measuredHeight, hs)
            setMeasuredDimension(w, hh)
            for (i in 1 until childCount) { val v = getChildAt(i); if (v.visibility != View.GONE)
                v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY)) }
        }
    }
    /** 浮层：半透明遮罩（点它 = 关闭）+ 卡片（皮肤配色）；[popSecs] 每种一块，按 [popKind] 只显示一块 */
    private var popLayer: FrameLayout? = null
    private var popCard: LinearLayout? = null
    private var popTitle: TextView? = null
    private val popSecs = HashMap<Int, View>()
    private val popTitles = HashMap<Int, String>()
    /** 浮层里可滚动的块（如播放列表）：显示时按面板可用高度收矮，[popScrollMax] = 原定高度 */
    private val popScrolls = HashMap<Int, View>()
    private val popScrollMax = HashMap<Int, Int>()
    /** 长按能开 / 关浮层的快捷键：落在它们上面的触摸穿过遮罩交给按键本身（再次长按关闭、点按照常开关） */
    private val popAnchors = ArrayList<View>()
    private var popKind = -1
    /** 浮层：伴奏页播放列表（与快捷键 id 不冲突） */
    private val POP_QUEUE = 1001
    private var popAnchorOf: (Int) -> View? = { null }
    private fun buildPop() {
        popSecs.clear(); popTitles.clear(); popAnchors.clear(); popScrolls.clear(); popScrollMax.clear(); popKind = -1
        val layer = FrameLayout(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply { cornerRadius = dp(sk.radius).toFloat(); setColor(0x40000000) }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true
            background = GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(PANEL_BG or 0xFF000000.toInt()); setStroke(dp(1f), ACCENT) }
            setPadding(dp(8f), dp(6f), dp(8f), dp(8f)); elevation = dp(6f).toFloat()
        }
        val title = tv("", 12f, ACCENT, bold = true).apply { setPadding(dp(2f), 0, 0, dp(4f)) }
        card.addView(title)
        layer.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { leftMargin = dp(8f); rightMargin = dp(8f) })
        val loc = IntArray(2)
        fun inside(v: View, e: MotionEvent): Boolean { v.getLocationOnScreen(loc); return e.rawX >= loc[0] && e.rawX < loc[0] + v.width && e.rawY >= loc[1] && e.rawY < loc[1] + v.height }
        layer.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                if (popAnchors.any { it.isShown && inside(it, e) }) return@setOnTouchListener false
                hidePop()
            }
            true
        }
        popLayer = layer; popCard = card; popTitle = title
    }
    /** 往浮层里加一块（[kind] 与快捷键 id 对应） */
    private fun addPopSec(kind: Int, title: String, sec: View) {
        sec.visibility = View.GONE; popSecs[kind] = sec; popTitles[kind] = title
        popCard?.addView(sec, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    /** 长按快捷键：同一个再长按 = 关，另一个 = 换成它那块 */
    private fun togglePop(kind: Int) { if (popKind == kind) hidePop() else showPop(kind) }
    private fun showPop(kind: Int) {
        val layer = popLayer ?: return; val card = popCard ?: return
        popKind = kind
        popSecs.forEach { (k, v) -> v.visibility = if (k == kind) View.VISIBLE else View.GONE }
        popTitle?.text = popTitles[kind].orEmpty()
        // 卡片放在触发键下方；放不下就上移，底边与面板底至少留面板内边距（与各页内容到面板底的距离一致，且避开圆角）；
        // 先按面板宽度量出卡片高度再定位（不靠 post 之后读旧位置）；播放列表这类可滚动的块再按可用高度收矮
        val a = popAnchorOf(kind)
        val host = layer.parent as? View
        if (a != null && host != null && host.height > 0) {
            val lpC = card.layoutParams as FrameLayout.LayoutParams
            val padB = maxOf(dp(10f), dp(sk.radius) / 2)
            val avail = host.height - padB - dp(4f)
            val wSpec = View.MeasureSpec.makeMeasureSpec((host.width - lpC.leftMargin - lpC.rightMargin).coerceAtLeast(0), View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            popScrolls[kind]?.let { sc -> (sc.layoutParams as? LinearLayout.LayoutParams)?.height = popScrollMax[kind] ?: dp(200f) }
            card.measure(wSpec, hSpec)
            popScrolls[kind]?.let { sc ->
                val over = card.measuredHeight - avail
                val lpS = sc.layoutParams as? LinearLayout.LayoutParams
                if (over > 0 && lpS != null) { lpS.height = (lpS.height - over).coerceAtLeast(dp(60f)); card.measure(wSpec, hSpec) }
            }
            val la = IntArray(2); val lh = IntArray(2); a.getLocationOnScreen(la); host.getLocationOnScreen(lh)
            val want = la[1] - lh[1] + a.height + dp(4f)
            lpC.topMargin = want.coerceAtMost(host.height - padB - card.measuredHeight).coerceAtLeast(dp(4f))
            card.requestLayout()
        }
        layer.visibility = View.VISIBLE
        refreshNow()
    }
    private fun hidePop() { popKind = -1; popLayer?.visibility = View.GONE }

    /** 第一页：通道条 */
    private fun mainPage(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // test17：快捷开关（虚拟声卡 / 耳返 / 降噪 / 回荡 / 闪避；test20 去掉「音效包」跳转键），与 App 内调音台卡同一套（ConsoleQuick）
        val quick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val qs = HashMap<Int, TextView>()
        for (it in ConsoleQuick.items(st() ?: UiState())) {
            val c = chip(it.label) { val v = vm(); if (v == null) needApp() else { ConsoleQuick.toggle(v, it.id, fromFloat = true); h.postDelayed({ refreshNow() }, 60) } }
            c.textSize = 11f; c.setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
            qs[it.id] = c
            // test21：回荡 / 闪避键长按弹出 / 关闭调节浮层（锁定只管拖动，这里照常可长按）
            if (it.id == ConsoleQuick.Q_REV || it.id == ConsoleQuick.Q_DUCK) {
                popAnchors += c
                c.setOnLongClickListener { _ -> runCatching { c.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }; togglePop(it.id); true }
            }
            quick.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (quick.childCount > 0) leftMargin = dp(4f) })
        }
        col.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(quick) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6f) })
        refreshers += { val s = st(); if (s != null) for (it in ConsoleQuick.items(s)) qs[it.id]?.let { v -> setChipOn(v, it.on) } }
        popAnchorOf = { k -> qs[k] }
        // test19：「回荡程度」（0–100 %，同 App 卡；− / + 每次 5 %，点数值回默认 50 %）；test20：下面一行选作用位置
        // test21：这些不再常驻面板，放进长按回荡键弹出的浮层（关着也能调，下次打开用）
        val echoSec = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val echoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8f), 0, dp(6f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor((TRACK and 0xFFFFFF) or (((TRACK ushr 24) / 2) shl 24)) } }
        val echoV = tv("", 11f, TXT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val setEcho = { a: Float -> val v = vm(); if (v == null) needApp() else { ConsoleQuick.setEchoAmt(v, a); echoV.text = "${ConsoleEcho.pct(a)}%" } }
        val echoBar = ThinBar(dp(2.5f).toFloat(), dp(5f).toFloat(), 100) { p, _ -> setEcho(p / 100f) }
        fun echoStep(t: String, k: Int) = tv(t, 12f, TXT).apply { gravity = Gravity.CENTER
            setOnClickListener { val a = ConsoleEcho.step(echoBar.value / 100f, k); echoBar.value = ConsoleEcho.pct(a); setEcho(a) }
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TRACK) } }
        echoV.setOnClickListener { echoBar.value = ConsoleEcho.pct(ConsoleEcho.DEFAULT); setEcho(ConsoleEcho.DEFAULT) }
        echoRow.addView(tv(tr("回荡程度"), 11f), LinearLayout.LayoutParams(dp(58f), ViewGroup.LayoutParams.WRAP_CONTENT))
        echoRow.addView(echoStep("−", -1), LinearLayout.LayoutParams(dp(20f), dp(20f)))
        echoRow.addView(echoBar, LinearLayout.LayoutParams(0, dp(26f), 1f).apply { leftMargin = dp(2f); rightMargin = dp(2f) })
        echoRow.addView(echoStep("+", 1), LinearLayout.LayoutParams(dp(20f), dp(20f)))
        echoRow.addView(echoV, LinearLayout.LayoutParams(dp(40f), ViewGroup.LayoutParams.WRAP_CONTENT))
        echoSec.addView(echoRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4f) })
        // test20：回荡作用位置（紧凑分段：效果链后 / kX 后 / JamesDSP 后 / 混音后）+ 混音后时「耳返也加」
        val posRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val posChips = ConsoleQuick.echoPosLabels().mapIndexed { i, t ->
            chip(t) { val v = vm(); if (v == null) needApp() else { ConsoleQuick.setEchoPos(v, i); h.postDelayed({ refreshNow() }, 60) } }.also { c ->
                // test21：按文字长度自适应宽度（wrap_content + 内边距），不等宽
                c.textSize = 10f; c.setPadding(dp(7f), dp(3f), dp(7f), dp(3f))
                posRow.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) leftMargin = dp(3f) })
            }
        }
        val monChip = chip(tr("耳返也加")) { val v = vm(); val s = st(); if (v == null || s == null) needApp() else { ConsoleQuick.setEchoMon(v, !ConsoleQuick.echoMon(s)); h.postDelayed({ refreshNow() }, 60) } }
            .apply { textSize = 10f; setPadding(dp(5f), dp(3f), dp(5f), dp(3f)) }
        posRow.addView(monChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4f) })
        // 选项不等宽后总宽可能超出浮层：放进横向滚动（窄屏 / 英文时可左右滑）
        echoSec.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(posRow) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        echoSec.addView(tv(tr("再次长按按键或点浮层外关闭"), 10f, SUB).apply { setPadding(dp(2f), dp(5f), 0, 0) })
        addPopSec(ConsoleQuick.Q_REV, tr("回荡"), echoSec)
        // test21：说话闪避的压低量（-3 … -30 dB，默认 -12，同 App 卡；滑块往右 = 压得更多，− / + 每次 1 dB，点数值回默认），放进长按闪避键弹出的浮层
        val dLo = com.taocrypt.micmask.inject.Ducker.DEPTH_MIN; val dHi = com.taocrypt.micmask.inject.Ducker.DEPTH_MAX; val dDef = com.taocrypt.micmask.inject.Ducker.DEPTH_DEFAULT
        val duckSec = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val duckRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8f), 0, dp(6f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor((TRACK and 0xFFFFFF) or (((TRACK ushr 24) / 2) shl 24)) } }
        val duckV = tv("", 11f, TXT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val setDuck = { d: Float -> val v = vm(); if (v == null) needApp() else { val x = d.coerceIn(dLo, dHi).roundToInt().toFloat(); v.setMix(ConsoleMix.P_DUCK_DB, x); duckV.text = "${x.roundToInt()} dB" } }
        val duckBar = ThinBar(dp(2.5f).toFloat(), dp(5f).toFloat(), (dHi - dLo).roundToInt()) { p, _ -> setDuck(dHi - p) }
        fun duckStep(t: String, k: Int) = tv(t, 12f, TXT).apply { gravity = Gravity.CENTER
            setOnClickListener { duckBar.value = duckBar.value + k; setDuck(dHi - duckBar.value) }
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TRACK) } }
        duckV.setOnClickListener { duckBar.value = (dHi - dDef).roundToInt(); setDuck(dDef) }
        duckRow.addView(tv(tr("压低"), 11f), LinearLayout.LayoutParams(dp(58f), ViewGroup.LayoutParams.WRAP_CONTENT))
        duckRow.addView(duckStep("−", -1), LinearLayout.LayoutParams(dp(20f), dp(20f)))
        duckRow.addView(duckBar, LinearLayout.LayoutParams(0, dp(26f), 1f).apply { leftMargin = dp(2f); rightMargin = dp(2f) })
        duckRow.addView(duckStep("+", 1), LinearLayout.LayoutParams(dp(20f), dp(20f)))
        duckRow.addView(duckV, LinearLayout.LayoutParams(dp(48f), ViewGroup.LayoutParams.WRAP_CONTENT))
        duckSec.addView(duckRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        duckSec.addView(tv(tr("说话时自动压低伴奏，停下约半秒后慢慢恢复"), 10f, SUB).apply { setSingleLine(false); maxLines = 2; setPadding(dp(2f), dp(5f), 0, 0) })
        duckSec.addView(tv(tr("再次长按按键或点浮层外关闭"), 10f, SUB).apply { setPadding(dp(2f), dp(3f), 0, 0) })
        addPopSec(ConsoleQuick.Q_DUCK, tr("说话闪避"), duckSec)
        refreshers += {
            val s = st()
            if (popKind == ConsoleQuick.Q_DUCK && s != null && !duckBar.dragging) {
                val d = s.mix.getOrElse(ConsoleMix.P_DUCK_DB) { dDef }.coerceIn(dLo, dHi)
                duckBar.value = (dHi - d).roundToInt(); duckV.text = "${d.roundToInt()} dB"
            }
        }
        refreshers += {
            val s = st(); val v = vm()
            val on = popKind == ConsoleQuick.Q_REV && s != null && v != null
            if (on && !echoBar.dragging) { val a = ConsoleQuick.echoAmt(v!!); echoBar.value = ConsoleEcho.pct(a); echoV.text = "${ConsoleEcho.pct(a)}%" }
            if (on) { val p = ConsoleQuick.echoPos(s!!); posChips.forEachIndexed { i, c -> setChipOn(c, i == p) }
                monChip.visibility = if (p == com.taocrypt.micmask.inject.EchoRack.POS_BUS) View.VISIBLE else View.GONE; setChipOn(monChip, ConsoleQuick.echoMon(s)) }
        }
        val seg = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val segs = listOf(tr("通道"), tr("送发送"), tr("送耳返")).mapIndexed { i, t -> chip(t) { edit = i; refreshNow() }.also { seg.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(4f) }) } }
        col.addView(seg)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6f), 0, 0) }
        val names = listOf(tr("人声"), tr("音效"), tr("伴奏"), tr("发送"), tr("耳返"))
        for (k in 0 until 5) {
            val strip = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            val name = tv(names[k], 11f).apply { gravity = Gravity.CENTER }
            val fader = FaderView()
            val value = tv("", 10f, SUB).apply { gravity = Gravity.CENTER }
            // 通道 M = 通道静音（O_MUTE）；发送 / 耳返的 M = 总线静音（P_SEND_MUTE / P_MON_MUTE，推子位置保留）
            val muteIdx = if (k < 3) ConsoleMix.idx(k, ConsoleMix.O_MUTE) else if (k == 3) ConsoleMix.P_SEND_MUTE else ConsoleMix.P_MON_MUTE
            val mute: TextView? = chip("M") { val s = st() ?: return@chip; vm()?.setMix(muteIdx, if (s.mix.getOrElse(muteIdx) { 0f } > 0.5f) 0f else 1f); refreshNow() }
            fun param(): Int = if (k < 3) ConsoleMix.idx(k, when (edit) { 1 -> ConsoleMix.O_SEND; 2 -> ConsoleMix.O_MON; else -> ConsoleMix.O_FADER }) else if (k == 3) ConsoleMix.P_SEND_MASTER else ConsoleMix.P_MON_MASTER
            fader.onDb = { db -> if (!needApp()) { vm()?.setMix(param(), db); value.text = dbLabel(db) } }
            strip.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            strip.addView(fader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(128f)))
            strip.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (mute != null) strip.addView(mute, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2f) })
            else strip.addView(View(this), LinearLayout.LayoutParams(1, dp(24f)))
            row.addView(strip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (k == 3) leftMargin = dp(6f) })
            refreshers += {
                val s = st()
                if (s != null && !fader.dragging) { val db = s.mix.getOrElse(param()) { 0f }; fader.db = db; value.text = dbLabel(db) }
                fader.peak = meter?.peaks?.getOrNull(k) ?: 0f; fader.invalidate()
                if (mute != null && s != null) { val on = s.mix.getOrElse(muteIdx) { 0f } > 0.5f; (mute.background as? GradientDrawable)?.setColor(if (on) HOT else TRACK) }
            }
        }
        col.addView(row)
        val hint = tv("", 10f, SUB).apply { setPadding(0, dp(4f), 0, 0); setSingleLine(false); maxLines = 2 }
        col.addView(hint)
        refreshers += {
            segs.forEachIndexed { i, v -> setChipOn(v, i == edit) }
            hint.text = when (edit) { 1 -> tr("正在调：各通道送进「发送」总线的电平（对方听到）"); 2 -> tr("正在调：各通道送进「耳返」总线的电平（本机耳机）"); else -> tr("正在调：通道推子（同时作用于两条总线）。M = 静音（发送 / 耳返的 M 只静那条总线，推子位置保留），双击推子复位") }
        }
        return col
    }

    /** 第二页：伴奏 */
    private fun accPage(): View {
        val sv = ScrollView(this)
        // 底部留 6dp：滚到底时最后一块（播放模式 / 播放列表、音量 / 微调）不贴面板底边
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(6f)) }
        sv.addView(col)
        val srcRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val srcs = listOf(tr("关"), tr("抓取播放"), tr("导入文件")).mapIndexed { i, t ->
            chip(t) { if (!needApp()) {
                val go = { if (i == 1 && st()?.accSrc != 1) android.widget.Toast.makeText(this, tr("请佩戴耳机：外放的伴奏会被麦克风再录一次。"), android.widget.Toast.LENGTH_SHORT).show(); vm()?.setAccSrc(i); refreshNow() }
                // test20：第一次切到「抓取」先确认伴奏抓取使用须知（悬浮窗上的系统对话框；取消不切换）
                if (i == 1 && st()?.accSrc != 1 && !AccCapNotice.acked(this)) capNotice { go() } else go()
            } }
                .also { srcRow.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(4f) }) }
        }
        col.addView(srcRow)
        val info = tv("", 11f, SUB).apply { setSingleLine(false); maxLines = 3; setPadding(0, dp(6f), 0, dp(4f)) }
        col.addView(info)
        // 精简播放器：抓取播放与导入文件共用同一套控件（与 App 声卡页播放器卡片同一逻辑）：
        // 小封面 + 歌名 · 歌手；三句歌词（上一句 / 当前句 / 下一句）；进度条；上一首 / 播放暂停 / 下一首；「播放模式」「播放列表」
        val mini = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(2f), 0, dp(2f)) }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val cover = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; clipToOutline = true
            background = GradientDrawable().apply { cornerRadius = dp(6f).toFloat(); setColor(TRACK) } }
        val miniT = tv("", 12f, TXT).apply { setSingleLine(false); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        head.addView(cover, LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { rightMargin = dp(8f) })
        head.addView(miniT, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mini.addView(head)
        val strip = LyricStrip()
        mini.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
        val progRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(2f), 0, dp(2f)) }
        val posT = tv("0:00", 10f, SUB); val lenT = tv("0:00", 10f, SUB)
        var seekLen = 1
        var seekCap = false
        val prog = ThinBar(dp(2f).toFloat(), dp(3f).toFloat(), 1000) { p, done -> if (done) {
            if (seekCap) PlayerHub.ctl(com.taocrypt.micmask.inject.MediaCmd.SEEK, p.toLong() * seekLen / 1000) else vm()?.accCtl(3, p / 1000f * seekLen) } }
        progRow.addView(posT); progRow.addView(prog, LinearLayout.LayoutParams(0, dp(18f), 1f).apply { leftMargin = dp(6f); rightMargin = dp(6f) }); progRow.addView(lenT)
        mini.addView(progRow)
        // 三键：三等分，每格居中（与 App 卡片一致）
        var capMode = false
        val ctl = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(2f), 0, dp(4f)) }
        val prev = IconBtn(com.taocrypt.micmask.ui2.AccIcons.PREV, tr("上一首"), dp(28f)) { if (capMode) PlayerHub.ctl(com.taocrypt.micmask.inject.MediaCmd.PREV) else vm()?.stepAcc(-1); refreshNow() }
        val play = IconBtn(com.taocrypt.micmask.ui2.AccIcons.PLAY, tr("播放"), dp(32f)) {
            if (capMode) PlayerHub.ctl(com.taocrypt.micmask.inject.MediaCmd.TOGGLE) else { val v = vm() ?: return@IconBtn; v.accCtl(if (v.accPlay(meter)?.playing == true) 2 else 1) }; refreshNow() }
        val next = IconBtn(com.taocrypt.micmask.ui2.AccIcons.NEXT, tr("下一首"), dp(28f)) { if (capMode) PlayerHub.ctl(com.taocrypt.micmask.inject.MediaCmd.NEXT) else vm()?.stepAcc(1); refreshNow() }
        for (v in listOf(prev, play, next)) ctl.addView(FrameLayout(this).apply { addView(v, FrameLayout.LayoutParams(v.sz, v.sz, Gravity.CENTER)) },
            LinearLayout.LayoutParams(0, maxOf(v.sz, dp(32f)), 1f))
        mini.addView(ctl)
        // 播放模式 / 播放列表：两等分，左右边界与三键行相同
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val modeB = IconChip { if (capMode) PlayerHub.cycleMode() else { val s = st() ?: return@IconChip; vm()?.setAccLoopMode(PlayMode.nextAcc(s.accLoopMode)) }; refreshNow() }
        val listB = IconChip { togglePop(POP_QUEUE) }
        btnRow.addView(modeB, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(listB, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6f) })
        mini.addView(btnRow)
        col.addView(mini)
        // 播放列表浮层（悬浮窗自己的浮层，不依赖 Activity 的底部弹窗）：当前曲目高亮并滚到它，点一项切过去并收起
        val qScroll = ScrollView(this)
        val qList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        qScroll.addView(qList)
        addPopSec(POP_QUEUE, tr("播放列表"), qScroll)
        (qScroll.layoutParams as? LinearLayout.LayoutParams)?.height = dp(200f)
        popScrolls[POP_QUEUE] = qScroll; popScrollMax[POP_QUEUE] = dp(200f)
        val anchorPrev = popAnchorOf
        popAnchorOf = { k -> if (k == POP_QUEUE) listB else anchorPrev(k) }
        var qSig = ""
        var qCurRow: View? = null
        fun fillQueue(items: List<Triple<Long, String, String>>, cur: Long, onPick: (Long) -> Unit) {
            val sig = items.joinToString("\u0001") { "${it.first}|${it.second}" } + "|" + cur
            if (sig == qSig) return
            qSig = sig; qList.removeAllViews(); qCurRow = null
            items.forEachIndexed { i, (id, t, sub) ->
                val on = id == cur
                val row = tv("${i + 1}. " + t.ifBlank { tr("未知曲目") } + if (sub.isNotBlank()) "  ·  $sub" else "", 12f, if (on) ACCENT else TXT, bold = on).apply {
                    setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
                    setOnClickListener { if (!on) onPick(id); hidePop(); refreshNow() }
                    if (on) background = GradientDrawable().apply { cornerRadius = dp(6f).toFloat(); setColor((ACCENT and 0xFFFFFF) or 0x26000000) }
                }
                qList.addView(row)
                if (on) qCurRow = row
            }
            qScroll.post { qCurRow?.let { r -> qScroll.scrollTo(0, (r.top - dp(48f)).coerceAtLeast(0)) } }
        }
        var miniArt: android.graphics.Bitmap? = null
        // test17：音量 / 对齐微调放进一块浅底分组（与上面的进度条区分）：标签固定宽、− 滑块 + 、数值右对齐固定宽；
        // 微调为居中滑块（0 在中间，从中间往两边填色），点数值归零；− / + 每次 5 %（音量）/ 5 ms（微调）
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8f), dp(2f), dp(6f), dp(2f))
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor((TRACK and 0xFFFFFF) or (((TRACK ushr 24) / 2) shl 24)) } }
        col.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
        fun seekRow(label: String, max: Int, center: Boolean, step: Int, onSet: (Int) -> Unit, onZero: (() -> Unit)?): Pair<ThinBar, TextView> {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val l = tv(label, 11f); val v = tv("", 11f, TXT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; if (onZero != null) setOnClickListener { onZero() } }
            val sb = ThinBar(dp(2.5f).toFloat(), dp(5f).toFloat(), max, center) { p, _ -> onSet(p) }
            fun stepBtn(t: String, d: Int) = tv(t, 12f, TXT).apply { gravity = Gravity.CENTER; setOnClickListener { sb.value = sb.value + d; onSet(sb.value) }
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TRACK) } }
            r.addView(l, LinearLayout.LayoutParams(dp(52f), ViewGroup.LayoutParams.WRAP_CONTENT))
            r.addView(stepBtn("−", -step), LinearLayout.LayoutParams(dp(20f), dp(20f)))
            r.addView(sb, LinearLayout.LayoutParams(0, dp(26f), 1f).apply { leftMargin = dp(2f); rightMargin = dp(2f) })
            r.addView(stepBtn("+", step), LinearLayout.LayoutParams(dp(20f), dp(20f)))
            r.addView(v, LinearLayout.LayoutParams(dp(54f), ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(r)
            return sb to v
        }
        val (vol, volT) = seekRow(tr("音量"), 150, false, 5, { p -> vm()?.accCtl(5, p / 100f) }, null)
        val (trim, trimT) = seekRow(tr("对齐微调"), ConsoleMix.TRIM_MS * 2 / 5, true, 1, { p -> vm()?.setMix(ConsoleMix.P_ACC_TRIM, p * 5f - ConsoleMix.TRIM_MS) },
            { vm()?.setMix(ConsoleMix.P_ACC_TRIM, 0f); refreshNow() })
        refreshers += {
            val s = st(); val mt = meter
            srcs.forEachIndexed { i, v -> setChipOn(v, s?.accSrc == i) }
            val src = s?.accSrc ?: 0
            info.text = when {
                s == null -> ""
                src == 1 -> {
                    val way = if (mt?.capPath == AccCapPath.QUVE) tr("Quve 方式") else if (mt?.capPath == AccCapPath.SCRCPY) tr("scrcpy 方式") else ""
                    val st0 = when {
                        mt == null -> if (s.liveOn) ConsoleQuick.meterNullText() else tr("开始变声后开始抓取")
                        mt.capStatus == AccCapture.ST_UNSUP -> tr("本机不支持抓取，请用导入")
                        mt.capStatus == AccCapture.ST_FAIL -> tr("抓取失败：{0}", mt.capNote)
                        mt.capStatus == AccCapture.ST_SILENT -> tr("有媒体在播放但抓不到声音：该 App 可能禁止被捕获（或有版权保护），也可能不在抓取范围")
                        mt.capStatus == AccCapture.ST_RUN -> if (mt.renderKept) tr("抓取中：本机照常播放原声") else tr("抓取中：本机原声已被接走，改由耳返播放")
                        else -> ""
                    }
                    listOf(st0, if (way.isEmpty()) "" else if (mt?.capMode == AccCapMode.AUTO) tr("抓取方式：自动（当前 {0}）", way) else tr("抓取方式：{0}", way)).filter { it.isNotEmpty() }.joinToString("\n")
                }
                src == 2 -> if (s.accItems.isEmpty()) tr("还没有导入伴奏：在 App 声卡页的播放器卡片里点「添加」") else if (!s.liveOn) tr("没在变声：在本机预览播放（对方听不到），开始变声后自动切到变声里接着播") else if (mt == null) ConsoleQuick.meterNullText() else ""
                else -> tr("伴奏关闭")
            }
            if (s != null) PlayerHub.source(src)   // 与 App 卡同一来源开关：切换时清空上一来源的歌词 / 快照
            val imp = src == 2 && s != null && s.accItems.isNotEmpty()
            val cap = src == 1 && s != null && s.liveOn
            capMode = cap
            // 抓取：注入进程的当前播放，悬浮窗停在伴奏页时每秒读一次；导入：导入时读出的文件信息 + 本 App 的伴奏播放
            val capOn = cap && page == 1 && root != null
            if (capOn != hubHeld) { if (capOn) PlayerHub.acquire(this) else PlayerHub.release(); hubHeld = capOn }
            val c = if (src == 1) PlayerHub.cap.value else null
            val lyr = PlayerHub.lyrics.value
            var art: android.graphics.Bitmap? = null; var title = ""
            var posMs = -1L; var lenMs = 0L; var playing = false; var canSeek = false; var enabled = false; var canPrev = false; var canNext = false
            var mode = PlayMode.UNKNOWN; var modeOk = false; var acc = false; var capNoMode = false
            var queue: List<Triple<Long, String, String>> = emptyList(); var qCur = -1L; var onPick: (Long) -> Unit = {}
            var carLines: List<String>? = null; var carSeq = 0
            var lyrKey = ""   // 当前曲目的歌词键（来源 + 曲目），只显示键相同的歌词：切换来源后不再显示上一个来源的歌词
            if (cap && c?.now != null) {
                val n: com.taocrypt.micmask.inject.MediaNow = c.now
                val dump = n.via == com.taocrypt.micmask.inject.MediaNow.VIA_DUMP
                val carOn = c.carLyric || c.extLyrics != null
                // 歌名行只放真实歌名：车载歌词未识别 / 疑似时 CarLyric 也给出真实歌名（显示标题、队列当前项、这首歌第一次的标题，都不能是歌词），不再出现「歌词 · 歌手」
                // 拿不到真歌名（显示标题 / 队列当前项 / 元数据标题都缺或都是歌词）时 t0 为空，歌名行只显示歌手
                val t0 = if (c.titleFixed) c.realTitle else c.realTitle.ifBlank { n.title.ifBlank { n.displayTitle } }
                val a0 = (if (carOn || c.realArtist.isNotBlank()) c.realArtist else n.artist).ifBlank { n.albumArtist }
                art = c.art; title = listOf(t0, a0).filter { it.isNotBlank() }.joinToString(" · ")
                val ref = PlayerHub.TrackRef(1, n.pkg, t0, a0, n.album, n.durMs); lyrKey = ref.stateKey
                PlayerHub.track(ref, carLines = c.carLyric, ext = c.extLyrics)
                posMs = n.posNow(android.os.SystemClock.elapsedRealtime()); lenMs = n.durMs; playing = n.playing
                canSeek = !dump && n.can(com.taocrypt.micmask.inject.MediaNow.A_SEEK); enabled = c.connected
                canPrev = n.can(com.taocrypt.micmask.inject.MediaNow.A_PREV) || n.actions == 0L; canNext = n.can(com.taocrypt.micmask.inject.MediaNow.A_NEXT) || n.actions == 0L
                mode = c.mode; modeOk = !dump && c.modeKind != PlayCap.NONE; capNoMode = !dump && c.modeKind == PlayCap.NONE
                c.queue?.takeIf { !dump }?.let { q -> queue = q.items.map { Triple(it.id, it.title, it.sub) }; qCur = q.activeId }
                onPick = { id -> PlayerHub.ctl(com.taocrypt.micmask.inject.MediaCmd.QUEUE, id) }
                if (c.carLyric && lyr.source != PlayerHub.L_MANUAL) { carLines = c.carLines; carSeq = c.carSeq }
            } else if (imp) {
                val item = s.accItems.firstOrNull { it.id == s.accCur }
                val ps = vm()?.accPlay(mt)
                if (item != null) {
                    val meta = AccMeta.get(this, item.id)
                    art = AccMeta.art(this, item.id)
                    val t0 = meta?.title?.ifBlank { null } ?: item.name.substringBeforeLast('.', item.name)
                    title = listOf(t0, meta?.artist.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
                    PlayerHub.init(this)
                    val ref = PlayerHub.TrackRef(2, item.id, t0, meta?.artist.orEmpty(), meta?.album.orEmpty(), item.lenMs.toLong(), accId = item.id); lyrKey = ref.stateKey
                    PlayerHub.track(ref)
                    posMs = (ps?.posMs ?: 0).toLong(); lenMs = (ps?.lenMs?.takeIf { it > 0 } ?: s.accLenMs).toLong(); canSeek = true
                } else title = tr("未选择")
                playing = ps?.playing == true; enabled = true
                canPrev = s.accItems.size > 1; canNext = canPrev
                mode = PlayMode.fromAcc(s.accLoopMode); modeOk = true; acc = true
                queue = s.accItems.mapIndexed { i, it -> Triple(i.toLong(), AccMeta.get(this, it.id)?.title?.ifBlank { null } ?: it.name, AccMeta.get(this, it.id)?.artist.orEmpty()) }
                qCur = s.accItems.indexOfFirst { it.id == s.accCur }.toLong()
                val items = s.accItems
                onPick = { i -> items.getOrNull(i.toInt())?.let { vm()?.selectAcc(it.id) } }
            }
            if (src == 1 && c != null && c.old) { title = tr("变声服务版本过旧，需重启变声服务才能控制播放器"); enabled = false }
            else if (cap && c?.now == null) title = tr("没有检测到正在播放的媒体")
            mini.visibility = if (cap || imp) View.VISIBLE else View.GONE
            miniT.text = title
            if (art !== miniArt) { miniArt = art; if (art != null) cover.setImageBitmap(art) else cover.setImageDrawable(null) }
            // 封面位置固定占 40dp（没有封面时空底块），歌名行高度不随有无封面变化
            cover.visibility = View.VISIBLE
            // 三句歌词：同步歌词（手动 / 扩展键 / 内嵌 / 在线）按进度；车载歌词逐句（只有上一句 / 当前句，不划过）
            val l = lyr.lyrics?.takeIf { it.synced && !it.isEmpty && lyrKey.isNotEmpty() && lyr.key == lyrKey }
            strip.set(l, carLines, carSeq, posMs, playing && (cap || imp))
            strip.live = expanded && screenOn && page == 1
            // 歌词区固定三行高：不论同步歌词、车载歌词（只有上一句 / 当前句）还是暂无歌词都占同样高度，不再在「三行」与「只剩歌名一行」之间跳
            strip.visibility = if (cap || imp) View.VISIBLE else View.GONE
            seekCap = cap
            progRow.visibility = if (lenMs > 0) View.VISIBLE else if (cap || imp) View.INVISIBLE else View.GONE
            seekLen = lenMs.toInt().coerceAtLeast(1)
            val pms = if (prog.dragging) prog.value.toLong() * seekLen / 1000 else posMs.coerceAtLeast(0)
            posT.text = fmt(pms.toInt()); lenT.text = fmt(lenMs.toInt())
            if (!prog.dragging) prog.value = (pms * 1000 / seekLen).toInt().coerceIn(0, 1000)
            prog.isEnabled = enabled && canSeek; prog.alpha = if (prog.isEnabled) 1f else 0.4f
            play.set(if (playing) com.taocrypt.micmask.ui2.AccIcons.PAUSE else com.taocrypt.micmask.ui2.AccIcons.PLAY, if (playing) tr("暂停") else tr("播放"), primary = true)
            for ((b, ok) in listOf(prev to canPrev, play to true, next to canNext)) { b.isEnabled = enabled && ok; b.alpha = if (b.isEnabled) 1f else 0.4f }
            val ml = com.taocrypt.micmask.ui2.playModeLabel(mode, acc)
            // 抓取的播放器没提供播放模式 / 播放列表：按钮置灰，无障碍描述说明原因（悬浮窗没有提示行）
            modeB.set(com.taocrypt.micmask.ui2.AccIcons.modeKind(mode), ml, if (capNoMode) tr("播放模式（这个播放器没有提供）") else tr("播放模式：{0}", ml), enabled && modeOk)
            listB.set(-1, tr("播放列表"), if (cap && c?.now != null && queue.isEmpty()) tr("播放列表（这个播放器没有提供）") else tr("播放列表"), enabled && queue.isNotEmpty())
            if (popKind == POP_QUEUE) { if (queue.isEmpty()) hidePop() else fillQueue(queue, qCur, onPick) } else qSig = ""
            vol.parent.let { (it as View).visibility = if (imp) View.VISIBLE else View.GONE }
            trim.parent.let { (it as View).visibility = if (src != 0) View.VISIBLE else View.GONE }
            box.visibility = if (src != 0) View.VISIBLE else View.GONE
            if (imp) { if (!vol.dragging) vol.value = (s.accVol * 100).roundToInt(); volT.text = "${(s.accVol * 100).roundToInt()}%" }
            if (s != null) { val tr0 = s.mix.getOrElse(ConsoleMix.P_ACC_TRIM) { 0f }; if (!trim.dragging) trim.value = ((tr0 + ConsoleMix.TRIM_MS) / 5f).roundToInt(); trimT.text = (if (tr0 > 0) "+" else "") + "${tr0.roundToInt()} ms" }
        }
        return sv.apply { layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280f)) }
    }

    /** 播放模式 / 播放列表按钮：左侧图标（AccIcons，-1 = 无）+ 文字，皮肤配色的圆角底 */
    private inner class IconChip(onTap: () -> Unit) : LinearLayout(this@ConsoleFloatService) {
        private val icon = object : View(this@ConsoleFloatService) {
            var kind = -1; var color = TXT
            override fun onDraw(c: Canvas) { if (kind >= 0) com.taocrypt.micmask.ui2.AccIcons.draw(c, kind, width / 2f, height / 2f, minOf(width, height).toFloat(), color) }
        }
        private val label = tv("", 12f, TXT)
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER; isClickable = true; setOnClickListener { onTap() }
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            background = GradientDrawable().apply { cornerRadius = dp(8f).toFloat(); setColor(TRACK) }
            addView(icon, LayoutParams(dp(16f), dp(16f)).apply { rightMargin = dp(4f) })
            addView(label, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        fun set(kind: Int, text: String, desc: String, enabled: Boolean) {
            icon.visibility = if (kind >= 0) View.VISIBLE else View.GONE
            if (icon.kind != kind) { icon.kind = kind; icon.invalidate() }
            label.text = text; contentDescription = desc
            isEnabled = enabled; alpha = if (enabled) 1f else 0.4f
        }
    }

    /**
     * 悬浮窗的三句歌词（自绘 View）：上一句 / 当前句 / 下一句，左对齐；当前句 15 sp 加粗强调色，上下句 12 sp（= 原来悬浮窗歌词字号）半透明。
     * 换到下一句时 280 ms 平滑上移：旧当前句缩小淡出到上一句位置，下一句放大淡入到当前句位置，旧上一句移出顶部、新下一句从底部淡入。
     * 当前句从左到右「划过」：有逐字时间按字，没有按本句到下一句线性（[Lyrics.sweepChars]），渐变遮罩。车载歌词（无时间轴）只显示上一句 / 当前句（下一句位置留空），不划过。
     * 高度固定三行（[onMeasure]），任何来源、缺行、暂无歌词都不改变高度；长句单行按宽度省略（字号不变）。
     * 只在 [live]（面板展开、亮屏、停在伴奏页）且自身可见时自己定时重绘（动画中约 60 帧、播放中约 20 帧划过）；收起、熄屏、换页即停，不碰音频线程。
     */
    private inner class LyricStrip : View(this@ConsoleFloatService) {
        var live = false
        private var lyrics: Lyrics? = null; private var car: List<String>? = null; private var carSeq = 0
        private var basePos = -1L; private var baseAt = 0L; private var playing = false
        private val small = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        private val big = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        private val hS = small * 1.45f; private val hB = big * 1.45f
        private val paint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG)
        private var shownSeq = Int.MIN_VALUE; private var animAt = 0L; private var oldPrev = ""; private var framePrev = ""
        private val dec = android.view.animation.DecelerateInterpolator(1.6f)
        private val noLyric = tr("暂无歌词")

        fun set(l: Lyrics?, carLines: List<String>?, seq: Int, posMs: Long, playing: Boolean) {
            if (l !== lyrics) basePos = -1L
            lyrics = l; car = if (l == null) carLines else null; carSeq = seq
            // 播放中新位置只比外推位置小一点（< 1.5 s，电平应答的位置有延迟）就沿用外推，不让当前句在两句交界处来回跳；大幅回退（拖动 / 换歌）照常
            val ext = pos()
            val now = android.os.SystemClock.uptimeMillis()
            if (playing && this.playing && ext >= 0 && posMs >= 0 && posMs < ext && ext - posMs < 1500) { basePos = ext; baseAt = now }
            else { basePos = posMs; baseAt = now }
            this.playing = playing
            invalidate()
        }
        private fun pos(): Long = if (basePos < 0) -1 else if (playing) basePos + (android.os.SystemClock.uptimeMillis() - baseAt) else basePos

        override fun onMeasure(ws: Int, hs: Int) { setMeasuredDimension(MeasureSpec.getSize(ws), (hS * 2 + hB).toInt() + dp(2f)) }

        /** 槽位 s（0 上一句、1 当前句、2 下一句，可带小数、可越界）的行中心 y */
        private fun cy(s: Float): Float {
            val c0 = hS / 2; val c1 = hS + hB / 2; val c2 = hS + hB + hS / 2
            return when {
                s <= 0f -> c0 + s * (c1 - c0)
                s <= 1f -> c0 + s * (c1 - c0)
                s <= 2f -> c1 + (s - 1f) * (c2 - c1)
                else -> c2 + (s - 2f) * (c2 - c1)
            }
        }
        private fun mix(a: Int, b: Int, f: Float): Int {
            val g = f.coerceIn(0f, 1f)
            fun ch(sh: Int) = (((a ushr sh) and 0xFF) + (((b ushr sh) and 0xFF) - ((a ushr sh) and 0xFF)) * g).toInt().coerceIn(0, 255)
            return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            if (w <= 0f) return
            var prev = ""; var cur = ""; var next = ""; var seq: Int; var sweep = -1f
            val l = lyrics; val cl = car
            if (l != null) {
                // 当前句落在空行（间奏）时保持上一句；上下句也跳过空行
                val p = pos(); val i = l.shownAt(p)
                seq = i
                prev = l.lines.getOrNull(l.prevText(i))?.text.orEmpty(); cur = l.lines.getOrNull(i)?.text.orEmpty()
                next = l.lines.getOrNull(if (i < 0) l.nextText(-1) else l.nextText(i))?.text.orEmpty()
                if (i >= 0) sweep = l.sweepChars(i, p)
            } else if (!cl.isNullOrEmpty()) {
                seq = carSeq; cur = cl.last(); prev = cl.getOrNull(cl.size - 2).orEmpty()
            } else {
                // 暂无歌词：三行位置照留，中间一行淡色提示
                shownSeq = Int.MIN_VALUE; animAt = 0L
                paint.shader = null; paint.textSize = small; paint.isFakeBoldText = false
                paint.color = (SUB and 0xFFFFFF) or (0x99 shl 24)
                val fm = paint.fontMetrics
                c.drawText(noLyric, 0f, cy(1f) - (fm.ascent + fm.descent) / 2, paint)
                return
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (seq != shownSeq) {
                if (shownSeq != Int.MIN_VALUE && seq == shownSeq + 1) { animAt = now; oldPrev = framePrev } else animAt = 0L
                shownSeq = seq
            }
            framePrev = prev
            val t = if (animAt == 0L) 1f else dec.getInterpolation(((now - animAt) / 280f).coerceIn(0f, 1f))
            val back = 1f - t   // 动画开始时整体在下方一格，逐渐上移到位
            val sub = SUB; val acc = ACCENT
            fun line(text: String, s: Float, isCur: Boolean) {
                if (text.isBlank()) return
                val d = kotlin.math.abs(s - 1f)
                if (d >= 2f) return
                paint.textSize = big + (small - big) * minOf(d, 1f)
                paint.isFakeBoldText = d < 0.5f
                val a = if (d <= 1f) 1f - 0.45f * d else 0.55f * (2f - d)
                val base = mix(acc, sub, minOf(d, 1f))
                val txt = android.text.TextUtils.ellipsize(text, paint, w, android.text.TextUtils.TruncateAt.END).toString()
                val fm = paint.fontMetrics
                val y = cy(s) - (fm.ascent + fm.descent) / 2
                paint.shader = null
                if (isCur && sweep >= 0f && d < 0.5f) {
                    // 划过：底层强调色半透明，上层强调色渐变遮罩从左到右
                    paint.color = (base and 0xFFFFFF) or ((0x80 * a).toInt() shl 24)
                    c.drawText(txt, 0f, y, paint)
                    val k = sweep.toInt().coerceIn(0, txt.length)
                    var x = paint.measureText(txt, 0, k)
                    if (k < txt.length) x += paint.measureText(txt, k, k + 1) * (sweep - k)
                    if (x > 0f) {
                        val edge = paint.textSize * 0.8f
                        val solid = (acc and 0xFFFFFF) or ((0xFF * a).toInt() shl 24)
                        paint.shader = android.graphics.LinearGradient(0f, 0f, x + edge, 0f, intArrayOf(solid, solid, solid and 0xFFFFFF),
                            floatArrayOf(0f, x / (x + edge), 1f), android.graphics.Shader.TileMode.CLAMP)
                        paint.color = solid
                        c.drawText(txt, 0f, y, paint)
                        paint.shader = null
                    }
                } else {
                    paint.color = (base and 0xFFFFFF) or ((0xFF * a).toInt().coerceIn(0, 255) shl 24)
                    c.drawText(txt, 0f, y, paint)
                }
            }
            if (back > 0f) line(oldPrev, -1f + back, false)
            line(prev, 0f + back, false)
            line(cur, 1f + back, true)
            line(next, 2f + back, false)
            val anim = back > 0f
            if (live && isShown && screenOn && (anim || (l != null && playing))) postInvalidateDelayed(if (anim) 16L else 50L)
        }
    }

    /**
     * test19：第三页「音效」：音效包里导入的音效（[UiState.sounds]，同主变声悬浮窗不列关了悬浮窗显示的分组）。
     * 顶部：数量 · 卡片 / 列表切换（cm_sfx_view，与 App 卡共用）· 正在送麦时「■ 停止」；分组小标题 + 卡片（每行 3 个）或列表。
     * 点一项 = [MainViewModel.playSound]（送麦，再点同一个停止），长按 = [MainViewModel.playSoundSpeaker]（只外放），同主变声悬浮窗；
     * 正在送的那项用强调色底。配色全取当前调音台皮肤；锁定只管拖动，这里照常可点。
     */
    private fun sfxPage(): View {
        val sv = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(col)
        var view = ConsoleSfx.view(prefs.getInt(ConsoleSfx.VIEW_KEY, ConsoleSfx.VIEW_GRID))
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val count = tv("", 11f, SUB)
        val stop = chip(tr("■ 停止")) { vm()?.stopSound(); h.postDelayed({ refreshNow() }, 60) }
        val viewB = chip("") {}
        top.addView(count, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(stop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4f) })
        top.addView(viewB)
        col.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4f) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        val items = HashMap<String, TextView>()
        var sig: String? = null
        fun paint(playing: String?) {
            items.forEach { (id, v) ->
                val on = id == playing
                (v.background as? GradientDrawable)?.setColor(if (on) ACCENT else TRACK)
                v.setTextColor(if (on) ON_ACCENT else TXT)
            }
            stop.visibility = if (playing != null) View.VISIBLE else View.GONE
        }
        fun item(e: ConsoleSfx.Entry, grid: Boolean): TextView = tv(if (grid) e.name else "${e.name}  ·  ${e.dur}", 12f).apply {
            gravity = if (grid) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(8f), dp(if (grid) 9f else 6f), dp(8f), dp(if (grid) 9f else 6f))
            background = GradientDrawable().apply { cornerRadius = dp(8f).toFloat(); setColor(TRACK) }
            setOnClickListener { val v = vm(); if (v == null) needApp() else { v.playSound(e.id); h.postDelayed({ refreshNow() }, 60) } }
            setOnLongClickListener { val v = vm(); if (v == null) needApp() else { v.playSoundSpeaker(e.id); h.postDelayed({ refreshNow() }, 60) }; true }
        }
        fun rebuild(s: UiState?) {
            list.removeAllViews(); items.clear()
            if (s == null) { list.addView(tv(tr("请先打开 MicMask"), 12f, SUB)); count.text = ""; return }
            val secs = ConsoleSfx.sections(s.sounds, s.sfxPlaying, s.packsOff, hideOff = true)
            count.text = tr("音效包 {0} 个", secs.sumOf { it.entries.size })
            when (ConsoleSfx.empty(s.sounds, s.packsOff, hideOff = true)) {
                ConsoleSfx.Empty.NO_SOUNDS -> {
                    list.addView(tv(tr("还没有音效：在 App「音效包」页添加 mp3 音效或导入 .mim3 音效包"), 12f, SUB).apply { setSingleLine(false); maxLines = 3; setPadding(0, dp(6f), 0, dp(6f)) })
                    list.addView(chip(tr("去导入音效")) { openSfxImport() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    return
                }
                ConsoleSfx.Empty.ALL_HIDDEN -> {
                    list.addView(tv(tr("音效包的分组都关了「在悬浮窗显示」：在 App「音效包」页打开分组开关"), 12f, SUB).apply { setSingleLine(false); maxLines = 3; setPadding(0, dp(6f), 0, dp(6f)) })
                    list.addView(chip(tr("去音效包")) { openSfxImport() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    return
                }
                ConsoleSfx.Empty.NONE -> {}
            }
            val grid = view == ConsoleSfx.VIEW_GRID
            for (sec in secs) {
                list.addView(tv("▍" + (if (sec.preset) tr("预设音效") else sec.pack) + tr(" {0} 个", sec.entries.size), 10.5f, SUB).apply { setPadding(0, dp(4f), 0, dp(3f)) })
                if (grid) sec.entries.chunked(ConsoleSfx.GRID_COLS).forEach { rowE ->
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    rowE.forEachIndexed { i, e -> val v = item(e, true); items[e.id] = v
                        row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(4f) }) }
                    repeat(ConsoleSfx.GRID_COLS - rowE.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(4f) }) }
                    list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4f) })
                } else sec.entries.forEach { e -> val v = item(e, false); items[e.id] = v
                    list.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(3f) }) }
            }
            list.addView(tv(tr("点一下送进麦克风，再点停止；长按只外放"), 10.5f, SUB).apply { setSingleLine(false); setPadding(0, dp(2f), 0, 0) })
        }
        fun setViewLabel() { viewB.text = if (view == ConsoleSfx.VIEW_GRID) tr("▦ 卡片") else tr("☰ 列表") }
        setViewLabel()
        viewB.setOnClickListener { view = ConsoleSfx.nextView(view); prefs.edit().putInt(ConsoleSfx.VIEW_KEY, view).apply(); setViewLabel(); sig = null; refreshNow() }
        refreshers += {
            if (page == ConsoleSfx.PAGE_SFX) {
                val s = st()
                // 换视图也可能是 App 卡那边改的：每次刷新对一下 Prefs
                val pv = ConsoleSfx.view(prefs.getInt(ConsoleSfx.VIEW_KEY, view))
                if (pv != view) { view = pv; setViewLabel() }
                val k = if (s == null) "" else ConsoleSfx.signature(s.sounds, s.packsOff, view)
                if (k != sig) { sig = k; rebuild(s) }
                paint(s?.sfxPlaying)
            }
        }
        return sv.apply { layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240f)) }
    }
    /** 空状态「去导入」：打开 App 的音效包页（音效包那一栏） */
    private fun openSfxImport() {
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_SFX, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    private fun fmt(ms: Int): String { val s = ms.coerceAtLeast(0) / 1000; return "%d:%02d".format(s / 60, s % 60) }
    private fun dbLabel(db: Float): String = if (db <= ConsoleMix.OFF_DB) "-∞" else (if (db > 0) "+" else "") + if (db == db.roundToInt().toFloat()) "${db.roundToInt()}" else "%.1f".format(db)

    /** 竖推子 + 右侧电平条；拖动改 dB，双击复位 0 dB（换算同声卡页 MixFader） */
    private inner class FaderView : View(this@ConsoleFloatService) {
        var db = 0f; var peak = 0f; var dragging = false
        var onDb: (Float) -> Unit = {}
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private var lastTap = 0L
        private fun pos(d: Float) = ((d.coerceIn(ConsoleMix.OFF_DB, ConsoleMix.MAX_DB) - ConsoleMix.OFF_DB) / (ConsoleMix.MAX_DB - ConsoleMix.OFF_DB))
        private fun fromPos(x: Float): Float { val d = ConsoleMix.OFF_DB + x.coerceIn(0f, 1f) * (ConsoleMix.MAX_DB - ConsoleMix.OFF_DB); return if (abs(d) < 0.6f) 0f else (d * 2).roundToInt() / 2f }
        private var sy = 0f; private var sp = 0f
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val top = dp(8f).toFloat(); val bot = height - dp(8f).toFloat()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastTap < 300L) { lastTap = 0L; db = 0f; onDb(0f); invalidate(); return true }
                    lastTap = now; sy = e.y; sp = pos(db); dragging = true; parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> { val nv = (sp - (e.y - sy) / (bot - top)).coerceIn(0f, 1f); val nd = fromPos(nv); if (nd != db) { db = nd; onDb(nd); invalidate() } }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            return true
        }
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            val top = 8f * d; val bot = height - 8f * d
            val cx = width / 2f - 4f * d
            p.strokeWidth = 4f * d; p.color = TRACK; c.drawLine(cx, top, cx, bot, p)
            val y = bot - (bot - top) * pos(db)
            p.color = ACCENT; c.drawLine(cx, y, cx, bot, p)
            val y0 = bot - (bot - top) * pos(0f)
            p.strokeWidth = 1f * d; p.color = SUB; c.drawLine(cx - 8f * d, y0, cx - 5f * d, y0, p)
            p.color = TXT; c.drawRoundRect(cx - 9f * d, y - 4f * d, cx + 9f * d, y + 4f * d, 3f * d, 3f * d, p)
            val mx = cx + 14f * d
            val pdb = if (peak <= 1e-6f) -100f else 20f * log10(peak)
            val f = ((pdb + 60f) / 60f).coerceIn(0f, 1f)
            p.strokeWidth = 3f * d; p.color = TRACK; c.drawLine(mx, top, mx, bot, p)
            if (f > 0f) { p.color = if (pdb > -3f) HOT else OK; c.drawLine(mx, bot, mx, bot - (bot - top) * f, p) }
        }
    }

    /** test15：圆形图标按钮（AccIcons 自绘）；[primary] = 强调色实心底，[on] = 循环类高亮 */
    private inner class IconBtn(var kind: Int, desc: String, val sz: Int, val onTap: () -> Unit) : View(this@ConsoleFloatService) {
        private var primary = false; private var on = false
        private val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        init { contentDescription = desc; isClickable = true; setOnClickListener { onTap() } }
        fun set(k: Int, desc: String, primary: Boolean = false, on: Boolean = false) {
            if (k != kind || primary != this.primary || on != this.on) { kind = k; this.primary = primary; this.on = on; invalidate() }
            contentDescription = desc
        }
        override fun onDraw(c: Canvas) {
            val r = minOf(width, height) / 2f
            bg.color = if (primary) ACCENT else if (isPressed) 0x55FFFFFF else TRACK
            c.drawCircle(width / 2f, height / 2f, r, bg)
            val fg = if (primary) ON_ACCENT else if (on) ACCENT else TXT
            com.taocrypt.micmask.ui2.AccIcons.draw(c, kind, width / 2f, height / 2f, r * 2f * 0.62f, fg)
        }
        override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
    }

    /** test15：细滑块（轨道 [trackW]、圆点半径 [thumbR]，0..[max]）；拖动中 [dragging]，回调 (值, 是否松手) */
    private inner class ThinBar(val trackW: Float, val thumbR: Float, val max: Int, val center: Boolean = false, val onSet: (Int, Boolean) -> Unit) : View(this@ConsoleFloatService) {
        var value = 0; set(v) { val n = v.coerceIn(0, max); if (n != field) { field = n; invalidate() } }
        var dragging = false; private set
        private val pt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { strokeCap = android.graphics.Paint.Cap.ROUND }
        private fun pad() = thumbR + dp(1f)
        private fun at(x: Float): Int { val w = (width - 2 * pad()).coerceAtLeast(1f); return (((x - pad()) / w).coerceIn(0f, 1f) * max).roundToInt() }
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dragging = true; parent?.requestDisallowInterceptTouchEvent(true); value = at(e.x); onSet(value, false) }
                MotionEvent.ACTION_MOVE -> { value = at(e.x); onSet(value, false) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { value = at(e.x); dragging = false; onSet(value, true) }
            }
            return true
        }
        override fun onDraw(c: Canvas) {
            val y = height / 2f; val x0 = pad(); val x1 = width - pad(); val xv = x0 + (x1 - x0) * value / max.coerceAtLeast(1)
            pt.strokeWidth = trackW; pt.color = TRACK; c.drawLine(x0, y, x1, y, pt)
            val xs = if (center) (x0 + x1) / 2f else x0
            if (center) { pt.strokeWidth = 1f * resources.displayMetrics.density; pt.color = SUB; c.drawLine(xs, y - thumbR * 0.9f, xs, y + thumbR * 0.9f, pt); pt.strokeWidth = trackW }
            pt.color = ACCENT; c.drawLine(xs, y, xv, y, pt)
            pt.style = android.graphics.Paint.Style.FILL; c.drawCircle(xv, y, thumbR, pt); pt.style = android.graphics.Paint.Style.STROKE
        }
    }

    private fun refreshNow() { for (r in refreshers) r() }
    private val tick = object : Runnable { override fun run() {
        if (root == null) return
        if (expanded && screenOn && panel != null) {
            ph.post {
                // 电平应答偶尔一次没拿到（返回 null）时 1 s 内沿用上一次，免得伴奏位置瞬间归零、导入文件的歌词一闪一闪
                val m0 = runCatching { if (vm() != null) com.taocrypt.micmask.inject.MicInjector.mixMeter() else null }.getOrNull()
                val tNow = android.os.SystemClock.uptimeMillis()
                if (m0 != null) { meter = m0; meterAt = tNow } else if (tNow - meterAt > 1000L || vm() == null) meter = null
                // test17：链路延迟约每秒取一次（信息行用，与悬浮 kX 调音台同口径）
                val now = android.os.SystemClock.uptimeMillis()
                if (now - latT >= 1000L) { latT = now; lat = runCatching { if (vm() != null) com.taocrypt.micmask.inject.MicInjector.chainLatency() else null }.getOrNull() }
                h.post { if (expanded) refreshNow() }
            }
            h.postDelayed(this, 100L)
        } else h.postDelayed(this, 500L)
    } }
}
