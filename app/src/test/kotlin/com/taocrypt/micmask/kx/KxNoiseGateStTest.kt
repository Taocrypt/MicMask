package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * batch36 E：ProFx「NoiseGateST」（GUID 825a404c，第三方闭源）用库里 Noise Gate 2Ts 的微码近似，参数按推断换算（换算表见 [KxPlugins.noiseGateSt]）。
 * 参考引擎跑：高于阈值的声音通过、低于阈值的被关掉、阈值与「阈值 + Delta」之间有迟滞。
 */
class KxNoiseGateStTest {
    private val lib: Map<String, KxMicrocode> by lazy { KxMicrocodeLib.parse(File("src/main/assets/kxfx/microcode.txt").readText()) }
    private val GUID = "825a404c-e821-4a69-8e55-a6b3dba6efef"
    private val C0 = 0x2040; private val ONE = 0x204f
    private val epiMc = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("inL", 0x4000, KxConst.GPR_INPUT, 0), KxReg("inR", 0x4001, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, KX_OUT(0), C0, 0x4000, ONE), intArrayOf(0, KX_OUT(1), C0, 0x4001, ONE)))

    private fun rack(params: IntArray): KxRack {
        val doc = KxFile.parseText("[pgm_1]\nguid=${GUID.uppercase()}\nname=NoiseGateST\nflag=3\n" + params.withIndex().joinToString("") { (k, v) -> "p$k=$v\n" } +
            "conn_4000=-1 0x2200\nconn_4001=-1 0x2201\n[microcode]\nmc_0=1\n")
        val r = KxRack.fromDoc("t", doc, lib)
        return KxRack("t", r.slots + KxSlot(99, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(1, 0x8000), 0x4001 to KxSrc(1, 0x8001))))
    }
    private val USER = intArrayOf(-545, -51, 300, 100, 100)

    @Test fun loadsAsApproxWithGate2TsMicrocode() {
        val r = rack(USER); val s = r.slot(1)!!
        assertEquals(KxRack.APPROX, s.status); assertEquals("NoiseGateST", s.label); assertEquals("", s.typeTag)
        val g = lib["7065d870-c198-4304-84ae-d9aecdbd857b"]!!
        assertEquals(g.code.size, s.mc.code.size); for (k in g.code.indices) assertArrayEquals(g.code[k], s.mc.code[k])
        assertEquals(5, s.paramDefs.size)
        assertNull("默认值只是推断，不提供「恢复插件默认值」", s.defaults)
        assertEquals(0, r.counts()[KxRack.SKIP])
    }

    /** 换算表：阈值 / 关门阈值按 0.1 dB，保持 / 启动 / 释放按毫秒换成每样本平滑系数 */
    @Test fun conversionTable() {
        val i = rack(USER).slot(1)!!.state()
        fun lv(db: Double) = (0x7fffffff * KxConst.dBtoG(db)).toLong().toInt()
        fun coef(ms: Double, div: Double) = KxConst.dbl(1 - exp(-1.0 / (ms / 1000.0 / div * 48000.0)))
        assertEquals(lv(-54.5), i.getReg(0x8003)); assertEquals(lv(-59.6), i.getReg(0x8004))
        assertEquals(coef(300.0, ln(10.0)), i.getReg(0x8002))
        assertEquals(coef(100.0, ln(100.0)), i.getReg(0x8006)); assertEquals(coef(100.0, ln(100.0)), i.getReg(0x8005))
        // 0 ms = 不平滑（系数 1）
        assertEquals(0x7fffffff, rack(intArrayOf(-545, -51, 0, 0, 0)).slot(1)!!.state().getReg(0x8002))
    }

    private fun block(e: KxRefEngine, peakDb: Double, sec: Double): Double {
        val amp = if (peakDb < -199) 0.0 else Math.pow(10.0, peakDb / 20)
        val n = (sec * 48000).toInt(); var s = 0.0; var si = 0.0
        for (k in 0 until n) {
            val x = amp * sin(2 * Math.PI * 440.0 * k / 48000); val m = (x * 2147483647.0).toInt()
            val o = e.step(m, m, 0, 0); val l = (o shr 32).toInt().toDouble(); s += l * l; si += m.toDouble() * m
        }
        return 10 * log10(maxOf(s, 1e-9) / maxOf(si, 1e-9))   // 输出相对输入的增益（dB）
    }

    @Test fun opensAboveClosesBelowWithHysteresis() {
        val img = rack(USER).compile().image
        // 高于阈值（峰值 −40 dBFS）：门开，增益约 0 dB
        val e = KxRefEngine(img)
        val open = block(e, -40.0, 0.5)
        assertTrue("门开 $open dB", abs(block(e, -40.0, 0.25)) < 0.5 && open > -3)
        // 降到阈值与关门阈值之间（峰值 −52 dBFS，检测电平约 −56 dB）：保持开
        block(e, -52.0, 0.3)
        assertTrue("迟滞内保持开", abs(block(e, -52.0, 0.25)) < 0.5)
        // 远低于关门阈值（峰值 −75 dBFS）：关
        block(e, -75.0, 1.0)
        assertTrue("门关", block(e, -75.0, 0.25) < -40)
        // 从关着开始，−52 dBFS 打不开门（低于开门阈值）
        val e2 = KxRefEngine(img)
        block(e2, -52.0, 0.5)
        assertTrue("迟滞内从关开始保持关", block(e2, -52.0, 0.25) < -40)
    }
}
