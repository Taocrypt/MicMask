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

    /** MX6：话筒进输入 1、伴奏进输入 3，所有推子 0（默认）、通道关、主输出关、旁路 / 静音——主输出、录音、发送 A / B 都 = 求和，发送满量 */
    @Test fun mx6SumsAllInputsIgnoringFadersAndMode() {
        for (mode in 0..2) for (out in listOf(0x8000, 0x8002, 0x8004, 0x8006)) {
            val mx = slot(1, KxBp.MX6, mode, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x4004 to KxSrc(-1, KX_FX(0)), 0x4005 to KxSrc(-1, KX_FX(1))))
            val r = KxRack("t", listOf(mx, epi(1, out)))
            val (l, rr) = run(r.compile().image)
            // 收尾插件乘 0x7fffffff 少 1 LSB
            near(MIC + AUX, l, 2); near(MIC + AUX, rr, 2)
        }
    }

    /** 左右分开：左输入只进左、右输入只进右；同一来源接到同一侧两个输入只算一次 */
    @Test fun mx6KeepsLeftRightAndDedupes() {
        val mx = slot(1, KxBp.MX6, 0, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4003 to KxSrc(-1, KX_FX(1)), 0x4002 to KxSrc(-1, KX_IN(0))))
        val (l, r) = run(KxRack("t", listOf(mx, epi(1))).compile().image)
        near(MIC, l, 2); near(AUX, r, 2)   // 左 = 话筒（接了两次只算一次）、右 = 伴奏
    }

    /** Mixer 6（按 MX6 推断的第三方调音台）与输入数不符的 MX6 变体同样求和直通 */
    @Test fun mixer6AndVariantPassThrough() {
        val m6 = slot(1, KxBp.MIXER6, 2, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x400a to KxSrc(-1, KX_FX(0)), 0x400b to KxSrc(-1, KX_FX(1))),
            IntArray(64) { -480 })
        run(KxRack("t", listOf(m6, epi(1))).compile().image).let { (a, b) -> near(MIC + AUX, a, 2); near(MIC + AUX, b, 2) }
        // 变体：连了 0x400e / 0x400f（库里的 MX6 只有 12 个输入）
        val v = slot(1, KxBp.MX6, 1, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x400e to KxSrc(-1, KX_FX(0)), 0x400f to KxSrc(-1, KX_FX(1))))
        run(KxRack("t", listOf(v, epi(1))).compile().image).let { (a, b) -> near(MIC + AUX, a, 2); near(MIC + AUX, b, 2) }
    }

    /** AC97：旁路 / 静音也照原微码送话筒（×0.25）；k1lt：所有输入求和 ×4 写前置输出，旁路 / 静音 / 路由参数忽略 */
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

    /** Src：导入时选 FX 总线就读 FX 总线（×1）；选其他源一律读话筒（×0.25） */
    @Test fun srcSourceSelection() {
        val fx = slot(3, KxHw.SRC_GUID, 1, emptyMap(), intArrayOf(12))
        assertEquals(AUX to AUX, run(KxRack("t", listOf(fx, epi(3))).compile().image).let { (a, b) -> near(AUX, a, 4); near(AUX, b, 4); AUX to AUX })
        for (v in listOf(0, 7)) {
            val m = slot(3, KxHw.SRC_GUID, 2, emptyMap(), intArrayOf(v))
            val (a, b) = run(KxRack("t", listOf(m, epi(3))).compile().image)
            near(MIC / 4, a, 4); near(MIC / 4, b, 4)
        }
    }

    /** 运行时改参数 / 运行方式：硬件插件不下发命令；参数不显示、无默认值、不能固定；KxBp 影子程序不再生成 */
    @Test fun hardwareIgnoresRuntimeChangesAndHidesParams() {
        val mx = slot(1, KxBp.MX6, 0, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1))))
        val live = KxLive(KxRack("t", listOf(mx, epi(1))), accDirect = true)
        assertEquals(0, live.setParam(1, 0, 50).size)
        assertEquals(0, live.setMode(1, 2).size)
        assertEquals(0, mx.mode)
        assertTrue(mx.hw); assertTrue(mx.paramDefs.isEmpty()); assertNull(mx.defaults); assertFalse(KxPins.pinnable(mx, 0))
        assertTrue(live.compiled.isHw(0)); assertFalse(live.compiled.isHw(1))
        assertTrue(live.compiled.shadowsOf(0).isEmpty())
        // 其余效果插件照常（例：Timbre 不是硬件）
        assertFalse(KxHw.isHw("80100004-0adf-11d6-bfbc-d4f706e10c52"))
        assertEquals(KxHw.MIXER, KxHw.kind(KxBp.MIXER6.uppercase()))
    }

    /** 逐插件日志：硬件插件标「硬件直通」，导入为旁路时写明已忽略；静态检查话筒 / 伴奏到输出都通 */
    @Test fun describeAndStaticCheck() {
        val mx = slot(1, KxBp.MX6, 1, mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x4002 to KxSrc(-1, KX_FX(0)), 0x4003 to KxSrc(-1, KX_FX(1))))
        val k1 = slot(6, KxHw.K1LT_GUID, 2, mapOf(0x4000 to KxSrc(1, 0x8000), 0x4001 to KxSrc(1, 0x8001)))
        val r = KxRack("t", listOf(mx, k1))
        val c = r.compile()
        val st = KxCheck.static(c.image, c.outName)!!
        assertTrue(st.reach); assertTrue(st.auxReach); assertTrue(st.outWritten); assertEquals(1, st.micReaders)
        val lines = KxCheck.describe(r, c.outName, st)
        assertTrue(lines[1], lines[1].contains("硬件直通") && lines[1].contains("已忽略") && lines[1].contains("静音=否"))
        assertTrue(lines[2], lines[2].contains("写 OUT0/OUT1"))
    }
}
