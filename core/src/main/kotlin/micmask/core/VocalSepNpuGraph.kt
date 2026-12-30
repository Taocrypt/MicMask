package micmask.core

import kotlin.math.PI
import kotlin.math.sqrt

/**
 * test7（用户 12-28 18:06）：只给「分离用 NPU」（骁龙 QNN）用的图变体——在手机上 ORT BASIC 折叠出的 folded.onnx 上改写 GELU，
 * **CPU 路径仍用原模板 / 原折叠图，数值逐位不变**。纯 Kotlin（[OnnxSub] 读写 protobuf），JVM 单测 VocalSepNpuGraphTest。
 *
 * 起因（真机 observed，V2329A / SM8650 / V75 / QNN 2.42.0，test6「NPU 分离精度诊断」）：整图 HTP 对 ORT CPU 只有 15.3 dB；
 * 120 个 GELU 节点切段留 CPU 后 35.7 dB（沙箱 fp16 存储模拟、GELU 精确时 35.6，吻合），Softmax / LayerNorm 留 CPU、fp16 精度=0、finalization 3 都不变。
 * ORT 1.29 QNN EP 的 gelu_fusion（qnn_node_group/gelu_fusion.cc，以 Erf 为锚）匹配：Erf 的输入来自 Div 且除数是常量 √2（容差 1e-5）、
 * Erf 的唯一消费者是 Add 且另一输入是常量 1.0、Add 的唯一消费者是 Mul，再要么另一路是 Mul(x, 0.5)（模式 1），要么这个 Mul 的一个输入就是 x 且它唯一的
 * 消费者是 Mul(·, 0.5)（模式 2，本模型导出就是这种）→ 整组换成 QNN 原生 Gelu（QNN_OP_GELU）。Erf 单独不在 QNN EP 的算子表里（op_builder_factory.cc 无 Erf），
 * 所以「保持 Erf、只打断融合」会让 24 个 Erf 回 CPU（多分区），不是全 NPU。
 *
 * 沙箱（真实权重，ORT 1.29 CPU；fp16 模拟 = 权重、输入和每个算子输出都过一次 fp16）：
 *  - mask 头（6 个 GELU）是关键：只把 mask 头的 GELU 换成低精度写法，合成样本整图就掉到 9 dB；enc / dual / dec 同样换，几乎不变（35.5–35.9）。
 *  - 合成校验样本里模型几乎判定「没有人声」：掩码均值 0.001–0.004（真实音乐 0.3–0.6），人声参考是很小的残差，所以掩码的绝对误差在
 *    150–500 Hz（输入谱最强处）被放大：掩码 SNR 26 → 人声 9（同一误差在真实音乐窗里两者都 ≈59 dB）。复数乘法本身无关：
 *    把掩码拿到 CPU 用 fp32 做最后的复数乘法，SNR 不变（差 <0.05 dB）。
 *  - 各写法（24 处全换）：fp32 / fp16 模拟 合成最小值：[Gelu.SIG5] 49.2 / 33.9；[Gelu.SIGTANH] 32.9 / 30.3；[Gelu.AS_SPLIT] 91.6 / 30.4；
 *    [Gelu.TANH] 32.9 / 24.2；[Gelu.AS_SIGN] 91.7 / 23.7；[Gelu.SIG1702] 1.1 / 1.1；保持 Erf（[Gelu.BRK]）312 / 24.4；精确（参考上限）35.6。
 *    超越函数输出再降到 bf16 精度（悲观假设 HTP 的 Sigmoid / Tanh / Exp 较粗）：SIG5 26.2、SIGTANH 25.8、AS_SPLIT 20.5、TANH 9.2。
 *  → 默认 [DEFAULT] = SIG5 全部 24 处（x·sigmoid(x·(c0 + c1x² + c2x⁴))，[-10,10] 上 minimax 拟合，最大绝对误差 2.6e-5，比 tanh 近似小 18 倍；
 *    负半轴没有 1+erf / 1+tanh 的相消，fp16 下尾部相对精度好；全是 HTP 支持的 Clip / Mul / Add / Sigmoid）。
 *
 * test8（真机 test7 诊断 observed，SM8650 / V75 / QNN 2.42.0，整图对原图 ORT CPU，两组样本取最小）：原生 Gelu 15.3（110 ms/窗）、s5 15.3、
 * sigmoid 三次 15.3、s5 只改 mask 15.4、x·sigmoid(1.702x) 0.9 —— Sigmoid 类写法都和原生 Gelu 一样差；tanh 24.1、A&S sign 23.6、保持 Erf 24.3
 * （与沙箱 fp16 模拟 24.2 / 23.7 / 24.4 吻合）；**A&S relu 拆分 30.9 dB（211 ms/窗，1348 节点，1 分区 0 CPU 节点）**；mask 头 GELU 留 CPU 31.4，
 * enc / dual / dec 单独留 CPU 15.3–15.6。inferred：HTP 的 Sigmoid（原生 Gelu 大概也基于它）输出有约 2^-10.5 的绝对误差——沙箱在 fp16 模拟上给
 * Sigmoid 输出加 2^-10 量化可复现 sigmoid 类 13.7–14.2 / tanh 24.2 / as 30.4 的排序（work/gelu7/sim8.py）；Tanh / Exp 没这么粗。
 *  → 默认 [DEFAULT] 改为 AS_SPLIT 全部 24 处（只用 Abs / Mul / Add / Reciprocal / Clip / Exp / Relu / Sub）。
 * test9（真机 test8 诊断）：骁龙默认改 as-mask（[DEFAULT]）；天玑写 .tflite 前也走这里的改写（[MTK_DEFAULT] = as，见 VocalSepTflite）。
 *    混合变体（[Variant.rest]）给诊断用：as 只改 mask 头、其余原生 Gelu（as-mask）或 tanh（as-mask+t），沙箱 fp16 都 ≈30.4，单窗应接近原生。
 */
