package com.taocrypt.micmask

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * 本机 TTS HTTP 接口（默认关）。开启后前台服务常驻，监听 127.0.0.1（打开「允许局域网」时为 0.0.0.0）。
 *
 *  - POST /v1/audio/speech  OpenAI 兼容：{"input": "...", "voice": "gsv|m5|remote" 或 GSV 语气 key（后端为 m5 时也可写 M5 音色名）, "response_format": "wav"}
 *    "voice" 是后端 id 时用该后端，是语气 key（calm/joy…）时用 GSV 内置音色并取该语气，是 GSV 自定义音色名（或 id）时用该音色，留空用 TTS 页当前设置。
 *    可带请求级临时参考（GSV）："ref_audio"（WAV 的 base64）+ "prompt_text"（参考里说的原话，中文 / 英文 / 中英混合），
 *    端侧现建一个临时音色（按音频 + 原话缓存，同一参考再次请求直接复用），需要已导入建音色模型。
 *  - GET  /tts?text=...&backend=gsv|m5|remote&voice=calm&seed=123  同上，参数走查询串。
 *  - GET  /v1/models、/health  简单状态。
 *  返回 16 位单声道 WAV。令牌：设置了就要求 `Authorization: Bearer <令牌>`；允许局域网时必须设置令牌（界面强制）。
 *  同一时间只合成一个（[TtsHub] 加锁），排队的请求等前一个完成。
 */
