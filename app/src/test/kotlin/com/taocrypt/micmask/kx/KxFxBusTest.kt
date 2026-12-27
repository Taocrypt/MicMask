package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_FX
import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * batch34 追加（反馈「FX 总线不受控 / 内环漏反馈」）：FX 总线只接收调音台送来的伴奏 —— 物理 KX_FX(0/1) 每个样本由宿主写入
 * （有伴奏 = 调音台伴奏发送，否则 0），话筒、任何插件输出、旁路求和、直通都不得写入；插件对 KX_FX 的写入在编译期丢弃。
 * 用参考引擎（与原生 kx_engine.cpp 逐位一致）连续跑多块。
 */
class KxFxBusTest {
    private val C0 = 0x2040; private val ONE = 0x204f
    private val mixMc = KxMicrocode(KxBp.MX6, "MX6", 0, 0, "", "",
        listOf(KxReg("In1L", 0x4000, KxConst.GPR_INPUT, 0), KxReg("In1R", 0x4001, KxConst.GPR_INPUT, 0), KxReg("In2L", 0x4002, KxConst.GPR_INPUT, 0), KxReg("In2R", 0x4003, KxConst.GPR_INPUT, 0),
            KxReg("MainL", 0x8000, KxConst.GPR_OUTPUT, 0), KxReg("MainR", 0x8001, KxConst.GPR_OUTPUT, 0), KxReg("SendL", 0x8002, KxConst.GPR_OUTPUT, 0), KxReg("SendR", 0x8003, KxConst.GPR_OUTPUT, 0)),
        listOf(intArrayOf(0, 0x8000, C0, 0x4000, ONE), intArrayOf(0, 0x8000, 0x8000, 0x4002, ONE),
            intArrayOf(0, 0x8001, C0, 0x4001, ONE), intArrayOf(0, 0x8001, 0x8001, 0x4003, ONE),
            intArrayOf(0, 0x8002, C0, 0x4002, ONE), intArrayOf(0, 0x8003, C0, 0x4003, ONE)))
    private val epiMc = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("inL", 0x4000, KxConst.GPR_INPUT, 0), KxReg("inR", 0x4001, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, KX_OUT(0), C0, 0x4000, ONE), intArrayOf(0, KX_OUT(1), C0, 0x4001, ONE)))
    private val ac97Mc = KxMicrocode(KxBp.AC97_GUID, "AC97", 0, 0, "", "",
        listOf(KxReg("L", 0x8000, KxConst.GPR_OUTPUT, 0), KxReg("R", 0x8001, KxConst.GPR_OUTPUT, 0)),
        listOf(intArrayOf(0, 0x8000, C0, KX_IN(0), 0x204c), intArrayOf(0, 0x8001, C0, KX_IN(1), 0x204c)))
    private fun fxbusMc() = KxRack.fxbusMc(KxMicrocode(KxPlugins.FXBUS, "FXBus", 0, 0, "kxfxlib/da_fxbus.cpp", "",
        (0 until 4).map { KxReg("FXBus$it", 0x8000 + it, KxConst.GPR_OUTPUT, 0) }, listOf(intArrayOf(0xff, 0xff, 0xff, 0xff, 0xff))), setOf(0x8000, 0x8001, 0x8002))
    /** 会回写 FX 总线的插件（复现「内环」）：KX_FX(0) = 话筒 + 输入（接 FXBus 输出 0，形成 FX → FXBus → 本插件 → FX 的环）；KX_FX(2) = 输入 */
    private val leakMc = KxMicrocode("leak", "Leak", 0, 0, "", "", listOf(KxReg("in", 0x4000, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(KxConst.ACC3, KX_FX(0), C0, KX_IN(0), 0x4000), intArrayOf(KxConst.ACC3, KX_FX(2), C0, 0x4000, C0)))

    /** 机架：Leak（排最前）→ AC97 → FXBus → MX6（In1 = AC97、In2 = FXBus 0/1）→ 收尾 */
    private fun rack(mixMode: Int, leak: Boolean): KxRack {
        val s = ArrayList<KxSlot>()
        if (leak) s += KxSlot(7, "leak", "Leak", null, leakMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(9, 0x8000)))
        s += KxSlot(8, KxBp.AC97_GUID, "AC97", null, ac97Mc, IntArray(0), 0, KxRack.OK, "", emptyMap())
        s += KxSlot(9, KxPlugins.FXBUS, "FXBus", null, fxbusMc(), IntArray(0), 0, KxRack.OK, "", emptyMap())
        s += KxSlot(1, KxBp.MX6, "MX6", null, mixMc, IntArray(0), mixMode, KxRack.OK, "",
            mapOf(0x4000 to KxSrc(8, 0x8000), 0x4001 to KxSrc(8, 0x8001), 0x4002 to KxSrc(9, 0x8000), 0x4003 to KxSrc(9, 0x8001)))
        s += KxSlot(2, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(1, 0x8000), 0x4001 to KxSrc(1, 0x8001)))
        return KxRack("t", s)
    }

    /** 连续跑 [n] 个样本（话筒 = 伪随机、伴奏 = [aux]），每个样本后读 FX 总线（物理 KX_FX(0/1/2) 与 FXBus 三个输出）的最大绝对值 */
    private fun fxPeak(c: KxCompiled, n: Int, aux: (Int) -> Int, check: ((Int, IntArray) -> Unit)? = null): Long {
        val eng = KxRefEngine(c.image)
        val fb = c.progIndex(9)
        val regs = intArrayOf(c.slot(0, KX_FX(0), false), c.slot(0, KX_FX(1), false), c.slot(0, KX_FX(2), false),
            c.slot(fb, 0x8000, false), c.slot(fb, 0x8001, false), c.slot(fb, 0x8002, false))
        var rnd = 12345; var pk = 0L
        for (i in 0 until n) {
            rnd = rnd * 1103515245 + 12345
            val mic = ((rnd shr 4) and 0x0fffffff) - 0x08000000
            val a = aux(i)
            eng.step(mic, mic, a, a)
            val v = IntArray(regs.size) { eng.r[regs[it]] }
            check?.invoke(a, v)
            for (x in v) pk = maxOf(pk, kotlin.math.abs(x.toLong()))
        }
        return pk
    }

    @Test fun noAccompanimentFxBusStaysZeroWithMicSignal() {
        for (mode in 0..2) for (d in listOf(false, true)) for (leak in listOf(false, true)) {
            val c = rack(mode, leak).compile(d)
            assertEquals("mode=$mode 直通=$d 回写插件=$leak：无伴奏时 FX 总线应恒为 0", 0L, fxPeak(c, 4800, { 0 }))
        }
    }

    @Test fun withAccompanimentFxBusEqualsConsoleSend() {
        for (mode in 0..2) for (d in listOf(false, true)) for (leak in listOf(false, true)) {
            val c = rack(mode, leak).compile(d)
            fxPeak(c, 2000, { i -> ((i * 7919) % 0x2000000) - 0x1000000 }) { a, v ->
                assertEquals("KX_FX(0) = 调音台伴奏发送", a, v[0]); assertEquals(a, v[1]); assertEquals("KX_FX(2) 没有来源，恒 0", 0, v[2])
                assertEquals("FXBus 0 = 伴奏", a, v[3]); assertEquals(a, v[4])
                assertEquals(0, v[5])
            }
        }
    }

    @Test fun pluginWritesToFxBusAreDropped() {
        val c = rack(0, true).compile(false)
        val fx0 = c.slot(0, KX_FX(0), false)
        // 编译期：任何插件写 KX_FX(k) 的指令，结果寄存器都改成丢弃（S_SINK）
        assertEquals(KxCompiler.S_SINK, c.slot(c.progIndex(7), KX_FX(0), true))
        assertEquals(KxCompiler.S_SINK, c.slot(c.progIndex(7), KX_FX(5), true))
        assertTrue(fx0 >= KxCompiler.S_FIRST)
        // 话筒不进 FX：只有话筒时机架输出 = AC97 那一路（话筒 × 0x204c 系数），不会经 FX 回流叠加增长
        val eng = KxRefEngine(c.image)
        var last = 0L
        repeat(2000) { last = eng.step(0x01000000, 0x01000000, 0, 0) }
        val first = KxRefEngine(c.image).step(0x01000000, 0x01000000, 0, 0)
        assertEquals("输出不随时间增长（没有内环）", first, last)
    }
}
