package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 阶段 B3：手机导入 so-vits-svc 4.1 G_xxx.pth。
 * 纯 JVM 部分（config 核对、MoeVS json、weight norm 折叠、说话人取行、模板包）总是跑；
 * 用真模型的整条转换只在本机有测试模型时跑（MICMASK_SVC_PTH_DIR，目录下 <名字>/<pth> + config.json；CI 跳过）。
 */
class SvcPthImportTest {
    private fun code(block: () -> Unit): SvcModel.Code {
        try { block() } catch (p: SvcModel.Problem) { return p.code }
        fail("应抛出 Problem"); throw IllegalStateException()
    }

    /** preprocess_flist_config.py --speech_encoder vec768l12 生成的配置（略去训练段） */
    private fun cfg(model: String = "", spk: String = "{\"Tim_Cook\": 0}", data: String = "") = """
        {"train": {"segment_size": 10240, "vol_aug": false},
         "data": {"sampling_rate": 44100, "filter_length": 2048, "hop_length": 512, "win_length": 2048 $data},
         "model": {"inter_channels": 192, "hidden_channels": 192, "filter_channels": 768, "n_heads": 2, "n_layers": 6,
           "kernel_size": 3, "p_dropout": 0.1, "resblock": "1", "resblock_kernel_sizes": [3, 7, 11],
           "resblock_dilation_sizes": [[1, 3, 5], [1, 3, 5], [1, 3, 5]], "upsample_rates": [8, 8, 2, 2, 2],
           "upsample_initial_channel": 512, "upsample_kernel_sizes": [16, 16, 4, 4, 4], "n_layers_q": 3,
           "n_layers_trans_flow": 3, "n_flow_layer": 4, "use_spectral_norm": false, "gin_channels": 768, "ssl_dim": 768,
           "n_speakers": 1, "vocoder_name": "nsf-hifigan", "speech_encoder": "vec768l12", "speaker_embedding": false,
           "vol_embedding": false, "use_depthwise_conv": false, "flow_share_parameter": false,
           "use_automatic_f0_prediction": true, "use_transformer_flow": false $model},
         "spk": $spk}
    """.trimIndent()

    private fun set(text: String, k: String, v: String) = text.replace(Regex("\"$k\": [^,}]+"), "\"$k\": $v")

    @Test fun defaultConfigSingle() {
        val c = SvcPthImport.parseConfig(cfg())
        assertEquals("v768_44k_one", c.key); assertFalse(c.vol); assertFalse(c.mix)
        assertEquals(listOf("Tim_Cook" to 0), c.speakers)
        assertTrue(SvcPthImport.isTrainConfig(cfg()))
        assertFalse(SvcPthImport.isTrainConfig("""{"Type":"SoVits","Hubert":"vec-768-layer-12","Characters":["a"]}"""))
    }

    @Test fun volAndMixKeepSpeakerOrder() {
        val t = set(set(cfg(spk = """{"b": 1, "a": 0, "e": 4, "c": 2, "d": 3}"""), "vol_embedding", "true"), "n_speakers", "5")
        val c = SvcPthImport.parseConfig(t)
        assertEquals("v768_44k_mix_vol", c.key)
        assertEquals(listOf("b", "a", "e", "c", "d"), c.speakers.map { it.first })
        assertEquals(listOf(1, 0, 4, 2, 3), c.speakers.map { it.second })
    }

