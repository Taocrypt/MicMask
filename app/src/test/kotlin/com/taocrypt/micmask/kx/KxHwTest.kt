package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_FX
import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * batch35：硬件类插件（AC97 / k1lt / MX6 / Mixer 6 / Src）手机上自动直通、不可调。用 assets 里的真实微码 + 参考引擎（与原生逐位一致）。
 */
class KxHwTest {
    private val lib: Map<String, KxMicrocode> by lazy { KxMicrocodeLib.parse(File("src/main/assets/kxfx/microcode.txt").readText()) }
    private val MIC = 0x01000000; private val AUX = 0x00100000
    private val C0 = 0x2040; private val ONE = 0x204f
    private val epiMc = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("inL", 0x4000, KxConst.GPR_INPUT, 0), KxReg("inR", 0x4001, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, KX_OUT(0), C0, 0x4000, ONE), intArrayOf(0, KX_OUT(1), C0, 0x4001, ONE)))

    private fun slot(pgm: Int, guid: String, mode: Int, conns: Map<Int, KxSrc>, params: IntArray? = null): KxSlot {
        val def = KxPlugins.def(guid, lib)!!; val mc = def.microcode(lib)!!
        val pv = params ?: IntArray(def.params.size) { def.params[it].def }
        return KxSlot(pgm, guid, def.kxName, def, mc, pv, mode, KxRack.OK, def.note, conns)
    }
    private fun epi(from: Int, l: Int = 0x8000) = KxSlot(99, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(from, l), 0x4001 to KxSrc(from, l + 1)))
    private fun run(img: IntArray, mic: Int = MIC, aux: Int = AUX): Pair<Int, Int> {
        val e = KxRefEngine(img); var o = 0L; repeat(3) { o = e.step(mic, mic, aux, aux) }
        return (o shr 32).toInt() to o.toInt()
    }
    private fun near(want: Int, got: Int, tol: Int = 16) = assertTrue("want $want got $got", kotlin.math.abs(want.toLong() - got) <= tol)

    /** batch36：调音台不再是硬件插件（见 [KxMixerFixedRunTest]）；只有输入数不符的变体编成求和——左右分开、同侧同一来源只算一次 */
    @Test fun variantKeepsLeftRightAndDedupes() {
        val mx = slot(1, KxBp.MX6, 0, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4003 to KxSrc(-1, KX_FX(1)), 0x4002 to KxSrc(-1, KX_IN(0)), 0x400d to KxSrc(-1, KX_FX(1))))
        assertTrue(mx.hw)
        val (l, r) = run(KxRack("t", listOf(mx, epi(1))).compile().image)
        near(MIC, l, 2); near(AUX, r, 2)   // 左 = 话筒（接了两次只算一次）、右 = 伴奏（同上）
        assertEquals(KxHw.NONE, KxHw.kind(KxBp.MX6)); assertEquals(KxHw.NONE, KxHw.kind(KxBp.MIXER6.uppercase())); assertFalse(KxHw.isHw(KxBp.MIXER6))
    }

    /** AC97：旁路 / 静音也照原微码送话筒（×0.25）；k1lt：一对都没路由到前置（全部路由到 KX_OUT 0x11）时才把全部输入求和 ×4 写前置，旁路 / 静音忽略 */
    @Test fun ac97AndK1ltChainIsUnity() {
        for (am in 0..2) for (km in 0..2) {
            val ac = slot(5, KxBp.AC97_GUID, am, emptyMap())
            val k1 = slot(6, KxHw.K1LT_GUID, km, mapOf(0x4000 to KxSrc(5, 0x8000), 0x4001 to KxSrc(5, 0x8001), 0x4006 to KxSrc(-1, KX_FX(0)), 0x4007 to KxSrc(-1, KX_FX(1))),
                intArrayOf(1, 5, 5, 5, 5, 5, 5, 5))
            val c = KxRack("t", listOf(ac, k1)).compile()
            assertEquals("前置输出", "前置输出", c.outName)
            val (l, r) = run(c.image)
            near(MIC + AUX * 4, l, 64); near(MIC + AUX * 4, r, 64)
        }
    }

    /** k1lt：机架指定了「输出取自」时写那一对 */
    @Test fun k1ltWritesSelectedOutput() {
        val k1 = slot(6, KxHw.K1LT_GUID, 0, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1))))
        val r = KxRack("t", listOf(k1), outSel = 4)   // 耳机输出
        val c = r.compile()
        assertEquals("耳机输出", c.outName)
        assertEquals(MIC * 4 to MIC * 4, run(c.image))
    }

    /** batch36 B：Src 导入时选 FX 总线就读 FX 总线（×1）；选其他源（AC97 / 其他 ADC 输入，手机上没有）输出 0，不读话筒 */
    @Test fun srcSourceSelection() {
        val fx = slot(3, KxHw.SRC_GUID, 1, emptyMap(), intArrayOf(12))
        run(KxRack("t", listOf(fx, epi(3))).compile().image).let { (a, b) -> near(AUX, a, 4); near(AUX, b, 4) }
        for (v in listOf(0, 5, 6, 7, 11)) {
            val m = slot(3, KxHw.SRC_GUID, 2, emptyMap(), intArrayOf(v))
            val r = KxRack("t", listOf(m, epi(3)))
            assertEquals("Src 选 $v", 0 to 0, run(r.compile().image))
            val c = r.compile(); val st = KxCheck.static(c.image, c.outName)!!
            assertEquals("不读话筒", 0, st.micReaders)
            assertTrue(KxCheck.describe(r, c.outName, st)[1].contains("读 无"))
        }
    }

    /** batch36 C：k1lt 只取路由到所选输出的那几对：话筒那对路由到前置、伴奏那对路由到 ADC 录音口——前置只有话筒、录音口只有伴奏，不再叠加 */
    @Test fun k1ltTakesOnlyPairsRoutedToSelectedOutput() {
        val conns = mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x400c to KxSrc(-1, KX_FX(0)), 0x400d to KxSrc(-1, KX_FX(1)))
        // p0 DOO，p1..p7 = 第 1..7 对的去向：第 1 对 → 前置（0），第 7 对 → ADC 录音（6）；其余没接线
        val params = intArrayOf(0, 0, 1, 2, 3, 4, 5, 6)
        fun rack(sel: Int) = KxRack("t", listOf(slot(6, KxHw.K1LT_GUID, 0, conns, params)), outSel = sel)
        rack(0).compile().let { c -> assertEquals("前置输出", c.outName); assertEquals(MIC * 4 to MIC * 4, run(c.image)) }
        rack(2).compile().let { c -> assertEquals("录音通道", c.outName); assertEquals(AUX * 4 to AUX * 4, run(c.image)) }
        // 选的输出（耳机 KX_OUT 6/7 = 第 4 对的去向，但第 4 对没接线）没有一对路由过去：全部相加
        rack(4).compile().let { c -> assertEquals("耳机输出", c.outName); run(c.image).let { (a, b) -> near((MIC + AUX) * 4, a, 4); near((MIC + AUX) * 4, b, 4) } }
        // 自动：前置没有接了线的对路由过去、录音口有 → 自动选录音口，只取那一对
        val p2 = intArrayOf(0, 5, 1, 2, 3, 4, 5, 6)
        KxRack("t", listOf(slot(6, KxHw.K1LT_GUID, 0, conns, p2))).compile().let { c -> assertEquals("录音通道", c.outName); assertEquals(AUX * 4 to AUX * 4, run(c.image)) }
        // 日志：写所选输出、取了哪几对
        val r = rack(0); val c = r.compile()
        val l = KxCheck.describe(r, c.outName, KxCheck.static(c.image, c.outName))[1]
        assertTrue(l, l.contains("写 OUT0/OUT1") && l.contains("取输入对 1/2"))
    }

    /** 运行时改参数 / 运行方式：硬件插件（AC97 / k1lt / Src）不下发命令；参数不显示、无默认值、不能固定 */
    @Test fun hardwareIgnoresRuntimeChangesAndHidesParams() {
        val k1 = slot(6, KxHw.K1LT_GUID, 0, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1))))
        val live = KxLive(KxRack("t", listOf(k1)), accDirect = true)
        assertEquals(0, live.setParam(6, 1, 3).size)
        assertEquals(0, live.setMode(6, 2).size)
        assertEquals(0, k1.mode)
        assertTrue(k1.hw); assertTrue(k1.paramDefs.isEmpty()); assertNull(k1.defaults); assertFalse(KxPins.pinnable(k1, 1))
        assertEquals(KxHw.HW_NOTE, k1.hwNote)
        assertTrue(live.compiled.isHw(0))
        // 其余效果插件照常（例：Timbre 不是硬件）
        assertFalse(KxHw.isHw("80100004-0adf-11d6-bfbc-d4f706e10c52"))
    }

    /** 逐插件日志：硬件插件标「硬件直通」、调音台标「运行」，导入为旁路 / 静音时写明已忽略；名称显示起的名字并括注类型；静态检查话筒到输出通 */
    @Test fun describeAndStaticCheck() {
        val ac = slot(5, KxBp.AC97_GUID, 1, emptyMap()).let { KxSlot(it.pgm, it.guid, "话筒放大器", it.def, it.mc, it.params, 1, it.status, it.note, it.conns) }
        val mx = slot(1, KxBp.MX6, 2, mapOf(0x4000 to KxSrc(5, 0x8000), 0x4001 to KxSrc(5, 0x8001)), IntArray(38).also { it[0] = 100; it[18] = 1; it[24] = 1; it[30] = 1 })
        val k1 = slot(6, KxHw.K1LT_GUID, 2, mapOf(0x4000 to KxSrc(1, 0x8000), 0x4001 to KxSrc(1, 0x8001)))
        val r = KxRack("t", listOf(ac, mx, k1))
        val c = r.compile()
        val st = KxCheck.static(c.image, c.outName)!!
        assertTrue(st.reach); assertTrue(st.outWritten); assertEquals(1, st.micReaders)
        val lines = KxCheck.describe(r, c.outName, st)
        assertTrue(lines[1], lines[1].contains("「话筒放大器（AC97）」硬件直通 直通（导入为旁路，已忽略）"))
        assertTrue(lines[2], lines[2].contains("「MX6」已支持 运行（导入为静音，已忽略） 静音=否"))
        assertTrue(lines[3], lines[3].contains("硬件直通") && lines[3].contains("写 OUT0/OUT1"))
    }
}
