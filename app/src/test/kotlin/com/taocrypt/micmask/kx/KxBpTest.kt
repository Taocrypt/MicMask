package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_FX
import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * batch33 B：多输入调音台旁路求和、伴奏直通（编译期影子程序）、FXBus 输出、伴奏到输出静态检查与挡路插件。
 * 用参考引擎（与原生逐位一致）按 Image 跑一个样本：话筒 = MIC、伴奏 FX 总线 = AUX。
 */
class KxBpTest {
    private val C0 = 0x2040; private val ONE = 0x204f
    private val MIC = 0x01000000; private val AUX = 0x00100000

    /** 仿 MX6：4 个输入（In1L/R、In2L/R），输出 MainL/R、SendL/R；运行时主输出只取 In1（In2 的主输出开关为 0 = 乘常量 0），发送取 In2 */
    private val mixMc = KxMicrocode(KxBp.MX6, "MX6", 0, 0, "", "",
        listOf(KxReg("In1L", 0x4000, KxConst.GPR_INPUT, 0), KxReg("In1R", 0x4001, KxConst.GPR_INPUT, 0), KxReg("In2L", 0x4002, KxConst.GPR_INPUT, 0), KxReg("In2R", 0x4003, KxConst.GPR_INPUT, 0),
            KxReg("MainL", 0x8000, KxConst.GPR_OUTPUT, 0), KxReg("MainR", 0x8001, KxConst.GPR_OUTPUT, 0), KxReg("SendL", 0x8002, KxConst.GPR_OUTPUT, 0), KxReg("SendR", 0x8003, KxConst.GPR_OUTPUT, 0)),
        listOf(intArrayOf(0, 0x8000, C0, 0x4000, ONE), intArrayOf(0, 0x8000, 0x8000, 0x4002, C0),
            intArrayOf(0, 0x8001, C0, 0x4001, ONE), intArrayOf(0, 0x8001, 0x8001, 0x4003, C0),
            intArrayOf(0, 0x8002, C0, 0x4002, ONE), intArrayOf(0, 0x8003, C0, 0x4003, ONE)))
    /** 收尾：输入 L/R 写 KX_OUT(0/1) */
    private val epiMc = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("inL", 0x4000, KxConst.GPR_INPUT, 0), KxReg("inR", 0x4001, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, KX_OUT(0), C0, 0x4000, ONE), intArrayOf(0, KX_OUT(1), C0, 0x4001, ONE)))
    private val ac97Mc = KxMicrocode(KxBp.AC97_GUID, "AC97", 0, 0, "", "",
        listOf(KxReg("L", 0x8000, KxConst.GPR_OUTPUT, 0), KxReg("R", 0x8001, KxConst.GPR_OUTPUT, 0)),
        listOf(intArrayOf(0, 0x8000, C0, KX_IN(0), 0x204c), intArrayOf(0, 0x8001, C0, KX_IN(1), 0x204c)))
    private fun fxbusMc(): KxMicrocode = KxRack.fxbusMc(KxMicrocode(KxPlugins.FXBUS, "FXBus", 0, 0, "kxfxlib/da_fxbus.cpp", "",
        (0 until 4).map { KxReg("FXBus$it", 0x8000 + it, KxConst.GPR_OUTPUT, 0) }, listOf(intArrayOf(0xff, 0xff, 0xff, 0xff, 0xff))), setOf(0x8000, 0x8001))

    /** 机架：话筒直接进调音台 In1、FX 总线（物理 KX_FX 或 FXBus 输出）进 In2，调音台主输出 → 收尾 */
    private fun mixRack(mixMode: Int, viaFxBus: Boolean = false): KxRack {
        val slots = ArrayList<KxSlot>()
        if (viaFxBus) slots += KxSlot(9, KxPlugins.FXBUS, "FXBus", null, fxbusMc(), IntArray(0), 0, KxRack.OK, "", emptyMap())
        val fxL = if (viaFxBus) KxSrc(9, 0x8000) else KxSrc(-1, KX_FX(0)); val fxR = if (viaFxBus) KxSrc(9, 0x8001) else KxSrc(-1, KX_FX(1))
        slots += KxSlot(1, KxBp.MX6, "MX6", null, mixMc, IntArray(0), mixMode, KxRack.OK, "",
            mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x4002 to fxL, 0x4003 to fxR))
        slots += KxSlot(2, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(1, 0x8000), 0x4001 to KxSrc(1, 0x8001)))
        return KxRack("t", slots)
    }
    /** MACS 乘 0x7fffffff 每级向下取整少 1 LSB，按 ±8 LSB 比较 */
    private fun assertEquals(want: Pair<Int, Int>, got: Pair<Int, Int>) {
        org.junit.Assert.assertTrue("want $want got $got", kotlin.math.abs(want.first - got.first) <= 8 && kotlin.math.abs(want.second - got.second) <= 8)
    }
    private fun assertEquals(want: Int, got: Int) = org.junit.Assert.assertEquals(want.toLong(), got.toLong())
    private fun assertEquals(msg: String, want: Int, got: Int) = org.junit.Assert.assertEquals(msg, want.toLong(), got.toLong())
    private fun run(img: IntArray, mic: Int = MIC, aux: Int = AUX, eng: KxRefEngine = KxRefEngine(img)): Pair<Int, Int> {
        var o = 0L; repeat(3) { o = eng.step(mic, mic, aux, aux) }
        return (o shr 32).toInt() to o.toInt()
    }

    @Test fun mixerRunningUsesItsOwnRouting() {
        for (d in listOf(false, true)) assertEquals(MIC to MIC, run(mixRack(0).compile(d).image))
    }

    @Test fun mixerBypassSumsInputsToMain() {
        // 原生旧行为 j → j：In1 → Main、In2 → Send，伴奏到不了主输出；现在主输出 = 各输入按左右求和（两种伴奏走法都生效）
        for (d in listOf(false, true)) {
            val c = mixRack(1).compile(d)
            assertEquals(MIC + AUX to MIC + AUX, run(c.image))
            val ch = KxCheck.static(c.image, c.outName)!!
            assertTrue(ch.auxReach); assertTrue(ch.reach); assertEquals("影子程序不重复计读话筒", 1, ch.micReaders)
        }
    }

    @Test fun mixerMuteBlocksOnlyInRackWiring() {
        val w = mixRack(2).compile(false)
        assertEquals(0 to 0, run(w.image))
        val chk = KxCheck.static(w.image, w.outName)!!
        assertFalse(chk.auxReach); assertEquals(2, chk.auxBlockMode)
        assertEquals("挡路的是调音台（机架里第 0 个）", 0, w.instOfProg(chk.auxBlock))
        // 直通：静音的调音台只放 FX 总线那一路
        val d = mixRack(2).compile(true)
        assertEquals(AUX to AUX, run(d.image))
        assertTrue(KxCheck.static(d.image, d.outName)!!.auxReach)
    }

    @Test fun runtimeModeSwitchTogglesShadows() {
        val live = KxLive(mixRack(0), accDirect = true)
        val eng = KxRefEngine(live.compiled.image)
        assertEquals(MIC to MIC, run(live.compiled.image, eng = eng))
        eng.push(live.setMode(1, 1)); assertEquals(MIC + AUX to MIC + AUX, run(live.compiled.image, eng = eng))
        eng.push(live.setMode(1, 2)); assertEquals(AUX to AUX, run(live.compiled.image, eng = eng))
        eng.push(live.setMode(1, 0)); assertEquals(MIC to MIC, run(live.compiled.image, eng = eng))
        // 与按新模式整套编译的结果一致
        val again = KxLive(mixRack(2), accDirect = true)
        assertEquals(AUX to AUX, run(again.compiled.image))
    }

    @Test fun fxBusOutputsCarryFxBus() {
        // FXBus 运行：输出 = KX_FX（以前恒为 0）
        val a = mixRack(1, viaFxBus = true)
        assertEquals(MIC + AUX to MIC + AUX, run(a.compile(false).image))
        // FXBus 旁路：按机架连线 → 伴奏断；直通 → 照样送出
        a.slot(9)!!.mode = 1
        assertEquals(MIC to MIC, run(a.compile(false).image))
        val w = a.compile(false); val ch = KxCheck.static(w.image, w.outName)!!
        assertFalse(ch.auxReach); assertEquals("挡路的是 FXBus", 0, w.instOfProg(ch.auxBlock)); assertEquals(1, ch.auxBlockMode)
        assertEquals(MIC + AUX to MIC + AUX, run(a.compile(true).image))
        // 调音台静音 + 直通：FXBus 输出被追溯为 FX 总线
        a.slot(9)!!.mode = 0; a.slot(1)!!.mode = 2
        assertEquals(AUX to AUX, run(a.compile(true).image))
    }

    @Test fun ac97OffOnlyCutsMic() {
        // AC97 → 调音台 In1，FX 总线 → In2；AC97 关掉只断话筒那一路
        fun rack(acMode: Int, mixMode: Int) = KxRack("t", listOf(
            KxSlot(5, KxBp.AC97_GUID, "AC97", null, ac97Mc, IntArray(0), acMode, KxRack.APPROX, "", emptyMap()),
            KxSlot(1, KxBp.MX6, "MX6", null, mixMc, IntArray(0), mixMode, KxRack.OK, "",
                mapOf(0x4000 to KxSrc(5, 0x8000), 0x4001 to KxSrc(5, 0x8001), 0x4002 to KxSrc(-1, KX_FX(0)), 0x4003 to KxSrc(-1, KX_FX(1)))),
            KxSlot(2, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(1, 0x8000), 0x4001 to KxSrc(1, 0x8001)))))
        val half = MIC / 4   // AC97 乘 0x20000000（0.25）
        assertEquals(half + AUX to half + AUX, run(rack(0, 1).compile(true).image))
        assertEquals(AUX to AUX, run(rack(1, 1).compile(true).image))
        assertEquals(AUX to AUX, run(rack(2, 1).compile(false).image))
        assertTrue(KxCheck.static(rack(2, 1).compile(false).image, "")!!.auxReach)
    }

    @Test fun zeroGainMeansBlocked() {
        // 调音台运行、伴奏所在输入不送主输出（乘常量 0）：静态检查判不通，没有被关掉的插件挡路
        val c = mixRack(0).compile(false)
        val ch = KxCheck.static(c.image, c.outName)!!
        assertFalse(ch.auxReach); assertEquals(-1, ch.auxBlock); assertTrue(ch.reach)
        assertEquals("影子程序不算读伴奏的插件", 1, KxCompiler.auxReaders(mixRack(1).compile(true).image))
    }

    @Test fun activeRule() {
        assertTrue(KxBp.active(KxBp.ALL, KxBp.MIXER, 1, false)); assertFalse(KxBp.active(KxBp.ALL, KxBp.MIXER, 2, true))
        assertFalse(KxBp.active(KxBp.FX, KxBp.MIXER, 2, false)); assertTrue(KxBp.active(KxBp.FX, KxBp.MIXER, 2, true))
        assertFalse(KxBp.active(KxBp.FX, KxBp.MIXER, 1, true))   // 旁路已由 ALL 求和（含 FX）
        assertTrue(KxBp.active(KxBp.FX, KxBp.AC97, 1, true)); assertTrue(KxBp.active(KxBp.FX, KxBp.FXBUS, 2, true)); assertFalse(KxBp.active(KxBp.FX, KxBp.FXBUS, 0, true))
        assertEquals(KxBp.MIXER, KxBp.kind(KxBp.MIXER6)); assertEquals(KxBp.NONE, KxBp.kind("x"))
    }
}
