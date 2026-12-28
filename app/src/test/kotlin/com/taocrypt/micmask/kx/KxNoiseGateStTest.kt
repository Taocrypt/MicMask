package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * batch37：ProFx「NoiseGateST」（GUID 825a404c，第三方闭源）改用专用门限微码（[KxGate]，Kotlin 生成），5 个参数一一对应。
 * 参考引擎（与原生逐位一致）用直流电平驱动：输出 / 输入 = 门的包络，开门 / 关门阈值、保持时长、启动 / 释放时间都按样本数核对。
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
    private fun lvl(db: Double) = (2147483647.0 * 10.0.pow(db / 20)).toInt()
    /** 直流 [db] dBFS 跑 [n] 个样本，返回每个样本的包络（左声道 输出 / 输入） */
    private fun env(e: KxRefEngine, db: Double, n: Int, r: Int? = null): DoubleArray { val m = lvl(db); return DoubleArray(n) { (e.step(m, r ?: m, 0, 0) shr 32).toInt().toDouble() / m } }

    @Test fun loadsAsApproxWithOwnMicrocode() {
        val r = rack(USER); val s = r.slot(1)!!
        assertEquals(KxRack.APPROX, s.status); assertEquals("NoiseGateST", s.label); assertEquals("", s.typeTag)
        assertEquals(KxGate.SOURCE, s.mc.source)
        val g = lib["7065d870-c198-4304-84ae-d9aecdbd857b"]!!
        assertFalse("不再借 Noise Gate 2Ts 微码", s.mc.code.size == g.code.size && s.mc.code.indices.all { s.mc.code[it].contentEquals(g.code[it]) })
        assertEquals(listOf("阈值", "关闭差值", "保持", "启动", "释放"), s.paramDefs.map { it.name })
        assertEquals(5, s.mc.controls.size)
        assertNull("默认值只是推断，不提供「恢复插件默认值」", s.defaults)
        assertEquals(0, r.counts()[KxRack.SKIP])
        assertTrue(s.note.contains("近似"))
    }

    /** 换算：阈值 / 关门阈值按 0.1 dB；保持 = 样本数 + 1；启动 / 释放 = 每样本步长（N 个样本走满）；0 ms = 一步到位 */
    @Test fun conversionTable() {
        val i = rack(USER).slot(1)!!.state()
        assertEquals(KxGate.level(-54.5), i.getReg(KxGate.THUP)); assertEquals(KxGate.level(-59.6), i.getReg(KxGate.THDN))
        assertEquals(300 * 48 + 1, i.getReg(KxGate.HOLD))
        assertEquals(KxGate.up(100), i.getReg(KxGate.UP)); assertEquals(-KxGate.up(100), i.getReg(KxGate.NDN))
        assertTrue(abs(KxGate.up(100).toLong() - 0x7fffffffL / 4800) <= 2)
        val z = rack(intArrayOf(-545, -51, 0, 0, 0)).slot(1)!!.state()
        assertEquals(1, z.getReg(KxGate.HOLD)); assertEquals(0x7fffffff, z.getReg(KxGate.UP)); assertEquals(-0x7fffffff, z.getReg(KxGate.NDN))
    }

    /** 开门阈值 −40 dB、关门阈值 −46 dB（Delta −6）：关着时 −39.5 开、−40.5 不开；开着时 −45.5 不关、−46.5 关（保持 10 ms 后） */
    @Test fun openAndCloseThresholds() {
        val p = intArrayOf(-400, -60, 10, 0, 0)
        val img = rack(p).compile().image
        run { val e = KxRefEngine(img); assertTrue(env(e, -40.5, 4800).all { it == 0.0 }) }
        run { val e = KxRefEngine(img); val x = env(e, -39.5, 4800); assertTrue("−39.5 dB 开门 ${x[0]}", x.all { abs(it - 1) < 1e-6 }) }
        run {
            val e = KxRefEngine(img); env(e, -30.0, 480)
            assertTrue("迟滞内（−45.5 dB）保持开", env(e, -45.5, 48000).all { abs(it - 1) < 1e-6 })
            val y = env(e, -46.5, 4800)
            val closeAt = y.indexOfFirst { it == 0.0 }
            assertEquals("低于关门阈值后过了保持时间（10 ms = 480 样本）才关", 480, closeAt)
            assertTrue(y.drop(closeAt).all { it == 0.0 })
            assertTrue("关着时 −45.5 dB 打不开", env(e, -45.5, 4800).all { it == 0.0 })
        }
    }

    /** 保持是真正的计数：最后一个过阈值的样本之后门再开整 300 ms（14400 样本），第 14401 个样本关 */
    @Test fun holdIsARealCounter() {
        for (h in intArrayOf(0, 50, 300, 1000)) {
            val e = KxRefEngine(rack(intArrayOf(-400, -60, h, 0, 0)).compile().image)
            env(e, -30.0, 2400)
            val y = env(e, -80.0, 48000 + 100)
            val open = y.indexOfFirst { it == 0.0 }
            assertEquals("保持 $h ms", h * 48, open)
            assertTrue("保持期间全开", y.take(open).all { abs(it - 1) < 1e-4 }); assertTrue(y.drop(open).all { it == 0.0 })
        }
        // 保持期间声音又回来：重新计时
        val e = KxRefEngine(rack(intArrayOf(-400, -60, 100, 0, 0)).compile().image)
        env(e, -30.0, 480); env(e, -80.0, 4000); env(e, -30.0, 1)
        assertEquals(4800, env(e, -80.0, 9600).indexOfFirst { it == 0.0 })
    }

    /** 启动 100 ms：从关着开始线性走满，50 ms 约一半、100 ms 到满；释放 200 ms：100 ms 约一半、200 ms 到 0（保持 0） */
    @Test fun attackAndReleaseTimes() {
        val e = KxRefEngine(rack(intArrayOf(-400, -60, 0, 100, 200)).compile().image)
        val a = env(e, -20.0, 9600)
        assertTrue("启动 50 ms：${a[2399]}", abs(a[2399] - 0.5) < 0.01)
        assertTrue("启动 99 ms 还没满：${a[4751]}", a[4751] < 0.995)
        assertTrue("启动 100 ms 到满：${a[4800]}", a[4800] > 0.9999)
        val full = a.indexOfFirst { it > 0.99999 }
        assertTrue("走满用 $full 样本", full in 4797..4801)
        val r = env(e, -80.0, 14400)
        assertTrue("释放第一个样本就开始降（保持 0）：${r[0]}", r[0] < 1.0)
        assertTrue("释放 100 ms：${r[4799]}", abs(r[4799] - 0.5) < 0.01)
        val zero = r.indexOfFirst { it == 0.0 }
        assertTrue("释放 200 ms 到 0：$zero", zero in 9597..9601)
        // 启动 / 释放 0 = 一步到位
        val e0 = KxRefEngine(rack(intArrayOf(-400, -60, 0, 0, 0)).compile().image)
        assertTrue(abs(env(e0, -20.0, 1)[0] - 1) < 1e-6); assertEquals(0.0, env(e0, -80.0, 1)[0], 0.0)
    }

    /** 立体声联动：只有左声道过阈值，右声道也跟着开 */
    @Test fun stereoLinked() {
        val e = KxRefEngine(rack(intArrayOf(-400, -60, 0, 0, 0)).compile().image)
        val m = lvl(-20.0); val q = lvl(-60.0)
        val o = e.step(m, q, 0, 0)
        assertEquals(q.toDouble(), o.toInt().toDouble(), 2.0)
    }

    /** 运行时改参数照常下发（SETREG）并生效：保持从 300 ms 改到 0 */
    @Test fun paramsAdjustableAtRuntime() {
        val r = rack(intArrayOf(-400, -60, 300, 0, 0))
        val live = KxLive(r); val e = KxRefEngine(live.compiled.image)
        val cmd = live.setParam(1, 2, 0)
        assertTrue(cmd.isNotEmpty()); assertEquals(KxEngineCmd.SETREG, cmd[0])
        e.push(cmd)
        env(e, -30.0, 480)
        assertEquals(0, env(e, -80.0, 480).indexOfFirst { it == 0.0 })
    }

    /** 用户机架的参数（阈值 −54.5 dB、Delta −5.1 dB、保持 300 ms）：正弦 −40 dBFS 通过、−75 dBFS 被关、阈值与关门阈值之间有迟滞 */
    @Test fun sineWithUserParams() {
        val img = rack(USER).compile().image
        val e = KxRefEngine(img)
        block(e, -40.0, 0.5)
        assertTrue("门开", abs(block(e, -40.0, 0.25)) < 0.1)
        block(e, -57.0, 0.5)
        assertTrue("迟滞内保持开", abs(block(e, -57.0, 0.25)) < 0.1)
        block(e, -75.0, 0.5)
        assertTrue("门关", block(e, -75.0, 0.25) < -60)
        val e2 = KxRefEngine(img)
        block(e2, -57.0, 0.5)
        assertTrue("从关开始，迟滞内打不开", block(e2, -57.0, 0.25) < -60)
    }

    private fun block(e: KxRefEngine, peakDb: Double, sec: Double): Double {
        val amp = 10.0.pow(peakDb / 20)
        val n = (sec * 48000).toInt(); var s = 0.0; var si = 0.0
        for (k in 0 until n) {
            val x = amp * sin(2 * Math.PI * 440.0 * k / 48000); val m = (x * 2147483647.0).toInt()
            val o = e.step(m, m, 0, 0); val l = (o shr 32).toInt().toDouble(); s += l * l; si += m.toDouble() * m
        }
        return 10 * log10(maxOf(s, 1e-9) / maxOf(si, 1e-9))
    }
}
