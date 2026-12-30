package com.taocrypt.micmask

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * TTS 基准模式（给外部测试者在真机上跑同口径数据，issue #40）。
 *
 * 口径与 #40 里 Qwen3-TTS 那组对齐：每个后端 × 每条语料 1 次 warmup（丢弃）+ 3 次测量取中位数，固定种子，
 * ORT CPU、intra-op 线程默认 4（可调）、ALL_OPT。语料同那组的 zh-short（23 字）/ zh-long（159 字）/ en-short；
 * GSV 只测中文，M5 加英文短句。
 *
 * 指标：冷加载耗时、总合成时间、RTF、首个可播块（第一段出声的时间；整段生成的后端等于总时间）、各阶段耗时、ms/帧、
 * 每后端单独的峰值 VmHWM（每个后端开始前写 /proc/self/clear_refs 清零，清不掉时如实记为累计值），
 * 每次测量前后的 thermal status 与电量，机型 / SoC / SDK / ORT 版本。
 * M5 用内置音色（Python 从 lingguang.wav 预算的码，各机器可比）跑「codec 并行」与「串行」两组；装了建音色模型时
 * 另用 lingguang.wav 在端上建一次音色，单独记编码耗时、峰值和与内置码的一致率（一次性开销，不影响合成组）。
 * Ming 后端已于 2026-12-30 移出主线（数据见 docs/tts/ming-eval-results.md，代码在 archive/tts-ming 分支）。
 *
 * 结果：<外部目录>/bench/<时间>/bench.json + 每条 WAV（中位那次）；[zip] 再加日志打成一个 zip 供分享。
 */
object TtsBench {
    private const val SEED = 1895L
    const val RUNS = 3

    class Case(val id: String, val text: String)

    val ZH_SHORT = Case("zh-short", "傍晚的风从山口吹过来，远处的云慢慢染成了金色。")
    val ZH_LONG = Case("zh-long", "清晨的校园里，鸟鸣声从树梢间传来，学生们拎着书包从校门口走进来，三三两两地谈论着昨天的作业和即将到来的运动会。" +
        "操场上，跑道被朝阳染成浅浅的金色，几位体育老师正在检查器械，为下午的比赛做准备。图书馆的阅览室也早早亮起了灯，" +
        "窗边坐着几个备考的学生，他们埋头翻书，笔尖在纸上沙沙作响，整个校园在新的一天里显得安静而充满希望。")
    val EN_SHORT = Case("en-short", "The evening wind is blowing softly over the hills.")

    @Volatile var lastDir: File? = null; private set

    // ------------------------------------------------------------------ 设备状态

