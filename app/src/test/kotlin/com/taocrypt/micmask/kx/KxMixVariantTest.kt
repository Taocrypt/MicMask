package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_FX
import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.log10
import kotlin.math.sin

/**
 * batch37：输入数不符的调音台变体按已知 MX6 / Mixer 6 每路规律推到实际路数（[KxMixVariant]）：推出来的微码在 6 路时与已知版本逐条 / 逐位相同，
 * 16 输入、84 参数的版本解出「Mixer 6 式 8 路」，推子 / 发送生效、可调，发送经混响 / 延时回流也不自激；解不出唯一可信布局时仍按 batch36 的求和兜底。
 */
class KxMixVariantTest {
    private val lib: Map<String, KxMicrocode> by lazy { KxMicrocodeLib.parse(File("src/main/assets/kxfx/microcode.txt").readText()) }
    private val MIC = 0x01000000; private val AUX = 0x00100000
    private val C0 = 0x2040; private val ONE = 0x204f
    private val REVERB_R = "80100009-0adf-11d6-bfbc-d4f706e10c52"
    private val DELAY_OLD = "d54d398d-a8df-4ec0-8c64-e706e0a1c466"
    private val epiMc = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("inL", 0x4000, KxConst.GPR_INPUT, 0), KxReg("inR", 0x4001, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, KX_OUT(0), C0, 0x4000, ONE), intArrayOf(0, KX_OUT(1), C0, 0x4001, ONE)))
    private fun epi(from: Int, l: Int = 0x8000) = KxSlot(99, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(from, l), 0x4001 to KxSrc(from, l + 1)))
    private fun run(img: IntArray, mic: Int = MIC, aux: Int = AUX, eng: KxRefEngine = KxRefEngine(img)): Pair<Int, Int> {
        var o = 0L; repeat(3) { o = eng.step(mic, mic, aux, aux) }
        return (o shr 32).toInt() to o.toInt()
    }
    private fun slot(pgm: Int, guid: String, conns: Map<Int, KxSrc>, params: IntArray? = null): KxSlot {
        val def = KxPlugins.def(guid, lib)!!; val mc = def.microcode(lib)!!
        val pv = params ?: IntArray(def.params.size) { def.params[it].def }
        return KxSlot(pgm, guid, def.kxName, def, mc, pv, 0, if (def.approx) KxRack.APPROX else KxRack.OK, def.note, conns)
    }

    /** Mixer 6 式参数：n 路，推子 [fad]（0.1 dB）、发送 A / B（%），送主 / 录音 / 通道开全 1，名字 4n 个（填非零垃圾也不影响） */
    private fun mixerParams(n: Int, fad: IntArray, sa: IntArray = IntArray(n), sb: IntArray = IntArray(n), names: Boolean = true): IntArray {
        val p = IntArray(if (names) 10 * n + 4 else 6 * n + 4)
        for (c in 0 until n) { p[c] = fad[c]; p[n + 2 + c] = sa[c]; p[2 * n + 2 + c] = sb[c]; p[3 * n + 2 + c] = 1; p[4 * n + 2 + c] = 1; p[5 * n + 2 + c] = 1 }
        if (names) for (k in 6 * n + 4 until p.size) p[k] = 0x5a5a5a5a + k
        return p
    }
    /** MX6 式参数：n 路，电平 [lv]（%）、发送 A / B（%），开 / 录音 / 主输出全 1 */
    private fun mx6Params(n: Int, lv: IntArray, sa: IntArray = IntArray(n), sb: IntArray = IntArray(n)): IntArray {
        val p = IntArray(6 * n + 2)
        for (c in 0 until n) { p[c] = lv[c]; p[n + 2 * c] = sa[c]; p[n + 2 * c + 1] = sb[c]; p[3 * n + c] = 1; p[4 * n + c] = 1; p[5 * n + c] = 1 }
        return p
    }

    /** 推到 6 路的 MX6 微码与库里 MX6（da_mx6.cpp）逐条相同：寄存器名、编号、类型、初值，指令五元组 */
    @Test fun extrapolationReproducesKnownMx6At6Channels() {
        val lib6 = lib[KxBp.MX6]!!; val g = KxMixVariant.mx6Microcode(KxBp.MX6, "MX6", 6)
        assertEquals(lib6.regs.size, g.regs.size)
        for (k in lib6.regs.indices) { val a = lib6.regs[k]; val b = g.regs[k]; assertEquals("reg $k", listOf(a.name, a.num, a.type, a.p), listOf(b.name, b.num, b.type, b.p)) }
        assertEquals(lib6.code.size, g.code.size)
        for (k in lib6.code.indices) assertEquals("指令 $k", lib6.code[k].toList(), g.code[k].toList())
        // 8 路：每侧 5×8 + 4 条，16 个输入、8 个输出
        val g8 = KxMixVariant.mx6Microcode(KxBp.MX6, "MX6", 8)
        assertEquals(2 * (5 * 8 + 4), g8.code.size); assertEquals(16, g8.inputs.size); assertEquals(8, g8.outputs.size)
    }

    /** 推到 6 路的两种布局与已知 MX6 / Mixer 6 的换算结果逐位相同（主、录音、发送 A、发送 B 四个输出） */
    @Test fun extrapolatedDefsMatchKnownDefsAt6Channels() {
        val conns = HashMap<Int, KxSrc>(); for (k in 0 until 12) conns[0x4000 + k] = KxSrc(-1, if (k / 2 % 2 == 0) KX_IN(k and 1) else KX_FX(k and 1))
        val mixP = mixerParams(6, intArrayOf(0, -60, -120, -480, -30, 0), intArrayOf(100, 0, 50, 0, 20, 0), intArrayOf(0, 70, 0, 100, 0, 10)).also { it[6] = -51; it[7] = 40; it[3 * 6 + 2 + 1] = 0; it[4 * 6 + 2 + 2] = 0 }
        val mxP = mx6Params(6, intArrayOf(100, 60, 30, 0, 80, 100), intArrayOf(100, 0, 50, 0, 20, 0), intArrayOf(0, 70, 0, 100, 0, 10)).also { it[3 * 6 + 3] = 0; it[5 * 6 + 1] = 0 }
        for ((guid, style, p) in listOf(Triple(KxBp.MIXER6, KxMixVariant.MIXER_STYLE, mixP), Triple(KxBp.MX6, KxMixVariant.MX6_STYLE, mxP))) {
            val known = slot(1, guid, conns, p)
            val vd = KxMixVariant.def(guid, known.name, KxMixVariant.Layout(style, 6, style == KxMixVariant.MIXER_STYLE))
            val gen = KxSlot(1, guid, "v", vd, vd.microcode(lib)!!, p.copyOf(), 0, KxRack.APPROX, vd.note, conns)
            for (out in listOf(0x8000, 0x8002, 0x8004, 0x8006)) {
                val a = run(KxRack("t", listOf(known, epi(1, out))).compile().image); val b = run(KxRack("t", listOf(gen, epi(1, out))).compile().image)
                assertEquals("$guid 输出 ${out.toString(16)}", a, b)
                if (out == 0x8000) assertTrue(a.first != 0)
            }
        }
    }

    @Test fun detectLayouts() {
        val in16 = (0 until 16).associate { 0x4000 + it to KxSrc(-1, KX_IN(it and 1)) }
        val fad8 = IntArray(8)
        // 16 输入、84 参数：唯一解 Mixer 6 式带名字 8 路
        KxMixVariant.detect(mixerParams(8, fad8), in16)!!.let { assertEquals(KxMixVariant.MIXER_STYLE, it.style); assertEquals(8, it.ch); assertTrue(it.names) }
        // 50 参数：MX6 式 8 路
        KxMixVariant.detect(mx6Params(8, IntArray(8) { 100 }), in16)!!.let { assertEquals(KxMixVariant.MX6_STYLE, it.style); assertEquals(8, it.ch) }
        // 不带名字的 Mixer 6 式 8 路（52 参数）
        KxMixVariant.detect(mixerParams(8, fad8, names = false), in16)!!.let { assertEquals(KxMixVariant.MIXER_STYLE, it.style); assertFalse(it.names) }
        // 全 0（所有通道关）、取值越界、参数个数解不出、路数放不下接线：都不可靠
        assertNull(KxMixVariant.detect(IntArray(84), in16))
        assertNull(KxMixVariant.detect(mixerParams(8, fad8).also { it[30] = 5 }, in16))
        assertNull(KxMixVariant.detect(mixerParams(8, fad8).also { it[10] = 300 }, in16))
        assertNull(KxMixVariant.detect(IntArray(83) { 1 }, in16))
        assertNull(KxMixVariant.detect(mixerParams(7, IntArray(7)), in16))
        // 两种读法都说得通（124 参数、24 个输入：带名字 12 路 / 不带名字 20 路）：不可靠
        val in24 = (0 until 24).associate { 0x4000 + it to KxSrc(-1, KX_IN(it and 1)) }
        val amb = IntArray(124).also { for (k in 38 until 124) it[k] = 1 }
        assertNull(KxMixVariant.detect(amb, in24))
    }

    // —— 16 输入、84 参数的 Mixer 6 式变体（MX6 GUID，用户包里见过的版本）——
    private fun variantDoc(params: IntArray, extraConns: String, more: String = "", order: String = "mc_0=1\n", flag: String = "0x40000003"): KxDoc = KxFile.parseText(
        "[pgm_1]\nguid=1175058b-a0df-4960-bdfb-0d4d2b3fd750\nname=16 路\nflag=$flag\n" + params.withIndex().joinToString("") { (k, v) -> "p$k=$v\n" } + extraConns + more + "[microcode]\n" + order)

    @Test fun variantRunsExtrapolatedLayoutAdjustable() {
        // 第 1 路话筒（推子 0 dB），第 8 路伴奏（推子 0 dB，发送 A 100%）；其余 6 路推子 −48 dB（关）
        val fad = IntArray(8) { -480 }.also { it[0] = 0; it[7] = 0 }
        val p = mixerParams(8, fad, sa = IntArray(8).also { it[7] = 100 })
        val conns = "conn_4000=-1 0x2200\nconn_4001=-1 0x2201\nconn_400e=-1 0x2400\nconn_400f=-1 0x2401\n"
        val r = KxRack.fromDoc("v", variantDoc(p, conns), lib)
        val s = r.slot(1)!!
        assertEquals(KxRack.APPROX, s.status); assertFalse(s.hw); assertNull(s.hwNote); assertTrue(s.fixedRun)
        assertEquals(52, s.paramDefs.size); assertEquals(84, s.params.size); assertEquals(16, s.mc.inputs.size)
        assertTrue(s.note.contains("推断")); assertNull("默认值是推断，不提供恢复插件默认值", s.defaults)
        // 载入日志写出推断结果
        val rr = KxRack("t", r.slots + epi(1)); val comp = rr.compile()
        val log = KxCheck.describe(rr, comp.outName, KxCheck.static(comp.image, comp.outName)) { comp.instOfProg(it) }
        assertTrue(log.joinToString("\n"), log.any { it.contains("「16 路（MX6）」近似（变体，按 Mixer 6 式 8 路推断） 运行") })
        // 主输出 = 话筒 + 伴奏；发送 A = 只有伴奏；发送 B = 0
        val main = run(KxRack("t", r.slots + epi(1)).compile().image)
        assertTrue("主输出 $main", kotlin.math.abs(main.first - (MIC + AUX)) < 64)
        val sendA = run(KxRack("t", r.slots + epi(1, 0x8004)).compile().image)
        assertTrue("发送 A $sendA", kotlin.math.abs(sendA.first - AUX) < 64)
        assertEquals(0 to 0, run(KxRack("t", r.slots + epi(1, 0x8006)).compile().image))
        // 运行时：第 8 路推子拉到底，命令下发后伴奏没了；改运行方式不下发
        val live = KxLive(KxRack("t", r.slots + epi(1)))
        val eng = KxRefEngine(live.compiled.image)
        assertEquals(0, live.setMode(1, 2).size)
        val cmd = live.setParam(1, 7, -480); assertTrue(cmd.isNotEmpty()); eng.push(cmd)
        assertTrue(kotlin.math.abs(run(live.compiled.image, eng = eng).first - MIC) < 64)
        assertTrue(KxPins.pinnable(s, 7))
        // 存档往返（fromJson 走的 restore；org.json 在 JVM 单测里是桩）：同样的布局与参数
        val back = KxRack.restore("v", listOf(KxPgm(1, s.guid, s.instName, 3, s.params.copyOf(), s.conns)), emptyMap(), false, lib).slot(1)!!
        assertEquals(52, back.paramDefs.size); assertFalse(back.hw); assertEquals(s.params.toList(), back.params.toList())
    }

    @Test fun mx6StyleVariantAlsoWorks() {
        val p = mx6Params(8, IntArray(8).also { it[0] = 100; it[6] = 50 })
        val conns = "conn_4000=-1 0x2200\nconn_4001=-1 0x2201\nconn_400c=-1 0x2400\nconn_400d=-1 0x2401\n"
        val r = KxRack.fromDoc("v", variantDoc(p, conns), lib)
        val s = r.slot(1)!!
        assertFalse(s.hw); assertEquals(50, s.paramDefs.size)
        val main = run(KxRack("t", r.slots + epi(1)).compile().image)
        val want = MIC + (AUX.toLong() * KxConst.itodsprScl(100, 50) shr 31).toInt()
        assertTrue("主输出 $main 期望 $want", kotlin.math.abs(main.first - want) < 64)
    }

    /** 布局不可靠（全 0）时仍按 batch36 兜底：主 / 录音 = 各路求和，发送 0，不可调 */
    @Test fun unreliableLayoutFallsBackToSum() {
        val conns = "conn_4000=-1 0x2200\nconn_4001=-1 0x2201\nconn_400e=-1 0x2400\nconn_400f=-1 0x2401\n"
        val r = KxRack.fromDoc("v", variantDoc(IntArray(84), conns), lib)
        val s = r.slot(1)!!
        assertEquals(KxRack.VARIANT_NOTE, s.note); assertTrue(s.hw); assertEquals(KxHw.MIX_VARIANT_NOTE, s.hwNote)
        assertTrue(kotlin.math.abs(run(KxRack("t", r.slots + epi(1)).compile().image).first - (MIC + AUX)) < 4)
        assertEquals(0 to 0, run(KxRack("t", r.slots + epi(1, 0x8004)).compile().image))
    }

    /**
     * 发送经混响 / 延时回流（同 [KxMixerFixedRunTest.sendReturnLoopDecays]，换成 16 输入变体、回流接第 7、8 路——库里 MX6 没有的输入）：
     * 话筒进第 1 路（发送 A / B 100%），发送 A → Reverb R → 第 7 路，发送 B → Delay Old → 第 8 路（回流两路发送 0）。
     * 机架内电平白噪声 0.5 s 后静音，静音满 1 s 后的 0.1 s 低于 −90 dB。三种导入方式（运行 / 旁路 / 静音，调音台都按运行）、两种推出来的布局、以及兜底求和都要过。
     */
    @Test fun variantSendReturnLoopDecays() {
        val rdef = KxPlugins.def(REVERB_R, lib)!!
        val rp = IntArray(rdef.params.size) { rdef.params[it].def }.also { it[2] = 0; it[5] = 50; it[15] = 14 }
        fun pgm(id: Int, guid: String, p: IntArray, conns: String) = "[pgm_$id]\nguid=$guid\nname=x\nflag=3\n" + p.withIndex().joinToString("") { (k, v) -> "p$k=$v\n" } + conns
        val more = pgm(2, REVERB_R, rp, "conn_4000=1 0x8004\nconn_4001=1 0x8005\n") + pgm(3, DELAY_OLD, intArrayOf(0x7fffffff, 0, 0x1c20000), "conn_4000=1 0x8007\n")
        val conns = "conn_4000=-1 0x2200\nconn_4001=-1 0x2201\nconn_400c=2 0x8000\nconn_400d=2 0x8001\nconn_400e=3 0x8000\nconn_400f=3 0x8000\n"
        val fad = IntArray(8) { -480 }.also { it[0] = 0; it[6] = 0; it[7] = 0 }
        val cases = listOf("Mixer 6 式" to mixerParams(8, fad, sa = IntArray(8).also { it[0] = 100 }, sb = IntArray(8).also { it[0] = 100 }),
            "MX6 式" to mx6Params(8, IntArray(8).also { it[0] = 100; it[6] = 100; it[7] = 100 }, sa = IntArray(8).also { it[0] = 100 }, sb = IntArray(8).also { it[0] = 100 }),
            "兜底" to IntArray(84))
        for ((label, p) in cases) for (flag in listOf("0x3", "0x7", "0x1")) {
            val r0 = KxRack.fromDoc("v", variantDoc(p, conns, more, "mc_0=2\nmc_1=3\nmc_2=1\n", flag), lib)
            val r = KxRack("t", r0.slots + epi(1))
            assertEquals(label != "兜底", !r.slot(1)!!.hw)
            // 有声时发送真的送进了混响（推出来的布局）
            val tail = tailDb(r.compile().image, 0.5, 1.0)
            assertTrue("$label 导入 $flag：静音 1 s 后 $tail dB", tail < -90)
        }
        // 对照：同一回流机架说话时确实有混响 / 延时回来（发送生效，不是靠全 0 才不自激）
        val r = KxRack("t", KxRack.fromDoc("v", variantDoc(cases[0].second, conns, more, "mc_0=2\nmc_1=3\nmc_2=1\n"), lib).slots + epi(2))
        val e = KxRefEngine(r.compile().image); var wet = -200.0
        repeat(4) { wet = block(e, 0.1, 0.25) }
        assertTrue("混响有声 $wet dB", wet > -80)
    }

    private fun tailDb(img: IntArray, on: Double, off: Double): Double {
        val e = KxRefEngine(img); val rnd = java.util.Random(3)
        repeat((on * 48000).toInt()) { val m = ((rnd.nextDouble() - 0.5) * 0.05 * 2147483647.0).toInt(); e.step(m, m, 0, 0) }
        repeat((off * 48000).toInt()) { e.step(0, 0, 0, 0) }
        return block(e, 0.0, 0.1)
    }
    private fun block(e: KxRefEngine, amp: Double, sec: Double): Double {
        val n = (sec * 48000).toInt(); var s = 0.0
        for (i in 0 until n) {
            val m = (amp * 2147483647.0 * sin(2 * Math.PI * 440.0 * i / 48000)).toInt()
            val o = e.step(m, m, 0, 0); val l = (o shr 32).toInt().toDouble(); s += l * l
        }
        return if (s <= 0) -200.0 else 10 * log10(s / n / (2147483647.0 * 2147483647.0)) + 3.01
    }
}
