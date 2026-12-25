package micmask.core

/**
 * 阶段 B14：WAV → M4A 编码的「输入 / 输出交替循环」，从 AudioIo.encodeAac 抽出来的纯逻辑（单测 AacLoopTest 用假编码器跑）。
 *
 * B12 / B13 为什么慢（读码 + 真机日志算数吻合，推断）：旧循环每一轮先 dequeueInputBuffer(10 ms)、再 dequeueOutputBuffer(10 ms)，
 * **每轮最多取一个输出缓冲**（一个 AAC 帧 = 1024 个样本）。编码器的输入缓冲都被占着（输出没取走它就不收新输入）时，
 * dequeueInputBuffer 每轮白等满 10 ms，于是每编出 1024 个样本就要付一次约 10–20 ms 的等待：
 * B12（48 kHz 单声道 215 s ≈ 10,080 帧）≈ 200 s；B13 ph-1708（44.1 kHz 单声道 217.36 s ≈ 9,360 帧）148 s，约 15.8 ms / 帧。
 * 不是死锁：B13 的 EOS 后还有 5 s 看门狗，但 EOS 前没有看门狗，界面也只有「导出 1/1」没有进度，看起来像卡死。
 *
 * 新循环：
 *  1. 先把**所有**现成的输出取走（超时 0），再把**所有**空的输入缓冲填满（超时 0，每个缓冲按容量送满）；
 *  2. 这一轮什么都没发生时才等一次输出（[waitUs]，默认 10 ms 一档）——输入满着时先等输出，不会死等输入；
 *  3. 看门狗：距上一次「有输出」（数据帧、输出格式、EOS）超过 [stallMs]（默认 30 s）才判失败；编码慢但一直有输出不算；
 *  4. 每轮查一次取消；进度按已编码的样本数（输出帧的时间戳）算；
 *  5. 输出格式（INFO_OUTPUT_FORMAT_CHANGED）到之前出数据、格式变两次都算失败；带 CODEC_CONFIG 的缓冲不写。
 */
object AacLoop {
    /** 和 MediaCodec 的常量同值 */
    const val TRY_AGAIN = -1
    const val FORMAT_CHANGED = -2
    const val BUFFERS_CHANGED = -3

    /** 一个输出缓冲的信息（对应 MediaCodec.BufferInfo） */
    class Out { var size = 0; var ptsUs = 0L; var eos = false; var config = false }

    /** 编码器 + 数据源 + 封装器的最小接口；app 里用 MediaCodec / MediaMuxer 实现，单测用假编码器 */
    interface Enc {
        /** 取一个空的输入缓冲；没有返回 < 0 */
        fun dequeueIn(timeoutUs: Long): Int
        /** 从数据源读最多能装满输入缓冲 [idx] 的帧并送进去（时间戳 [ptsUs]），返回送了多少帧；0 = 数据源读完（这时不送） */
        fun feed(idx: Int, ptsUs: Long): Int
        /** 往输入缓冲 [idx] 送一个空的 EOS */
        fun queueEos(idx: Int, ptsUs: Long)
        /** 取一个输出缓冲：>= 0 为下标并填好 [o]；否则 [TRY_AGAIN] / [FORMAT_CHANGED] / [BUFFERS_CHANGED] */
        fun dequeueOut(o: Out, timeoutUs: Long): Int
        /** 输出格式到了：addTrack + muxer.start */
        fun startMux()
        /** 把输出缓冲 [idx] 写进封装器 */
        fun write(idx: Int, o: Out)
        fun releaseOut(idx: Int)
    }

    class Stall(msg: String) : java.io.IOException(msg)
    class Cancelled : java.io.IOException("已取消")

    /** 跑完一次的统计 */
    class Stats(val fedFrames: Long, val encodedFrames: Long, val outBuffers: Int, val waits: Int, val loops: Int, val ms: Long)

    /**
     * 跑编码循环直到输出 EOS。[totalFrames] 只用于进度；[progress] 每轮最多调一次（参数 0..1，按已编码样本数）。
     * [now] 毫秒时钟（单测用假时钟）。失败抛 [Stall] / [Cancelled] / IllegalStateException。
     */
    fun run(e: Enc, rate: Int, totalFrames: Long, now: () -> Long, cancelled: () -> Boolean = { false },
            progress: (Float) -> Unit = {}, waitUs: Long = 10_000, stallMs: Long = 30_000): Stats {
        val t0 = now()
        var lastOut = t0
        var fed = 0L; var inEos = false; var outEos = false; var muxing = false
        var encoded = 0L; var outBufs = 0; var waits = 0; var loops = 0
        val o = Out()
        var lastP = -1f

        /** 处理一个 dequeueOut 的返回值；有动作返回 true */
        fun handle(oi: Int): Boolean = when {
            oi == FORMAT_CHANGED -> {
                check(!muxing) { "编码器输出格式变了两次" }
                e.startMux(); muxing = true; lastOut = now(); true
            }
            oi == BUFFERS_CHANGED -> true
            oi >= 0 -> {
                lastOut = now()
                if (o.config) o.size = 0
                if (o.size > 0) {
                    check(muxing) { "编码器没给输出格式就出数据" }
                    e.write(oi, o); outBufs++
                    // 已编码样本数：这一帧的起点 + 1024（AAC-LC 一帧），不超过已送的
                    encoded = minOf(fed, maxOf(encoded, o.ptsUs * rate / 1_000_000L + 1024))
                }
                e.releaseOut(oi)
                if (o.eos) { outEos = true; encoded = fed }
                true
            }
            else -> false
        }

        while (!outEos) {
            loops++
            if (cancelled()) throw Cancelled()
            var moved = false
            // 1. 先把现成的输出都取走（不等）
            while (!outEos) { if (!handle(e.dequeueOut(o, 0))) break; moved = true }
            // 2. 再把空的输入缓冲都填上（不等）
            while (!inEos && !outEos) {
                val ii = e.dequeueIn(0)
                if (ii < 0) break
                val pts = M4aPlan.ptsUs(fed, rate)
                val n = e.feed(ii, pts)
                if (n <= 0) { e.queueEos(ii, pts); inEos = true } else fed += n
                moved = true
            }
            if (outEos) break
            // 3. 这一轮什么都没动：等一次输出（输入满着时先等输出）
            if (!moved) { waits++; handle(e.dequeueOut(o, waitUs)) }
            if (outEos) break
            // 4. 看门狗：只看「有没有输出」，编码慢但一直有输出不算
            val idle = now() - lastOut
            if (idle > stallMs) throw Stall("编码器 ${idle / 1000} 秒没有任何输出（已送 $fed/$totalFrames 帧，" +
                "${if (inEos) "EOS 已送" else "EOS 未送"}，${if (muxing) "已开始写文件" else "还没给输出格式"}，已写 $outBufs 个输出）")
            if (totalFrames > 0) {
                val p = (encoded.toFloat() / totalFrames).coerceIn(0f, 1f)
                if (p - lastP >= 0.01f) { lastP = p; progress(p) }
            }
        }
        check(muxing && outBufs > 0) { "没有编码出任何数据" }
        progress(1f)
        return Stats(fed, encoded, outBufs, waits, loops, now() - t0)
    }
}
