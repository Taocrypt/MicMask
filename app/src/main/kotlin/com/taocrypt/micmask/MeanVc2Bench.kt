package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * MeanVC2 P0 测速（feat/meanvc2）：决定要不要接 MeanVC2 引擎。在 App 进程里跑，不经注入、不占麦克风。
 *
 * 输入：内置 CC0 男声（assets/meanvc2/src_male16.pcm，16 kHz），目标：内置女声声纹（emb_female.txt）。
 *  1. 线程扫描：1–4 线程各不限速跑完 10 s，统计每块（160 ms 输入）处理耗时 p50 / p95 / max。
 *  2. 实时：用最快的线程数按 160 ms 节拍循环喂 [seconds] 秒，模拟播放端（攒够 [PREBUF_MS] 开播，空了算断流并顺延），
 *     统计首出延迟、端到端延迟（输入样本到播放样本）、每块耗时、超时块（>160 ms）、断流、负载。
 *  结果写日志（「MeanVC2 测速」开头），实时段转换结果存 16 kHz WAV 供试听（[outFile]）。
 */
object MeanVc2Bench {
    /** 播放端预缓冲：上游建议一块 + 60–100 ms */
    const val PREBUF_MS = 240

    fun outFile(ctx: Context) = File(ctx.cacheDir, "meanvc2-bench.wav")

