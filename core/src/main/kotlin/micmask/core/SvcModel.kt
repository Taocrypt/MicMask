package micmask.core

/**
 * SVC（so-vits-svc 4.1）模型：读配置、核对 ONNX 输入、帧率对齐（feat/file-vc 阶段 B1）。
 *
 * 模型来自用户电脑上用官方 4.1-Stable 仓库自带的 onnx_export.py 导出的两个文件：
 *  - <名字>_SoVits.onnx：合成器，输入 c[1,T,768]、f0[1,T]、mel2ph[1,T](int64)、uv[1,T]、noise[1,192,T]、sid，
 *    带音量嵌入时多一个 vol[1,T]；输出 audio[1,1,T·Hop]。
 *    sid：单说话人导出是 int64 [1]（说话人编号）；多说话人导出（CharaMix）是 float [T, 说话人数]（每帧的混合比例）。
 *  - <名字>.json（MoeVS 配置）：Rate、Hop、Hubert、CharaMix、Volume、HiddenSize、Characters 等。
 * 这里只按这两个文件的公开格式读写，推理代码是本项目自写的（不含 so-vits-svc 源码）。
 *
 * 支持两种内容编码器（[Encoder]）：
 *  - vec768l12（json 的 Hubert = "vec-768-layer-12"）：与 RVC v2 用的 HuBERT（ContentVec，第 12 层、不过 final_proj，768 维）
 *    同一种特征，用基础模型 hubert_dyn8.onnx 的 feat 输出；
 *  - vec256l9（"vec-256-layer-9"，阶段 B6）：so-vits-svc 4.0 与 4.1 的 vec256l9，ContentVec 第 9 层 + final_proj，256 维，
 *    与 RVC v1 同一种特征，用 hubert_dyn8.onnx 的 feat9 输出（沙箱对照 vencoder/ContentVec256L9.py：余弦均值 0.996，见 work/b6）。
 * 其它编码器（hubertsoft、whisper-ppg 等）提示暂不支持。
 */
object SvcModel {
    /** 内容编码器：[json] = MoeVS json 的 Hubert，[config] = 训练 config.json 的 speech_encoder，[hubertOut] = hubert_dyn8 的输出名 */
    enum class Encoder(val json: String, val config: String, val dim: Int, val hubertOut: String) {
        VEC768L12("vec-768-layer-12", "vec768l12", 768, "feat"),
        VEC256L9("vec-256-layer-9", "vec256l9", 256, "feat9");

        companion object {
            fun ofJson(s: String): Encoder? = entries.firstOrNull { it.json.equals(s.trim(), ignoreCase = true) }
            fun ofConfig(s: String): Encoder? = entries.firstOrNull { it.config.equals(s.trim(), ignoreCase = true) }
        }
    }

    const val ENCODER = "vec-768-layer-12"
    /** vec768l12 的维度（旧代码 / 单测沿用）；按模型取用 [Conf.dim] */
    const val DIM = 768
    const val NOISE_CH = 192

    /** 导入 / 校验问题。[code] 给 App 翻成界面文字，[args] 是要填进去的值 */
    class Problem(val code: Code, vararg val args: String) : IllegalArgumentException(code.name + args.joinToString(",", " "))

    enum class Code {
        NOT_JSON,           // json 读不了
        NOT_SOVITS,         // 不是 so-vits-svc 4 的 MoeVS 配置（Type / SoVits4）
        MISSING_FIELD,      // 缺字段 args[0]
        BAD_RATE,           // 采样率不对 args[0]
        BAD_HOP,            // hop 不对 args[0]
        ENCODER,            // 编码器不是 vec768l12 / vec256l9，args[0] = json 里的 Hubert
        CONFIG_ENCODER,     // 一起选的 config.json 里 speech_encoder 不受支持，args[0]
        ENCODER_MISMATCH,   // 阶段 B6：config.json 的编码器 args[0] 和 json 的 args[1] 不一致
        NO_CHARACTERS,      // 说话人列表为空
        MISSING_INPUT,      // ONNX 缺输入 args[0]
        EXTRA_INPUT,        // ONNX 多出不认识的输入 args[0]
        BAD_TYPE,           // 输入 args[0] 类型应为 args[1]，实际 args[2]
        BAD_SHAPE,          // 输入 args[0] 形状应为 args[1]，实际 args[2]
        VOL_MISMATCH,       // json Volume=args[0]，ONNX 有无 vol 输入 = args[1]
        MIX_MISMATCH,       // json CharaMix=args[0]，ONNX sid 是 args[1]
        NO_OUTPUT,          // ONNX 没有 float 输出
        UNSUPPORTED_CONFIG, // 阶段 B3：config.json 的结构不在手机导入模板里，args[0] 字段、args[1] 值（提示用电脑导出 ONNX）
        NOT_SVC_PTH,        // 阶段 B3：.pth 不是 so-vits-svc 4 的 G 模型，args[0] 说明
        PTH_MISMATCH,       // 阶段 B3：pth 权重和 config / 模板对不上，args[0] 键、args[1] 说明
        NEED_CONFIG,        // 阶段 B3：.pth 没有配上训练用 config.json，args[0] = pth 文件名
    }

