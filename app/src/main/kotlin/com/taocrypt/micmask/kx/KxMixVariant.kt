package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.ACC3
import com.taocrypt.micmask.kx.KxConst.C_0
import com.taocrypt.micmask.kx.KxConst.C_1
import com.taocrypt.micmask.kx.KxConst.GPR_INPUT
import com.taocrypt.micmask.kx.KxConst.GPR_OUTPUT
import com.taocrypt.micmask.kx.KxConst.GPR_STATIC
import com.taocrypt.micmask.kx.KxConst.GPR_TEMP
import com.taocrypt.micmask.kx.KxConst.INTERP
import com.taocrypt.micmask.kx.KxConst.LIMIT
import com.taocrypt.micmask.kx.KxConst.LOG
import com.taocrypt.micmask.kx.KxConst.MACINTS
import com.taocrypt.micmask.kx.KxConst.MACS
import com.taocrypt.micmask.kx.KxConst.dBtoG
import com.taocrypt.micmask.kx.KxConst.dbl
import com.taocrypt.micmask.kx.KxConst.itodsprScl

/**
 * batch37：输入数与库里不符的调音台变体（MX6 / Mixer 6 同 GUID、连了第 7 路及以后的输入）按「已知布局的每路规律」推到实际路数。
 *
 * 依据（读码）：
 * - .kx 不存每个插件的寄存器（GPR）值：kX 保存设置只写 guid / name / offset / pos / flag、`get_param` 的 p0..pn 与连线（kxmixer/plugin.cpp save_plugin_settings；
 *   iKXPlugin 基类的 save_plugin_settings 为空），所以没法用文件里的寄存器值去跑原微码。
 * - MX6 微码（kxfx_pack/da_mx6.cpp）每路左右各 5 条指令、3 个寄存器（推子、发送 A、发送 B），尾部 4 条（主 / 录音插值、电平表）；参数 6 路 × 6 + 2。
 * - Mixer 6（第三方，按 MX6 推断）参数：n 推子、主 / 录音推子、n 发送 A、n 发送 B、n 送主、n 送录音、n 通道开、监听、电平表、4n 个通道名字（16 字节 GBK）= 10n + 4。
 *
 * 推到 n 路：参数个数先按三种布局（MX6 式 6n + 2；Mixer 6 式带名字 10n + 4、不带名字 6n + 4）解出 n，要求 n 路能放下所有接了线的输入，
 * 且参数值都在各自范围内（推子 / 发送 0..100% 或 −96..+24 dB、开关只有 0 / 1）、至少一路「开着、推子没拉到底、送主或录音」。
 * 恰好一种布局通过才采用（状态「近似」，推子和发送可调）；零种或多种通过 = 布局不可靠，仍按 batch36 的「主 / 录音 = 求和、发送 0、不可调」（[KxHw.MIX_VARIANT_NOTE]）。
 * 例：用户包里见过的 16 输入、84 参数版本只有「Mixer 6 式带名字、8 路」一种解（推断它与 Mixer 6 同一作者的 8 路版）。
 */
object KxMixVariant {
    const val MX6_STYLE = 1; const val MIXER_STYLE = 2
    const val MAX_CH = 32

    class Layout(val style: Int, val ch: Int, val names: Boolean) {
        override fun toString() = (if (style == MX6_STYLE) "MX6 式" else "Mixer 6 式") + " $ch 路"
    }

    /** 按参数个数与取值推布局；不可靠（零个或多个解）返回 null */
    fun detect(params: IntArray, conns: Map<Int, KxSrc>): Layout? {
        val ins = conns.keys.filter { it in 0x4000..0x7fff }
        val maxIn = (ins.maxOrNull() ?: return null) - 0x4000
        val p = params.size
        val cands = ArrayList<Layout>()
        if (p >= 8 && (p - 2) % 6 == 0) cands += Layout(MX6_STYLE, (p - 2) / 6, false)
        if (p >= 14 && (p - 4) % 10 == 0) cands += Layout(MIXER_STYLE, (p - 4) / 10, true)
        if (p >= 10 && (p - 4) % 6 == 0) cands += Layout(MIXER_STYLE, (p - 4) / 6, false)
        return cands.filter { it.ch in 1..MAX_CH && 2 * it.ch > maxIn && plausible(it, params) }.singleOrNull()
    }