    fun thermal(ctx: Context): Int = if (Build.VERSION.SDK_INT >= 29)
        runCatching { (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus }.getOrDefault(-1) else -1

    private fun headroom(ctx: Context): Double = if (Build.VERSION.SDK_INT >= 30)
        runCatching { (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).getThermalHeadroom(0).toDouble() }.getOrDefault(-1.0).takeIf { it.isFinite() } ?: -1.0 else -1.0

    private fun battery(ctx: Context): JSONObject {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return JSONObject().put("pct", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("temp_c", (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -10) ?: -10) / 10.0)
            .put("charging", (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
    }

    private fun state(ctx: Context) = JSONObject().put("thermal", thermal(ctx)).put("headroom", headroom(ctx)).put("battery", battery(ctx))
        .put("time", System.currentTimeMillis())

    /** 错误连同 cause 链一起记：外层常是 NoClassDefFoundError 之类只有类名的壳，根本原因在最深处 */
    private fun errText(e: Throwable): String = generateSequence(e) { it.cause?.takeIf { c -> c !== it } }
        .joinToString(" <- ") { t -> t.message?.takeIf { it.isNotBlank() }?.let { "${t.javaClass.simpleName}: $it" } ?: t.javaClass.simpleName }

    private fun resetPeak(): Boolean = runCatching { File("/proc/self/clear_refs").writeText("5"); true }.getOrDefault(false)
    private fun peak() = micmask.core.M5Engine.peakRssMiB()

    private fun device(ctx: Context, threads: Int): JSONObject {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrDefault("?")
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("device", Build.DEVICE)
            .put("soc", if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE)
            .put("hardware", Build.HARDWARE).put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
            .put("abi", Build.SUPPORTED_ABIS.joinToString(",")).put("cores", Runtime.getRuntime().availableProcessors())
            .put("ram_mib", mi.totalMem shr 20)
            .put("ort", runCatching { ai.onnxruntime.OrtEnvironment.getEnvironment().version }.getOrDefault("?"))
            .put("app", "${ctx.packageName} $ver").put("git", BuildConfig.GIT_HEAD).put("build", BuildConfig.BUILD_STAMP).put("build_type", BuildConfig.BUILD_TYPE)
            .put("threads", threads).put("ep", "CPU").put("opt", "ALL_OPT").put("seed", SEED)
            .put("protocol", "1 warmup + $RUNS measured, median")
            .put("streaming", "2026-12-30 (2nd round): gsv = serial whole-segment decode, fp32 vits.onnx, AR and SoVITS both [threads] (reference); " +
                "gsv_pipe_44 = segment pipeline (AR of segment n+1 runs while SoVITS decodes segment n, bit-identical output) with AR [threads] + SoVITS [threads] = the f966502 default (zh-long only); " +
                "gsv_pipe = new default: pipeline with the GsvThreads split (8+ cores: AR 2 + SoVITS 4, little cores left free), fp32; gsv_pipe_nospin = same with ORT thread spinning off (zh-long only); " +
                "gsv_pipe_int8 = new default with vits_int8.onnx (gsv-vits-int8-model.zip; skipped when not imported); gsv_int8 = serial with vits_int8.onnx (zh-short only, clean SoVITS ms/frame). " +
                "Pipelined runs re-cut segments after the lead chunk at commas to <= ${TtsText.PIPE_SEG_UNITS} units. Start hold: TtsStartHold simulates the remaining segments with measured AR/SoVITS ms per unit, " +
                "cap = 35% of estimated audio clamped to ${TtsHub.HOLD_CAP_MIN_MS}-${TtsHub.HOLD_CAP_MAX_MS} ms; hold_start_ms / hold_stall_* = simulated playback that waits for the hold hint; stage vits_wait = time the SoVITS thread waited for AR. " +
                "first_chunk_ms = first PCM chunk handed to the sink (M5 streams every 4 frames through codec_decoder_cached; m5 = codec on its own thread, m5_serial = same thread; GSV synthesizes whole segments, the first segment is split at its first comma into a 6-14 unit lead chunk). " +
                "Every mode records first_playable_ms and stall_count/stall_ms/gapless_start_ms from simulated playback that starts the moment the first chunk arrives. GSV semantic-token streaming (vits_stream.onnx) was removed on 2026-12-30.")
    }

    // ------------------------------------------------------------------ 统计

    private fun median(xs: List<Double>): Double { val s = xs.sorted(); val n = s.size; return if (n == 0) 0.0 else if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2 }

    /**
     * 按块到达时间模拟「收到第一块立刻播放」：[stallMs] = 播放中断粮的总时长；[gaplessMs] = 想一次不断地播完，最早能从什么时候开播
     * （= max(块到达时间 − 之前已收到的音频时长)）。[arrivals] 为 (距合成开始毫秒, 样本数)。
     */
    class Playback(arrivals: List<Pair<Long, Int>>, sr: Int, holds: List<Pair<Long, Long>> = emptyList(), endMs: Long = Long.MAX_VALUE) {
        var stallMs = 0.0; private set
        /** 断粮次数（每次块到达晚于已排播放的结尾算一次） */
        var stalls = 0; private set
        var gaplessMs = 0.0; private set
        /** 第一块可播放的时间（毫秒，距合成开始）；没有块时 −1 */
        val firstMs: Double = arrivals.firstOrNull()?.first?.toDouble() ?: -1.0
        val chunks = arrivals.size
        /** 按起播等待提示（[holds] = (发出时刻, 等到时刻)，距合成开始）开播的时刻；合成结束（[endMs]）一定开播。没有提示时 = [firstMs] */
        var holdStartMs = firstMs; private set
        /** 按提示开播时的断粮总时长 / 次数 */
        var holdStallMs = 0.0; private set
        var holdStalls = 0; private set
        init {
            fun play(start: Double): Pair<Double, Int> {
                var playEnd = -1.0; var st = 0.0; var c = 0
                for ((t, n) in arrivals) {
                    val dur = n * 1000.0 / sr
                    if (playEnd < 0) playEnd = maxOf(start, t.toDouble()) + dur
                    else if (t > playEnd) { st += t - playEnd; c++; playEnd = t + dur } else playEnd += dur
                }
                return st to c
            }
            var cum = 0.0
            for ((t, n) in arrivals) { gaplessMs = maxOf(gaplessMs, t - cum); cum += n * 1000.0 / sr }
            play(firstMs).let { stallMs = it.first; stalls = it.second }
            if (arrivals.isNotEmpty()) {
                // 播放器：第一块到了（预缓冲略去）且到了提示时刻就开播；提示可在开播前被后来的提示改掉
                val hs = holds.sortedBy { it.first }
                var t = firstMs; var until = hs.lastOrNull { it.first <= firstMs }?.second?.toDouble() ?: 0.0
                while (true) {
                    val c = minOf(maxOf(t, until), endMs.toDouble())
                    val next = hs.firstOrNull { it.first > t && it.first <= c } ?: run { holdStartMs = c; null } ?: break
                    t = next.first.toDouble(); until = next.second.toDouble()
                }
                play(holdStartMs).let { holdStallMs = it.first; holdStalls = it.second }
            }
        }
    }

    private class Run(val r: TtsHub.Result, val before: JSONObject, val after: JSONObject, val play: Playback? = null) {
        val audioS = r.audio.size.toDouble() / r.sampleRate
        val rtf = if (audioS > 0) r.synthMs / 1000.0 / audioS else 0.0
        /** 真实首块：流式回调第一次送出音频的时间（M5 / GSV 段内流式；GSV 整段 / 远程等于第一段完成）；都没有时用总时间 */
        val first = when { r.firstAudioMs > 0 -> r.firstAudioMs; r.firstSegMs > 0 -> r.firstSegMs; else -> r.synthMs }
    }

    private fun caseJson(c: Case, warm: Run, runs: List<Run>): JSONObject {
        val j = JSONObject().put("id", c.id).put("chars", c.text.length).put("text", c.text)
        fun med(f: (Run) -> Double) = median(runs.map(f))
        j.put("synth_ms", med { it.r.synthMs.toDouble() }).put("rtf", med { it.rtf }).put("first_chunk_ms", med { it.first.toDouble() })
            .put("audio_s", med { it.audioS }).put("frames", med { it.r.steps.toDouble() }).put("segments", runs.first().r.segments)
        if (runs.all { it.play != null }) j.put("first_playable_ms", med { it.play!!.firstMs }).put("stall_count", med { it.play!!.stalls.toDouble() })
            .put("stall_ms", med { it.play!!.stallMs }).put("gapless_start_ms", med { it.play!!.gaplessMs })
            .put("chunks", med { it.play!!.chunks.toDouble() })
            // 起播等待（2026-12-30）：按 TtsHub 的提示开播时的开播时刻 / 断粮（hold_start_ms = first_playable_ms 说明没等）
            .put("hold_start_ms", med { it.play!!.holdStartMs }).put("hold_stall_count", med { it.play!!.holdStalls.toDouble() })
            .put("hold_stall_ms", med { it.play!!.holdStallMs })
        val stages = JSONObject()
        for (k in runs.first().r.stageMs.keys) stages.put(k, med { (it.r.stageMs[k] ?: 0L).toDouble() })
        j.put("stage_ms", stages)
        val ar = med { (it.r.stageMs["AR"] ?: 0L).toDouble() }; val fr = med { it.r.steps.toDouble() }
        if (fr > 0) j.put("ms_per_frame", ar / fr)
        j.put("runs", JSONArray().apply {
            for ((i, x) in (listOf(warm) + runs).withIndex()) put(JSONObject().put("warmup", i == 0).put("synth_ms", x.r.synthMs).put("rtf", x.rtf)
                .put("first_chunk_ms", x.first).put("first_playable_ms", x.play?.firstMs ?: -1.0).put("stall_count", x.play?.stalls ?: -1).put("stall_ms", x.play?.stallMs ?: -1.0).put("gapless_start_ms", x.play?.gaplessMs ?: -1.0)
                .put("hold_start_ms", x.play?.holdStartMs ?: -1.0).put("hold_stall_ms", x.play?.holdStallMs ?: -1.0).put("hold_stall_count", x.play?.holdStalls ?: -1).put("audio_s", x.audioS).put("frames", x.r.steps).put("stage_ms", JSONObject(x.r.stageMs as Map<*, *>))
                .put("before", x.before).put("after", x.after))
        })
        return j
    }

    // ------------------------------------------------------------------ 主流程

    private fun runBackend(ctx: Context, label: String, o: TtsHub.Opts, cases: List<Case>, threads: Int, outDir: File, onLine: (String) -> Unit): JSONObject {
        val j = JSONObject().put("backend", label)
        TtsHub.unavailable(ctx, o)?.let { return j.put("skipped", it) }
        if (o.backend == TtsHub.GSV) TtsHub.gsvThreads(o, threads).let { (a, v) ->
            j.put("ar_threads", a).put("vits_threads", v).put("vits", if (o.gsvVitsInt8 && TtsAssetStore.vitsInt8Ready(ctx)) TtsEngine.VITS_INT8 else TtsEngine.VITS)
                .put("spin", o.gsvSpin).put("pipeline", o.gsvPipeline)
        }
        TtsHub.release(); TtsHub.cache.clear(); System.gc()
        j.put("peak_reset", resetPeak())
        val arr = JSONArray()
        var loadMs = -1L; var loadLog = ""
        for (c in cases) {
            fun one(tag: String): Run {
                onLine(tr("基准：{0} {1} {2}…", label, c.id, tag))
                TtsHub.cache.clear()
                val b = state(ctx)
                // 走流式回调（M5 / GSV 流式边合成边出块），首块按真实送出时间算；RTF 含流式的额外开销
                val arrivals = ArrayList<Pair<Long, Int>>()
                val holds = ArrayList<Pair<Long, Long>>()
                val tStart = System.currentTimeMillis()
                val r = TtsHub.synthesize(ctx, c.text, o, threads = threads, onAudio = object : TtsHub.AudioSink {
                    override fun on(pcm: FloatArray, sampleRate: Int) { arrivals += (System.currentTimeMillis() - tStart) to pcm.size }
                    override fun holdUntil(epochMs: Long) { val now = System.currentTimeMillis(); holds += (now - tStart) to (epochMs - tStart) }
                })
                if (r.loadMs > 0 && loadMs < 0) { loadMs = r.loadMs; loadLog = r.log.lineSequence().firstOrNull() ?: "" }
                // 到达时间从合成开始（加载之后）算：TtsHub 的首块也是这个口径；第一块对齐到 firstAudioMs
                val shift = if (arrivals.isNotEmpty() && r.firstAudioMs > 0) arrivals[0].first - r.firstAudioMs else 0L
                return Run(r, b, state(ctx), Playback(arrivals.map { (it.first - shift) to it.second }, r.sampleRate,
                    holds.map { (it.first - shift) to (it.second - shift) }, r.synthMs))
            }
            val cj = runCatching {
                val warm = one(tr("预热"))
                val runs = (1..RUNS).map { one("$it/$RUNS") }
                val mid = runs.sortedBy { it.r.synthMs }[runs.size / 2]
                File(outDir, "${label}_${c.id}.wav").writeBytes(WavBytes.encode16(peakNorm(mid.r.audio), mid.r.sampleRate))
                caseJson(c, warm, runs).put("log", mid.r.log)
            }.getOrElse { e -> L.e("基准 $label ${c.id} 失败", e); JSONObject().put("id", c.id).put("error", errText(e)) }
            arr.put(cj)
            val s = if (cj.has("error")) tr("失败 {0}", cj.optString("error")) else "RTF %.2f，首块 %.1f s，总 %.1f s".format(cj.optDouble("rtf"), cj.optDouble("first_chunk_ms") / 1000, cj.optDouble("synth_ms") / 1000)
            L.i("基准 $label ${c.id}：$s")
        }
        j.put("load_ms", loadMs).put("load_info", loadLog).put("cases", arr).put("peak_vmhwm_mib", peak())
        TtsHub.release()
        return j
    }

    /** 跑完整基准；返回给人看的摘要。阻塞，十几到几十分钟。 */
    fun run(ctx: Context, base: TtsHub.Opts, threads: Int, onLine: (String) -> Unit): String {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val ext = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val outDir = File(ext, "bench/$ts").apply { mkdirs() }
        lastDir = outDir
        val root = JSONObject().put("kind", "micmask-tts-bench").put("version", 2).put("started", ts).put("device", device(ctx, threads))
            .put("state_start", state(ctx))
        L.i("===== TTS 基准开始 $ts 线程 $threads =====")
        val sum = StringBuilder()
        val backends = JSONArray()
        val common = base.copy(seedLocked = true, seed = SEED, leadChunk = true, gsvVoice = "", m5Voice = M5Voices.BUILTIN)   // GSV 固定用内置音色，结果可比

        // 1. GSV（只测中文）。2026-12-30 第二轮（f966502 真机：段间并行 AR 4 + SoVITS 4 抢核，RTF≈1.35 与串行一样）：
        //    gsv = 串行整段 fp32（对照）；gsv_pipe_44 = f966502 的默认（段间并行，两边各 [threads] 线程，只测长句）；
        //    gsv_pipe = 新默认（段间并行 + GsvThreads 分配：8 核 AR 2 + SoVITS 4）fp32；gsv_pipe_nospin = 同上关 ORT 自旋（只测长句）；
        //    gsv_pipe_int8 = 新默认 + INT8 SoVITS（导入 gsv-vits-int8-model.zip 才跑）；gsv_int8 = 串行 INT8（只测短句，看 SoVITS 本身快多少）。
        //    段内流式 2026-12-30 起已移除，不再测。
        val gsvBase = common.copy(backend = TtsHub.GSV, holdCapMs = TtsHub.HOLD_CAP_MAX_MS, gsvArThreads = 0, gsvVitsThreads = 0, gsvSpin = true)
        val fp32 = gsvBase.copy(gsvVitsInt8 = false)
        val q8 = gsvBase.copy(gsvVitsInt8 = true)
        val q8ok = TtsAssetStore.vitsInt8Ready(ctx)
        val gsvRuns = listOf(
            Triple("gsv", fp32.copy(gsvPipeline = false), listOf(ZH_SHORT, ZH_LONG)),
            Triple("gsv_pipe_44", fp32.copy(gsvPipeline = true, gsvArThreads = threads, gsvVitsThreads = threads), listOf(ZH_LONG)),
            Triple("gsv_pipe", fp32.copy(gsvPipeline = true), listOf(ZH_SHORT, ZH_LONG)),
            Triple("gsv_pipe_nospin", fp32.copy(gsvPipeline = true, gsvSpin = false), listOf(ZH_LONG)),
            Triple("gsv_pipe_int8", q8.copy(gsvPipeline = true), listOf(ZH_SHORT, ZH_LONG)),
            Triple("gsv_int8", q8.copy(gsvPipeline = false), listOf(ZH_SHORT)),
        )
        for ((label, o, cs) in gsvRuns) backends.put(
            if (o.gsvVitsInt8 && !q8ok) JSONObject().put("backend", label).put("skipped", "no ${TtsEngine.VITS_INT8} (${TtsAssetStore.VITS_INT8_PACK})")
            else runBackend(ctx, label, o, cs, threads, outDir, onLine).put("mode", if (o.gsvPipeline) "pipeline" else "lead_chunk").put("seg_units", TtsText.PIPE_SEG_UNITS))

        // 2. M5 Lite：内置音色，codec 并行 / 串行两组
        backends.put(runBackend(ctx, "m5", common.copy(backend = TtsHub.M5, m5Parallel = true), listOf(ZH_SHORT, ZH_LONG, EN_SHORT), threads, outDir, onLine)
            .put("voice", M5Voices.BUILTIN).put("codec", "parallel"))
        backends.put(runBackend(ctx, "m5_serial", common.copy(backend = TtsHub.M5, m5Parallel = false), listOf(ZH_SHORT, ZH_LONG), threads, outDir, onLine)
            .put("voice", M5Voices.BUILTIN).put("codec", "serial"))

        // 3. M5 端上建音色（装了编码器才测）：编码耗时、峰值、与 Python 预算码的一致率
        val clone = JSONObject()
        when {
            !M5AssetStore.ready(ctx) -> clone.put("skipped", tr("M5 离线模型还没下载"))
            !M5AssetStore.cloneReady(ctx) -> clone.put("skipped", tr("建音色的模型还没下载"))
            runCatching { ctx.assets.open("tts_bench/lingguang.wav").close() }.isFailure -> clone.put("skipped", "no lingguang.wav asset")
            else -> runCatching {
                onLine(tr("基准：M5 建音色…"))
                TtsHub.release(); System.gc()
                clone.put("peak_reset", resetPeak())
                val wav = File(ctx.cacheDir, "bench_lingguang.wav")
                ctx.assets.open("tts_bench/lingguang.wav").use { i -> wav.outputStream().use { i.copyTo(it) } }
                val b = state(ctx); val t0 = System.currentTimeMillis()
                val name = M5Voices.create(ctx, android.net.Uri.fromFile(wav), "bench_lingguang", M5Voices.REF_TEXT_DEFAULT) {}
                clone.put("encode_ms", System.currentTimeMillis() - t0).put("peak_vmhwm_mib", peak()).put("before", b).put("after", state(ctx))
                val mine = M5Voices.load(ctx, name); val ref = M5Voices.load(ctx, M5Voices.BUILTIN)
                val n = minOf(mine.frames, ref.frames)
                clone.put("ref_audio_s", 3.29).put("frames", mine.frames).put("frames_python", ref.frames)
                    .put("code_match", (0 until n * 16).count { mine.codes[it] == ref.codes[it] }.toDouble() / maxOf(1, n * 16))
                    .put("codebook0_match", (0 until n).count { mine.codes[it * 16] == ref.codes[it * 16] }.toDouble() / maxOf(1, n))
                M5Voices.delete(ctx, name)
            }.onFailure { L.e("基准 M5 建音色失败", it); clone.put("error", errText(it)) }
        }
        root.put("m5_clone", clone)
        if (clone.has("encode_ms")) sum.append(tr("M5 建音色：{0} ms，峰值 {1} MiB\n", clone.optLong("encode_ms"), clone.optLong("peak_vmhwm_mib")))

        root.put("backends", backends).put("state_end", state(ctx)).put("finished", SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()))
        // 全程最高温控等级
        var maxT = -1
        for (i in 0 until backends.length()) backends.getJSONObject(i).optJSONArray("cases")?.let { cs ->
            for (k in 0 until cs.length()) cs.getJSONObject(k).optJSONArray("runs")?.let { rs ->
                for (r in 0 until rs.length()) maxT = maxOf(maxT, rs.getJSONObject(r).getJSONObject("after").optInt("thermal", -1)) } }
        root.put("thermal_max", maxT)
        File(outDir, "bench.json").writeText(root.toString(2))

        for (i in 0 until backends.length()) {
            val b = backends.getJSONObject(i); val name = b.optString("backend")
            if (b.has("skipped")) { sum.append("$name：${tr("跳过")}（${b.optString("skipped")}）\n"); continue }
            sum.append("$name：${tr("加载")} ${b.optLong("load_ms")} ms，${tr("峰值")} ${b.optLong("peak_vmhwm_mib")} MiB\n")
            val cs = b.getJSONArray("cases")
            for (k in 0 until cs.length()) { val c = cs.getJSONObject(k)
                if (c.has("error")) sum.append("  ${c.optString("id")}：${tr("失败")} ${c.optString("error")}\n")
                else sum.append("  %s：RTF %.2f，%s %.1f s，%s %.1f s%s\n".format(c.optString("id"), c.optDouble("rtf"), tr("首块"), c.optDouble("first_chunk_ms") / 1000, tr("总"), c.optDouble("synth_ms") / 1000,
                    (if (c.has("stall_count")) "，" + tr("断粮 {0} 次 / {1} s", c.optDouble("stall_count").toLong(), "%.1f".format(c.optDouble("stall_ms") / 1000)) else "") +
                    (if (c.has("hold_start_ms") && c.optDouble("hold_start_ms") > c.optDouble("first_playable_ms") + 1) "；" + tr("起播等待后 {0} s 开播，断粮 {1} 次 / {2} s",
                        "%.1f".format(c.optDouble("hold_start_ms") / 1000), c.optDouble("hold_stall_count").toLong(), "%.1f".format(c.optDouble("hold_stall_ms") / 1000)) else "")))
            }
        }
        val b0 = root.getJSONObject("state_start").getJSONObject("battery").optInt("pct"); val b1 = root.getJSONObject("state_end").getJSONObject("battery").optInt("pct")
        sum.append(tr("温控最高 {0}，电量 {1}% → {2}%", maxT, b0, b1))
        L.i("===== TTS 基准完成 → ${outDir.absolutePath}\n$sum")
        return sum.toString()
    }

    /** 把最近一次结果（bench.json + WAV）和日志打成一个 zip，放在 cache/benchshare/ 供分享 */
    fun zip(ctx: Context): File {
        val dir = lastDir ?: (ctx.getExternalFilesDir(null) ?: ctx.filesDir).let { File(it, "bench") }.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
            ?: throw IllegalStateException(tr("还没有基准结果"))
        val outDir = File(ctx.cacheDir, "benchshare").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val dev = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]"), "")
        val out = File(outDir, "micmask-tts-bench-$dev-${dir.name}.zip")
        val log = runCatching { L.zipForFeedback(ctx, 8L shl 20) }.getOrNull()
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            for (f in dir.listFiles().orEmpty().sortedBy { it.name }) { z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            if (log != null) { z.putNextEntry(ZipEntry("logs.zip")); log.inputStream().use { it.copyTo(z) }; z.closeEntry() }
        }
        return out
    }
}