    class Conf(
        val name: String,
        val rate: Int,
        val hop: Int,
        val hubert: String,
        val charaMix: Boolean,
        val volume: Boolean,
        val hiddenSize: Int,
        val characters: List<String>,
        val encoder: Encoder = Encoder.VEC768L12,
    ) {
        /** 内容特征维度（768 / 256） */
        val dim: Int get() = encoder.dim
        /** 每秒帧数（44.1 kHz / 512 ≈ 86.13） */
        val fps: Double get() = rate.toDouble() / hop
    }

    /**
     * 读 MoeVS json。只接受 so-vits-svc 4（SoVits4 = true 或 Type = SoVits）、编码器 vec-768-layer-12 或 vec-256-layer-9。
     * 编码器不对时抛 [Code.ENCODER]（App 显示「暂不支持」）。
     */
    fun parseConf(text: String, fallbackName: String = "svc"): Conf {
        val root = try { MiniJson.parse(text.removePrefix("\uFEFF")) } catch (e: Exception) { throw Problem(Code.NOT_JSON, e.message ?: "") }
        val m = root as? Map<*, *> ?: throw Problem(Code.NOT_JSON, "不是对象")
        val type = m["Type"] as? String
        val v4 = m["SoVits4"] as? Boolean
        if (type != null && !type.equals("SoVits", ignoreCase = true)) throw Problem(Code.NOT_SOVITS, type)
        if (type == null && v4 == null) throw Problem(Code.NOT_SOVITS, "")
        if (v4 == false || m["SoVits3"] == true) throw Problem(Code.NOT_SOVITS, "SoVits3")
        fun int(k: String): Int {
            val x = m[k] ?: throw Problem(Code.MISSING_FIELD, k)
            val d = (x as? Double) ?: (x as? String)?.toDoubleOrNull() ?: throw Problem(Code.MISSING_FIELD, k)
            return d.toInt()
        }
        val hubert = (m["Hubert"] as? String)?.trim() ?: throw Problem(Code.MISSING_FIELD, "Hubert")
        val enc = Encoder.ofJson(hubert) ?: throw Problem(Code.ENCODER, hubert)
        val rate = int("Rate")
        if (rate !in 8000..96000) throw Problem(Code.BAD_RATE, rate.toString())
        val hop = int("Hop")
        if (hop !in 64..4096) throw Problem(Code.BAD_HOP, hop.toString())
        val hidden = (m["HiddenSize"] as? Double)?.toInt() ?: enc.dim
        if (hidden != enc.dim) throw Problem(Code.ENCODER, "$hubert / HiddenSize $hidden")
        val chars = (m["Characters"] as? List<*>)?.map { it?.toString() ?: "" } ?: throw Problem(Code.MISSING_FIELD, "Characters")
        if (chars.isEmpty()) throw Problem(Code.NO_CHARACTERS)
        val name = ((m["Name"] as? String) ?: (m["Folder"] as? String))?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackName
        return Conf(
            name = name, rate = rate, hop = hop, hubert = hubert,
            charaMix = m["CharaMix"] == true, volume = m["Volume"] == true,
            hiddenSize = hidden, characters = chars, encoder = enc,
        )
    }

    /**
     * 可选：训练用的 config.json（和模型一起选了的话）里的编码器。
     * MoeVS json 的 Hubert 字段是按维度写的（onnx_export.py：768 → vec-768-layer-12，否则 vec-256-layer-9），
     * dphubert、wavlmbase+ 等其它 768 维编码器、hubertsoft 等 256 维编码器导出来也是这两个名字，只有 config.json 能分清。
     * 阶段 B6：so-vits-svc 4.0 的 config.json 没有 speech_encoder（4.0 只有 vec256l9）；这时 ssl_dim = 256 视为 vec256l9
     * （4.1 README「兼容 4.0 模型」要求补的就是 "speech_encoder": "vec256l9"）。读不出来返回 null（不判断）。
     */
    fun configEncoder(text: String): String? = runCatching {
        val m = MiniJson.parse(text.removePrefix("\uFEFF")) as? Map<*, *> ?: return null
        val model = m["model"] as? Map<*, *> ?: return null
        (model["speech_encoder"] as? String)?.trim()
            ?: if ((model["ssl_dim"] as? Double)?.toInt() == 256) Encoder.VEC256L9.config else null
    }.getOrNull()

