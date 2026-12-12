package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmPlayout
import com.taocrypt.micmask.link.MmPlayoutN

/**
 * 电脑端接收用的自适应抖动缓冲。第 5 轮起存储 / 漂移 / PLC 交给与手机共用的 [MmPlayout]（app/…/link/MmLinkProto.kt），
 * 这里只保留电脑端自己的「目标水位」规则：
 *  - 目标 = max(2×抖动 + 20 ms, 到达间隔尖峰 − 10) 按传输方式夹在 UDP 30–150 / TCP 60–250 ms，再加断流补偿
 *    （每次断流 +10 ms，UDP 最多 +60、TCP 最多 +100；没断流一段时间后每 5 秒回落 5 ms）；
 *  - 到达间隔尖峰（win-alpha.9 草稿）：平衡 / 稳定优先看最近 60 秒每秒最大到达间隔（平衡取第二大，单次离群不算），延迟优先仍看最近 10 秒最大值；
 *    补偿回落等待平衡 / 稳定优先 60 秒、延迟优先 30 秒。12-09 实测 Wi-Fi 每 30–60 秒来一次 50–460 ms 的尖峰，旧规则 10 秒后就把水位降回 30–50 ms、
 *    漂移裁剪再把多出的缓冲裁掉（50 分钟裁 3.8 s），下一次尖峰就断流（50 分钟 59 次）；
 *  - TCP（EasyTier 全程 TCP、队头阻塞）时音频一阵一阵到，目标要覆盖最大到达间隔；
 *  - 漂移：共享 MmDriftCtl 看 1 秒窗口的最低水位，低能量段整帧丢 / 补，一直有声（音乐）时在有声段做 5–15 ms 的 WSOLA 式平滑拼接
 *    （第 2 轮评估时共享版只在无声处丢，连续音水位涨到 390 ms；现在同一用例最高约 90 ms，旧 DeskPlayout 104 ms）；
 *  - 断流：PLC 镜像衰减 10 ms 后静音、重新预缓冲；硬上限 400 ms。
 * 所有方法线程安全（网络线程写、播放线程读）。
 *
 * 协议修订 2（B9b 立体声，按需）：收到双声道帧时（[writeCh] ch = 2）改用共享的 [MmPlayoutN]（L/R 交错，同一套水位 / 漂移规则），
 * 单声道时仍是原来的 [MmPlayout]（逐行旧路径）。输入格式变了就清掉另一个缓冲（重新预缓冲一次）。播放器用 [readCh] 按自己的声道数取：
 * 单声道源读给双声道设备 = 复制到两个声道（与旧版相同），双声道源读给单声道设备 = (L+R)/2。
 */
class DeskPlayout(private val sr: Int = MmLink.SR) : PcmSource {
    private val pb = MmPlayout(targetMs = 30, hardMs = 400, sr = sr)
    @Volatile private var pbN: MmPlayoutN? = null
    /** 当前写入的是双声道（[writeCh] ch = 2） */
    @Volatile var stereo = false; private set
    override val srcChannels get() = if (stereo) 2 else 1
    private var tmp = ShortArray(0)

    @Volatile var jitterMs = 0f
    /** B4（12-09 第二批）：延迟模式 0 延迟优先 / 1 平衡（默认）/ 2 稳定优先，见 [bounds] */
    @Volatile var mode = 1
    /** 音频经 TCP 到达（UDP 不通 / 隧道只走 TCP）：水位下限、上限更高 */
    @Volatile var tcp = false
    // 最近 60 秒每秒最大到达间隔（毫秒），按秒环形
    private val gapMax = IntArray(GAP_SEC)
    private var gapSec = 0L
    private var lastWriteNs = 0L
    private var boostMs = 0
    private var lastUnderruns = 0L
    private var clock = 0L   // 读过的样本数（不依赖墙钟，自测可快进）
    private var lastUnderrunAt = 0L

    val underruns get() = pb.underruns + (pbN?.underruns ?: 0)
    val trimmedMs get() = pb.trimmedMs + (pbN?.trimmedMs ?: 0)
    val insertedMs get() = pb.insertedMs + (pbN?.insertedMs ?: 0)
    val smoothOps get() = pb.smoothOps + (pbN?.smoothOps ?: 0)
    val plcFrames get() = pb.plcFrames + (pbN?.plcFrames ?: 0)

    fun targetMs(): Int {
        val b = bounds(mode, tcp)
        val gap = synchronized(this) { spikeMs(gapMax, gapSec, mode) } - 10
        return maxOf((2 * jitterMs + 20).toInt(), gap).coerceIn(b.lo, b.hi) + boostMs.coerceAtMost(b.boostMax)
    }

    /** 目标水位下限 / 上限 / 断流补偿上限（毫秒） */
    data class Bounds(val lo: Int, val hi: Int, val boostMax: Int)

