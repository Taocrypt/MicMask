package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.KX_FX
import com.taocrypt.micmask.kx.KxConst.KX_IN
import com.taocrypt.micmask.kx.KxConst.KX_OUT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * batch36 A：调音台（MX6 / Mixer 6）退出 batch35 硬件直通，回到 3.0.2-alpha.1 的真实微码 + 导入参数（推子 / 静音 / 发送生效、可调），
 * 运行方式固定为「运行」（导入为旁路 / 静音也按运行），batch33 的旁路求和影子不再生成；输入数不符的变体编成「主 / 录音 = 求和，发送 = 0」。
 * 反馈「聊天效果①.kx」在 test/b35 上无输入自激到满幅。仓库里不放用户的效果包内容，这里用手写的同结构机架（[CHAT]：同样的插件、连线与执行顺序，
 * 参数是自己定的；关键是调音台话筒那路发送 A / B 100% 送混响 / 延时、两者回流到调音台）用参考引擎（与原生逐位一致）验证不再自激。原件在沙箱另行实测（见 batch36 笔记）。
 */
class KxMixerFixedRunTest {
    private val lib: Map<String, KxMicrocode> by lazy { KxMicrocodeLib.parse(File("src/main/assets/kxfx/microcode.txt").readText()) }
    private val MIC = 0x01000000; private val AUX = 0x00100000
    private val C0 = 0x2040; private val ONE = 0x204f
    private val REVERB_R = "80100009-0adf-11d6-bfbc-d4f706e10c52"
    private val DELAY_OLD = "d54d398d-a8df-4ec0-8c64-e706e0a1c466"
    private val epiMc = KxMicrocode("e", "epilog", 0, 0, "", "", listOf(KxReg("inL", 0x4000, KxConst.GPR_INPUT, 0), KxReg("inR", 0x4001, KxConst.GPR_INPUT, 0)),
        listOf(intArrayOf(0, KX_OUT(0), C0, 0x4000, ONE), intArrayOf(0, KX_OUT(1), C0, 0x4001, ONE)))

    private fun slot(pgm: Int, guid: String, mode: Int, conns: Map<Int, KxSrc>, params: IntArray? = null, name: String? = null): KxSlot {
        val def = KxPlugins.def(guid, lib)!!; val mc = def.microcode(lib)!!
        val pv = params ?: IntArray(def.params.size) { def.params[it].def }
        return KxSlot(pgm, guid, name ?: def.kxName, def, mc, pv, mode, if (def.approx) KxRack.APPROX else KxRack.OK, def.note, conns)
    }
    private fun epi(from: Int, l: Int = 0x8000) = KxSlot(99, "e", "Epilog", null, epiMc, IntArray(0), 0, KxRack.OK, "", mapOf(0x4000 to KxSrc(from, l), 0x4001 to KxSrc(from, l + 1)))
    private fun run(img: IntArray, mic: Int = MIC, aux: Int = AUX, eng: KxRefEngine = KxRefEngine(img)): Pair<Int, Int> {
        var o = 0L; repeat(3) { o = eng.step(mic, mic, aux, aux) }
        return (o shr 32).toInt() to o.toInt()
    }
    private fun near(want: Int, got: Int, tol: Int = 64) = assertTrue("want $want got $got", kotlin.math.abs(want.toLong() - got) <= tol)

