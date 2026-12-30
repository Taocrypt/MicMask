package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 不需要模型的 M5 部件：噪声与 Python 参照逐位一致、音色文件、参考音频预处理、codec 元数据 */
class M5PartsTest {
    @Test fun noiseMatchesPython() {
        // tools/m5_fixture.py splitmix_exp(1234, 5) 与接着的 3 个
        val n = M5Noise(1234)
        val a = FloatArray(5).also { n.fill(it) }
        assertArrayEquals(floatArrayOf(1.311805009841919f, 0.8986715078353882f, 0.22581321001052856f, 0.36555251479148865f, 1.2835373878479004f), a, 0f)
        val b = FloatArray(3).also { n.fill(it) }
        assertArrayEquals(floatArrayOf(1.1725550889968872f, 0.6837976574897766f, 0.25829970836639404f), b, 0f)
        val c = FloatArray(32816 * 3).also { M5Noise(1234).fill(it) }
        assertEquals(98258.41038443253, c.sumOf { it.toDouble() }, 1e-6)
        assertEquals(10.675765991210938f, c.max(), 0f)
    }

    @Test fun voiceFileRoundTrip() {
        val v = M5Engine.Voice(IntArray(38 * 16) { (it * 37) % 2048 }, "诶，你今天有空吗？")
        val back = M5VoiceFile.read(M5VoiceFile.write(v).inputStream())
        assertArrayEquals(v.codes, back.codes); assertEquals(v.refText, back.refText); assertEquals(38, back.frames)
    }

    @Test fun refAudioTrimsSilenceAndNormalizes() {
        val sr = 24000
        val x = FloatArray(sr * 3)
        for (i in sr / 2 until sr) x[i] = 0.25f * kotlin.math.sin(i * 0.05f)            // 0.5 s 有声
        for (i in 2 * sr until 2 * sr + sr / 2) x[i] = 0.25f * kotlin.math.sin(i * 0.07f)  // 1 s 静音后再 0.5 s
        val y = M5RefAudio.prepare(x, sr)
        assertTrue("去掉长静音后约 1.1 s，实为 ${y.size}", y.size in (sr * 1.0).toInt()..(sr * 1.25).toInt())
        assertEquals(1f, y.maxOf { kotlin.math.abs(it) }, 1e-3f)
        val z = M5RefAudio.prepare(FloatArray(sr * 20) { 0.3f * kotlin.math.sin(it * 0.03f) }, sr, maxSec = 10.0)
        assertEquals(sr * 10, z.size)
    }

    @Test fun langTag() {
        assertEquals("Chinese", M5Engine.lang("傍晚的风"))
        assertEquals("English", M5Engine.lang("The evening wind"))
        assertEquals("Chinese", M5Engine.lang("iPhone 发布了新的手机"))
    }

    @Test fun codecMetaParse() {
        val j = """{"layers":8,"kv_heads":16,"head_dim":64,"states":[{"name":"a","shape":[1,512,2]},{"name":"b","shape":[1,96,6]}],
            "inputs":["codes","offset","past","conv_0","conv_1"]}"""
        val m = M5Engine.CodecMeta.parse(j)
        assertEquals(16, m.kvHeads); assertEquals(2, m.stateShapes.size); assertArrayEquals(longArrayOf(1, 96, 6), m.stateShapes[1])
    }
}

/** M5_DIR=<M5 Lite 目录>：tokenizer.bin 与 HuggingFace tokenizers（官方 tokenizer.json）逐条对拍；没设时跳过。数据由 tools/m5_fixture.py tok 生成。 */
class M5TokenizerTest {
    private fun dir(): File? = System.getenv("M5_DIR")?.let(::File)?.takeIf { File(it, M5Engine.TOKENIZER).isFile }

    @Test fun matchesHuggingFace() {
        val d = dir(); assumeTrue("未设 M5_DIR，跳过", d != null)
        val tok = M5Tokenizer.load(File(d, M5Engine.TOKENIZER))
        assertEquals(M5Tokenizer.LLAMA3_REGEX, tok.regex)
        assertEquals(128000, tok.bos); assertEquals(128001, tok.eos)
        @Suppress("UNCHECKED_CAST")
        val cases = (MiniJson.parse(javaClass.getResource("/m5_tok_fixture.json")!!.readText()) as Map<String, Any?>)["cases"] as List<Map<String, Any?>>
        var bad = 0
        for (c in cases) {
            val text = c["text"] as String
            val want = (c["ids"] as List<Number>).map { it.toInt() }.toIntArray()
            val got = tok.encode(text)
            if (!want.contentEquals(got)) { bad++; println("M5TOK 不一致：\"$text\"\n  py=${want.toList()}\n  kt=${got.toList()}") }
        }
        assertEquals("不一致 $bad / ${cases.size} 条", 0, bad)
        assertEquals(129991, tok.added.values.max())
    }
}

