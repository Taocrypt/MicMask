package com.taocrypt.micmask.desktop

import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmPlayout

/**
 * 电脑端接收用的自适应抖动缓冲。第 5 轮起存储 / 漂移 / PLC 交给与手机共用的 [MmPlayout]（app/…/link/MmLinkProto.kt），
 * 这里只保留电脑端自己的「目标水位」规则：
 *  - 目标 = max(2×抖动 + 20 ms, 最近 10 秒最大到达间隔 − 10) 按传输方式夹在 UDP 30–150 / TCP 60–250 ms，再加断流补偿
 *    （每次断流 +10 ms，UDP 最多 +60、TCP 最多 +100；30 秒没断流后每 5 秒回落 5 ms）；
 *  - TCP（EasyTier 全程 TCP、队头阻塞）时音频一阵一阵到，目标要覆盖最大到达间隔；
 *  - 漂移：共享 MmDriftCtl 看 1 秒窗口的最低水位，低能量段整帧丢 / 补，一直有声（音乐）时在有声段做 5–15 ms 的 WSOLA 式平滑拼接
 *    （第 2 轮评估时共享版只在无声处丢，连续音水位涨到 390 ms；现在同一用例最高约 90 ms，旧 DeskPlayout 104 ms）；
 *  - 断流：PLC 镜像衰减 10 ms 后静音、重新预缓冲；硬上限 400 ms。
 * 所有方法线程安全（网络线程写、播放线程读）。
 */
class DeskPlayout(private val sr: Int = MmLink.SR) {
    private val pb = MmPlayout(targetMs = 30, hardMs = 400, sr = sr)

    @Volatile var jitterMs = 0f
    /** B4（12-09 第二批）：延迟模式 0 延迟优先 / 1 平衡（默认）/ 2 稳定优先，见 [bounds] */
    @Volatile var mode = 1
    /** 音频经 TCP 到达（UDP 不通 / 隧道只走 TCP）：水位下限、上限更高 */
    @Volatile var tcp = false
    // 最近 10 秒每秒最大到达间隔（毫秒）
    private val gapMax = IntArray(10)
    private var gapSec = 0L
    private var lastWriteNs = 0L
    private var boostMs = 0
    private var lastUnderruns = 0L
    private var clock = 0L   // 读过的样本数（不依赖墙钟，自测可快进）
    private var lastUnderrunAt = 0L

    val underruns get() = pb.underruns
    val trimmedMs get() = pb.trimmedMs
    val insertedMs get() = pb.insertedMs
    val smoothOps get() = pb.smoothOps
    val plcFrames get() = pb.plcFrames

    fun targetMs(): Int {
        val b = bounds(mode, tcp)
        val gap = synchronized(this) { gapMax.max() } - 10
        return maxOf((2 * jitterMs + 20).toInt(), gap).coerceIn(b.lo, b.hi) + boostMs.coerceAtMost(b.boostMax)
    }

    /** 目标水位下限 / 上限 / 断流补偿上限（毫秒） */
    data class Bounds(val lo: Int, val hi: Int, val boostMax: Int)

    companion object {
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
    /** 最近 10 秒最大到达间隔（日志用） */
    @Synchronized fun peakGapMs() = gapMax.max()

    private fun noteArrival() {
        val now = System.nanoTime()
        if (lastWriteNs != 0L) {
            val g = ((now - lastWriteNs) / 1_000_000).toInt().coerceIn(0, 1000)
            val sec = now / 1_000_000_000L
            if (sec != gapSec) { val steps = (sec - gapSec).coerceIn(1, 10).toInt(); repeat(steps) { i -> gapMax[((gapSec + 1 + i) % 10).toInt()] = 0 }; gapSec = sec }
            val b = (sec % 10).toInt(); if (g > gapMax[b]) gapMax[b] = g
        }
        lastWriteNs = now
    }
    fun size() = pb.size()
    fun sizeMs() = pb.sizeMs()
    /** 最近 1 秒的最低水位（STATS.bufMs 用） */
    fun lowWaterMs() = pb.lowWaterMs()
    fun clear() { synchronized(this) { gapMax.fill(0); lastWriteNs = 0L }; pb.clear() }

    fun write(s: ShortArray, off: Int = 0, len: Int = s.size) {
        synchronized(this) { noteArrival() }
        pb.targetMs = targetMs()
        pb.write(s, off, len)
    }

    /** 总是填满 [len]（不够的补 PLC / 静音），返回其中真实音频的样本数 */
    fun read(dst: ShortArray, len: Int): Int {
        pb.targetMs = targetMs()
        val k = pb.read(dst, len)
        synchronized(this) {
            clock += len
            val u = pb.underruns
            if (u > lastUnderruns) { boostMs = (boostMs + 10 * (u - lastUnderruns).toInt()).coerceAtMost(bounds(mode, tcp).boostMax); lastUnderruns = u; lastUnderrunAt = clock }
            // 30 秒没断流，补偿每 5 秒回落 5 ms
            if (boostMs > 0 && clock - lastUnderrunAt > 30L * sr) { boostMs -= 5; lastUnderrunAt = clock - 25L * sr }
        }
        return k
    }
}