class TtsHttpServer : Service() {
    companion object {
        const val DEFAULT_PORT = 9880
        private const val CH = "tts_http"
        private const val NID = 4121
        @Volatile var running = false; private set
        @Volatile var lastError = ""; private set

        fun start(ctx: Context) {
            val i = Intent(ctx, TtsHttpServer::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, TtsHttpServer::class.java)) }
    }

    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        I18n.init(applicationContext)
        val p = Prefs.main(this)
        val port = p.getInt("ttsHttpPort", DEFAULT_PORT)
        val lan = p.getBoolean("ttsHttpLan", false)
        val token = p.getString("ttsHttpToken", "") ?: ""
        runCatching {
            ServiceCompat.startForeground(this, NID, note(port, lan),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        }.onFailure { lastError = "前台服务启动失败：${it.message}"; L.w("TTS 接口 $lastError"); stopSelf(); return START_NOT_STICKY }
        if (server != null) return START_STICKY
        if (lan && token.isBlank()) { lastError = tr("允许局域网时必须设置令牌"); stopSelf(); return START_NOT_STICKY }
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(if (lan) InetAddress.getByName("0.0.0.0") else InetAddress.getLoopbackAddress(), port))
            server = ss; running = true; lastError = ""
            L.i("TTS 接口已启动 ${if (lan) "0.0.0.0" else "127.0.0.1"}:$port")
            Thread({
                while (!ss.isClosed) {
                    val s = runCatching { ss.accept() }.getOrNull() ?: break
                    pool.execute { handle(s, token) }
                }
            }, "tts-http").apply { isDaemon = true; start() }
        } catch (t: Throwable) {
            lastError = tr("端口 {0} 打不开：{1}", port, t.message); L.w("TTS 接口 $lastError"); stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { server?.close() }; server = null; running = false
        pool.shutdownNow()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun note(port: Int, lan: Boolean): android.app.Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, tr("文字转语音接口"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        return NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(tr("文字转语音接口运行中"))
            .setContentText((if (lan) tr("局域网 ") else "127.0.0.1") + ":$port")
            .setOngoing(true).setSilent(true).setShowWhen(false)
            .apply { if (open != null) setContentIntent(open) }.build()
    }

    // ------------------------------------------------------------------ HTTP（够用的最小实现）

    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: ByteArray)

    private fun parse(ins: BufferedInputStream): Req? {
        fun line(): String? {
            val sb = StringBuilder(); var c: Int
            while (true) { c = ins.read(); if (c < 0) return if (sb.isEmpty()) null else sb.toString(); if (c == '\n'.code) break; if (c != '\r'.code) sb.append(c.toChar()); if (sb.length > 16384) return null }
            return sb.toString()
        }
        val first = line() ?: return null
        val parts = first.split(' ')
        if (parts.size < 2) return null
        val h = HashMap<String, String>()
        while (true) { val l = line() ?: break; if (l.isEmpty()) break; val k = l.indexOf(':'); if (k > 0) h[l.substring(0, k).trim().lowercase()] = l.substring(k + 1).trim() }
        // 带参考音频（base64 WAV，10 秒 48 kHz 约 1.3 MB）时请求体较大，上限 16 MB
        val len = h["content-length"]?.toIntOrNull()?.coerceIn(0, 16 shl 20) ?: 0
        val body = ByteArray(len); var got = 0
        while (got < len) { val r = ins.read(body, got, len - got); if (r < 0) break; got += r }
        val target = parts[1]; val q = target.substringAfter('?', "")
        val query = q.split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        return Req(parts[0].uppercase(), target.substringBefore('?'), query, h, body)
    }

    private fun send(o: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Error" }
        o.write(("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n" +
            "Access-Control-Allow-Origin: *\r\n\r\n").toByteArray())
        o.write(body); o.flush()
    }

    private fun json(o: OutputStream, code: Int, j: JSONObject) = send(o, code, "application/json; charset=utf-8", j.toString().toByteArray())
    private fun err(o: OutputStream, code: Int, msg: String) = json(o, code, JSONObject().put("error", JSONObject().put("message", msg)))

    private fun handle(s: Socket, token: String) = s.use { sock ->
        sock.soTimeout = 30_000
        val o = sock.getOutputStream()
        try {
            val r = parse(BufferedInputStream(sock.getInputStream())) ?: return@use
            if (r.method == "OPTIONS") { send(o, 200, "text/plain", ByteArray(0)); return@use }
            if (token.isNotBlank() && r.headers["authorization"] != "Bearer $token" && r.query["token"] != token) { err(o, 401, "unauthorized"); return@use }
            when (r.path) {
                "/health" -> json(o, 200, JSONObject().put("ok", true).put("busy", TtsHub.busy))
                "/v1/models" -> json(o, 200, JSONObject().put("object", "list").put("data", JSONArray().apply {
                    for (id in TtsHub.BACKENDS) put(JSONObject().put("id", id).put("object", "model")
                        .put("available", TtsHub.unavailable(this@TtsHttpServer, TtsHub.Opts.fromPrefs(this@TtsHttpServer).copy(backend = id)) == null))
                }))
                "/v1/audio/speech", "/tts" -> {
                    var refB64 = ""; var refText = ""
                    var (text, opts) = if (r.method == "POST" && r.body.isNotEmpty()) {
                        val j = JSONObject(String(r.body, Charsets.UTF_8))
                        refB64 = j.optString("ref_audio", j.optString("ref_audio_b64"))
                        refText = j.optString("prompt_text", j.optString("ref_text"))
                        j.optString("input", j.optString("text")) to optsFor(j.optString("voice"), j.optString("model"), j.optLong("seed", -1))
                    } else (r.query["text"] ?: r.query["input"] ?: "") to optsFor(r.query["voice"] ?: "", r.query["backend"] ?: "", r.query["seed"]?.toLongOrNull() ?: -1)
                    if (text.isBlank()) { err(o, 400, "empty input"); return@use }
                    if (refB64.isNotEmpty()) {
                        if (!GsvVoices.modelsReady(this)) { err(o, 400, "ref_audio needs ${GsvVoices.SSL_MODEL} and ${GsvVoices.SV_MODEL} (import them first)"); return@use }
                        if (refText.isBlank()) { err(o, 400, "ref_audio needs prompt_text (what the reference audio says)"); return@use }
                        val wav = runCatching { android.util.Base64.decode(refB64.substringAfter("base64,"), android.util.Base64.DEFAULT) }
                            .getOrElse { err(o, 400, "ref_audio is not valid base64"); return@use }
                        val e = runCatching { TtsHub.exclusive { GsvVoices.temp(this, wav, refText) } }
                            .getOrElse { err(o, 400, "ref_audio: " + (it.message ?: it.toString())); return@use }
                        opts = opts.copy(backend = TtsHub.GSV, gsvVoice = e.id)
                    }
                    val t0 = System.currentTimeMillis()
                    val res = runCatching { TtsHub.synthesize(this, text, opts) }.getOrElse { err(o, 500, it.message ?: it.toString()); return@use }
                    L.i("TTS 接口：${res.backend} ${text.length} 字 → ${"%.2f".format(res.audio.size.toFloat() / res.sampleRate)} s，${System.currentTimeMillis() - t0} ms")
                    send(o, 200, "audio/wav", WavBytes.encode16(peakNorm(res.audio), res.sampleRate))
                }
                else -> err(o, 404, "not found: ${r.path}")
            }
        } catch (t: Throwable) {
            runCatching { err(o, 500, t.message ?: t.toString()) }
        }
    }

    /** voice/model 里写后端 id 就用那个后端；写 GSV 语气 key 就用 GSV 的该语气；都没有用 TTS 页当前设置 */
    private fun optsFor(voice: String, model: String, seed: Long): TtsHub.Opts {
        var o = TtsHub.Opts.fromPrefs(this)
        val backends = TtsHub.BACKENDS.toSet()
        when {
            model in backends -> o = o.copy(backend = model)
            voice in backends -> o = o.copy(backend = voice)
        }
        if (voice in RefFeatureStore.EMOTIONS) o = o.copy(backend = if (model in backends) o.backend else TtsHub.GSV, voice = voice, gsvVoice = "")
        // M5 音色：后端是 m5（model 指定或当前设置）时 voice 写 M5 音色名
        val m5Named = voice.isNotEmpty() && o.backend == TtsHub.M5 && voice !in backends &&
            runCatching { M5Voices.list(this).any { it.name == voice } }.getOrDefault(false)
        if (m5Named) o = o.copy(m5Voice = voice)
        // GSV 自定义音色：voice 写音色名或 id（也可写 u:<id>）
        if (!m5Named && voice.isNotEmpty() && voice !in backends && voice !in RefFeatureStore.EMOTIONS) {
            val id = GsvVoices.idOf(voice)
            GsvVoices.list(this).firstOrNull { it.id == id || it.name == voice }?.let { e ->
                o = o.copy(backend = if (model in backends) o.backend else TtsHub.GSV, gsvVoice = e.id)
            }
        }
        if (seed >= 0) o = o.copy(seedLocked = true, seed = seed)
        return o
    }
}

/** 峰值超过 0.999 时整体缩放（与 TTS 页落盘一致） */
fun peakNorm(a: FloatArray): FloatArray {
    var peak = 0f; for (v in a) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
    if (peak <= 0.999f) return a
    val g = 0.999f / peak; return FloatArray(a.size) { a[it] * g }
}