    private fun source(ctx: Context): FloatArray {
        val b = ctx.assets.open("meanvc2/src_male16.pcm").use { it.readBytes() }
        return FloatArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() / 32768f }
    }

    private fun embedding(ctx: Context): FloatArray =
        ctx.assets.open("meanvc2/emb_female.txt").bufferedReader().use { it.readText() }.trim().split(Regex("\\s+")).map { it.toFloat() }.toFloatArray()

    private fun pct(v: List<Double>, p: Double): Double = if (v.isEmpty()) 0.0 else v.sorted()[((v.size - 1) * p).toInt()]
    private fun f0(d: Double) = "%.0f".format(d)

    class Sweep(val threads: Int, val loadMs: Long, val p50: Double, val p95: Double, val max: Double, val firstOutMs: Int)

    /** [seconds] 实时段时长；[cancel] 返回 true 时尽快停；[onStep] 进度文字 */
    fun run(ctx: Context, seconds: Int, cancel: () -> Boolean, onStep: (String) -> Unit): String {
        val dir = MeanVc2Store.dir(ctx)
        val src = source(ctx); val emb = embedding(ctx)
        val cpu = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} soc=${if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else "?"} cores=${Runtime.getRuntime().availableProcessors()}"
        L.i("MeanVC2 测速：开始 $cpu 实时 ${seconds}s 预缓冲 ${PREBUF_MS}ms，模型 int8 120ms，ODE 3 步")
        val C = MeanVc2Stream.CHUNK
        // 1. 线程扫描
        val sweeps = ArrayList<Sweep>()
        for (th in 1..4) {
            if (cancel()) return "已停止"
            onStep(tr("线程扫描 {0}/4 …", th))
            val st = runCatching { MeanVc2Stream.load(dir, th) }.getOrElse { L.e("MeanVC2 测速：加载失败（$th 线程）", it); return tr("加载模型失败：{0}", it.message ?: it.javaClass.simpleName) }
            st.use { s ->
                s.setTarget(emb)
                val per = ArrayList<Double>(); var first = -1
                var i = 0; var n = 0
                while (i + C <= src.size) {
                    val t0 = System.nanoTime()
                    val o = s.process(src.copyOfRange(i, i + C))
                    val ms = (System.nanoTime() - t0) / 1e6
                    if (n >= 3) per += ms
                    if (first < 0 && o.isNotEmpty()) first = (n + 1) * 160
                    i += C; n++
                }
                val sw = Sweep(th, s.loadMs, pct(per, .5), pct(per, .95), per.maxOrNull() ?: 0.0, first)
                sweeps += sw
                val tm = s.timing.map { f0(it / n) }
                L.i("MeanVC2 测速：$th 线程 加载 ${s.loadMs}ms · 每块 p50=${f0(sw.p50)} p95=${f0(sw.p95)} max=${f0(sw.max)}ms（预算 160）· 分图均值 fbank/asr/dit/vocos=${tm.joinToString("/")}ms · 首出在输入 ${first}ms 后")
            }
        }
        val best = sweeps.minByOrNull { it.p95 } ?: return tr("没有结果")
        // 2. 实时段
        if (cancel()) return "已停止"
        onStep(tr("实时 {0} 秒（{1} 线程）…", seconds, best.threads))
        val out = java.io.ByteArrayOutputStream()
        val per = ArrayList<Double>()
        var over = 0; var underruns = 0; var gapMs = 0.0; var firstOutMs = -1.0
        var busyNs = 0L
        var e2e = 0.0; var loadPct = 0.0
        val total = seconds * 1000 / 160
        MeanVc2Stream.load(dir, best.threads).use { s ->
            s.setTarget(emb)
            val start = System.nanoTime()
            var produced = 0L          // 已产出样本数
            var playStart = -1.0       // 开播时刻（ms，相对 start）
            var shift = 0.0            // 断流顺延累计
            var pos = 0
            for (k in 0 until total) {
                if (cancel()) break
                // 第 k 块在 (k+1)*160 ms 时到齐
                val due = start + (k + 1) * 160_000_000L
                val wait = due - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                if (pos + C > src.size) pos = 0
                val t0 = System.nanoTime()
                val o = s.process(src.copyOfRange(pos, pos + C)); pos += C
                val t1 = System.nanoTime()
                busyNs += t1 - t0
                val ms = (t1 - t0) / 1e6
                if (k >= 3) { per += ms; if (ms > 160) over++ }
                val now = (t1 - start) / 1e6
                if (o.isNotEmpty()) {
                    if (firstOutMs < 0) firstOutMs = now
                    // 播放端：攒够 PREBUF 开播；之后检查这批到达前队列是否已放空
                    if (playStart >= 0) {
                        val playedUntil = playStart + shift + produced * 1000.0 / MeanVc2Stream.SR  // 已有数据放完的时刻
                        if (now > playedUntil) { underruns++; val g = now - playedUntil; gapMs += g; shift += g }
                    }
                    produced += o.size
                    if (playStart < 0 && produced * 1000 / MeanVc2Stream.SR >= PREBUF_MS) playStart = now
                    if (out.size() < 60 * MeanVc2Stream.SR * 2) for (v in o) {
                        val x = (v.coerceIn(-1f, 1f) * 32767).toInt(); out.write(x and 0xff); out.write((x shr 8) and 0xff)
                    }
                }
                if (k % 30 == 29) onStep(tr("实时 {0}/{1} 秒 · 每块 p50 {2} ms · 断流 {3}", (k + 1) * 160 / 1000, seconds, f0(pct(per, .5)), underruns))
            }
            val wall = (System.nanoTime() - start) / 1e6
            // 端到端：输入第 0 个样本在 0 ms 进入，输出第 0 个样本在 playStart 播放（+ 断流顺延 = 最后的延迟）
            val e2eStart = playStart; val e2eEnd = playStart + shift
            val load = busyNs / 1e6 / wall * 100
            e2e = e2eEnd; loadPct = load
            val line = "MeanVC2 测速：实时 ${f0(wall / 1000)}s ${best.threads} 线程 · 每块 p50=${f0(pct(per, .5))} p95=${f0(pct(per, .95))} max=${f0(per.maxOrNull() ?: 0.0)}ms · " +
                "超 160ms ${over} 块/${per.size} · 首出 ${f0(firstOutMs)}ms · 端到端 ${f0(e2eStart)}→${f0(e2eEnd)}ms · 断流 $underruns 次 共 ${f0(gapMs)}ms · 负载 ${f0(load)}%"
            L.i(line)
            writeWav(outFile(ctx), out.toByteArray())
        }
        val sweepTxt = sweeps.joinToString("；") { "${it.threads} 线程 p50 ${f0(it.p50)} / p95 ${f0(it.p95)} ms" }
        return tr("线程扫描：{0}", sweepTxt) + "\n" + tr("实时 {0} 秒（{1} 线程）：每块 p50 {2} / p95 {3} ms，超时 {4} 块，首出 {5} ms，端到端约 {6} ms，断流 {7} 次，负载 {8}%",
            seconds, best.threads, f0(pct(per, .5)), f0(pct(per, .95)), over, f0(firstOutMs), f0(e2e), underruns, f0(loadPct))
    }

    private fun writeWav(f: File, pcm: ByteArray) {
        val sr = MeanVc2Stream.SR
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVEfmt ".toByteArray()); h.putInt(16)
        h.putShort(1); h.putShort(1); h.putInt(sr); h.putInt(sr * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(pcm.size)
        f.outputStream().use { it.write(h.array()); it.write(pcm) }
    }
}
