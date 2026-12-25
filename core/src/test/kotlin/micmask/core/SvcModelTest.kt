package micmask.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SvcModelTest {
    // 官方 4.1-Stable onnx_export.py 写出的 json（单说话人、无音量嵌入）
    private val single = """
        {
            "Folder": "tim",
            "Name": "tim",
            "Type": "SoVits",
            "Rate": 44100,
            "Hop": 512,
            "Hubert": "vec-768-layer-12",
            "SoVits4": true,
            "SoVits3": false,
            "CharaMix": false,
            "Volume": false,
            "HiddenSize": 768,
            "Characters": [
                "Tim_Cook"
            ],
            "Cluster": ""
        }
    """.trimIndent()

    private val mix = """{"Folder":"mixvol","Name":"mixvol","Type":"SoVits","Rate":44100,"Hop":512,"Hubert":"vec-768-layer-12","SoVits4":true,"SoVits3":false,"CharaMix":true,"Volume":true,"HiddenSize":768,"Characters":["a","b","c"],"Cluster":""}"""

    private fun code(block: () -> Unit): SvcModel.Code {
        try { block() } catch (p: SvcModel.Problem) { return p.code }
        fail("应抛出 Problem"); throw IllegalStateException()
    }

    @Test fun parseSingle() {
        val c = SvcModel.parseConf(single)
        assertEquals("tim", c.name)
        assertEquals(44100, c.rate); assertEquals(512, c.hop)
        assertFalse(c.charaMix); assertFalse(c.volume)
        assertEquals(listOf("Tim_Cook"), c.characters)
        assertEquals(86.13, c.fps, 0.01)
    }

    @Test fun parseMixVol() {
        val c = SvcModel.parseConf("\uFEFF" + mix)
        assertTrue(c.charaMix); assertTrue(c.volume)
        assertEquals(3, c.characters.size)
    }

    @Test fun rejectOtherEncoders() {
        assertEquals(SvcModel.Code.ENCODER, code { SvcModel.parseConf(single.replace("vec-768-layer-12", "hubert-soft")) })
        // vec256l9 的 HiddenSize 要是 256
        assertEquals(SvcModel.Code.ENCODER, code { SvcModel.parseConf(single.replace("vec-768-layer-12", "vec-256-layer-9")) })
        assertEquals(SvcModel.Code.ENCODER, code { SvcModel.parseConf(single.replace("\"HiddenSize\": 768", "\"HiddenSize\": 1024")) })
        assertEquals(SvcModel.Code.NOT_SOVITS, code { SvcModel.parseConf(single.replace("\"Type\": \"SoVits\"", "\"Type\": \"RVC\"")) })
        assertEquals(SvcModel.Code.NOT_JSON, code { SvcModel.parseConf("{\"Rate\": ") })
        assertEquals(SvcModel.Code.MISSING_FIELD, code { SvcModel.parseConf(single.replace("\"Hop\": 512,", "")) })
        assertEquals(SvcModel.Code.NO_CHARACTERS, code { SvcModel.parseConf(single.replace("\"Tim_Cook\"", "")) })
    }

    /** 阶段 B6：vec256l9（so-vits-svc 4.0 与 4.1 的 vec-256-layer-9，HiddenSize 256） */
    @Test fun parseVec256() {
        val c = SvcModel.parseConf(single.replace("vec-768-layer-12", "vec-256-layer-9").replace("\"HiddenSize\": 768", "\"HiddenSize\": 256"))
        assertEquals(SvcModel.Encoder.VEC256L9, c.encoder); assertEquals(256, c.dim); assertEquals("feat9", c.encoder.hubertOut)
        // 没写 HiddenSize 时按编码器的维度
        assertEquals(256, SvcModel.parseConf(single.replace("vec-768-layer-12", "vec-256-layer-9").replace("\"HiddenSize\": 768,", "")).dim)
        assertEquals(SvcModel.Encoder.VEC768L12, SvcModel.parseConf(single).encoder)
        assertEquals("feat", SvcModel.parseConf(single).encoder.hubertOut)
    }

    /** 阶段 B6：config.json 缺 speech_encoder 时 ssl_dim = 256 按 vec256l9（so-vits-svc 4.0），768 不判断 */
    @Test fun configEncoderVec256Fallback() {
        assertEquals("vec256l9", SvcModel.configEncoder("""{"model":{"ssl_dim":256,"gin_channels":256}}"""))
        assertEquals(null, SvcModel.configEncoder("""{"model":{"ssl_dim":768}}"""))
        assertEquals("vec768l12", SvcModel.configEncoder("""{"model":{"speech_encoder":"vec768l12","ssl_dim":256}}"""))
        SvcModel.checkConfigEncoder("""{"model":{"ssl_dim":256}}""", SvcModel.Encoder.VEC256L9)
        assertEquals(SvcModel.Code.ENCODER_MISMATCH, code { SvcModel.checkConfigEncoder("""{"model":{"ssl_dim":256}}""", SvcModel.Encoder.VEC768L12) })
        assertEquals(SvcModel.Code.ENCODER_MISMATCH, code { SvcModel.checkConfigEncoder("""{"model":{"speech_encoder":"vec768l12"}}""", SvcModel.Encoder.VEC256L9) })
        assertEquals(SvcModel.Encoder.VEC256L9, SvcModel.Encoder.ofConfig(" VEC256L9 "))
        assertEquals(SvcModel.Encoder.VEC256L9, SvcModel.Encoder.ofJson("vec-256-layer-9"))
        assertEquals(null, SvcModel.Encoder.ofConfig("hubertsoft"))
    }

    /** 阶段 B6：vec256l9 模型的 ONNX 输入 c 是 [1,T,256]，768 维的送进来要报形状不对 */
    @Test fun onnxVec256() {
        val c256 = SvcModel.parseConf(single.replace("vec-768-layer-12", "vec-256-layer-9").replace("\"HiddenSize\": 768", "\"HiddenSize\": 256"))
        val in256 = inSingle.map { if (it.name == "c") p("c", "float", -1, -1, 256) else it }
        SvcModel.checkOnnx(in256, out, c256)
        assertEquals(SvcModel.Code.BAD_SHAPE, code { SvcModel.checkOnnx(inSingle, out, c256) })
        // 对齐按模型维度
        val feats = arrayOf(FloatArray(256) { 1f }, FloatArray(256) { 2f })
        val a = SvcModel.alignContent(feats, 4, 256)
        assertEquals(4 * 256, a.size); assertEquals(2f, a[3 * 256], 0f)
    }

    @Test fun configEncoder() {
        SvcModel.checkConfigEncoder("""{"model":{"speech_encoder":"vec768l12","ssl_dim":768}}""")
        SvcModel.checkConfigEncoder("""{"model":{"ssl_dim":768}}""")   // 旧配置没有这个字段：不判断
        assertEquals(SvcModel.Code.CONFIG_ENCODER, code { SvcModel.checkConfigEncoder("""{"model":{"speech_encoder":"dphubert"}}""") })
        assertTrue(SvcModel.looksLikeMoeVs(single))
        assertFalse(SvcModel.looksLikeMoeVs("""{"model":{"speech_encoder":"vec768l12"}}"""))
    }

    private fun p(n: String, t: String, vararg s: Long) = SvcModel.Port(n, t, s)
    // 沙箱用官方脚本导出后 ORT 读到的输入（动态维 = -1）
    private val inSingle = listOf(p("c", "float", -1, -1, 768), p("f0", "float", 1, -1), p("mel2ph", "int64", 1, -1),
        p("uv", "float", 1, -1), p("noise", "float", 1, 192, -1), p("sid", "int64", 1))
    private val inMix = listOf(p("c", "float", -1, -1, 768), p("f0", "float", 1, -1), p("mel2ph", "int64", 1, -1),
        p("uv", "float", 1, -1), p("noise", "float", 1, 192, -1), p("sid", "float", -1, 3), p("vol", "float", 1, -1))
    private val out = listOf(p("audio", "float", -1, 1, -1))

    @Test fun onnxLayouts() {
        val a = SvcModel.checkOnnx(inSingle, out, SvcModel.parseConf(single))
        assertEquals(SvcModel.Sid.INDEX, a.sid); assertFalse(a.vol)
        val b = SvcModel.checkOnnx(inMix, out, SvcModel.parseConf(mix))
        assertEquals(SvcModel.Sid.MIX, b.sid); assertTrue(b.vol)
    }

    @Test fun onnxMismatches() {
        val cs = SvcModel.parseConf(single); val cm = SvcModel.parseConf(mix)
        assertEquals(SvcModel.Code.MISSING_INPUT, code { SvcModel.checkOnnx(inSingle.filterNot { it.name == "noise" }, out, cs) })
        assertEquals(SvcModel.Code.BAD_SHAPE, code { SvcModel.checkOnnx(inSingle.map { if (it.name == "c") p("c", "float", -1, -1, 256) else it }, out, cs) })
        assertEquals(SvcModel.Code.BAD_SHAPE, code { SvcModel.checkOnnx(inSingle.map { if (it.name == "noise") p("noise", "float", 1, 96, -1) else it }, out, cs) })
        assertEquals(SvcModel.Code.BAD_TYPE, code { SvcModel.checkOnnx(inSingle.map { if (it.name == "mel2ph") p("mel2ph", "float", 1, -1) else it }, out, cs) })
        // json 说有音量嵌入、模型没有 vol；反过来也报
        assertEquals(SvcModel.Code.VOL_MISMATCH, code { SvcModel.checkOnnx(inMix.filterNot { it.name == "vol" }, out, cm) })
        assertEquals(SvcModel.Code.VOL_MISMATCH, code { SvcModel.checkOnnx(inSingle + p("vol", "float", 1, -1), out, cs) })
        // json 与模型的 sid 形式不一致
        assertEquals(SvcModel.Code.MIX_MISMATCH, code { SvcModel.checkOnnx(inMix.map { if (it.name == "sid") p("sid", "int64", 1) else it }, out, cm) })
        // 说话人数对不上
        assertEquals(SvcModel.Code.BAD_SHAPE, code { SvcModel.checkOnnx(inMix.map { if (it.name == "sid") p("sid", "float", -1, 5) else it }, out, cm) })
        assertEquals(SvcModel.Code.EXTRA_INPUT, code { SvcModel.checkOnnx(inSingle + p("spk_mix", "float", 1), out, cs) })
        assertEquals(SvcModel.Code.NO_OUTPUT, code { SvcModel.checkOnnx(inSingle, emptyList(), cs) })
    }

    @Test fun frameRate() {
        // 30 s @ 16 kHz → 44.1 kHz 1,323,000 样本 / 512 = 2583 帧
        assertEquals(2583, SvcModel.frames(480000, 44100, 512))
        assertEquals(3000, SvcModel.frames(480000, 32000, 320))
        // 最近邻展开：首尾对齐、单调、不越界
        val t = 2583; val src = 1500
        assertEquals(0, SvcModel.srcIndex(0, t, src))
        assertEquals(src - 1, SvcModel.srcIndex(t - 1, t, src))
        var last = 0
        for (i in 0 until t) { val j = SvcModel.srcIndex(i, t, src); assertTrue(j >= last && j < src); last = j }
        // 第 i 帧的时间与取到的源帧时间相差不超过一个源帧
        for (i in 0 until t step 37) {
            val ti = i * 512.0 / 44100; val tj = SvcModel.srcIndex(i, t, src) / 50.0
            assertTrue("i=$i", ti - tj in -0.01..0.021)
        }
    }

    @Test fun alignContentCopiesRows() {
        val feats = Array(3) { r -> FloatArray(768) { r.toFloat() } }
        val c = SvcModel.alignContent(feats, 6)
        assertEquals(6 * 768, c.size)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 1f, 2f, 2f), FloatArray(6) { c[it * 768] }, 0f)
    }

    @Test fun alignF0FillsUnvoiced() {
        val f0 = floatArrayOf(0f, 0f, 100f, 0f, 0f, 200f, 0f)
        val (g, uv) = SvcModel.alignF0(f0, 7)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f), uv, 0f)
        assertArrayEquals(floatArrayOf(100f, 100f, 100f, 133.33333f, 166.66667f, 200f, 200f), g, 1e-3f)
        val (g2, _) = SvcModel.alignF0(f0, 7, 12f)
        assertEquals(400f, g2[5], 1e-3f)
        val (g3, uv3) = SvcModel.alignF0(FloatArray(5), 9)
        assertTrue(g3.all { it == 0f } && uv3.all { it == 0f })
    }

    @Test fun volumeRms() {
        // 恒定幅度 0.5 的方波 → 均方根 0.5
        val x = FloatArray(16000) { if (it % 2 == 0) 0.5f else -0.5f }
        val t = SvcModel.frames(x.size, 44100, 512)
        val v = SvcModel.volume(x, t, 44100, 512)
        assertEquals(t, v.size)
        assertTrue(v.all { kotlin.math.abs(it - 0.5f) < 1e-4f })
        assertTrue(SvcModel.volume(FloatArray(1600), 5, 44100, 512).all { it == 0f })
    }

    @Test fun mixRowsAndChunks() {
        val m = SvcModel.mixRows(2, 3, 1)
        assertArrayEquals(floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f), m, 0f)
        assertEquals(1, SvcModel.chunks(900, 1000, 32, 8).size)
        val cs = SvcModel.chunks(2583, 1000, 32, 8)
        assertEquals(3, cs.size)
        assertEquals(0, cs[0].s); assertEquals(1000, cs[0].e); assertEquals(0, cs[0].a); assertEquals(1040, cs[0].b)
        assertEquals(1000, cs[1].s); assertEquals(968, cs[1].a); assertEquals(2040, cs[1].b)
        assertEquals(2583, cs[2].e); assertEquals(2583, cs[2].b)
        // 输出帧覆盖 [0, T) 不重不漏
        assertEquals((0 until 2583).toList(), cs.flatMap { (it.s until it.e).toList() })
    }

    @Test fun miniJson() {
        val v = MiniJson.parse("""{"a":[1,2.5,-3e2],"b":{"c":"x\"y\u4e2d"},"d":null,"e":true}""") as Map<*, *>
        assertEquals(listOf(1.0, 2.5, -300.0), v["a"])
        assertEquals("x\"y中", (v["b"] as Map<*, *>)["c"])
        assertTrue(v.containsKey("d") && v["d"] == null)
        assertEquals(true, v["e"])
        try { MiniJson.parse("[1,2"); fail() } catch (_: MiniJson.Bad) {}
    }
}
