package com.taocrypt.micmask.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.taocrypt.micmask.I18n
import com.taocrypt.micmask.L
import com.taocrypt.micmask.MainActivity
import com.taocrypt.micmask.R
import com.taocrypt.micmask.tr

/**
 * 传音前台服务：网络收发在 App 进程里，切到 QQ/微信/游戏后要靠它不被系统冻结。
 * 类型 mediaPlayback（接收外放 / 注入）+ microphone（未开变声时 App 自己录原始麦克风发送，有录音权限才加）；
 * 都被拒时退 dataSync（只保活网络收发）。
 *
 * alpha.31（修 ForegroundServiceDidNotStartInTimeException，用户日志 crash-1104：自动连接 7 ms 就失败 → 前台服务还没
 * startForeground 就被 stopService，40 秒崩 6 次）：
 * - onCreate / onStartCommand 的每条路径第一件事都是 [ensureForeground]（含 stop 动作、重复 start、参数异常）；
 * - startForeground 自身抛异常：逐级降类型，全失败记日志后 stopSelf，不崩；
 * - 启停经 [LinkFgGate]（主线程）：已在前台只发普通 intent 刷新、还没到前台时不 stopService（等它到前台后自己停）、
 *   刚到前台就要停推迟 1.5 s、连续短命退避 1 s…30 s，不再反复 startForegroundService。
 */
class LinkService : Service() {
    companion object {
        private const val CH = "micmask_link"
        private const val NID = 43
        private const val ACTION_REFRESH = "refresh"
        private val main by lazy { Handler(Looper.getMainLooper()) }
        /** 只在主线程读写 */
        private val gate = LinkFgGate()
        private var app: Context? = null
        private val timer = Runnable { app?.let { act(it, gate.onTimer(SystemClock.uptimeMillis())) } }

        fun start(ctx: Context) { val c = ctx.applicationContext; main.post { app = c; act(c, gate.onStartRequest(SystemClock.uptimeMillis())) } }
        fun stop(ctx: Context) { val c = ctx.applicationContext; main.post { app = c; act(c, gate.onStopRequest(SystemClock.uptimeMillis())) } }

        private fun act(c: Context, a: LinkFgGate.Action) {
            main.removeCallbacks(timer)
            when (a) {
                LinkFgGate.Action.START_FG -> runCatching { c.startForegroundService(Intent(c, LinkService::class.java)) }
                    .onFailure { gate.onForegroundFailed(SystemClock.uptimeMillis()); L.w("传音：前台服务启动失败 ${it.message}") }
                // 已在前台：普通 intent 只刷新通知（有前台服务时 App 不算后台，startService 允许）
                LinkFgGate.Action.REFRESH -> runCatching { c.startService(Intent(c, LinkService::class.java).setAction(ACTION_REFRESH)) }
                    .onFailure { L.w("传音：刷新前台通知失败 ${it.message}") }
                LinkFgGate.Action.STOP -> runCatching { c.stopService(Intent(c, LinkService::class.java)) }
                LinkFgGate.Action.SCHEDULE -> {
                    val wait = (gate.timerAt - SystemClock.uptimeMillis()).coerceAtLeast(0)
                    if (gate.want && gate.backoffMs() > 0) L.i("传音：前台服务连续 ${gate.shortLived} 次很快停止，${wait}ms 后再启动（退避）")
                    main.postDelayed(timer, wait)
                }
                LinkFgGate.Action.NONE, LinkFgGate.Action.STOP_SELF -> {}
            }
        }
    }