    @Test fun unsupportedStructures() {
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "use_depthwise_conv", "true")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "flow_share_parameter", "true")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "use_transformer_flow", "true")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "sampling_rate", "48000")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "n_flow_layer", "6")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "vocoder_name", "\"nsf-snake-hifigan\"")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "speaker_embedding", "true")) })
        // n_layers_trans_flow 只在 use_transformer_flow=true 时进图（读码），单独改它不影响模板
        assertEquals("v768_44k_one", SvcPthImport.parseConfig(set(cfg(), "n_layers_trans_flow", "5")).key)
        val p = try { SvcPthImport.parseConfig(set(cfg(), "use_depthwise_conv", "true")); null } catch (e: SvcModel.Problem) { e }
        assertEquals(listOf("use_depthwise_conv", "true"), p!!.args.toList())
    }

    @Test fun encoderMustBeVec768l12() {
        assertEquals(SvcModel.Code.CONFIG_ENCODER, code { SvcPthImport.parseConfig(set(cfg(), "speech_encoder", "\"dphubert\"")) })
        assertEquals(SvcModel.Code.CONFIG_ENCODER, code { SvcPthImport.parseConfig(cfg().replace("\"speech_encoder\": \"vec768l12\",", "")) })
    }

    /** 阶段 B6：4.1 的 vec256l9 配置（ssl_dim = gin_channels = 256）走 v256 模板 */
    @Test fun vec256Config() {
        val t = set(set(set(cfg(), "speech_encoder", "\"vec256l9\""), "ssl_dim", "256"), "gin_channels", "256")
        val c = SvcPthImport.parseConfig(t)
        assertEquals("v256_44k_one", c.key); assertEquals(SvcModel.Encoder.VEC256L9, c.enc); assertEquals("vec256l9", c.encoder)
        val mv = SvcPthImport.parseConfig(set(set(t, "vol_embedding", "true"), "n_speakers", "3").replace("{\"Tim_Cook\": 0}", "{\"a\": 0, \"b\": 1}"))
        assertEquals("v256_44k_mix_vol", mv.key)
        val j = SvcModel.parseConf(SvcPthImport.moeVsJson("m", c))
        assertEquals(SvcModel.Encoder.VEC256L9, j.encoder); assertEquals(256, j.hiddenSize)
        // 维度和编码器对不上
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(t, "ssl_dim", "768")) })
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(set(cfg(), "gin_channels", "256")) })
    }

    /** 阶段 B6：so-vits-svc 4.0 的配置没有 speech_encoder，ssl_dim = 256 时按 vec256l9（4.0 与 4.1 vec256l9 结构相同） */
    @Test fun soVits40Config() {
        // so-vits-svc 4.0 configs_template 的 model 段（没有 speech_encoder、vol_embedding、use_depthwise_conv 等）
        val t = """
            {"train": {"segment_size": 10240},
             "data": {"sampling_rate": 44100, "filter_length": 2048, "hop_length": 512, "win_length": 2048},
             "model": {"inter_channels": 192, "hidden_channels": 192, "filter_channels": 768, "n_heads": 2, "n_layers": 6,
               "kernel_size": 3, "p_dropout": 0.1, "resblock": "1", "resblock_kernel_sizes": [3, 7, 11],
               "resblock_dilation_sizes": [[1, 3, 5], [1, 3, 5], [1, 3, 5]], "upsample_rates": [8, 8, 2, 2, 2],
               "upsample_initial_channel": 512, "upsample_kernel_sizes": [16, 16, 4, 4, 4], "n_layers_q": 3,
               "use_spectral_norm": false, "gin_channels": 256, "ssl_dim": 256, "n_speakers": 200},
             "spk": {"a": 0, "b": 1}}
        """.trimIndent()
        val c = SvcPthImport.parseConfig(t)
        assertEquals("v256_44k_mix", c.key); assertEquals(SvcModel.Encoder.VEC256L9, c.enc)
        assertEquals(listOf("a" to 0, "b" to 1), c.speakers); assertEquals(200, c.nSpeakers)
        // 同样缺 speech_encoder、ssl_dim 是 768：判断不了，照旧报编码器
        assertEquals(SvcModel.Code.CONFIG_ENCODER, code { SvcPthImport.parseConfig(cfg().replace("\"speech_encoder\": \"vec768l12\",", "")) })
    }

    @Test fun olderConfigMissingOptionalKeysUsesDefaults() {
        var t = cfg()
        for (k in listOf("vol_embedding", "use_depthwise_conv", "flow_share_parameter", "n_flow_layer", "vocoder_name"))
            t = t.replace(Regex("\"$k\": [^,}]+,?"), "")
        assertEquals("v768_44k_one", SvcPthImport.parseConfig(t).key)
    }

    @Test fun speakerIdOutOfRange() {
        assertEquals(SvcModel.Code.UNSUPPORTED_CONFIG, code { SvcPthImport.parseConfig(cfg(spk = "{\"a\": 3}")) })
    }

    @Test fun moeVsJsonMatchesOfficialShape() {
        val c = SvcPthImport.parseConfig(set(set(cfg(spk = """{"x": 0, "y": 1, "z": 2}"""), "vol_embedding", "true"), "n_speakers", "3"))
        val j = SvcModel.parseConf(SvcPthImport.moeVsJson("my \"m\"", c))
        assertEquals("my \"m\"", j.name); assertEquals(44100, j.rate); assertEquals(512, j.hop)
        assertTrue(j.charaMix); assertTrue(j.volume); assertEquals(listOf("x", "y", "z"), j.characters)
        assertEquals(SvcModel.ENCODER, j.hubert)
    }

    @Test fun weightNormFold() {
        // 2 个通道，每通道 3 个数：w = g · v / ‖v‖
        val v = floatArrayOf(3f, 0f, 4f, 1f, 2f, 2f)
        SvcPthImport.foldWeightNorm(floatArrayOf(10f, 6f), v, 2)
        assertArrayEquals(floatArrayOf(6f, 0f, 8f, 2f, 4f, 4f), v, 1e-5f)
    }

    @Test fun speakerRowsAndTranspose() {
        val emb = FloatArray(4 * 3) { it.toFloat() }   // 4 行 × 3
        assertArrayEquals(floatArrayOf(6f, 7f, 8f, 0f, 1f, 2f), SvcPthImport.speakerRows(emb, 3, listOf(2, 0)), 0f)
        assertArrayEquals(floatArrayOf(0f, 3f, 1f, 4f, 2f, 5f), SvcPthImport.transpose(floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f), 2, 3), 0f)
    }

    @Test fun nameFromPth() {
        assertNull(SvcPthImport.nameFromPth("G_32000.pth"))
        assertNull(SvcPthImport.nameFromPth("G_32000_release_half.pth"))
        assertNull(SvcPthImport.nameFromPth("model.pth"))
        assertEquals("Tim_Cook", SvcPthImport.nameFromPth("Tim_Cook.pth"))
        assertEquals("nyaru", SvcPthImport.nameFromPth("dir/nyaru_release.pth"))
    }

    // ------------------------------------------------------------- 模板包

    private fun kitFile(): File? = listOf("../app/src/main/assets/svckit/svckit.zip", "app/src/main/assets/svckit/svckit.zip").map { File(it) }.firstOrNull { it.isFile }

    @Test fun kitHasAllTemplatesAndRecipes() {
        val kit = kitFile(); assumeTrue("找不到 svckit.zip", kit != null)
        val dir = kotlin.io.path.createTempDirectory("svckit").toFile()
        try {
            // 阶段 B6：加 vec256l9 的四份模板
            for (key in listOf("v768_44k_one", "v768_44k_one_vol", "v768_44k_mix", "v768_44k_mix_vol",
                    "v256_44k_one", "v256_44k_one_vol", "v256_44k_mix", "v256_44k_mix_vol")) {
                val (onnx, plan) = kit!!.inputStream().use { SvcPthImport.readKit(it, key, dir) }
                assertTrue(onnx.length() in 100_000L..2_000_000L)   // 只有图，没有权重
                assertTrue(plan.recipe.size > 400)
                assertTrue(plan.recipe.all { it.op in setOf("plain", "wn", "T", "spk", "spkmap") })
                assertEquals(1, plan.recipe.count { it.op == (if ("mix" in key) "spkmap" else "spk") })
                assertEquals(if ("vol" in key) 1 else 0, plan.recipe.count { it.src == "emb_vol.weight" })
                assertTrue(plan.recipe.none { it.src.startsWith("enc_q.") || it.src.startsWith("f0_decoder.") })
            }
            val names = java.util.zip.ZipFile(kit).use { z -> z.entries().toList().map { it.name } }
            assertTrue("LICENSE-AGPL-3.0.txt" in names && "NOTICE.md" in names && "svckit.json" in names)
        } finally { dir.deleteRecursively() }
    }

    // ------------------------------------------------------------- 小 pth：{model: {...}, optimizer: {...}}

    private class T(val name: String, val data: FloatArray, val shape: IntArray)

    /** 写一个 so-vits-svc 训练存档格式的最小 pth：根 {model: {...}, iteration: 1, optimizer: {state: {0: {exp_avg}}}} */
    private fun writeSvcPth(tensors: List<T>, opt: T? = null, prefix: String = ""): File {
        val pk = ByteArrayOutputStream()
        fun op(vararg b: Int) = b.forEach { pk.write(it) }
        fun str(s: String) { val b = s.toByteArray(); op(0x8c, b.size); pk.write(b) }
        fun int(v: Int) { op(0x4a); pk.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun global(m: String, n: String) { op(0x63); pk.write("$m\n$n\n".toByteArray()) }
        fun tuple(xs: IntArray) { op(0x28); xs.forEach { int(it) }; op(0x74) }
        fun tensor(i: Int, t: T) {
            global("torch._utils", "_rebuild_tensor_v2")
            op(0x28)
            op(0x28); str("storage"); global("torch", "FloatStorage"); str("$i"); str("cpu"); int(t.data.size); op(0x74); op(0x51)
            int(0); tuple(t.shape)
            val st = IntArray(t.shape.size); var acc = 1
            for (d in t.shape.indices.reversed()) { st[d] = acc; acc *= t.shape[d] }
            tuple(st); op(0x89); op(0x74); op(0x52)
        }
        op(0x80, 2); op(0x7d)
        str("model"); op(0x7d)
        tensors.forEachIndexed { i, t -> str(prefix + t.name); tensor(i, t); op(0x73) }
        op(0x73)
        str("iteration"); int(1); op(0x73)
        str("learning_rate"); op(0x47); pk.write(ByteBuffer.allocate(8).putDouble(1e-4).array()); op(0x73)
        if (opt != null) { str("optimizer"); op(0x7d); str("state"); op(0x7d); int(0); op(0x7d); str("exp_avg"); tensor(tensors.size, opt); op(0x73); op(0x73); op(0x73); op(0x73) }
        op(0x2e)
        val f = File.createTempFile("svcpth", ".pth"); f.deleteOnExit()
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("archive/data.pkl")); z.write(pk.toByteArray()); z.closeEntry()
            (tensors + listOfNotNull(opt)).forEachIndexed { i, t ->
                z.putNextEntry(ZipEntry("archive/data/$i"))
                z.write(ByteBuffer.allocate(t.data.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(t.data) }.array())
                z.closeEntry()
            }
        }
        return f
    }

    private fun mini(prefix: String = "") = writeSvcPth(listOf(
        T("emb_g.weight", FloatArray(3 * 4) { it.toFloat() }, intArrayOf(3, 4)),
        T("emb_uv.weight", FloatArray(4) { 1f }, intArrayOf(2, 2)),
        T("enc_p.f0_emb.weight", FloatArray(4), intArrayOf(2, 2)),
        T("dec.m_source.l_linear.weight", floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f), intArrayOf(2, 3)),
        T("dec.conv_post.weight_g", floatArrayOf(10f, 6f), intArrayOf(2, 1, 1)),
        T("dec.conv_post.weight_v", floatArrayOf(3f, 0f, 4f, 1f, 2f, 2f), intArrayOf(2, 1, 3)),
    ), opt = T("opt", FloatArray(16), intArrayOf(16)), prefix = prefix)

    @Test fun recipeOpsOnMiniPth() {
        val one = SvcPthImport.parseConfig(set(cfg(spk = "{\"solo\": 2}"), "n_speakers", "3"))
        val mix = SvcPthImport.parseConfig(set(cfg(spk = "{\"b\": 1, \"a\": 0}"), "n_speakers", "3"))
        for (prefix in listOf("", "module.")) PthImport.openPth(mini(prefix)).use { p ->
            assertTrue(SvcPthImport.isSvcPth(p))
            val ts = SvcPthImport.modelTensors(p)
            fun t(k: String) = ts[k] ?: throw SvcModel.Problem(SvcModel.Code.PTH_MISMATCH, k, "模型里没有")
            fun w(line: String, c: SvcPthImport.Config) = SvcPthImport.weight(p, PthImport.parsePlan(line).recipe[0], c, ::t)
            val (spk, d1) = w("R\temb_g.weight\temb_g.weight\tspk\t1,4", one)
            assertArrayEquals(floatArrayOf(8f, 9f, 10f, 11f), spk, 0f); assertArrayEquals(longArrayOf(1, 4), d1)
            val (map, d2) = w("R\tspeaker_map\temb_g.weight\tspkmap\t1,0,1,1,4", mix)
            assertArrayEquals(floatArrayOf(4f, 5f, 6f, 7f, 0f, 1f, 2f, 3f), map, 0f); assertArrayEquals(longArrayOf(1, 2, 1, 1, 4), d2)
            val (tr, _) = w("R\tonnx::MatMul_1\tdec.m_source.l_linear.weight\tT\t3,2", one)
            assertArrayEquals(floatArrayOf(1f, 4f, 2f, 5f, 3f, 6f), tr, 0f)
            val (wn, _) = w("R\tdec.conv_post.weight\tdec.conv_post.weight\twn\t2,1,3", one)
            assertArrayEquals(floatArrayOf(6f, 0f, 8f, 2f, 4f, 4f), wn, 1e-5f)
            assertEquals(SvcModel.Code.PTH_MISMATCH, code { w("R\tx\tdec.conv_post.weight_g\tplain\t5", one) })
            assertEquals(SvcModel.Code.PTH_MISMATCH, code { w("R\tx\tenc_p.nope\tplain\t4", one) })
        }
    }

    @Test fun rvcPthIsNotSvc() {
        // RVC 推理模型：根 {weight: {...}}，没有 model
        val pk = ByteArrayOutputStream().apply { write(byteArrayOf(0x80.toByte(), 2, 0x7d, 0x8c.toByte(), 6)); write("weight".toByteArray()); write(byteArrayOf(0x7d, 0x73, 0x2e)) }
        val f = File.createTempFile("rvc", ".pth"); f.deleteOnExit()
        ZipOutputStream(f.outputStream()).use { z -> z.putNextEntry(ZipEntry("a/data.pkl")); z.write(pk.toByteArray()); z.closeEntry() }
        PthImport.openPth(f).use { p ->
            assertFalse(SvcPthImport.isSvcPth(p))
            val e = try { SvcPthImport.modelTensors(p); null } catch (x: SvcModel.Problem) { x }
            assertEquals(SvcModel.Code.NOT_SVC_PTH, e!!.code); assertEquals("RVC", e.args[0])
        }
    }

    // ------------------------------------------------------------- 真模型（本机有文件才跑）

    /**
     * MICMASK_SVC_PTH_DIR/<名字>/{*.pth, config.json}：逐个转换，写到 MICMASK_SVC_OUT/<名字>_SoVits.onnx（给 Python 对照官方导出），
     * 并用 ORT 跑一次核对输入、输出有限。打印耗时与 Java 堆采样峰值。
     */
    @Test fun realModels() {
        val root = System.getenv("MICMASK_SVC_PTH_DIR")?.let { File(it) }
        assumeTrue("未设 MICMASK_SVC_PTH_DIR", root?.isDirectory == true)
        val kit = kitFile(); assumeTrue(kit != null)
        val out = File(System.getenv("MICMASK_SVC_OUT") ?: kotlin.io.path.createTempDirectory("svcout").toFile().path).also { it.mkdirs() }
        val only = System.getenv("MICMASK_SVC_ONLY")?.split(',')?.toSet()
        val env = OrtEnvironment.getEnvironment()
        for (d in root!!.listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }) {
            if (only != null && d.name !in only) continue
            val pth = d.listFiles()!!.firstOrNull { it.name.endsWith(".pth") } ?: continue
            System.gc(); Thread.sleep(200)
            val mem = PthImport.MemWatch(); mem.mark("开始")
            val t0 = System.nanoTime()
            val c = SvcPthImport.parseConfig(File(d, "config.json").readText())
            val tmp = kotlin.io.path.createTempDirectory("kit").toFile()
            val (tpl, plan) = kit!!.inputStream().use { SvcPthImport.readKit(it, c.key, tmp) }
            val dst = File(out, "${d.name}_SoVits.onnx")
            val r = PthImport.openPth(pth).use { p -> mem.mark("pkl"); tpl.inputStream().use { SvcPthImport.build(p, c, plan, it, dst) { _, _ -> mem.sample() } } }
            val ms = (System.nanoTime() - t0) / 1e6
            mem.mark("完成")
            tmp.deleteRecursively()
            File(out, "${d.name}.json").writeText(SvcPthImport.moeVsJson(d.name, c))
            // ORT：核对输入并跑 50 帧
            val t1 = System.nanoTime()
            OrtSession.SessionOptions().use { so ->
                so.setIntraOpNumThreads(2)
                env.createSession(dst.path, so).use { s ->
                    val conf = SvcModel.parseConf(SvcPthImport.moeVsJson(d.name, c))
                    fun port(m: Map<String, ai.onnxruntime.NodeInfo>) = m.map { (k, v) -> val ti = v.info as ai.onnxruntime.TensorInfo
                        SvcModel.Port(k, when (ti.type) { ai.onnxruntime.OnnxJavaType.FLOAT -> "float"; ai.onnxruntime.OnnxJavaType.INT64 -> "int64"; else -> "?" }, ti.shape) }
                    val lay = SvcModel.checkOnnx(port(s.inputInfo), port(s.outputInfo), conf)
                    val n = 50L
                    val ins = LinkedHashMap<String, OnnxTensor>()
                    val d = conf.dim.toLong()   // 阶段 B6：vec256l9 = 256，vec768l12 = 768
                    assertEquals(c.enc.dim.toLong(), d)
                    ins["c"] = OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(FloatArray((n * d).toInt()) { ((it * 7919) % 1000) / 1000f - 0.5f }), longArrayOf(1, n, d))
                    ins["f0"] = OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(FloatArray(n.toInt()) { 200f }), longArrayOf(1, n))
                    ins["mel2ph"] = OnnxTensor.createTensor(env, java.nio.LongBuffer.wrap(LongArray(n.toInt()) { it + 1L }), longArrayOf(1, n))
                    ins["uv"] = OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(FloatArray(n.toInt()) { 1f }), longArrayOf(1, n))
                    ins["noise"] = OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(FloatArray((192 * n).toInt())), longArrayOf(1, 192, n))
                    ins["sid"] = if (lay.sid == SvcModel.Sid.INDEX) OnnxTensor.createTensor(env, java.nio.LongBuffer.wrap(longArrayOf(0)), longArrayOf(1))
                        else OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(FloatArray((n * c.speakers.size).toInt()) { if (it % c.speakers.size == 0) 1f else 0f }), longArrayOf(n, c.speakers.size.toLong()))
                    if (lay.vol) ins["vol"] = OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(FloatArray(n.toInt()) { 0.1f }), longArrayOf(1, n))
                    try {
                        s.run(ins).use { res ->
                            val a = (res[0] as OnnxTensor).floatBuffer
                            assertEquals(n * 512, a.remaining().toLong())
                            var bad = 0; while (a.hasRemaining()) if (!a.get().isFinite()) bad++
                            assertEquals(0, bad)
                        }
                    } finally { ins.values.forEach { it.close() } }
                }
            }
            // 阶段 B6：和 Python 用同一模板填的参考模型（<目录>/../ref/<名字>.onnx，fill_ref.py 生成）逐个初始化器对照
            val ref = File(root.parentFile, "ref/${d.name}.onnx")
            val cmp = if (!ref.isFile) "无参考模型" else {
                val a = VocoderSplit.parse(VocoderSplit.map(dst)); val b = VocoderSplit.parse(VocoderSplit.map(ref))
                var worst = 0.0; var worstName = ""; var n = 0; var miss = 0
                for ((name, tb) in b.inits) {
                    val ta = a.inits[name] ?: run { miss++; null } ?: continue
                    if (tb.type != 1 && tb.type != 10) continue
                    assertEquals(name, tb.dims, ta.dims)
                    val x = ta.floats(); val y = tb.floats()
                    for (i in x.indices) { val e = kotlin.math.abs(x[i].toDouble() - y[i]); if (e > worst) { worst = e; worstName = name } }
                    n++
                }
                assertEquals("参考模型里有、Kotlin 生成的没有的初始化器", 0, miss)
                assertTrue("${d.name} 最大误差 $worst（$worstName）", worst < 1e-5)
                "对照参考 浮点初始化器 $n 个 最大误差 ${"%.2e".format(worst)}${if (worstName.isNotEmpty()) "（$worstName）" else ""}"
            }
            println("B6CMP ${d.name} 编码器=${c.encoder} 模板=${c.key} $cmp")
            println("B3 ${d.name} pth=${pth.length() shr 20}MB ${r.dtype} key=${r.key} 张量=${r.tensors} onnx=${dst.length() shr 20}MB 转换 ${"%.0f".format(ms)}ms 核对+跑50帧 ${(System.nanoTime() - t1) / 1000000}ms；$mem")
        }
    }
}
