package com.taocrypt.micmask

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue

/**
 * TTS 页「边生成边播」（阶段 C2-19）：接 [TtsHub.AudioSink] 送来的 PCM 块，用 AudioTrack（MODE_STREAM、float）顺序播放。
 *
 * - 先攒够 [prebufferMs] 再开播：GSV 在旗舰机上 RTF≈1，一开始就播很容易在段与段之间断音；攒一小段换来更连贯。
 *   合成结束（[finish]）时不够也立刻开播。
 * - AudioTrack 缓冲取最小缓冲的 2 倍：流式轨道要把缓冲填满才真正出声（AudioFlinger 的 filling 状态），缓冲越大首响越晚；
 *   Android 12+ 另设起播门限为最小值。
 * - 起播等待（[holdUntil]，2026-12-30）：编排层估计「现在开播后面会断粮」时给一个开播时刻，攒够预缓冲后再等到那时；合成结束（[finish]）立刻开播。
 * - 断粮（合成跟不上）时 AudioTrack 自己输出静音，下一段到了接着播，听起来是一个稍长的停顿。2026-12-30 起每次断粮都记日志
 *   （开播后第几毫秒、停了多久），播完记一行汇总（首块、开播、断粮次数 / 总时长），GSV / M5 都一样，下一份真机日志直接看卡在哪。
 * - 播放不做整段峰值归一化（还没合成完不知道峰值），只削顶到 ±1；落盘的 WAV 仍按整段归一化，两者音量可能略有差别。
 *
 * 所有方法可在任意线程调用；[onDone] 在主线程回调（播完或被 [stop]）。一个实例只播一次。
 */
class TtsStreamPlayer(private val prebufferMs: Int = DEFAULT_PREBUFFER_MS, private val onDone: () -> Unit = {}) {
    companion object {
        const val DEFAULT_PREBUFFER_MS = 400
        /** 比这短的空档不算断粮（播放头位置的读数有十几毫秒的抖动） */
        const val UNDERRUN_MIN_MS = 40L
        private val END = FloatArray(0)

        /**
         * 播放线程等下一块时估计断粮时长：开始等时音轨里还剩 [bufferedMs] 没播，等了 [waitedMs] 才来，空出来的就是断粮。纯函数，可单测。
         */
        fun underrunMs(bufferedMs: Long, waitedMs: Long): Long = (waitedMs - bufferedMs.coerceAtLeast(0)).coerceAtLeast(0)
    }

    private val createdAt = System.currentTimeMillis()
    @Volatile private var firstPushAt = 0L
    @Volatile private var startedAt = 0L
    /** 断粮次数与总时长（毫秒），开播之后才算 */
    @Volatile var underruns = 0; private set
    @Volatile var underrunTotalMs = 0L; private set

    private val q = LinkedBlockingQueue<FloatArray>()
    @Volatile private var stopped = false
    @Volatile private var track: AudioTrack? = null
    @Volatile var sampleRate = 0; private set
    /** 已交给 AudioTrack 的样本数 */
    @Volatile var written = 0L; private set
    /** 已收到的样本数（含还在队列里的） */
    @Volatile var received = 0L; private set
    @Volatile var started = false; private set
    /** 起播等待到这个时刻（[System.currentTimeMillis]）；0 = 不等。开播后不再看 */
    @Volatile private var holdUntilMs = 0L
    /** 实际因起播等待多等的毫秒数（攒够预缓冲之后） */
    @Volatile var heldMs = 0L; private set
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var doneSent = false

    /** 已播放的毫秒数（没开播为 0） */
    fun positionMs(): Int {
        val t = track ?: return 0
        val sr = sampleRate.takeIf { it > 0 } ?: return 0
        return runCatching { (t.playbackHeadPosition.toLong() and 0xffffffffL) * 1000 / sr }.getOrDefault(0L).toInt()
    }

    /** 已收到的音频总长（毫秒） */
    fun receivedMs(): Int = if (sampleRate > 0) (received * 1000 / sampleRate).toInt() else 0

    @Synchronized fun push(pcm: FloatArray, sr: Int) {
        if (stopped || pcm.isEmpty()) return
        if (thread == null) {
            firstPushAt = System.currentTimeMillis()
            sampleRate = sr
            thread = Thread({ loop() }, "tts-stream").also { it.start() }
        }
        if (sr != sampleRate) { L.w("TtsStreamPlayer 采样率变化 $sampleRate→$sr，忽略此块"); return }
        received += pcm.size
        q.put(pcm)
    }

    /** 起播等待提示（见 [TtsHub.AudioSink.holdUntil]）；可多次调用，开播后忽略 */
    fun holdUntil(epochMs: Long) { if (!started) holdUntilMs = epochMs }

    /** 合成结束：播完剩下的就结束 */
    @Synchronized fun finish() {
        if (thread == null) { fireDone(); return }
        q.put(END)
    }

    /** 立刻停（新的一次合成、离开页面、开始试听别的） */
    fun stop() {
        stopped = true
        q.clear(); q.put(END)
        track?.let { t -> runCatching { t.pause(); t.flush() } }
        if (thread == null) fireDone()
    }

    private fun fireDone() { if (!doneSent) { doneSent = true; main.post(onDone) } }