object VocalSepNpuGraph {
    enum class Gelu(val tag: String, val label: String) {
        /** 不改：QNN EP 融合成原生 Gelu（test6 及以前） */
        NATIVE("n", "原生 Gelu（QNN 融合）"),
        /** x·sigmoid(x·(c0 + c1x² + c2x⁴))，x 在 sigmoid 里截到 ±10 */
        SIG5("s5", "x·sigmoid(五次)"),
        /** tanh 近似的 sigmoid 写法：x·sigmoid(1.5958x + 0.07135x³)（同一函数，没有 1+tanh 相消） */
        SIGTANH("st", "x·sigmoid(三次)＝tanh 近似"),
        /** 0.5x(1 + tanh(√(2/π)(x + 0.044715x³))) */
        TANH("t", "tanh 近似"),
        /** x·sigmoid(1.702x) */
        SIG1702("s17", "x·sigmoid(1.702x)"),
        /** A&S 7.1.26：relu(x) − |x|·½erfc(|x|/√2)，erfc 用 t·多项式·exp(−x²/2) 显式写 */
        AS_SPLIT("as", "A&S 7.1.26（relu 拆分）"),
        /** A&S 7.1.26：0.5x(1 + sign(x)·erf(|x|/√2)) */
        AS_SIGN("asg", "A&S 7.1.26（sign 写法）"),
        /** 保持 Erf，改成 x·(0.5 + 0.5·erf(x/√2))：Erf 后接 Mul 不接 Add，融合不命中；Erf 不在 QNN EP 算子表 → 回 CPU */
        BRK("brk", "保持 Erf、打断融合"),
    }

    /**
     * [only] = 这些区域（[REGIONS] 的键）用 [gelu]，null = 全部；[rest] = 其余区域的写法（test8 混合变体，默认 [Gelu.NATIVE] = 不改）。
     * 标签：s5、s5-mask、as-mask+t（mask 用 as、其余 tanh）
     */
    class Variant(val gelu: Gelu, val only: Set<String>? = null, val rest: Gelu = Gelu.NATIVE) {
        val tag: String get() = gelu.tag + (only?.sorted()?.joinToString("") { "-$it" } ?: "") + (if (only != null && rest != Gelu.NATIVE) "+${rest.tag}" else "")
        /** 某区域的 GELU 用哪种写法 */
        fun kindFor(region: String?): Gelu = if (only == null || region in only) gelu else rest
        /** 一处都不改（全原生） */
        val isNative: Boolean get() = gelu == Gelu.NATIVE && (only == null || rest == Gelu.NATIVE)
        /** 日志用说明（中文原文，界面另用 tr） */
        val label: String get() = if (isNative) Gelu.NATIVE.label else gelu.label + (only?.let { o ->
            "（只改 ${o.sorted().joinToString("/")}" + (if (rest != Gelu.NATIVE) "，其余 ${rest.label}" else "，其余原生 Gelu") + "）" } ?: "")
        override fun toString() = tag
    }