    private var lastType = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 第一件事：进前台（不管随后 onStartCommand 带什么）
        ensureForeground("onCreate")
    }

    override fun onDestroy() {
        L.i("传音：前台服务已停止")
        val a = gate.onDestroyed(SystemClock.uptimeMillis())
        app?.let { act(it, a) }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 第一件事：进前台。重复 start / stop 动作 / 参数异常（intent 为 null）都一样先进前台，再做别的
        if (!ensureForeground("onStartCommand")) return START_NOT_STICKY
        runCatching {
            if (intent?.action == "stop") { LinkHub.stopSend(); LinkHub.stopReceive(); stopSelf(); return START_NOT_STICKY }
        }.onFailure { L.w("传音：停止收发失败 ${it.message}"); stopSelf(); return START_NOT_STICKY }
        // 闸门说已不需要（启动请求发出后连接已失败 / 已关闭）：进前台之后再停，系统不会判超时
        if (!gate.want) { L.i("传音：前台服务启动时收发已结束，立即停止"); stopSelf() }
        return START_NOT_STICKY
    }

    /** 进前台：通知或类型出错逐级降级；全部失败记日志、stopSelf，返回 false（不抛出、不崩） */
    private fun ensureForeground(from: String): Boolean {
        runCatching { L.init(applicationContext); I18n.init(applicationContext) }
        val n = runCatching { buildNotification() }.getOrElse { e ->
            L.w("传音：通知构建失败（${e.message}），用简化通知")
            runCatching { minimalNotification() }.getOrNull()
        }
        val type = if (n == null) null else startWithFallback(n)
        val now = SystemClock.uptimeMillis()
        if (type == null) {
            L.w("传音：前台服务所有类型都启动失败（$from），停止服务")
            gate.onForegroundFailed(now)
            runCatching { stopSelf() }
            return false
        }
        if (type != lastType) { lastType = type; L.i("传音：前台服务 $type（$from）") }
        if (gate.onForegroundUp(now) == LinkFgGate.Action.STOP_SELF && from == "onCreate") {
            // onStartCommand 紧接着会再判一次并 stopSelf，这里只记一笔
            L.i("传音：前台服务到前台时收发已结束，将立即停止")
        }
        return true
    }

    /** 依次尝试 mediaPlayback|microphone（有录音权限）→ mediaPlayback → dataSync；Android 10 以前不带类型。返回实际类型，全失败 null */
    private fun startWithFallback(n: Notification): String? {
        if (Build.VERSION.SDK_INT < 29) return runCatching { startForeground(NID, n); "legacy" }
            .getOrElse { L.w("传音：前台服务启动失败：${it.message}"); null }
        val mic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val tries = buildList {
            if (Build.VERSION.SDK_INT >= 30 && mic) add("mediaPlayback|microphone" to (ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE))
            add("mediaPlayback" to ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            add("dataSync" to ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        if (!mic) L.i("传音：没有录音权限，前台服务不带 microphone 类型")
        for ((name, t) in tries) {
            val r = runCatching { startForeground(NID, n, t) }
            if (r.isSuccess) return name
            L.w("传音：前台服务（$name）被拒：${r.exceptionOrNull()?.javaClass?.simpleName} ${r.exceptionOrNull()?.message}，降级")
        }
        return null
    }

    private fun channel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, tr("传音"), NotificationManager.IMPORTANCE_LOW))
    }

    private fun minimalNotification(): Notification {
        channel()
        return Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_notify).setContentTitle(tr("传音")).setOngoing(true).build()
    }

    private fun buildNotification(): Notification {
        channel()
        val open = PendingIntent.getActivity(this, 20, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 21, Intent(this, LinkService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val st = LinkHub.state.value
        val what = listOfNotNull(if (st.txOn) tr("发送中") else null, if (st.rxOn) tr("接收中") else null).joinToString(" · ").ifEmpty { tr("传音") }
        // 第 6 轮：作为推理节点时通知写明「正在为 X 变声」（类型仍是 mediaPlayback：节点把变声结果作为音频流实时回传）
        val node = st.vcServing.isNotEmpty() && st.vcNode
        val crypto = listOf(st.txCrypto, st.rxCrypto).firstOrNull { it.isNotEmpty() }
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (node) tr("正在为「{0}」变声", st.vcServing) else tr("传音 {0}", what))
            .setContentText(if (LinkHub.proto != LinkHub.PROTO_MM) tr("局域网明文传输，请只在可信网络使用")
                else if (crypto != null && crypto != tr("已加密")) tr("MicMask 自有协议，音频{0}", crypto) else tr("MicMask 自有协议，已加密"))
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, tr("停止"), stop).build())
            .build()
    }
}