    companion object {
        const val GAP_SEC = 60
        /**
         * 到达间隔尖峰（纯函数，自测覆盖）：[ring] 为按秒环形的每秒最大到达间隔，[nowSec] 为当前秒。
         * 延迟优先只看最近 10 秒最大值；平衡看 60 秒里第二大（一次离群尖峰不抬高水位一分钟）；稳定优先看 60 秒最大值。
         */
        fun spikeMs(ring: IntArray, nowSec: Long, mode: Int): Int {
            val n = ring.size
            if (mode == 0) { var m = 0; for (i in 0 until minOf(10, n)) m = maxOf(m, ring[(((nowSec - i) % n + n) % n).toInt()]); return m }
            var a = 0; var b = 0
            for (v in ring) { if (v > a) { b = a; a = v } else if (v > b) b = v }
            return if (mode == 2) a else b
        }
        /** 补偿开始回落前要多久没断流（样本数换算前的秒数） */
        fun boostHoldSec(mode: Int) = if (mode == 0) 30 else 60
        /**
         * B4：延迟模式 → 水位范围（纯函数，自测覆盖）。平衡 = 以前的固定值（UDP 30–150 / TCP 60–250，补偿 60 / 100）；
         * 延迟优先压低下限和补偿（Wi-Fi 下断流会多）；稳定优先抬高下限（多 30–40 ms 延迟换更少断流）。
         */
        fun bounds(mode: Int, tcp: Boolean): Bounds = when (mode) {
            0 -> if (tcp) Bounds(40, 180, 60) else Bounds(20, 100, 30)
            2 -> if (tcp) Bounds(100, 300, 150) else Bounds(60, 200, 100)
            else -> if (tcp) Bounds(60, 250, 100) else Bounds(30, 150, 60)
        }
    }
    /** 当前延迟模式下用于水位的到达间隔尖峰（日志用） */
    @Synchronized fun peakGapMs() = spikeMs(gapMax, gapSec, mode)

    private fun noteArrival() {
        val now = System.nanoTime()
        if (lastWriteNs != 0L) {
            val g = ((now - lastWriteNs) / 1_000_000).toInt().coerceIn(0, 1000)
            val sec = now / 1_000_000_000L
            if (sec != gapSec) { val steps = (sec - gapSec).coerceIn(1, GAP_SEC.toLong()).toInt(); repeat(steps) { i -> gapMax[((gapSec + 1 + i) % GAP_SEC).toInt()] = 0 }; gapSec = sec }
            val b = (sec % GAP_SEC).toInt(); if (g > gapMax[b]) gapMax[b] = g
        }
        lastWriteNs = now
    }
    fun size() = pbN?.takeIf { stereo }?.size() ?: pb.size()
    fun sizeMs() = pbN?.takeIf { stereo }?.sizeMs() ?: pb.sizeMs()
    /** 最近 1 秒的最低水位（STATS.bufMs 用） */
    fun lowWaterMs() = pbN?.takeIf { stereo }?.lowWaterMs() ?: pb.lowWaterMs()
    fun clear() { synchronized(this) { gapMax.fill(0); lastWriteNs = 0L }; pb.clear(); pbN?.clear(); stereo = false }

    fun write(s: ShortArray, off: Int = 0, len: Int = s.size) {
        synchronized(this) { noteArrival() }
        if (stereo) { stereo = false; pbN?.clear() }   // 双声道 → 单声道：回到旧路径
        pb.targetMs = targetMs()
        pb.write(s, off, len)
    }

    /** 修订 2：写 [ch] 声道交错样本（[len] = 交错样本总数）。ch = 1 等于 [write] */
    fun writeCh(s: ShortArray, ch: Int, off: Int = 0, len: Int = s.size - off) {
        if (ch != 2) { write(s, off, len); return }
        synchronized(this) { noteArrival() }
        val n = pbN ?: MmPlayoutN(2, targetMs = 30, hardMs = 400, sr = sr).also { pbN = it }
        if (!stereo) { stereo = true; pb.clear() }
        n.targetMs = targetMs()
        n.write(s, off, len / 2)
    }

    /** 总是填满 [len]（不够的补 PLC / 静音），返回其中真实音频的样本数（单声道读法；双声道源时 (L+R)/2） */
    fun read(dst: ShortArray, len: Int): Int = readCh(dst, len, 1)

    /** [PcmSource]：填满 [frames] 个样本帧、按 [ch] 声道交错写进 [dst]，返回真实音频帧数 */
    override fun readCh(dst: ShortArray, frames: Int, ch: Int): Int {
        val tgt = targetMs()
        val n = pbN
        val k = if (stereo && n != null) {
            n.targetMs = tgt
            if (ch == 2) n.read(dst, frames)
            else synchronized(this) {
                if (tmp.size < frames * 2) tmp = ShortArray(frames * 2)
                val r = n.read(tmp, frames)
                for (i in 0 until frames) dst[i] = ((tmp[2 * i] + tmp[2 * i + 1]) / 2).toShort()
                r
            }
        } else {
            pb.targetMs = tgt
            if (ch == 1) pb.read(dst, frames)
            else {
                val r = pb.read(dst, frames)
                for (i in frames - 1 downTo 0) { val v = dst[i]; dst[2 * i] = v; dst[2 * i + 1] = v }   // 从后往前，原地展开
                r
            }
        }
        synchronized(this) {
            clock += frames
            val u = underruns
            if (u > lastUnderruns) { boostMs = (boostMs + 10 * (u - lastUnderruns).toInt()).coerceAtMost(bounds(mode, tcp).boostMax); lastUnderruns = u; lastUnderrunAt = clock }
            // 一段时间（延迟优先 30 秒、其余 60 秒）没断流，补偿每 5 秒回落 5 ms
            val hold = boostHoldSec(mode).toLong()
            if (boostMs > 0 && clock - lastUnderrunAt > hold * sr) { boostMs -= 5; lastUnderrunAt = clock - (hold - 5) * sr }
        }
        return k
    }
}

/**
 * 播放器的音源（修订 2）：[DeskPlayout]（单台，与旧版同一路径）或 [RxMixer]（多台混音）。
 * [readCh] 总是填满 [frames] 个样本帧（不够补 PLC / 静音），返回真实音频帧数；[srcChannels] = 音源当前是不是双声道（播放器据此按需改开双声道）。
 */
interface PcmSource {
    fun readCh(dst: ShortArray, frames: Int, ch: Int): Int
    val srcChannels: Int
}