    /**
     * 骁龙 QNN 正常路径首选的 NPU 图（qnnshim-test2，用户 12-29 19:47 批准）：s5-mask（只把 mask 头 6 处 GELU 写成 x·sigmoid(五次)，其余 18 处原生 Gelu），
     * 且首次编译经 QNN 垫片加 HTP 图配置 [DEFAULT_CFG]（高精度 Sigmoid）——合起来是 [QNN_PRIMARY]。
     * 真机 qnnshim-test1 诊断（SM8650 / V75 / QNN 2.42.0，observed）：s5-mask+16=1 31.1 dB / 101 ms / 编译 103 s，as-mask 29.1 / 116，
     * s5+16=1 33.8 / 191，as-mask+16=1 29.1 / 118，原生+15=0 15.5（关融合无效）→ HTP Sigmoid 默认精度是根因，高精度 Sigmoid 下 s5-mask 又准又快。
     * test9–test1 的默认是 as-mask（现在是 [FALLBACK]：垫片不可用 / 带配置编译出错时用）。
     */
    val DEFAULT = Variant(Gelu.SIG5, setOf("mask"))
    /** [DEFAULT] 首次编译要加的 HTP 图配置：QNN_HTP_GRAPH_CONFIG_OPTION_HIGH_PRECISION_SIGMOID = true（ORT 1.29 未暴露，经垫片 MM_QNN_GCFG） */
    const val DEFAULT_CFG = "16=1"
    /**
     * 骁龙回退变体：as-mask（不加图配置，test9–test1 的默认；真机 29.1 dB / 116–118 ms）。QNN 垫片不可用、带配置编译出错或进程崩溃时本次改用它。
     */
    val FALLBACK = Variant(Gelu.AS_SPLIT, setOf("mask"))

    /** 骁龙 QNN 的一种编译方案：图变体 + 首次编译的 HTP 图配置（null = 不加）。[tag] 进上下文 / 结论文件名与结论 tpl（如 s5-mask_g161、as-mask） */
    class QnnPlan(val v: Variant, val cfg: String?) {
        val tag: String get() = v.tag + cfgTag(cfg)
        override fun toString() = tag
    }
    val QNN_PRIMARY = QnnPlan(DEFAULT, DEFAULT_CFG)
    val QNN_FALLBACK = QnnPlan(FALLBACK, null)

    /** 图配置的文件名标记：null / 空 → ""；"15=0" → "_g150"；"15=0,16=1" → "_g150-161" */
    fun cfgTag(cfg: String?): String = if (cfg.isNullOrBlank()) "" else
        "_g" + cfg.split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("-") { it.replace("=", "") }

    /**
     * test9：天玑（LiteRT + 联发科编译插件）写 .tflite 前用的图变体：as（24 处全换，不用内置 GELU）。未经天玑真机验证（inferred）。
     * 理由（沙箱 work/mtk9/sim9.py，fp16 存储模拟 + 超越函数输出量化，合成样本最小值）：APU 的内置 GELU 实现未知；把它按「sigmoid 形式 + 输出绝对误差 2^-k」建模，
     * as-mask 在 2^-8 时 30.1、2^-6 时 25.8、2^-4 时 16.0，原生全用 2^-8 时只有 3.4；as 不含 GELU / Sigmoid，与这项无关（30.4）。
     * 两者都受 Exp 精度影响且相近（Exp 2^-10：as 27.3、as-mask 27.4；2^-8：18.9 / 18.6）。→ 对未知硬件 as 最稳；也不依赖 APU 是否支持 GELU 算子。
     */
    val MTK_DEFAULT = Variant(Gelu.AS_SPLIT)

    /** test9 诊断（骁龙、天玑同一套）：原生、as-mask、as、tanh 整图 */
    val DIAG = listOf(Variant(Gelu.NATIVE), Variant(Gelu.AS_SPLIT, setOf("mask")), Variant(Gelu.AS_SPLIT), Variant(Gelu.TANH))