    /** MX6 参数：输入 k（0 起）电平 [lv]%，发送 A / B，通道开、主输出、录音 */
    private fun mx6(lv: IntArray, sa: IntArray = IntArray(6), sb: IntArray = IntArray(6), on: Boolean = true, main: Boolean = true, rec: Boolean = true): IntArray {
        val p = IntArray(38)
        for (k in 0 until 6) { p[k] = lv[k]; p[6 + k * 2] = sa[k]; p[7 + k * 2] = sb[k]; p[18 + k] = if (on) 1 else 0; p[24 + k] = if (rec) 1 else 0; p[30 + k] = if (main) 1 else 0 }
        return p
    }
    private val micIn1 = mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x4002 to KxSrc(-1, KX_FX(0)), 0x4003 to KxSrc(-1, KX_FX(1)))

    /** 推子生效：输入 1（话筒）100%、输入 2（伴奏）0% → 主输出只有话筒；导入为旁路 / 静音也按运行，结果相同；不是硬件直通、没有影子程序 */
    @Test fun mixerRunsRealMicrocodeWithImportedParamsInEveryImportedMode() {
        var first: Pair<Int, Int>? = null
        for (mode in 0..2) {
            val mx = slot(1, KxBp.MX6, mode, micIn1, mx6(intArrayOf(100, 0, 0, 0, 0, 0)))
            val c = KxRack("t", listOf(mx, epi(1))).compile(true)
            val (l, r) = run(c.image)
            assertTrue("话筒过去了 $l", l > MIC / 2); assertEquals(l, r)
            if (first == null) first = l to r else assertEquals(first, l to r)
            assertFalse(c.isHw(0)); assertTrue(c.shadowsOf(0).isEmpty())
            assertFalse(mx.hw); assertTrue(mx.fixedRun); assertEquals(0, mx.state().mode)
        }
        // 伴奏那路推到 100%：伴奏也进主输出（推子真的在起作用）
        val both = slot(1, KxBp.MX6, 0, micIn1, mx6(intArrayOf(100, 100, 0, 0, 0, 0)))
        val (l2, _) = run(KxRack("t", listOf(both, epi(1))).compile().image)
        near(first!!.first + AUX, l2, 256)
        // 全部推子 0：无声（batch35 时是满量求和）
        val zero = slot(1, KxBp.MX6, 0, micIn1, mx6(IntArray(6)))
        assertEquals(0 to 0, run(KxRack("t", listOf(zero, epi(1))).compile().image))
        // 主输出开关关：主输出无声；录音口照常
        val noMain = slot(1, KxBp.MX6, 0, micIn1, mx6(intArrayOf(100, 0, 0, 0, 0, 0), main = false))
        assertEquals(0 to 0, run(KxRack("t", listOf(noMain, epi(1))).compile().image))
        assertTrue(run(KxRack("t", listOf(noMain, epi(1, 0x8002))).compile().image).first > MIC / 2)
    }

    /** Mixer 6（按 MX6 推断的第三方调音台）：输入推子 −48 dB 视为关 → 无声；0 dB → 有声。导入为静音也按运行 */
    @Test fun mixer6FadersWork() {
        fun p(f0: Int) = IntArray(64).also { it[0] = f0; for (k in 1..5) it[k] = -480; it[6] = 0; it[7] = 0; for (k in 20 until 38) it[k] = 1 }
        val loud = slot(1, KxBp.MIXER6, 2, micIn1, p(0))
        assertTrue(run(KxRack("t", listOf(loud, epi(1))).compile().image).first > MIC / 2)
        val off = slot(1, KxBp.MIXER6, 2, micIn1, p(-480))
        assertEquals(0 to 0, run(KxRack("t", listOf(off, epi(1))).compile().image))
    }

    /** 运行时：参数照常下发并生效；运行方式变化不下发、不改 slot.mode；参数可见、可固定、有插件默认值 */
    @Test fun modeFixedParamsAdjustable() {
        val mx = slot(1, KxBp.MX6, 1, micIn1, mx6(intArrayOf(100, 0, 0, 0, 0, 0)))
        val live = KxLive(KxRack("t", listOf(mx, epi(1))), accDirect = true)
        val eng = KxRefEngine(live.compiled.image)
        val before = run(live.compiled.image, eng = eng)
        assertTrue(before.first > MIC / 2)
        assertEquals(0, live.setMode(1, 2).size); assertEquals(0, live.setMode(1, 0).size); assertEquals(1, mx.mode)
        val cmd = live.setParam(1, 0, 0)
        assertTrue("推子变化要下发命令", cmd.isNotEmpty())
        eng.push(cmd)
        assertEquals(0 to 0, run(live.compiled.image, eng = eng))
        assertTrue(mx.paramDefs.isNotEmpty()); assertTrue(KxPins.pinnable(mx, 0)); assertNotNull(mx.defaults)
        assertEquals(null, mx.hwNote)
    }

    /**
     * 发送经混响 / 延时回流到调音台：话筒进输入 1（发送 A / B 100%），发送 A → Reverb R → 输入 2，发送 B → Delay Old → 输入 3（回流两路发送 0）。
     * 机架内电平的白噪声（±0.025 满幅，约 −37 dBFS RMS，相当于 −20 dBFS 的话筒经 AC97 ×0.25 之后）0.5 s 后静音，静音满 1 s 后的 0.1 s 低于 −90 dB
     * （batch35 发送满量时这类机架无输入也满幅自激）。混响衰减取最短、干声关、湿声衰减 50，延时反馈 0：只看回路会不会自己维持，不测效果本身的尾巴长度。
     */
    @Test fun sendReturnLoopDecays() {
        val conns = mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)),
            0x4002 to KxSrc(2, 0x8000), 0x4003 to KxSrc(2, 0x8001), 0x4004 to KxSrc(3, 0x8000), 0x4005 to KxSrc(3, 0x8000))
        for (mode in 0..2) {
            val mx = slot(1, KxBp.MX6, mode, conns, mx6(intArrayOf(100, 100, 100, 0, 0, 0), sa = intArrayOf(100, 0, 0, 0, 0, 0), sb = intArrayOf(100, 0, 0, 0, 0, 0)))
            val rdef = KxPlugins.def(REVERB_R, lib)!!
            val rp = IntArray(rdef.params.size) { rdef.params[it].def }.also { it[2] = 0; it[5] = 50; it[15] = 14 }
            val rv = slot(2, REVERB_R, 0, mapOf(0x4000 to KxSrc(1, 0x8004), 0x4001 to KxSrc(1, 0x8005)), rp)
            val dl = slot(3, DELAY_OLD, 0, mapOf(0x4000 to KxSrc(1, 0x8007)), intArrayOf(0x7fffffff, 0, 0x1c20000))
            val r = KxRack("t", listOf(rv, dl, mx, epi(1)))
            val tail = tailDb(r.compile().image, 0.5, 1.0)
            assertTrue("导入方式 $mode：静音 1 s 后 $tail dB", tail < -90)
        }
    }

    /**
     * 手写的「聊天效果①」同结构机架：话筒 → AC97 → 高通 → 扩展 → 压缩 →（干声：NoiseGateST → 音色 → GainX → gain → 调音台 3）＋（变声：Pitch → 音色 → GainX → 调音台 4）；
     * 调音台（Mixer 6）发送 A → Reverb R → 调音台 5，发送 B → Delay Old → 调音台 6；两个 Src 进调音台 1 / 2；主输出 → gainHQ → k1lt 第 1..5 对，录音 → k1lt 第 7 对（→ 前置）。
     */
    private val CHAT = """
        ; 手写测试样本（结构仿反馈机架，参数自定）
        [General]
        device_0=Test 10k1
        [pgm_1]
        guid=fc2acf07-5b4b-4c80-a157-1e6fd59909b6
        name=输出
        flag=3
        p0=0
        p1=4
        p2=2
        p3=3
        p4=1
        p5=5
        p6=6
        p7=0
        conn_4000=4 0x8000
        conn_4001=4 0x8001
        conn_4002=4 0x8000
        conn_4003=4 0x8001
        conn_4008=4 0x8000
        conn_4009=4 0x8001
        conn_400a=-1 0x2040
        conn_400b=-1 0x2040
        conn_400c=3 0x8002
        conn_400d=3 0x8003
        [pgm_2]
        guid=141a09a2-3d0b-11d6-a4c7-8fae6d701847
        name=扩展
        flag=3
        conn_4000=6 0x8000
        conn_4001=6 0x8001
        [pgm_3]
        guid=f02fc662-a8b0-45fa-bde5-459c23549314
        name=调音台
        flag=0x40000003
        p0=0
        p1=-100
        p2=0
        p3=0
        p4=-200
        p5=0
        p6=-30
        p7=0
        p10=100
        p14=100
        p16=100
        p17=50
        p20=1
        p21=1
        p22=1
        p23=0
        p24=1
        p25=0
        p26=0
        p27=0
        p28=1
        p29=1
        p30=1
        p31=1
        p32=1
        p33=1
        p34=1
        p35=1
        p36=1
        p37=1
        conn_4000=9 0x8000
        conn_4001=9 0x8001
        conn_4002=19 0x8000
        conn_4003=19 0x8001
        conn_4004=7 0x8000
        conn_4005=7 0x8001
        conn_4006=15 0x8000
        conn_4007=15 0x8001
        conn_4008=18 0x8000
        conn_4009=18 0x8001
        conn_400a=17 0x8000
        conn_400b=17 0x8000
        [pgm_4]
        guid=d7e58d27-eb7f-4cde-84fc-a4a238fc1025
        name=监听
        flag=3
        conn_4000=3 0x8000
        conn_4001=3 0x8001
        [pgm_5]
        guid=441a09a7-3d0b-11d6-a4c7-8fae6d701845
        name=变调
        flag=3
        conn_4000=11 0x8000
        conn_4001=11 0x8001
        [pgm_6]
        guid=b9c879c8-e95e-4463-a470-41348f475d59
        name=高通
        flag=3
        conn_4000=14 0x8000
        conn_4001=14 0x8001
        [pgm_7]
        guid=79b68b0b-cd7e-4856-ba97-31189a6ae8e9
        name=干声
        flag=3
        p0=0x40000000
        conn_4000=12 0x8000
        conn_4001=12 0x8001
        [pgm_8]
        guid=80100004-0adf-11d6-bfbc-d4f706e10c52
        name=变声音色
        flag=3
        conn_4000=5 0x8000
        conn_4001=5 0x8001
        [pgm_9]
        guid=6e302861-0df9-4b21-b91a-6631220da97d
        name=源一
        flag=3
        p0=6
        [pgm_10]
        guid=80100004-0adf-11d6-bfbc-d4f706e10c52
        name=干声音色
        flag=3
        conn_4000=16 0x8000
        conn_4001=16 0x8001
        [pgm_11]
        guid=441a09a2-3d0b-11d6-a4c7-8fae6d701845
        name=压缩
        flag=3
        conn_4000=2 0x8000
        conn_4001=2 0x8001
        [pgm_12]
        guid=e063bf42-054c-4485-b11d-68bca792aea8
        name=增益一
        flag=3
        conn_4000=10 0x8000
        conn_4001=10 0x8001
        [pgm_14]
        guid=9a35a629-3467-4fbe-bab9-99fa62fc2a73
        name=话筒
        flag=3
        [pgm_15]
        guid=e063bf42-054c-4485-b11d-68bca792aea8
        name=增益二
        flag=3
        conn_4000=8 0x8000
        conn_4001=8 0x8001
        [pgm_16]
        guid=825a404c-e821-4a69-8e55-a6b3dba6efef
        name=噪声门
        flag=3
        p0=-500
        p1=-50
        p2=300
        p3=100
        p4=100
        conn_4000=11 0x8000
        conn_4001=11 0x8001
        [pgm_17]
        guid=d54d398d-a8df-4ec0-8c64-e706e0a1c466
        name=延时
        flag=3
        conn_4000=3 0x8007
        [pgm_18]
        guid=80100009-0adf-11d6-bfbc-d4f706e10c52
        name=混响
        flag=3
        conn_4000=3 0x8004
        conn_4001=3 0x8005
        [pgm_19]
        guid=6e302861-0df9-4b21-b91a-6631220da97d
        name=源二
        flag=3
        p0=8
        [microcode]
        mc_0=18
        mc_1=17
        mc_2=15
        mc_3=5
        mc_4=16
        mc_5=11
        mc_6=7
        mc_7=3
        mc_8=19
        mc_9=4
        mc_10=9
        mc_11=10
        mc_12=1
        mc_13=14
        mc_14=2
        mc_15=6
        mc_16=8
        mc_17=12
    """.trimIndent()

    /** 同结构机架：纯静音输入全程低于 −90 dB（不自激）；说话 1 s 停下后 1.5 s 低于 −90 dB；说话时不顶到满幅 */
    @Test fun chatLikeRackDoesNotSelfOscillate() {
        val rack = KxRack.fromDoc("chat", KxFile.parseText(CHAT), lib)
        assertEquals("跳过 0（NoiseGateST 近似）", 0, rack.counts()[KxRack.SKIP])
        val mixer = rack.slots.first { it.guid == KxBp.MIXER6 }
        assertTrue(mixer.fixedRun); assertFalse(mixer.hw)
        val img = rack.compile().image
        val e0 = KxRefEngine(img); var worst = -999.0
        repeat(8) { worst = maxOf(worst, block(e0, 0.0, 0.25)) }
        assertTrue("纯静音输入 $worst dB", worst < -90)
        val e = KxRefEngine(img); var talk = 0.0
        repeat(4) { talk = block(e, 0.1, 0.25) }
        assertTrue("说话时 $talk dB", talk > -40 && talk < -1)
        repeat(6) { block(e, 0.0, 0.25) }
        val after = block(e, 0.0, 0.25)
        assertTrue("停声 1.5 s 后 $after dB", after < -90)
    }

    /** 输入数不符的 MX6 变体：主 / 录音 = 各输入求和，发送 A / B = 0；不可调（参数不显示），界面说明是变体说明 */
    @Test fun variantSumsMainAndRecordButSendsAreSilent() {
        val conns = mapOf(0x4000 to KxSrc(-1, KX_IN(0)), 0x4001 to KxSrc(-1, KX_IN(1)), 0x400e to KxSrc(-1, KX_FX(0)), 0x400f to KxSrc(-1, KX_FX(1)))
        val v = KxSlot(1, KxBp.MX6, "16 路", KxPlugins.def(KxBp.MX6, lib), KxPlugins.def(KxBp.MX6, lib)!!.microcode(lib)!!, IntArray(84), 1, KxRack.APPROX, KxRack.VARIANT_NOTE, conns)
        for (out in listOf(0x8000, 0x8002)) run(KxRack("t", listOf(v, epi(1, out))).compile().image).let { (a, b) -> near(MIC + AUX, a, 2); near(MIC + AUX, b, 2) }
        for (out in listOf(0x8004, 0x8006)) assertEquals(0 to 0, run(KxRack("t", listOf(v, epi(1, out))).compile().image))
        assertTrue(v.hw); assertEquals(KxHw.MIX_VARIANT_NOTE, v.hwNote); assertTrue(v.paramDefs.isEmpty())
        val live = KxLive(KxRack("t", listOf(v, epi(1))))
        assertEquals(0, live.setParam(1, 0, 50).size)
    }

    // —— 工具：参考引擎跑一段，返回最后 [sec] 秒的 RMS（dBFS，左声道） ——
    private fun block(e: KxRefEngine, amp: Double, sec: Double): Double {
        val n = (sec * 48000).toInt(); var s = 0.0
        for (i in 0 until n) {
            val m = (amp * 2147483647.0 * sin(2 * Math.PI * 440.0 * i / 48000)).toInt()
            val o = e.step(m, m, 0, 0); val l = (o shr 32).toInt().toDouble(); s += l * l
        }
        val rms = sqrt(s / n) / 2147483647.0
        return if (rms <= 0) -200.0 else 20 * log10(rms)
    }
    /** 白噪声（±0.025 满幅）[on] 秒后静音，返回静音满 [off] 秒之后 0.1 s 的 RMS dB */
    private fun tailDb(img: IntArray, on: Double, off: Double): Double {
        val e = KxRefEngine(img); val rnd = java.util.Random(3)
        repeat((on * 48000).toInt()) { val m = ((rnd.nextDouble() - 0.5) * 0.05 * 2147483647.0).toInt(); e.step(m, m, 0, 0) }
        repeat((off * 48000).toInt()) { e.step(0, 0, 0, 0) }
        return block(e, 0.0, 0.1)
    }
}
