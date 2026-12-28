package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch32 B（估计增益 ≤ -40 dB）/ C（读话筒、写所选输出的静态检查）/ D（逐插件日志） */
class KxCheckTest {
    private val C0 = 0x2040; private val ONE = 0x204f   // 常量 0、0x7fffffff
    /** 直通插件：输入 0x4000 → 输出 0x8000（MACS out = 0 + in × 1） */
    private val pass = KxMicrocode("p", "pass", 0, 0, "", "", listOf(KxReg("in", 0x4000, KxConst.GPR_INPUT, 0), KxReg("out", 0x8000, KxConst.GPR_OUTPUT, 0)),
        listOf(intArrayOf(0, 0x8000, C0, 0x4000, ONE)))
    /** 收尾插件：输入 0x4000 写物理输出 [o]/[o]+1 */
    private fun epi(o: Int) = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("in", 0x4000, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, o, C0, 0x4000, ONE), intArrayOf(0, o + 1, C0, 0x4000, ONE)))

    private fun rack(aSrc: KxSrc?, aMode: Int = 0, eOut: Int = KX_OUT(0), eSrc: KxSrc? = KxSrc(1, 0x8000)): KxRack {
        val a = KxSlot(1, "p", "A", null, pass, IntArray(0), aMode, KxRack.OK, "", if (aSrc == null) emptyMap() else mapOf(0x4000 to aSrc))
        val e = KxSlot(2, "e", "E", null, epi(eOut), IntArray(0), 0, KxRack.OK, "", if (eSrc == null) emptyMap() else mapOf(0x4000 to eSrc))
        return KxRack("t", listOf(a, e))
    }
    private fun check(r: KxRack): KxCheck.Static { val c = r.compile(); return KxCheck.static(c.image, c.outName)!! }

    @Test fun lowGainThreshold() {
        assertTrue(KxUi.Gain(-40.0, 0.0).low); assertTrue(KxUi.Gain(-120.0, 0.0).low)
        assertFalse(KxUi.Gain(-39.9, 0.0).low); assertFalse(KxUi.Gain(0.0, 0.0).low)
        assertFalse(KxUi.lowDb(Double.NaN))
        // 正常链路估计约 0 dB，不提示；话筒没接进来的机架估计 -120 dB → 提示
        val ok = KxUi.estimateGain(rack(KxSrc(-1, KX_IN(0))).compile().image, 0.3)
        assertTrue("${ok.db}", ok.db > -3 && !ok.low)
        val dead = KxUi.estimateGain(rack(KxSrc(-1, KX_IN(2))).compile().image, 0.3)
        assertTrue("${dead.db}", dead.low)
    }

    @Test fun healthyRack() {
        val c = check(rack(KxSrc(-1, KX_IN(0))))
        assertEquals(1, c.micReaders); assertTrue(c.outWritten); assertTrue(c.reach); assertFalse(c.problem)
        assertEquals("前置输出", c.outName)
        // 旁路的插件把话筒直通出去也算读
        val b = check(rack(KxSrc(-1, KX_IN(1)), aMode = 1))
        assertEquals(1, b.micReaders); assertTrue(b.reach)
    }

    @Test fun micNotRead() {
        val c = check(rack(KxSrc(-1, KX_IN(2))))            // 接在别的物理输入
        assertEquals(0, c.micReaders); assertTrue(c.noMic); assertTrue(c.outWritten); assertFalse(c.reach)
        val m = check(rack(KxSrc(-1, KX_IN(0)), aMode = 2))  // 读话筒的插件静音
        assertEquals(0, m.micReaders); assertEquals(1, m.mutedMicReaders); assertTrue(m.noMic); assertFalse(m.reach)
    }

    @Test fun outputNotWritten() {
        // 收尾插件写到可选输出以外（KX_OUT 0x20）：自动退回前置输出，但没有人写
        val c = check(rack(KxSrc(-1, KX_IN(0)), eOut = KX_OUT(0x20)))
        assertEquals(1, c.micReaders); assertTrue(c.noOut); assertEquals("前置输出", c.outName); assertFalse(c.reach)
        // 机架指定的输出（录音通道）没人写
        val r = rack(KxSrc(-1, KX_IN(0))); r.outSel = 2
        val s = check(r); assertTrue(s.noOut); assertEquals("录音通道", s.outName)
        // 自动时选中第一对有人写的：耳机输出
        val h = check(rack(KxSrc(-1, KX_IN(0)), eOut = KX_OUT(6)))
        assertFalse(h.noOut); assertEquals("耳机输出", h.outName); assertTrue(h.reach)
    }

    @Test fun brokenChainOnlyInReach() {
        // 读话筒、也写输出，但中间断了：两项静态检查都过（不提示），通路估计为不通（只进日志）
        val c = check(rack(KxSrc(-1, KX_IN(0)), eSrc = null))
        assertFalse(c.problem); assertFalse(c.reach)
    }

    @Test fun describeLines() {
        val r = rack(KxSrc(-1, KX_IN(0)), aMode = 2)
        val c = r.compile()
        val l = KxCheck.describe(r, c.outName, KxCheck.static(c.image, c.outName))
        assertEquals(3, l.size)
        assertTrue(l[0], l[0].contains("2 个插件") && l[0].contains("输出取自 前置输出（自动）") && l[0].contains("读话筒的插件 0 个（另有 1 个处于静音）") && l[0].contains("不通"))
        assertTrue(l[1], l[1].startsWith("kX 插件 1/2「A（pass）」已支持 静音 静音=是 推子为0=否 读 IN0 写 #2"))
        assertTrue(l[2], l[2].contains("读 #1 写 OUT0,OUT1"))
        // 限长
        val many = KxRack("m", (1..50).map { KxSlot(it, "p", "A", null, pass, IntArray(0), 0, KxRack.OK, "", emptyMap()) })
        val ml = KxCheck.describe(many, "前置输出", null)
        assertEquals(1 + KxCheck.MAX_LINES + 1, ml.size); assertTrue(ml.last().contains("其余 10 个"))
        assertTrue(ml.all { it.length <= KxCheck.MAX_LINE + 60 })
    }

    @Test fun invalidImage() { assertEquals(null, KxCheck.static(IntArray(3), "")) }
}