    /** 区域 → 顶层模块名前缀判断（折叠图节点名 /<模块>/…） */
    val REGIONS = listOf("enc", "dual", "dec", "mask")
    fun regionOf(top: String): String? = when {
        top.startsWith("enc") -> "enc"
        top.startsWith("dual") -> "dual"
        top.startsWith("dec") -> "dec"
        top == "mask" -> "mask"
        else -> null
    }

    /** 一处精确 GELU：输入 x、输出 y、5 个节点（Div / Erf / Add / Mul / Mul）的下标、区域 */
    class G(val x: String, val y: String, val nodes: List<Int>, val region: String?)

    /** 找导出时的精确 GELU：Div(x,√2) → Erf → Add(1) → Mul(x,·) → Mul(·,0.5)（要求完整五节点） */
    fun gelus(m: OnnxSub.Model): List<G> {
        val r = ArrayList<G>()
        for (e in m.nodes) if (e.op == "Erf") {
            val d = m.producer(e.inputs.first())?.takeIf { it.op == "Div" } ?: continue
            val a = m.consumersOf(e.outputs.first()).singleOrNull()?.takeIf { it.op == "Add" } ?: continue
            val m1 = m.consumersOf(a.outputs.first()).singleOrNull()?.takeIf { it.op == "Mul" } ?: continue
            val m2 = m.consumersOf(m1.outputs.first()).singleOrNull()?.takeIf { it.op == "Mul" } ?: continue
            val x = d.inputs.first()
            if (x !in m1.inputs) continue
            val top = e.name.split('/').getOrNull(1) ?: ""
            r += G(x, m2.outputs.first(), listOf(d.idx, e.idx, a.idx, m1.idx, m2.idx), regionOf(top))
        }
        return r
    }

    private val S5 = doubleArrayOf(1.59500879, 0.0740176437, -0.000704065263)
    private val AS = doubleArrayOf(0.254829592, -0.284496736, 1.421413741, -1.453152027, 1.061405429)
    private const val AS_P = 0.3275911
    private val SQ2 = sqrt(2.0)
    private val K = sqrt(2.0 / PI)

    class Result(val model: OnnxSub.Model, val count: Int, val added: Int)

    /** 改写：返回新模型（节点仍是拓扑序，新常量是内联标量）、改了几处、新增节点数。[Gelu.NATIVE] 原样返回 */
    fun apply(m: OnnxSub.Model, v: Variant): Result {
        if (v.isNative) return Result(m, 0, 0)
        val gs = gelus(m).filter { v.kindFor(it.region) != Gelu.NATIVE }
        val kill = HashSet<Int>(); val at = HashMap<Int, Int>()
        gs.forEachIndexed { i, g -> kill += g.nodes; at[g.nodes.last()] = i }
        val inits = LinkedHashMap(m.inits)
        val consts = HashMap<Float, String>()
        fun c(v0: Double): String { val f = v0.toFloat(); return consts.getOrPut(f) { "npu_c${consts.size}".also { inits[it] = OnnxSub.scalarInit(it, f) } } }
        val out = ArrayList<OnnxSub.Node>(m.nodes.size + gs.size * 20)
        var added = 0
        for (n in m.nodes) {
            val gi = at[n.idx]
            if (gi == null) { if (n.idx !in kill) out += OnnxSub.Node(out.size, n.name, n.op, n.inputs, n.outputs, n.raw); continue }
            val g = gs[gi]; val tag = "/npu_gelu/$gi"; var k = 0
            fun op(t: String, ins: List<String>, o: String? = null): String {
                k++; val name = "$tag/${t}_$k"; val res = o ?: name
                out += OnnxSub.Node(out.size, name, t, ins, listOf(res), OnnxSub.nodeBytes(name, t, ins, listOf(res))); added++
                return res
            }
            emit(v.kindFor(g.region), g.x, g.y, ::c, ::op)
        }
        val removed = gs.size * 5
        return Result(OnnxSub.Model(m.head, m.graphName, out, inits, m.inputs, m.outputs, m.valueInfo), gs.size, added - removed)
    }

