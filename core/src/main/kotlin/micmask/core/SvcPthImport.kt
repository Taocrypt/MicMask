package micmask.core

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * 手机上直接导入 so-vits-svc 4.1（阶段 B6 起也包括 4.0）的 G_xxx.pth（加训练用 config.json），转成与官方 onnx_export.py 同输入输出的 ONNX
 * （feat/file-vc 阶段 B3）。做法同 RVC 的 [PthImport]：
 *  - 模板包 assets/svckit/svckit.zip（tools/svc_template/make_svckit.py 生成，AGPL-3.0，见同目录 NOTICE.md）：
 *    每种结构一份只有图、没有权重的 ONNX（<key>.onnx）和配方（<key>.plan，每行 R 初始化器名 pth 键 算法 维度）；
 *  - 手机端：读 config.json 定结构 → 选模板 → 按配方从 pth 的 model 字典逐个算出 fp32 权重（weight norm 折叠、
 *    说话人嵌入取行），按 protobuf 合并规则追加在模板字节后面，写出 <名字>_SoVits.onnx；再写一份 MoeVS json，
 *    之后与电脑导出的模型走同一条推理路（[SvcModel] / SvcFilePipeline）。
 * 本文件是本项目自写的代码，只按 pth / config / 配方的格式读写，不含 so-vits-svc 源码。
 *
 * 读 pth：只解析 data.pkl 和 model 字典里用到的张量，一次读一个张量的 storage，训练存档里的优化器状态（exp_avg 等，
 * 约占 G_xxx.pth 的 2/3）不读；compress_model.py 压缩过的 release.pth（可能是 fp16、没有 enc_q）同样能读。
 */
object SvcPthImport {

    /**
     * 模板覆盖的结构：preprocess_flist_config.py --speech_encoder vec768l12 / vec256l9 生成的默认配置（44.1 kHz、hop 512）；
     * so-vits-svc 4.0 的默认配置（没有 speech_encoder，ssl_dim = gin_channels = 256）与 4.1 vec256l9 结构相同，按 vec256l9 处理。
     */
    const val ENCODER = "vec768l12"
    const val RATE = 44100
    const val HOP = 512
    const val KIT = "svckit.zip"

    /**
     * 训练配置里决定图结构的字段与模板的值。缺字段按 so-vits-svc 4.1 SynthesizerTrn 的默认值算（读码：models.py / onnxexport）。
     * n_layers_trans_flow 只在 use_transformer_flow=true 时用到（读码），模板要求 use_transformer_flow=false，所以不单独核对。
     */
    private val FIXED: List<Triple<String, Any?, Any>> = listOf(
        Triple("data.sampling_rate", null, RATE),
        Triple("data.hop_length", null, HOP),
        Triple("model.inter_channels", null, 192),
        Triple("model.hidden_channels", null, 192),
        Triple("model.filter_channels", null, 768),
        Triple("model.n_heads", null, 2),
        Triple("model.n_layers", null, 6),
        Triple("model.kernel_size", null, 3),
        Triple("model.resblock", null, "1"),
        Triple("model.resblock_kernel_sizes", null, listOf(3, 7, 11)),
        Triple("model.resblock_dilation_sizes", null, listOf(listOf(1, 3, 5), listOf(1, 3, 5), listOf(1, 3, 5))),
        Triple("model.upsample_rates", null, listOf(8, 8, 2, 2, 2)),
        Triple("model.upsample_initial_channel", null, 512),
        Triple("model.upsample_kernel_sizes", null, listOf(16, 16, 4, 4, 4)),
        Triple("model.n_flow_layer", 4, 4),
        Triple("model.vocoder_name", "nsf-hifigan", "nsf-hifigan"),
        Triple("model.use_depthwise_conv", false, false),
        Triple("model.flow_share_parameter", false, false),
        Triple("model.use_transformer_flow", false, false),
    )