    private fun flag(v: Int) = v == 0 || v == 1
    internal fun plausible(l: Layout, p: IntArray): Boolean {
        val n = l.ch
        return if (l.style == MX6_STYLE) {
            (0 until 3 * n).all { p[it] in 0..100 } && (3 * n until 6 * n + 2).all { flag(p[it]) } &&
                (0 until n).any { c -> p[c] > 0 && p[3 * n + c] == 1 && (p[4 * n + c] == 1 || p[5 * n + c] == 1) }
        } else {
            (0 until n).all { p[it] in -960..240 } && p[n] in -960..240 && p[n + 1] in -960..240 &&
                (n + 2 until 3 * n + 2).all { p[it] in 0..100 } && (3 * n + 2 until 6 * n + 4).all { flag(p[it]) } &&
                (0 until n).any { c -> p[c] > -480 && p[5 * n + 2 + c] == 1 && (p[3 * n + 2 + c] == 1 || p[4 * n + 2 + c] == 1) }
        }
    }

    /**
     * MX6 微码推到 [n] 路（寄存器与指令按 da_mx6.cpp 的每路规律生成）；n = 6 时与库里 MX6 逐条相同（单测核对）。
     * 寄存器：输入 0x4000 + 2c / +1；输出 主 8000/1、录音 8002/3、发送 A 8004/5、发送 B 8006/7；vol_c 0x8008 + c；发送 A / B 0x8008 + n + 2c / +1；
     * result_l / r、res、a、m、rc、fx1、fx2 依次接在后面。
     */
    fun mx6Microcode(guid: String, name: String, n: Int): KxMicrocode {
        val regs = ArrayList<KxReg>()
        for (c in 0 until n) { regs += KxReg("In${c + 1}L", 0x4000 + 2 * c, GPR_INPUT, 0); regs += KxReg("In${c + 1}R", 0x4001 + 2 * c, GPR_INPUT, 0) }
        listOf("MainL", "MainR", "RecL", "RecR", "Send1L", "Send1R", "Send2L", "Send2R").forEachIndexed { k, s -> regs += KxReg(s, 0x8000 + k, GPR_OUTPUT, 0) }
        for (c in 0 until n) regs += KxReg("vol${c + 1}", 0x8008 + c, GPR_STATIC, 0)
        for (c in 0 until n) { regs += KxReg("S${c + 1}a", 0x8008 + n + 2 * c, GPR_STATIC, 0); regs += KxReg("S${c + 1}b", 0x8009 + n + 2 * c, GPR_STATIC, 0) }
        val b = 0x8008 + 3 * n
        regs += KxReg("result_l", b, GPR_STATIC, 0); regs += KxReg("result_r", b + 1, GPR_STATIC, 0); regs += KxReg("res", b + 2, GPR_STATIC, 0x1f)
        val a = b + 3; val m = b + 4; val rc = b + 5; val fx1 = b + 6; val fx2 = b + 7
        listOf("a" to a, "m" to m, "rc" to rc, "fx1" to fx1, "fx2" to fx2).forEach { (s, r) -> regs += KxReg(s, r, GPR_TEMP, 0) }
        val code = ArrayList<IntArray>()
        for (s in 0..1) {
            for (c in 0 until n) {
                val first = c == 0; val last = c == n - 1
                code += intArrayOf(MACS, a, C_0, 0x4000 + 2 * c + s, 0x8008 + c)
                code += intArrayOf(MACS, m, if (first) C_0 else m, a, C_0)
                code += intArrayOf(MACS, rc, if (first) C_0 else rc, a, C_0)
                code += intArrayOf(MACS, if (last) 0x8004 + s else fx1, if (first) C_0 else fx1, a, 0x8008 + n + 2 * c)
                code += intArrayOf(MACS, if (last) 0x8006 + s else fx2, if (first) C_0 else fx2, a, 0x8009 + n + 2 * c)
            }
            code += intArrayOf(INTERP, 0x8000 + s, m, C_0, rc)
            code += intArrayOf(INTERP, 0x8002 + s, rc, C_0, m)
            code += intArrayOf(LOG, a, rc, b + 2, C_1)
            code += intArrayOf(LIMIT, b + s, a, a, b + s)
        }
        return KxMicrocode(guid, name, 0, 0, "kxfx_pack/da_mx6.cpp（batch37 按每路规律推到 $n 路）", "Copyright (c) LeMury, 2003-2004. All rights reserved.", regs, code)
    }

    /** Mixer 6 式：MX6 式微码 + 主 / 录音输出各一级增益（与 [KxPlugins.mixer6] 相同做法，寄存器接在 MX6 式之后） */
    fun mixerMicrocode(guid: String, name: String, n: Int): KxMicrocode {
        val m = mx6Microcode(guid, name, n)
        val e = 0x8008 + 3 * n + 8
        val regs = m.regs + listOf(KxReg("mgi", e, GPR_STATIC, 1), KxReg("mgf", e + 1, GPR_STATIC, 0), KxReg("rgi", e + 2, GPR_STATIC, 1), KxReg("rgf", e + 3, GPR_STATIC, 0), KxReg("gt", e + 4, GPR_TEMP, 0))
        val extra = listOf(0x8000 to e, 0x8001 to e, 0x8002 to e + 2, 0x8003 to e + 2).flatMap { (o, g) ->
            listOf(intArrayOf(MACINTS, e + 4, C_0, o, g), intArrayOf(MACS, o, e + 4, o, g + 1)) }
        return KxMicrocode(guid, name, 0, 0, m.source, m.copyright, regs, m.code + extra)
    }