    /** 各写法的节点序列（与沙箱 work/gelu7/variants.py 一致） */
    private fun emit(kind: Gelu, x: String, y: String, c: (Double) -> String, op: (String, List<String>, String?) -> String) {
        fun o(t: String, vararg ins: String) = op(t, ins.toList(), null)
        when (kind) {
            Gelu.SIG5 -> {
                val xc = o("Clip", x, c(-10.0), c(10.0)); val x2 = o("Mul", xc, xc)
                val p = o("Add", o("Mul", o("Add", o("Mul", x2, c(S5[2])), c(S5[1])), x2), c(S5[0]))
                val s = o("Sigmoid", o("Mul", xc, p)); op("Mul", listOf(x, s), y)
            }
            Gelu.SIGTANH -> {
                val xc = o("Clip", x, c(-12.0), c(12.0)); val x2 = o("Mul", xc, xc)
                val p = o("Add", o("Mul", x2, c(2 * 0.044715 * K)), c(2 * K))
                val s = o("Sigmoid", o("Mul", xc, p)); op("Mul", listOf(x, s), y)
            }
            Gelu.TANH -> {
                val x2 = o("Mul", x, x); val x3 = o("Mul", x2, x); val u = o("Mul", x3, c(0.044715)); val vv = o("Add", x, u)
                val w = o("Mul", vv, c(K)); val t = o("Tanh", w); val a = o("Add", t, c(1.0))
                val h = o("Mul", x, c(0.5)); op("Mul", listOf(h, a), y)
            }
            Gelu.SIG1702 -> { val s = o("Sigmoid", o("Mul", x, c(1.702))); op("Mul", listOf(x, s), y) }
            Gelu.AS_SPLIT, Gelu.AS_SIGN -> {
                val half = if (kind == Gelu.AS_SPLIT) 0.5 else 1.0
                val ax = o("Abs", x)
                val t = o("Reciprocal", o("Add", o("Mul", ax, c(AS_P / SQ2)), c(1.0)))
                var h = o("Mul", t, c(AS[4] * half))
                for (ai in doubleArrayOf(AS[3], AS[2], AS[1])) h = o("Mul", o("Add", h, c(ai * half)), t)
                h = o("Mul", o("Add", h, c(AS[0] * half)), t)
                val axc = o("Clip", ax, c(0.0), c(12.0))
                val e = o("Exp", o("Mul", o("Mul", axc, axc), c(-0.5)))
                val q = o("Mul", h, e)
                if (kind == Gelu.AS_SPLIT) op("Sub", listOf(o("Relu", x), o("Mul", ax, q)), y)
                else {
                    val erf = o("Mul", o("Sign", x), o("Sub", c(1.0), q))
                    op("Mul", listOf(o("Mul", x, c(0.5)), o("Add", erf, c(1.0))), y)
                }
            }
            Gelu.BRK -> {
                val e = o("Erf", o("Div", x, c(SQ2))); val a = o("Add", o("Mul", e, c(0.5)), c(0.5)); op("Mul", listOf(x, a), y)
            }
            Gelu.NATIVE -> error("NATIVE 不改写")
        }
    }

    /** 掩码张量（mask 头最后的 Concat 输出，[1,4,2048,256]：通道 0/1 实部、2/3 虚部），找不到为 null */
    fun maskTensor(m: OnnxSub.Model): String? = m.nodes.lastOrNull { it.name.startsWith("/mask/") }?.outputs?.firstOrNull()

    /**
     * 图尾的复数乘法（CPU，fp32）：vocal = mask ⊙ spec。布局同模型输出：[1,4,BINS,FRAMES]，通道 0/1 = 左右实部，2/3 = 虚部。
     * 与原图 /Mul…/Sub/Add/Concat_2 一样：实部 = mr·sr − mi·si，虚部 = mr·si + mi·sr。
     */
    fun complexMul(mask: FloatArray, spec: FloatArray, out: FloatArray = FloatArray(spec.size)): FloatArray {
        val q = spec.size / 4; val h = 2 * q
        for (i in 0 until h) {
            val mr = mask[i]; val mi = mask[i + h]; val sr = spec[i]; val si = spec[i + h]
            out[i] = mr * sr - mi * si; out[i + h] = mr * si + mi * sr
        }
        return out
    }
}
