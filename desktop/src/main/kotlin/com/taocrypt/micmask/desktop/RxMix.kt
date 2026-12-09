package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmSession
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tanh

/*
 * 协议修订 2（B9a）：多台手机同时接收并混音（电脑端）。线格式不变，只用共享 MmLinkServer 的 maxSessions。
 *  - 每台手机一条 [RxStrip]：自己的 [DeskPlayout]（各自的水位 / 漂移裁剪，按同一个声卡时钟拉取）、电平、音量、静音；
 *  - [RxMixer] 是播放器的音源（[PcmSource]）：每 10 ms 从各 strip 各取一帧，按增益求和，超过 −1 dBFS 才软限幅（[MixMath.softLimit]），
 *    手机离开时用它缓冲里剩下的声音做 10 ms 线性淡出后再移除（不爆音）；
 *  - 「多台同时接收」关着时不经过这里：所有会话写同一个 DeskLink.playBuf，播放器直接读它（与旧版同一路径）。
 */

/** 一台手机的混音通道 */
class RxStrip(val ses: MmSession) {
    val buf = DeskPlayout()
    val level = AudioIO.Level()
    /** 这台手机的音量（dB，−12 ~ +12）与静音（只在本次运行里） */
    @Volatile var gainDb = 0f
    @Volatile var muted = false
    /** 会话已结束：下一次混音时淡出后移除 */
    @Volatile var leaving = false
    val joinedAt = System.currentTimeMillis()
    val key: String get() = ses.peerId
}

/** 混音用的纯函数（自测覆盖，不调 tr()） */
object MixMath {
    /** −1 dBFS */
    val THRESH = (32767 * 10.0.pow(-1.0 / 20)).toInt()

    /** 软限幅：|x| ≤ −1 dBFS 原样；超过的部分用 tanh 压进剩余的 1 dB 余量（单调、连续、永不超过 32767） */
    fun softLimit(x: Int): Int {
        val a = abs(x)
        if (a <= THRESH) return x
        val room = 32767 - THRESH
        val y = THRESH + (room * tanh((a - THRESH).toDouble() / room)).toInt()
        return if (x < 0) -y.coerceAtMost(32767) else y.coerceAtMost(32767)
    }

    fun gainOf(db: Float): Float = if (db == 0f) 1f else 10.0.pow(db / 20.0).toFloat()

    /**
     * 把各路（已按声道交错、长度相同）按各自增益混到 [out]，返回这一帧被限幅的样本数。[fades] 非空时对应那一路做线性淡出（1 → 0）。
     */
    fun mix(srcs: List<ShortArray>, gains: FloatArray, fades: BooleanArray, out: ShortArray, n: Int, ch: Int): Int {
        var lim = 0
        val frames = n / ch
        for (i in 0 until n) {
            var acc = 0f
            for (k in srcs.indices) {
                var v = srcs[k][i] * gains[k]
                if (fades[k]) v *= (frames - i / ch).toFloat() / frames
                acc += v
            }
            val xi = acc.toInt().coerceIn(-1_000_000, 1_000_000)
            val y = softLimit(xi)
            if (y != xi) lim++
            out[i] = y.toShort()
        }
        return lim
    }
}

/** 多台手机的混音器（播放器音源） */
class RxMixer : PcmSource {
    private val strips = java.util.concurrent.CopyOnWriteArrayList<RxStrip>()
    /** 限幅的样本数（累计；日志每 10 秒报差值） */
    @Volatile var limited = 0L; private set
    private var bufs = ArrayList<ShortArray>()

    fun list(): List<RxStrip> = strips.filter { !it.leaving }
    fun of(s: MmSession): RxStrip? = strips.firstOrNull { it.ses === s }
    fun add(s: MmSession): RxStrip = of(s) ?: RxStrip(s).also { strips.add(it) }
    /** 会话结束：标记淡出（下一帧混音时淡出并移除） */
    fun leave(s: MmSession) { of(s)?.leaving = true }
    fun clear() { strips.clear() }

    override val srcChannels: Int get() = if (strips.any { it.buf.stereo }) 2 else 1

    override fun readCh(dst: ShortArray, frames: Int, ch: Int): Int {
        val cur = strips.toList()
        val n = frames * ch
        if (cur.isEmpty()) { java.util.Arrays.fill(dst, 0, n, 0); return 0 }
        while (bufs.size < cur.size) bufs.add(ShortArray(n))
        val srcs = ArrayList<ShortArray>(cur.size)
        val gains = FloatArray(cur.size); val fades = BooleanArray(cur.size)
        var real = 0
        for ((i, st) in cur.withIndex()) {
            if (bufs[i].size < n) bufs[i] = ShortArray(n)
            val b = bufs[i]
            val k = st.buf.readCh(b, frames, ch)
            if (k > real) real = k
            gains[i] = if (st.muted) 0f else MixMath.gainOf(st.gainDb)
            fades[i] = st.leaving
            if (!st.muted && !st.leaving) st.level.observe(b, n)
            srcs.add(b)
        }
        limited += MixMath.mix(srcs, gains, fades, dst, n, ch)
        for (st in cur) if (st.leaving) strips.remove(st)
        return real
    }
}

/** E8（协议修订 2）：一台手机的音色状态（电脑是控制方），Compose 用 */
data class PhoneVoice(
    val key: String,
    val name: String,
    /** 0 手机版本较旧（没声明 CAP_VOICE）/ 1 手机没允许 / 2 可切换 */
    val level: Int,
    val items: List<com.taocrypt.micmask.link.MmVoiceItem> = emptyList(),
    val cur: String = "",
    val curLabel: String = "",
    val state: Int = 0,
    /** 正在切换到的音色 id（"" = 没有） */
    val pending: String = "",
    /** 最近一条结果（已按界面语言） */
    val msg: String = "",
    val msgErr: Boolean = false,
    /** 「为对方变声」在跑时等用户确认的音色 id */
    val confirm: String = "",
)