    /** 推到 [l] 布局的插件定义（参数名沿用 MX6 / Mixer 6 的写法；默认值是推断，不提供「恢复插件默认值」） */
    fun def(guid: String, kxName: String, l: Layout): KxPluginDef =
        if (l.style == MX6_STYLE) Mx6Style(guid, kxName, l) else MixerStyle(guid, kxName, l)

    /** 推出来的变体定义（[layoutOf] 用来在日志里写出推断结果） */
    abstract class VariantDef(guid: String, kxName: String, val layout: Layout) : KxPluginDef(guid, kxName)
    fun layoutOf(d: KxPluginDef?): Layout? = (d as? VariantDef)?.layout

    private class Mx6Style(guid: String, kxName: String, val l: Layout) : VariantDef(guid, kxName, l) {
        override val approx = true
        override val note = "该调音台的输入数与已知版本不同，按已知调音台每一路的规律推断参数布局，推子和发送可调"
        override val reliableDefaults = false
        private val n = l.ch
        override val params = (1..n).map { KxP("输入 $it 电平", 0, 100, 0, "%") } + (1..n).flatMap { listOf(KxP("输入 $it 发送 A", 0, 100, 0, "%"), KxP("输入 $it 发送 B", 0, 100, 0, "%")) } +
            (1..n).map { KxP("输入 $it 开", 0, 1, 0) } + (1..n).map { KxP("输入 $it 录音", 0, 1, 0) } + (1..n).map { KxP("输入 $it 主输出", 0, 1, 0) } +
            listOf(KxP("录音监听", 0, 1, 0), KxP("电平表选择", 0, 1, 0))
        override fun microcode(lib: Map<String, KxMicrocode>): KxMicrocode = mx6Microcode(guid, kxName, n)
        override fun apply(i: KxInst, p: IntArray) = KxPlugins.mx6applyN(i, n, { itodsprScl(100, p.at(it)) }, { itodsprScl(100, p.at(n + it * 2)) }, { itodsprScl(100, p.at(n + 1 + it * 2)) },
            { p.at(3 * n + it) != 0 }, { p.at(4 * n + it) != 0 }, { p.at(5 * n + it) != 0 }, p.at(6 * n) != 0, p.at(6 * n + 1) != 0)
    }

    private class MixerStyle(guid: String, kxName: String, val l: Layout) : VariantDef(guid, kxName, l) {
        override val approx = true
        override val note = "该调音台的输入数与已知版本不同，按已知调音台每一路的规律推断参数布局，推子和发送可调"
        override val reliableDefaults = false
        private val n = l.ch
        override val params = (1..n).map { KxP("输入 $it 推子", -480, 0, 0, "ddB") } + listOf(KxP("主输出推子", -480, 120, 0, "ddB"), KxP("录音输出推子", -480, 120, 0, "ddB")) +
            (1..n).map { KxP("输入 $it 发送 A", 0, 100, 0, "%") } + (1..n).map { KxP("输入 $it 发送 B", 0, 100, 0, "%") } +
            (1..n).map { KxP("输入 $it 主输出", 0, 1, 1) } + (1..n).map { KxP("输入 $it 录音", 0, 1, 1) } + (1..n).map { KxP("输入 $it 开", 0, 1, 1) } +
            listOf(KxP("录音监听", 0, 1, 0), KxP("电平表选择", 0, 1, 0))
        override fun microcode(lib: Map<String, KxMicrocode>): KxMicrocode = mixerMicrocode(guid, kxName, n)
        private fun db(v: Int) = if (v <= -480) 0.0 else dBtoG(v / 10.0)
        override fun apply(i: KxInst, p: IntArray) {
            KxPlugins.mx6applyN(i, n, { dbl(db(p.at(it)).coerceAtMost(1.0)) }, { itodsprScl(100, p.at(n + 2 + it)) }, { itodsprScl(100, p.at(2 * n + 2 + it)) },
                { p.at(5 * n + 2 + it) != 0 }, { p.at(4 * n + 2 + it) != 0 }, { p.at(3 * n + 2 + it) != 0 }, p.at(6 * n + 2) != 0, p.at(6 * n + 3) != 0)
            val e = 0x8008 + 3 * n + 8
            fun g(v: Int, ri: Int, rf: Int) { val x = db(v).coerceAtMost(4.0); val gi = x.toInt(); i.setReg(ri, gi); i.setReg(rf, dbl(x - gi)) }
            g(p.at(n), e, e + 1); g(p.at(n + 1), e + 2, e + 3)
        }
    }
}