    /** 随编码器变的字段：gin_channels、ssl_dim 都等于特征维度（filter_channels 两种都是 768，在 [FIXED] 里） */
    private fun dimFields(e: SvcModel.Encoder) = listOf("model.gin_channels" to e.dim, "model.ssl_dim" to e.dim)

    class Config(
        val encoder: String,
        val rate: Int,
        val hop: Int,
        val vol: Boolean,
        /** spk 字典，按 config 里的顺序（= 官方导出 json 的 Characters 顺序） */
        val speakers: List<Pair<String, Int>>,
        val nSpeakers: Int,
        val enc: SvcModel.Encoder = SvcModel.Encoder.VEC768L12,
    ) {
        val mix: Boolean get() = speakers.size >= 2
        /** 模板名：v768_44k_<one|mix>[_vol] 或 v256_44k_…（阶段 B6） */
        val key: String get() = "v${enc.dim}_44k_${if (mix) "mix" else "one"}${if (vol) "_vol" else ""}"
    }

    private fun path(root: Map<*, *>, p: String): Pair<Boolean, Any?> {
        var cur: Any? = root
        for (k in p.split('.')) {
            val m = cur as? Map<*, *> ?: return false to null
            if (!m.containsKey(k)) return false to null
            cur = m[k]
        }
        return true to cur
    }

    /** MiniJson 的数字都是 Double：转成 Int / 列表里的 Int，便于和 [FIXED] 比较 */
    private fun norm(x: Any?): Any? = when (x) {
        is Double -> if (x == Math.floor(x)) x.toInt() else x
        is List<*> -> x.map { norm(it) }
        is String -> x.trim()
        else -> x
    }

    private fun show(x: Any?): String = when (x) {
        null -> "（未写）"
        is List<*> -> x.joinToString(",", "[", "]") { show(it) }
        else -> x.toString()
    }

    /** 这段 json 是不是 so-vits-svc 的训练配置（config.json / *_config.json）：有 model.speech_encoder，或 model + data + spk */
    fun isTrainConfig(text: String): Boolean = runCatching {
        val m = MiniJson.parse(text.removePrefix("\uFEFF")) as? Map<*, *> ?: return false
        val model = m["model"] as? Map<*, *> ?: return false
        model.containsKey("speech_encoder") || (m["data"] is Map<*, *> && m["spk"] is Map<*, *> && model.containsKey("gin_channels"))
    }.getOrDefault(false)