    /** config.json 的编码器要受支持，且和 json 的一致（[expect] 为 null 时只看受不受支持） */
    fun checkConfigEncoder(text: String, expect: Encoder? = null) {
        val e = configEncoder(text) ?: return
        val enc = Encoder.ofConfig(e) ?: throw Problem(Code.CONFIG_ENCODER, e)
        if (expect != null && enc != expect) throw Problem(Code.ENCODER_MISMATCH, enc.config, expect.json)
    }

    /** 这段 json 看起来是不是 SVC 的 MoeVS 配置（「导入模型」用来认出 SVC 文件，只看不校验） */
    fun looksLikeMoeVs(text: String): Boolean = runCatching {
        val m = MiniJson.parse(text.removePrefix("\uFEFF")) as? Map<*, *> ?: return false
        (m["Type"] as? String)?.equals("SoVits", true) == true || m.containsKey("SoVits4") || (m.containsKey("Hubert") && m.containsKey("Characters"))
    }.getOrDefault(false)

    // ------------------------------------------------------------------ ONNX 输入核对

    /** ONNX 输入（或输出）的描述：类型 float / int64 / 其它名字；形状里动态维为 -1 */
    class Port(val name: String, val type: String, val shape: LongArray)

    /** ONNX 里 sid 的形式 */
    enum class Sid { INDEX, MIX }

    class Layout(val sid: Sid, val vol: Boolean)

    private fun shapeStr(s: LongArray) = s.joinToString(",", "[", "]") { if (it < 0) "T" else it.toString() }

    /**
     * 核对官方导出的 ONNX 与 json 是否对得上。不对抛 [Problem]，对就返回实际要送的输入形式。
     */
    fun checkOnnx(inputs: List<Port>, outputs: List<Port>, c: Conf): Layout {
        val byName = inputs.associateBy { it.name }
        fun need(n: String): Port = byName[n] ?: throw Problem(Code.MISSING_INPUT, n)
        fun type(p: Port, t: String) { if (p.type != t) throw Problem(Code.BAD_TYPE, p.name, t, p.type) }
        fun dim(p: Port, i: Int, want: Long, wantStr: String) {
            val d = p.shape.getOrNull(i)
            if (d == null || (d >= 0 && d != want)) throw Problem(Code.BAD_SHAPE, p.name, wantStr, shapeStr(p.shape))
        }
        fun rank(p: Port, r: Int, wantStr: String) { if (p.shape.size != r) throw Problem(Code.BAD_SHAPE, p.name, wantStr, shapeStr(p.shape)) }

        val cs = "[1,T,${c.dim}]"
        val cc = need("c"); type(cc, "float"); rank(cc, 3, cs); dim(cc, 0, 1, cs); dim(cc, 2, c.dim.toLong(), cs)
        for (n in listOf("f0", "uv")) { val p = need(n); type(p, "float"); rank(p, 2, "[1,T]"); dim(p, 0, 1, "[1,T]") }
        val m2 = need("mel2ph"); type(m2, "int64"); rank(m2, 2, "[1,T]"); dim(m2, 0, 1, "[1,T]")
        val nz = need("noise"); type(nz, "float"); rank(nz, 3, "[1,192,T]"); dim(nz, 0, 1, "[1,192,T]")
        if (nz.shape[1] != NOISE_CH.toLong()) throw Problem(Code.BAD_SHAPE, "noise", "[1,192,T]", shapeStr(nz.shape))
        val sid = need("sid")
        val sidKind = when (sid.type) {
            "int64" -> {
                if (sid.shape.size !in 1..2) throw Problem(Code.BAD_SHAPE, "sid", "[1]", shapeStr(sid.shape))
                Sid.INDEX
            }
            "float" -> {
                val want = "[T,${c.characters.size}]"
                rank(sid, 2, want); dim(sid, 1, c.characters.size.toLong(), want)
                Sid.MIX
            }
            else -> throw Problem(Code.BAD_TYPE, "sid", "int64 / float", sid.type)
        }
        if (c.charaMix != (sidKind == Sid.MIX)) throw Problem(Code.MIX_MISMATCH, c.charaMix.toString(), if (sidKind == Sid.MIX) "float" else "int64")
        val vol = byName["vol"]
        if (vol != null) { type(vol, "float"); rank(vol, 2, "[1,T]"); dim(vol, 0, 1, "[1,T]") }
        if (c.volume != (vol != null)) throw Problem(Code.VOL_MISMATCH, c.volume.toString(), (vol != null).toString())
        val known = setOf("c", "f0", "mel2ph", "uv", "noise", "sid", "vol")
        inputs.firstOrNull { it.name !in known }?.let { throw Problem(Code.EXTRA_INPUT, it.name) }
        if (outputs.none { it.type == "float" }) throw Problem(Code.NO_OUTPUT)
        return Layout(sidKind, vol != null)
    }