/**
 * M5_DIR=<M5 Lite 目录> + M5_FIXTURE=<tools/m5_fixture.py synth 的输出目录>：Kotlin 引擎与 Python 参照实现对拍
 * （同提示词、同 SplitMix64 噪声 → 码逐帧相同，PCM 高 SNR）；串行与并行 codec 输出逐样本相同。没设时跳过。
 */
class M5EngineTest {
    @Test fun matchesPythonReference() {
        val d = System.getenv("M5_DIR")?.let(::File)?.takeIf { it.isDirectory }
        val fx = System.getenv("M5_FIXTURE")?.let(::File)?.takeIf { File(it, "m5_synth_fixture.json").isFile }
        assumeTrue("未设 M5_DIR / M5_FIXTURE，跳过", d != null && fx != null)
        @Suppress("UNCHECKED_CAST") val j = MiniJson.parse(File(fx, "m5_synth_fixture.json").readText()) as Map<String, Any?>
        val threads = (j["threads"] as Number).toInt()
        val voice = M5Engine.Voice((j["voice_codes"] as List<Number>).map { it.toInt() }.toIntArray(), j["ref_text"] as String)
        val seed = (j["seed"] as Number).toLong()
        val e = M5Engine(d!!)
        println("M5 " + e.load(threads))
        try {
            @Suppress("UNCHECKED_CAST")
            for (c in j["cases"] as List<Map<String, Any?>>) {
                val name = c["name"] as String; val text = c["text"] as String; val lang = c["lang"] as String
                assertArrayEquals("$name 提示词", (c["prompt_ids"] as List<Number>).map { it.toInt() }.toIntArray(), e.promptIds(voice.refText, text, lang))
                val codes = ArrayList<IntArray>(); val chunks = ArrayList<Int>()
                e.parallelCodec = false
                val (pcm, tm) = e.synthesize(text, voice, seed, lang, onAudio = { chunks += it.size }, codesOut = codes)
                println("M5 $name serial: $tm audio=${"%.2f".format(pcm.size / 24000.0)}s rtf=${"%.2f".format(tm.totalMs / 1000.0 / (pcm.size / 24000.0))} peak=${M5Engine.peakRssMiB()}MiB")
                val want = (c["codes"] as List<Number>).map { it.toInt() }.toIntArray()
                val got = codes.flatMap { it.toList() }.toIntArray()
                val wf = want.size / 16; val gf = got.size / 16
                var same = 0; while (same < minOf(wf, gf) && (0 until 16).all { want[same * 16 + it] == got[same * 16 + it] }) same++
                println("M5 $name 帧：python $wf / kotlin $gf，前 $same 帧逐码相同")
                assertEquals("$name 码逐帧相同", wf, same); assertEquals(wf, gf)
                val ref = File(fx, "$name.f32").readBytes().let { b -> val fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(); FloatArray(fb.remaining()).also { fb.get(it) } }
                assertEquals("$name 样本数", ref.size, pcm.size)
                var num = 0.0; var den = 0.0
                for (i in ref.indices) { num += ref[i].toDouble() * ref[i]; den += (ref[i] - pcm[i]).toDouble().let { it * it } }
                val snr = 10 * kotlin.math.log10(num / maxOf(den, 1e-30))
                println("M5 $name PCM SNR vs python ${"%.1f".format(snr)} dB，块 ${chunks.size} 个，首块 ${chunks.firstOrNull()} 样本")
                assertTrue("$name SNR $snr", snr > 60)
                assertEquals(pcm.size, chunks.sum())
                // 并行 codec：逐样本相同
                e.parallelCodec = true
                val (pcm2, tm2) = e.synthesize(text, voice, seed, lang)
                println("M5 $name parallel: $tm2")
                assertArrayEquals(pcm, pcm2, 0f)
            }
        } finally { e.close() }
    }
}

/**
 * M5_ENCODER=<官方 codec_encoder.onnx> + M5_REF_WAV=<参考 wav> + M5_FIXTURE：端上建音色（[M5RefAudio] + 编码器）与 Python 预算的音色码对比。
 * 重采样器不同（Kotlin 自带 vs scipy resample_poly），码不要求逐个相同，只要求帧数相近、大部分码相同。没设时跳过。
 */