    /**
     * 读训练配置并核对模板覆盖范围。编码器不是 vec768l12 / vec256l9 抛 [SvcModel.Code.CONFIG_ENCODER]
     * （没写 speech_encoder 时 ssl_dim = 256 按 4.0 的 vec256l9，见 [SvcModel.configEncoder]）；
     * 其它不在模板里的结构抛 [SvcModel.Code.UNSUPPORTED_CONFIG]（字段、值），App 提示用电脑端导出 ONNX。
     */
    fun parseConfig(text: String): Config {
        val root = try { MiniJson.parse(text.removePrefix("\uFEFF")) } catch (e: Exception) { throw SvcModel.Problem(SvcModel.Code.NOT_JSON, e.message ?: "") }
        val m = root as? Map<*, *> ?: throw SvcModel.Problem(SvcModel.Code.NOT_JSON, "不是对象")
        if (m["model"] !is Map<*, *>) throw SvcModel.Problem(SvcModel.Code.MISSING_FIELD, "model")
        val encName = SvcModel.configEncoder(text) ?: throw SvcModel.Problem(SvcModel.Code.CONFIG_ENCODER, "（未写 speech_encoder）")
        val e = SvcModel.Encoder.ofConfig(encName) ?: throw SvcModel.Problem(SvcModel.Code.CONFIG_ENCODER, encName)
        val enc = e.config
        for ((p, want) in dimFields(e)) {
            val (has, v0) = path(m, p)
            val v = norm(if (has) v0 else null)
            if (v != want) throw SvcModel.Problem(SvcModel.Code.UNSUPPORTED_CONFIG, p.substringAfter('.'), show(v))
        }
        for ((p, def, want) in FIXED) {
            val (has, v0) = path(m, p)
            val v = norm(if (has) v0 else def)
            if (v != want) throw SvcModel.Problem(SvcModel.Code.UNSUPPORTED_CONFIG, p.substringAfter('.'), show(v))
        }
        val vol = when (val v = path(m, "model.vol_embedding").second) { null -> false; is Boolean -> v
            else -> throw SvcModel.Problem(SvcModel.Code.UNSUPPORTED_CONFIG, "vol_embedding", show(v)) }
        if (path(m, "model.speaker_embedding").second == true) throw SvcModel.Problem(SvcModel.Code.UNSUPPORTED_CONFIG, "speaker_embedding", "true")
        val spk = (m["spk"] as? Map<*, *>)?.entries?.map { (k, v) ->
            val id = (v as? Double)?.toInt() ?: throw SvcModel.Problem(SvcModel.Code.UNSUPPORTED_CONFIG, "spk.$k", show(v))
            k.toString() to id
        } ?: throw SvcModel.Problem(SvcModel.Code.MISSING_FIELD, "spk")
        if (spk.isEmpty()) throw SvcModel.Problem(SvcModel.Code.NO_CHARACTERS)
        val nSpk = (norm(path(m, "model.n_speakers").second) as? Int) ?: (spk.maxOf { it.second } + 1)
        spk.firstOrNull { it.second < 0 || it.second >= nSpk }?.let {
            throw SvcModel.Problem(SvcModel.Code.UNSUPPORTED_CONFIG, "spk.${it.first}", "${it.second} ≥ n_speakers $nSpk")
        }
        return Config(enc, RATE, HOP, vol, spk, nSpk, e)
    }

    /** 与官方 onnx_export.py 写出的 MoeVS json 同字段同含义（Characters = config spk 的键，按顺序） */
    fun moeVsJson(name: String, c: Config): String {
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        return buildString {
            append("{\n")
            append("    \"Folder\": ${q(name)},\n")
            append("    \"Name\": ${q(name)},\n")
            append("    \"Type\": \"SoVits\",\n")
            append("    \"Rate\": ${c.rate},\n")
            append("    \"Hop\": ${c.hop},\n")
            append("    \"Hubert\": \"${c.enc.json}\",\n")
            append("    \"SoVits4\": true,\n")
            append("    \"SoVits3\": false,\n")
            append("    \"CharaMix\": ${c.mix},\n")
            append("    \"Volume\": ${c.vol},\n")
            append("    \"HiddenSize\": ${c.enc.dim},\n")
            append("    \"Characters\": ").append(c.speakers.joinToString(", ", "[", "]") { q(it.first) }).append(",\n")
            append("    \"Cluster\": \"\",\n")
            append("    \"MicMaskFrom\": \"pth\"\n")
            append("}\n")
        }
    }

    // ---------------------------------------------------------------- pth

    /**
     * pth 的 model 字典（训练存档 G_xxx.pth 和 compress_model.py 的 release.pth 都是 {model, iteration, optimizer, learning_rate}；
     * 也接受直接存的 state_dict）。DataParallel 留下的 "module." 前缀去掉。
     */
    @Suppress("UNCHECKED_CAST")
    fun modelTensors(p: PthImport.Pth): Map<String, PthImport.Tensor> {
        val root = p.root as? Map<Any?, Any?> ?: throw SvcModel.Problem(SvcModel.Code.NOT_SVC_PTH, "根对象不是字典")
        val m = (root["model"] as? Map<Any?, Any?>) ?: root
        val out = LinkedHashMap<String, PthImport.Tensor>()
        for ((k, v) in m) { val t = v as? PthImport.Tensor ?: continue; out[k.toString().removePrefix("module.")] = t }
        if (out.isEmpty()) throw SvcModel.Problem(SvcModel.Code.NOT_SVC_PTH, if (root.containsKey("weight")) "RVC" else "没有 model")
        return out
    }