    private fun loop() {
        val sr = sampleRate
        val t = runCatching { open(sr) }.getOrElse { L.e("TtsStreamPlayer 打开 AudioTrack 失败", it); stopped = true; fireDone(); return }
        track = t
        try {
            val pre = ArrayList<FloatArray>()
            var preN = 0L
            val need = sr.toLong() * prebufferMs / 1000
            var ended = false
            // 1. 攒预缓冲；再按起播等待提示等到开播时刻（期间照收；合成结束就不等）
            var tReady = 0L
            while (!stopped) {
                val now = System.currentTimeMillis()
                if (preN >= need) {
                    if (tReady == 0L) tReady = now
                    if (now >= holdUntilMs) break
                }
                val b = if (preN < need) q.take() else q.poll(minOf(50L, (holdUntilMs - now).coerceAtLeast(1)), java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                if (b === END) { ended = true; break }
                pre.add(b); preN += b.size
            }
            if (stopped) return
            if (tReady > 0) heldMs = (System.currentTimeMillis() - tReady).coerceAtLeast(0)
            startedAt = System.currentTimeMillis()
            L.i("TtsStreamPlayer 开播：创建后 ${startedAt - createdAt} ms（首块 ${firstPushAt - createdAt} ms 到），已攒 ${preN * 1000 / sr} ms" +
                (if (heldMs > 0) "，起播等待 $heldMs ms" else "") + (if (ended) "，合成已结束" else ""))
            started = true
            // 先 play() 再写：不在播放状态时 WRITE_BLOCKING 也是非阻塞的，预缓冲比音轨缓冲大，先写会写满返回 0（见 PcmWrite）。
            // 开播后音轨等起播门限 / 缓冲填满才真正出声，预缓冲已在手里，一口气写进去，效果同「攒够再播」。
            t.play()
            for (b in pre) write(t, b)
            // 2. 边收边播；队列空着时记下音轨里还剩多少没播，下一块来晚了就是断粮
            while (!ended && !stopped) {
                var b = q.poll()
                if (b == null) {
                    val tw = System.currentTimeMillis()
                    val buffered = (written - head(t)).coerceAtLeast(0) * 1000 / sr
                    b = q.take()
                    if (b === END || stopped) break
                    val gap = underrunMs(buffered, System.currentTimeMillis() - tw)
                    if (gap >= UNDERRUN_MIN_MS) {
                        underruns++; underrunTotalMs += gap
                        L.i("TtsStreamPlayer 断粮 #$underruns：开播后 ${tw + buffered - startedAt} ms（音频 ${written * 1000 / sr} ms 处）停了约 $gap ms")
                    }
                }
                if (b === END) break
                write(t, b)
            }
            if (stopped) return
            // 3. 播完：不再写入，等播放头追上已写入的（最多多等 2 秒），再 stop
            val deadline = System.currentTimeMillis() + (written - head(t)).coerceAtLeast(0) * 1000 / sr + 2000
            while (!stopped && head(t) < written && System.currentTimeMillis() < deadline) Thread.sleep(30)
            L.i("TtsStreamPlayer 播完：音频 ${written * 1000 / sr} ms，首块 ${firstPushAt - createdAt} ms，开播 ${startedAt - createdAt} ms，" +
                "断粮 $underruns 次共 $underrunTotalMs ms，音轨 underrun ${runCatching { t.underrunCount }.getOrDefault(-1)}")
            runCatching { t.stop() }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            L.e("TtsStreamPlayer 播放出错", e)
        } finally {
            runCatching { t.release() }
            track = null
            fireDone()
        }
    }

    private fun head(t: AudioTrack): Long = runCatching { t.playbackHeadPosition.toLong() and 0xffffffffL }.getOrDefault(Long.MAX_VALUE)

    @Volatile private var zeroLogged = false
    @Volatile private var problemLogged = false

    private fun write(t: AudioTrack, b: FloatArray) {
        // 只削顶，不改原数组（原数组还要拼成整段落盘）
        val c = FloatArray(b.size)
        for (i in b.indices) c[i] = b[i].coerceIn(-1f, 1f)
        val sink = object : PcmWrite.Sink {
            override fun write(buf: FloatArray, off: Int, len: Int) = t.write(buf, off, len, AudioTrack.WRITE_BLOCKING)
            override val playing get() = runCatching { t.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
            override fun play() { if (!stopped) runCatching { t.play() } }
            override fun describe() = trackState(t)
        }
        val n = PcmWrite.writeFully(sink, c, cancelled = { stopped },
            onProblem = { msg -> if (!problemLogged) { problemLogged = true; L.w("TtsStreamPlayer $msg") } },
            onZero = { if (!zeroLogged && !stopped) { zeroLogged = true; L.i("TtsStreamPlayer write=0（缓冲满，已重试）；${trackState(t)}") } })
        written += n
    }

    private fun trackState(t: AudioTrack): String = runCatching {
        "playState=${t.playState} state=${t.state} bufFrames=${t.bufferSizeInFrames} head=${head(t)} written=$written " +
            "underruns=${t.underrunCount} stopped=$stopped"
    }.getOrDefault("（读音轨状态失败）")

    private fun open(sr: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(min * 2)
            .build()
        if (Build.VERSION.SDK_INT >= 31) runCatching { t.setStartThresholdInFrames(minOf(t.bufferSizeInFrames, sr / 50)) }
        return t
    }
}