    // ------------------------------------------------------------------ 帧率对齐

    /** 16 kHz 的 [n16] 个样本在 SVC 帧率下的帧数（模型采样率下的样本数 ÷ Hop，向下取整，同 so-vits-svc） */
    fun frames(n16: Int, rate: Int, hop: Int): Int = (FileSegments.mapPos(n16.toLong(), 16000, rate) / hop).toInt()

    /**
     * SVC 第 i 帧取第几个源帧：floor(i · src / T)（最近邻展开，T 帧对齐 src 帧，首尾对齐）。
     * 内容特征（50 帧/秒）、音高（100 帧/秒）都按这个对到 SVC 帧率。
     */
    fun srcIndex(i: Int, t: Int, src: Int): Int {
        if (src <= 0 || t <= 0) return 0
        return minOf(src - 1, ((i.toLong() * src) / t).toInt())
    }

    /** 内容特征对齐：feats [src][维度] → 展平 [T·维度] */
    fun alignContent(feats: Array<FloatArray>, t: Int, dim: Int = DIM): FloatArray {
        val d = if (feats.isEmpty()) dim else feats[0].size
        val out = FloatArray(t * d)
        if (feats.isEmpty()) return out
        for (i in 0 until t) System.arraycopy(feats[srcIndex(i, t, feats.size)], 0, out, i * d, d)
        return out
    }

    /**
     * 音高对齐：RMVPE f0（Hz，0 = 无声，100 帧/秒）→ SVC 帧率的 f0 与 uv。
     * uv = 该帧有音高；无声帧的 f0 按前后有声帧线性插值（两头取最近的有声值），全无声时 f0 全 0。
     * 变调乘 2^(半音/12)。
     */
    fun alignF0(f0: FloatArray, t: Int, semitones: Float = 0f): Pair<FloatArray, FloatArray> {
        val g = FloatArray(t) { f0.getOrElse(srcIndex(it, t, f0.size)) { 0f } }
        val uv = FloatArray(t) { if (g[it] > 0f) 1f else 0f }
        var last = -1
        for (i in 0 until t) {
            if (g[i] <= 0f) continue
            if (last < 0) { for (k in 0 until i) g[k] = g[i] }
            else if (i - last > 1) { val a = g[last]; val b = g[i]; for (k in last + 1 until i) g[k] = a + (b - a) * (k - last) / (i - last) }
            last = i
        }
        if (last >= 0) for (k in last + 1 until t) g[k] = g[last]
        if (semitones != 0f) { val r = Math.pow(2.0, semitones / 12.0).toFloat(); for (i in 0 until t) g[i] *= r }
        return g to uv
    }

    /**
     * 音量（带音量嵌入的模型用）：每帧以该帧起点为中心、宽一个 Hop 的窗口算均方根（窗口按 16 kHz 换算，两头镜像补齐）。
     */
    fun volume(x16: FloatArray, t: Int, rate: Int, hop: Int): FloatArray {
        val w = hop * 16000.0 / rate
        val half = w / 2
        val n = x16.size
        fun at(j: Int): Float {
            if (n == 0) return 0f
            var k = j
            if (k < 0) k = -k
            if (k >= n) k = 2 * (n - 1) - k
            return x16[k.coerceIn(0, n - 1)]
        }
        return FloatArray(t) { i ->
            val c = i * w
            val a = Math.floor(c - half).toInt(); val b = maxOf(a + 1, Math.floor(c + half).toInt())
            var s = 0.0
            for (j in a until b) { val v = at(j); s += v * v }
            Math.sqrt(s / (b - a)).toFloat()
        }
    }

    /** 混合说话人模型的 sid：每帧一行，只有选中的说话人为 1 */
    fun mixRows(t: Int, nSpk: Int, spk: Int): FloatArray {
        val out = FloatArray(t * nSpk)
        val s = spk.coerceIn(0, nSpk - 1)
        for (i in 0 until t) out[i * nSpk + s] = 1f
        return out
    }

    /**
     * 合成分块：每块输出 [s, e) 帧，送进模型的是 [a, b)（两边各多 [ctx] 帧上下文、右边再多 [xf] 帧用来和下一块交叉淡化）。
     * T 不超过 [maxFrames] 时只有一块。
     */
    class Chunk(val s: Int, val e: Int, val a: Int, val b: Int)

    fun chunks(t: Int, maxFrames: Int, ctx: Int, xf: Int): List<Chunk> {
        if (t <= 0) return emptyList()
        if (t <= maxFrames) return listOf(Chunk(0, t, 0, t))
        val out = ArrayList<Chunk>()
        var s = 0
        while (s < t) {
            val e = minOf(t, s + maxFrames)
            out += Chunk(s, e, maxOf(0, s - ctx), minOf(t, e + xf + ctx))
            s = e
        }
        return out
    }
}