    /** 看起来是 so-vits-svc 4.x 的合成器权重（「导入模型」用来认出 SVC pth） */
    fun looksLikeSvc(keys: Set<String>): Boolean =
        "emb_uv.weight" in keys && keys.any { it.startsWith("enc_p.f0_emb.") } && keys.any { it.startsWith("dec.m_source.") }

    fun isSvcPth(p: PthImport.Pth): Boolean = runCatching { looksLikeSvc(modelTensors(p).keys) }.getOrDefault(false)

    // ---------------------------------------------------------------- 生成

    class Result(val key: String, val tensors: Int, val bytes: Long, val dtype: String)

    /**
     * 按配方算出全部初始化器，追加在模板后写到 [out]。堆上同时只有正在算的一两个张量（最大约 8 MB）。
     * @param tpl 模板 ONNX 字节流（只读一遍）；@param tick 每写完一个张量调用（进度 / 内存采样）
     */
    fun build(p: PthImport.Pth, c: Config, plan: PthImport.Plan, tpl: InputStream, out: File, tick: (Int, Int) -> Unit = { _, _ -> }): Result {
        val ts = modelTensors(p)
        if (!looksLikeSvc(ts.keys)) throw SvcModel.Problem(SvcModel.Code.NOT_SVC_PTH, "缺少 so-vits-svc 4 的权重")
        if (c.vol && "emb_vol.weight" !in ts) throw SvcModel.Problem(SvcModel.Code.PTH_MISMATCH, "emb_vol.weight", "config 写了 vol_embedding=true，模型里没有")
        if (!c.vol && "emb_vol.weight" in ts) throw SvcModel.Problem(SvcModel.Code.PTH_MISMATCH, "emb_vol.weight", "模型带音量嵌入，config 写的是 vol_embedding=false")
        fun t(k: String) = ts[k] ?: throw SvcModel.Problem(SvcModel.Code.PTH_MISMATCH, k, "模型里没有")
        val dtype = ts.values.first().storage.type
        var bytes = 0L
        val tmp = File(out.path + ".part")
        try {
            tmp.outputStream().buffered(1 shl 20).use { o ->
                tpl.copyTo(o, 1 shl 16)
                plan.recipe.forEachIndexed { i, r ->
                    val (a, dims) = weight(p, r, c, ::t)
                    PthImport.writeInit(o, r.name, PthImport.FLOAT, dims, a.size * 4L) { s -> writeFloats(s, a) }
                    bytes += a.size * 4L
                    tick(i + 1, plan.recipe.size)
                }
            }
            out.delete()
            if (!tmp.renameTo(out)) throw java.io.IOException("改名失败：${out.name}")
        } catch (e: Throwable) { tmp.delete(); throw e }
        return Result(c.key, plan.recipe.size, bytes, dtype)
    }

    /** 一条配方 → (fp32 数据, 维度) */
    internal fun weight(p: PthImport.Pth, r: PthImport.R, c: Config, t: (String) -> PthImport.Tensor): Pair<FloatArray, LongArray> {
        val want = r.dims.fold(1L) { x, y -> x * y }
        return when (r.op) {
            "wn" -> {
                val gt = t(r.src + "_g"); val vt = t(r.src + "_v")
                val g = p.floats(gt); val v = p.floats(vt)
                if (v.size.toLong() != want) throw mismatch(r.src + "_v", vt, r.dims)
                foldWeightNorm(g, v, vt.shape[0])
                v to r.dims
            }
            "T" -> {
                val tt = t(r.src); val x = p.floats(tt)
                if (tt.shape.size != 2 || x.size.toLong() != want) throw mismatch(r.src, tt, r.dims)
                transpose(x, tt.shape[0], tt.shape[1]) to r.dims
            }
            "spk", "spkmap" -> {
                val tt = t(r.src)
                if (tt.shape.size != 2 || tt.shape[1].toLong() != r.dims.last()) throw mismatch(r.src, tt, r.dims)
                val rows = tt.shape[0]; val dim = tt.shape[1]
                val x = p.floats(tt)
                val ids = if (r.op == "spk") listOf(c.speakers.first().second) else c.speakers.map { it.second }
                ids.firstOrNull { it >= rows }?.let { throw SvcModel.Problem(SvcModel.Code.PTH_MISMATCH, r.src, "说话人编号 $it 超出 emb_g 的 $rows 行") }
                val a = speakerRows(x, dim, ids)
                val dims = if (r.op == "spk") longArrayOf(1, dim.toLong()) else r.dims.copyOf().also { it[1] = ids.size.toLong() }
                a to dims
            }
            else -> {
                val tt = t(r.src); val x = p.floats(tt)
                if (x.size.toLong() != want) throw mismatch(r.src, tt, r.dims)
                x to r.dims
            }
        }
    }