class M5CloneTest {
    @Test fun encoderMatchesPython() {
        val enc = System.getenv("M5_ENCODER")?.let(::File)?.takeIf { it.isFile }
        val wav = System.getenv("M5_REF_WAV")?.let(::File)?.takeIf { it.isFile }
        val fx = System.getenv("M5_FIXTURE")?.let(::File)?.takeIf { File(it, "m5_synth_fixture.json").isFile }
        assumeTrue("未设 M5_ENCODER / M5_REF_WAV / M5_FIXTURE，跳过", enc != null && wav != null && fx != null)
        @Suppress("UNCHECKED_CAST") val j = MiniJson.parse(File(fx, "m5_synth_fixture.json").readText()) as Map<String, Any?>
        val want = (j["voice_codes"] as List<Number>).map { it.toInt() }.toIntArray()
        val d = Wav.read(wav!!)
        val t0 = System.currentTimeMillis()
        val a = M5RefAudio.prepare(d.samples, d.sampleRate)
        val v = M5Engine.encodeVoice(enc!!, a, "x", threads = 2)
        val wf = want.size / 16
        var same = 0; val n = minOf(wf, v.frames)
        for (i in 0 until n * 16) if (want[i] == v.codes[i]) same++
        val firstCb = (0 until n).count { want[it * 16] == v.codes[it * 16] }
        println("M5CLONE 帧 python $wf / kotlin ${v.frames}，码相同 ${"%.1f".format(100.0 * same / (n * 16))}%，第 1 码本相同 ${"%.1f".format(100.0 * firstCb / n)}%，${System.currentTimeMillis() - t0} ms，峰值 ${M5Engine.peakRssMiB()} MiB")
        assertTrue(kotlin.math.abs(wf - v.frames) <= 1)
        assertTrue("第 1 码本相同率过低", firstCb >= n * 0.8)
    }
}

/**
 * M5_DIR + M5_EVAL_OUT=<目录>：用 Kotlin 引擎合成评测语料（zh-short / zh-long 整段一段 / en-short，若干种子），写 WAV 与 timings.json，
 * 给 eval/m5kt 的 CER / CAM++ / 尾段 >4 kHz 比例脚本用。可选 M5_EVAL_SEEDS（逗号分隔，默认 1234）、M5_EVAL_THREADS（默认 4）。没设时跳过。
 */
class M5EvalDump {
    @Test fun dump() {
        val d = System.getenv("M5_DIR")?.let(::File)?.takeIf { it.isDirectory }
        val out = System.getenv("M5_EVAL_OUT")?.let(::File)
        assumeTrue("未设 M5_DIR / M5_EVAL_OUT，跳过", d != null && out != null)
        out!!.mkdirs()
        val seeds = (System.getenv("M5_EVAL_SEEDS") ?: "1234").split(',').map { it.trim().toLong() }
        val threads = System.getenv("M5_EVAL_THREADS")?.toInt() ?: 4
        val voice = File(System.getProperty("user.dir")).resolve("../app/src/main/assets/m5/voice_lingguang.m5vc").inputStream().use(M5VoiceFile::read)
        val cases = linkedMapOf(
            "zh_short" to "傍晚的风从山口吹过来，远处的云慢慢染成了金色。",
            "zh_long" to ("清晨的校园里，鸟鸣声从树梢间传来，学生们拎着书包从校门口走进来，三三两两地谈论着昨天的作业和即将到来的运动会。" +
                "操场上，跑道被朝阳染成浅浅的金色，几位体育老师正在检查器械，为下午的比赛做准备。图书馆的阅览室也早早亮起了灯，" +
                "窗边坐着几个备考的学生，他们埋头翻书，笔尖在纸上沙沙作响，整个校园在新的一天里显得安静而充满希望。"),
            "en_short" to "The evening wind is blowing softly over the hills.",
        )
        val t0 = System.currentTimeMillis()
        val e = M5Engine(d!!, parallelCodec = System.getenv("M5_EVAL_PARALLEL") == "1")
        val loadInfo = e.load(threads)
        val loadMs = System.currentTimeMillis() - t0
        val sb = StringBuilder("{\"load_ms\":$loadMs,\"load\":\"$loadInfo\",\"threads\":$threads,\"parallel\":${e.parallelCodec},\"runs\":[\n")
        var first = true
        for (seed in seeds) for ((name, text) in cases) {
            val (pcm, tm) = e.synthesize(text, voice, seed)
            val sec = pcm.size / 24000.0
            Wav.write(File(out, "m5kt_${name}_s$seed.wav"), pcm, 24000)
            val line = "{\"case\":\"$name\",\"seed\":$seed,\"audio_s\":${"%.3f".format(sec)},\"total_ms\":${tm.totalMs},\"rtf\":${"%.3f".format(tm.totalMs / 1000.0 / sec)}," +
                "\"first_ms\":${tm.firstAudioMs},\"frames\":${tm.frames},\"prefill_ms\":${tm.prefillMs},\"backbone_ms\":${tm.backboneMs},\"depth_ms\":${tm.depthMs}," +
                "\"codec_ms\":${tm.codecMs},\"drain_ms\":${tm.drainMs},\"peak_mib\":${M5Engine.peakRssMiB()}}"
            println("M5EVAL $line")
            sb.append(if (first) "" else ",\n").append(line); first = false
        }
        sb.append("\n]}\n")
        File(out, "timings.json").writeText(sb.toString())
        e.close()
    }
}
