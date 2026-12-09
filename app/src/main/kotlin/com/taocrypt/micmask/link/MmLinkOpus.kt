package com.taocrypt.micmask.link

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal

/*
 * MicMask Link 的 Opus 编解码（Concentus 1.0.2：libopus 的纯 Java 移植，BSD-3-Clause，手机与电脑共用）。
 * 48 kHz 单声道、10 ms 一帧（480 样本）、VOIP 模式、带内 FEC 开、DTX 关（静音段也照常出包，接收端判断断流更简单）。
 * 协议修订 2（B9b 立体声）：[channels] = 2 时用 AUDIO 模式 + MUSIC 信号（音乐 / 直播），数据为 L/R 交错，每声道仍是 480 样本；
 * 单声道（默认）的参数与以前逐项相同。
 */
class MmOpusEncoder(bitrate: Int = DEFAULT_BITRATE, complexity: Int = 5, val channels: Int = 1) {
    // 构造参数另存为 kbps / cx：写成 val bitrate 会在下面 apply 里被 OpusEncoder 自己的 bitrate / complexity 属性遮住（沙箱单测踩到）
    private val kbps = bitrate
    private val cx = complexity
    private var enc = make()
    private fun make() = OpusEncoder(MmLink.SR, channels, if (channels == 2) OpusApplication.OPUS_APPLICATION_AUDIO else OpusApplication.OPUS_APPLICATION_VOIP).apply {
        setBitrate(kbps)
        setComplexity(cx)
        setUseInbandFEC(true)
        setPacketLossPercent(10)
        setUseDTX(false)
        setSignalType(if (channels == 2) OpusSignal.OPUS_SIGNAL_MUSIC else OpusSignal.OPUS_SIGNAL_VOICE)
    }
    private val out = ByteArray(1500)
    private val silence = ShortArray(MmLink.FRAME * channels)

    /** 编码出错（[encodeSafe] 捕获、已重建编码器）的累计次数 */
    var errors = 0L; private set
    /** 最近一次编码出错的异常（日志用） */
    @Volatile var lastError: Throwable? = null; private set
    /** 仅测试用：接下来 N 次 [encode] 直接抛 AssertionError（模拟 Concentus 内部断言） */
    internal var testFailNext = 0

    /** 编码一帧（必须正好 480 样本 / 声道；双声道时 [pcm] 从 [off] 起是 960 个交错样本）→ Opus 包。出错时抛出（见 [encodeSafe]） */
    fun encode(pcm: ShortArray, off: Int = 0): ByteArray {
        if (testFailNext > 0) { testFailNext--; throw AssertionError("test") }
        val n = enc.encode(pcm, off, MmLink.FRAME, out, 0, out.size)
        return out.copyOf(n)
    }

    /**
     * 12-09 真机：Concentus 把 libopus 只在调试版启用的内部断言（silk_assert）常开，个别输入（响度大、变声引擎重启后的第一块等）会让
     * 编码抛 java.lang.AssertionError（PitchAnalysisCore / Filters.silk_prefilter），而且出错后编码器内部状态已坏、之后每帧都会再抛（沙箱复现）。
     * 这里捕获任何异常（含 Error；只放过 VirtualMachineError，如内存不足）→ 丢掉旧编码器、新建一个，这一帧用新编码器编一帧静音
     * （接收端照常收到连续的包，只是这 10 ms 无声）；静音也编不出时返回 null（调用方跳过这一帧，接收端按丢包补）。
     * 正常时与 [encode] 完全相同。
     */
    fun encodeSafe(pcm: ShortArray, off: Int = 0): ByteArray? = try { encode(pcm, off) } catch (t: Throwable) {
        if (t is VirtualMachineError) throw t
        errors++; lastError = t
        runCatching { enc = make() }
        runCatching { encode(silence, 0) }.getOrNull()
    }

    companion object { const val DEFAULT_BITRATE = 48_000 }
}

/** [channels] = 2 时输出 L/R 交错（480 × 2）；单声道解码器也能解双声道包（解成混音，旧版行为，探针 T5a） */
class MmOpusDecoder(val channels: Int = 1) {
    private var dec = OpusDecoder(MmLink.SR, channels)
    var plcFrames = 0L; private set
    var fecFrames = 0L; private set

    /** 解码出错（[decode] 抛出后调用方 [reset] 重建）的累计次数 */
    var errors = 0L; private set
    /** 仅测试用：接下来 N 次 [decode] 直接抛 AssertionError */
    internal var testFailNext = 0

    /** 解码出错后调用：丢掉内部状态、新建解码器（Concentus 断言 / 坏包后状态可能已坏，与编码侧同理） */
    fun reset() { errors++; runCatching { dec = OpusDecoder(MmLink.SR, channels) } }

    fun decode(pkt: ByteArray): ShortArray {
        if (testFailNext > 0) { testFailNext--; throw AssertionError("test") }
        val o = ShortArray(MmLink.FRAME * channels)
        val n = dec.decode(pkt, 0, pkt.size, o, 0, MmLink.FRAME, false)
        return if (n == MmLink.FRAME) o else o.copyOf((n * channels).coerceAtLeast(0))
    }

    /**
     * 丢了 [lost] 帧、下一包是 [next]：最后一帧用 next 里的带内 FEC 恢复，更早的用 PLC 补；最多补 [maxConceal] 帧（之后由抖动缓冲当断流处理）。
     */
    fun conceal(lost: Int, next: ByteArray?, maxConceal: Int = 5): List<ShortArray> {
        val k = lost.coerceAtMost(maxConceal)
        val r = ArrayList<ShortArray>(k)
        for (i in 0 until k) {
            val o = ShortArray(MmLink.FRAME * channels)
            val useFec = i == k - 1 && next != null
            runCatching {
                if (useFec) { dec.decode(next, 0, next.size, o, 0, MmLink.FRAME, true); fecFrames++ }
                else { dec.decode(null, 0, 0, o, 0, MmLink.FRAME, false); plcFrames++ }
            }.onFailure { if (it is VirtualMachineError) throw it; reset() }
            r.add(o)
        }
        return r
    }
}