    private fun mismatch(k: String, t: PthImport.Tensor, dims: LongArray) =
        SvcModel.Problem(SvcModel.Code.PTH_MISMATCH, k, "形状 ${t.shape.joinToString(",", "[", "]")}，模板要 ${dims.joinToString(",", "[", "]") { if (it == 0L) "S" else it.toString() }}")

    /** weight norm 折叠（原地）：w = g · v / ‖v‖，‖v‖ 按第 0 维每个通道算（torch weight_norm 默认 dim=0） */
    fun foldWeightNorm(g: FloatArray, v: FloatArray, ch: Int) {
        require(g.size == ch && v.size % ch == 0) { "weight norm 形状不符" }
        val per = v.size / ch
        for (c in 0 until ch) {
            var s = 0.0
            for (i in 0 until per) { val x = v[c * per + i].toDouble(); s += x * x }
            val k = g[c] / Math.sqrt(s)
            for (i in 0 until per) v[c * per + i] = (v[c * per + i] * k).toFloat()
        }
    }

    fun transpose(x: FloatArray, rows: Int, cols: Int): FloatArray =
        FloatArray(x.size).also { o -> for (i in 0 until rows) for (j in 0 until cols) o[j * rows + i] = x[i * cols + j] }

    /** 按 [ids] 顺序取 emb_g 的行，拼成 [ids.size × dim] */
    fun speakerRows(emb: FloatArray, dim: Int, ids: List<Int>): FloatArray =
        FloatArray(ids.size * dim).also { o -> ids.forEachIndexed { k, id -> System.arraycopy(emb, id * dim, o, k * dim, dim) } }

    private fun writeFloats(o: OutputStream, a: FloatArray) {
        val bb = java.nio.ByteBuffer.allocate(1 shl 16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < a.size) {
            bb.clear(); val k = minOf(a.size - i, bb.capacity() / 4)
            bb.asFloatBuffer().put(a, i, k); o.write(bb.array(), 0, k * 4); i += k
        }
    }

    /** 从 svckit.zip（流）里取出 <key>.onnx 与 <key>.plan */
    fun readKit(zip: InputStream, key: String, dir: File): Pair<File, PthImport.Plan> {
        val need = setOf("$key.onnx", "$key.plan")
        java.util.zip.ZipInputStream(zip.buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name in need) File(dir, e.name).outputStream().use { z.copyTo(it) }
            }
        }
        val onnx = File(dir, "$key.onnx"); val plan = File(dir, "$key.plan")
        if (!onnx.isFile || !plan.isFile) throw IllegalStateException("模板缺失：$key")
        return onnx to PthImport.parsePlan(plan.readText())
    }

    /** 文件名里的模型名：G_12345 / model / xxx_release[_half] 这类通用名返回 null */
    fun nameFromPth(file: String): String? {
        val stem = file.substringAfterLast('/').substringBeforeLast('.')
        val s = stem.replace(Regex("(_release)?(_half)?$", RegexOption.IGNORE_CASE), "")
        if (s.isEmpty() || Regex("^(G_\\d+|G|model|checkpoint|ckpt|net_g.*)$", RegexOption.IGNORE_CASE).matches(s)) return null
        return s
    }
}
