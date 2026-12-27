package com.taocrypt.micmask.inject

import com.taocrypt.micmask.CardExtra
import com.taocrypt.micmask.UserPreset
import com.taocrypt.micmask.kx.KxBackend
import com.taocrypt.micmask.kx.KxStage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * batch34 第三条：App 效果「作用范围」只人声 / 总线（FxPipe + FxChain 三段 + ConsoleMix.BusFx + 预设）。
 * 只人声 = 以前的样子（逐样本相同）；总线 = 清理类只处理人声、在混音前，音色与空间类 / 回荡 / JamesDSP / airwindows 作用在发送总线，输出级最后。
 */
class FxScopeTest {
    private val sr = 48000; private val hop = 480

    /** kX 没导入机架（App 效果这一支） */
    private object NoKx : KxBackend {
        override val available = true
        override fun create(img: IntArray) = 0x1000L
        override fun free(h: Long) {}
        override fun process(h: Long, buf: FloatArray, n: Int) {}
        override fun push(h: Long, cmds: IntArray) = 0
        override fun instr(h: Long) = 1L
    }
    private class Stages(val g: Float) : FxPipe.Stages {
        val jdspBufs = ArrayList<FloatArray>(); var aw = 0
        override fun jdsp(x: FloatArray, n: Int) { jdspBufs += x; if (g != 1f) for (i in 0 until n) x[i] *= g }
        override fun aw(x: FloatArray, n: Int, ceil: Float) { aw++ }
    }
    private class Rig(fx: FloatArray, bus: Boolean, withMon: Boolean = true, jdspGain: Float = 0.5f, mixExtra: (FloatArray) -> Unit = {}) {
        val fx = FxChain(48000); val fxMon = FxChain(48000, noRn = true); val console = ConsoleMix(48000); val kx = KxStage(NoKx); val st = Stages(jdspGain)
        val pipe = FxPipe(this.fx, console, kx, st, if (withMon) fxMon else null)
        init {
            this.fx.set(fx); fxMon.set(fx)
            val m = ConsoleMix.defaults()
            m[ConsoleMix.P_FX_SCOPE] = if (bus) 1f else 0f
            m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_SEND)] = 0f
            m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_MON)] = 0f
            mixExtra(m); console.set(m)
        }
        fun block(voice: FloatArray, acc: FloatArray? = null): Pair<FloatArray, FloatArray> {
            console.accPrepare(acc, acc != null, false, voice.size)
            val mon = FloatArray(voice.size)
            pipe.run(voice, voice.size, FloatArray(voice.size), false, mon)
            return voice to mon
        }
    }
    private fun sine(b: Int, f: Double, amp: Double) = FloatArray(hop) { i -> (amp * sin(2 * PI * f * (b * hop + i) / sr)).toFloat() }
    private fun rms(a: FloatArray): Double { var s = 0.0; for (v in a) s += v.toDouble() * v; return sqrt(s / a.size) }
    private fun peak(a: FloatArray): Float { var p = 0f; for (v in a) if (abs(v) > p) p = abs(v); return p }

    private val heavy = FxChain.neutral().also {
        it[FxChain.P_LOW] = 6f; it[FxChain.P_HIGH] = 4f; it[FxChain.P_EQ0 + 8] = 5f; it[FxChain.P_COMP] = 0.5f; it[FxChain.P_DRIVE] = 0.4f
        it[FxChain.P_REVERB] = 0.4f; it[FxChain.P_CHORUS] = 0.3f; it[FxChain.P_ECHO] = 0.3f; it[FxChain.P_TUBE] = 0.3f; it[FxChain.P_DES_AMT] = 0.5f
        it[FxChain.P_GATE] = -60f; it[FxChain.P_LOWCUT] = 120f; it[FxChain.P_AGC] = 1f; it[FxChain.P_OUT] = 3f
    }

    /** 默认只人声：与以前的链（FxChain.process → 回荡 → JamesDSP → airwindows → 调音台）逐样本相同，伴奏不经过效果 */
    @Test fun voiceScopeIsBitExactWithOldChain() {
        val r = Rig(heavy, bus = false)
        val ref = FxChain(48000).also { it.set(heavy) }; val refMix = ConsoleMix(48000)
        val m = ConsoleMix.defaults(); m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_SEND)] = 0f; m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_MON)] = 0f; refMix.set(m)
        for (b in 0 until 40) {
            val v = sine(b, 300.0, 0.3); val a = sine(b, 110.0, 0.2)
            val v2 = v.copyOf()
            val (send, mon) = r.block(v, a)
            refMix.accPrepare(a, true, false, hop)
            ref.process(v2, hop); refMix.echoStage(EchoRack.POS_FX, v2, hop); refMix.echoStage(EchoRack.POS_KX, v2, hop)
            for (i in 0 until hop) v2[i] *= 0.5f
            refMix.echoStage(EchoRack.POS_JDSP, v2, hop)
            val mon2 = FloatArray(hop); refMix.mix(v2, FloatArray(hop), false, mon2, hop)
            assertArrayEquals(v2, send, 0f); assertArrayEquals(mon2, mon, 0f)
        }
        assertFalse(r.pipe.busNow)
    }

    /** 效果全中性（JamesDSP 换成恒等）时两种作用范围的发送 / 耳返逐样本相同：伴奏对齐延迟、说话闪避、推子都不受影响 */
    @Test fun neutralFxBusEqualsVoice() {
        val extra: (FloatArray) -> Unit = { m -> m[ConsoleMix.P_DUCK] = 1f; m[ConsoleMix.P_ACC_TRIM] = 37f; m[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_FADER)] = -3f }
        val a = Rig(FxChain.neutral(), bus = false, jdspGain = 1f, mixExtra = extra); val b = Rig(FxChain.neutral(), bus = true, jdspGain = 1f, mixExtra = extra)
        a.console.targetDelay = 1234; b.console.targetDelay = 1234
        for (k in 0 until 60) {
            val v = if (k % 10 < 5) sine(k, 250.0, 0.4) else FloatArray(hop)
            val acc = sine(k, 90.0, 0.3)
            val (s1, m1) = a.block(v.copyOf(), acc)
            val (s2, m2) = b.block(v.copyOf(), acc)
            assertArrayEquals(s1, s2, 0f); assertArrayEquals(m1, m2, 0f)
            assertEquals(a.console.appliedDelay, b.console.appliedDelay)
        }
        assertTrue(b.pipe.busNow)
    }

    /** 总线：伴奏也过音色类（这里 15 段 EQ 1 kHz +5 dB 与三段高频），只人声时伴奏原样 */
    @Test fun busScopeColorsAccompaniment() {
        val eq = FxChain.neutral().also { it[FxChain.P_EQ0 + 8] = 12f; it[FxChain.P_HIGH] = 0f }
        val v = Rig(eq, bus = false); val b = Rig(eq, bus = true)
        var rv = 0.0; var rb = 0.0; var ra = 0.0
        for (k in 0 until 30) {
            val acc = sine(k, 1000.0, 0.1)
            val (s1, _) = v.block(FloatArray(hop), acc)
            val (s2, _) = b.block(FloatArray(hop), acc)
            if (k > 10) { rv += rms(s1); rb += rms(s2); ra += rms(acc) }
        }
        assertEquals(ra, rv, ra * 1e-3)                     // 只人声：伴奏不经过 App 效果（JamesDSP 假实现也只在人声上）
        assertTrue("总线：1 kHz +12 dB 后再 ×0.5 应明显变大 $rb vs $ra", rb > ra * 1.5)
    }

    /** 清理类永远只处理人声：低切 400 Hz 不切 100 Hz 的伴奏，但切人声 */
    @Test fun cleanupOnlyOnVoice() {
        val lc = FxChain.neutral().also { it[FxChain.P_LOWCUT] = 400f }
        val b = Rig(lc, bus = true); val bv = Rig(lc, bus = true)
        var accOut = 0.0; var voiceOut = 0.0; var want = 0.0
        for (k in 0 until 40) {
            val s = b.block(FloatArray(hop), sine(k, 100.0, 0.3)).first
            val s2 = bv.block(sine(k, 100.0, 0.3)).first
            if (k > 20) { accOut += rms(s); voiceOut += rms(s2); want += 0.3 / sqrt(2.0) * 0.5 }
        }
        assertEquals("伴奏 100 Hz 只过了总线上的假 JamesDSP ×0.5", want, accOut, want * 0.02)
        assertTrue("人声 100 Hz 被低切 $voiceOut vs $want", voiceOut < want * 0.2)
    }

    /** 输出级永远最后：+24 dB 输出增益 + 回荡「混音后」，发送峰值仍不超过限幅（软限幅渐近 1.0，限幅天花板 -1 dBFS） */
    @Test fun outputLimiterIsLast() {
        val loud = FxChain.neutral().also { it[FxChain.P_OUT] = 24f }
        val b = Rig(loud, bus = true) { m -> m[ConsoleMix.P_ECHO_ON] = 1f; m[ConsoleMix.P_ECHO_AMT] = 1f; m[ConsoleMix.P_ECHO_POS] = EchoRack.POS_BUS.toFloat() }
        var pk = 0f
        for (k in 0 until 80) { val (s, m) = b.block(sine(k, 200.0, 0.5), sine(k, 300.0, 0.5)); if (k > 5) pk = maxOf(pk, peak(s), peak(m)) }
        assertTrue("峰值 $pk", pk <= 1.0f)
    }

    /** JamesDSP / airwindows 只在发送总线上跑一份（耳返不跑），耳返由第二份 FxChain 处理音色类 */
    @Test fun nativeStagesOnSendOnlyMonitorGetsSecondChain() {
        val eq = FxChain.neutral().also { it[FxChain.P_EQ0 + 8] = 12f }
        val b = Rig(eq, bus = true)
        val noMon = Rig(eq, bus = true, withMon = false)
        var withEq = 0.0; var dry = 0.0
        for (k in 0 until 30) {
            val v = sine(k, 1000.0, 0.1)
            val buf = v.copyOf()
            val (_, mon) = b.block(buf)
            val (_, mon0) = noMon.block(v.copyOf())
            assertTrue(b.st.jdspBufs.last() === buf)        // JamesDSP 处理的是发送总线（就地）
            if (k > 10) { withEq += rms(mon); dry += rms(mon0) }
        }
        assertEquals(30, b.st.jdspBufs.size); assertEquals(30, b.st.aw)
        assertTrue("耳返有第二份音色类", withEq > dry * 2)
        assertEquals("没有第二份时耳返 = 清理后人声", 0.1 / sqrt(2.0) * 19, dry, 0.01)
    }

    /** 回荡：总线时人声位置的回荡改在发送总线上做，耳返另加一份（units[4]）；只人声时不变 */
    @Test fun echoUnitsFollowScope() {
        val r = EchoRack(48000, 4800)
        r.set(true, 0.5f, EchoRack.POS_JDSP, false, busScope = false)
        assertTrue(r.units[2].enabled); assertFalse(r.units[4].enabled)
        r.set(true, 0.5f, EchoRack.POS_JDSP, false, busScope = true)
        assertTrue(r.units[2].enabled); assertTrue(r.units[4].enabled); assertFalse(r.units[3].enabled)
        r.set(true, 0.5f, EchoRack.POS_BUS, false, busScope = true)
        assertTrue(r.units[3].enabled); assertFalse(r.units[4].enabled)
        r.set(false, 0.5f, EchoRack.POS_JDSP, true, busScope = true)
        assertFalse(r.units.any { it.enabled })
    }

    /** 15 段 EQ 超时旁路覆盖总线处理：发送那份的看门狗旁路后，耳返那份也不做 15 段 EQ */
    @Test fun eqGuardCoversMonitorCopy() {
        val eq = FxChain.neutral().also { it[FxChain.P_EQ0 + 8] = 12f }
        val b = Rig(eq, bus = true)
        repeat(5) { k -> b.block(sine(k, 1000.0, 0.1)) }
        // 人为让发送那份的 15 段 EQ 看门狗触发
        var n = 0
        while (!b.fx.guardEq.bypassed && n++ < 100000) b.fx.guardEq.feed(50_000_000L, 10_000_000L)
        assertTrue(b.fx.guardEq.bypassed)
        var mon = 0.0
        for (k in 5 until 40) { val (_, m) = b.block(sine(k, 1000.0, 0.1)); if (k > 20) mon += rms(m) }
        assertEquals(0.1 / sqrt(2.0) * 19, mon, 0.02)
    }

    /** 调音台参数：作用范围追加在末尾，旧 28 项补默认 = 只人声；套用预设 / 恢复默认时保留当前值（由预设的 card.fxScope 决定） */
    @Test fun consoleParamDefaultsAndKeep() {
        assertEquals(29, ConsoleMix.N)
        val old = FloatArray(28) { ConsoleMix.defaults()[it] }
        assertEquals(0f, ConsoleMix.pad(old)[ConsoleMix.P_FX_SCOPE], 0f)
        assertTrue(ConsoleMix.P_FX_SCOPE in ConsoleMix.KEEP_KEYS)
        val cur = ConsoleMix.defaults().also { it[ConsoleMix.P_FX_SCOPE] = 1f }
        assertEquals(1f, ConsoleMix.keepEcho(ConsoleMix.defaults(), cur)[ConsoleMix.P_FX_SCOPE], 0f)
        assertTrue(ConsoleMix.diag(cur).contains("作用范围=总线"))
    }

    /** 预设 / 分享码：总线时写 fxScope=1，只人声不写（旧码逐字节不变）；旧码缺省 = 只人声 */
    @Test fun presetRoundTrip() {
        val busP = UserPreset("t", 2, 0f, FxChain.neutral().toList(), CardExtra(fxScope = CardExtra.SCOPE_BUS))
        val back = UserPreset.fromShareCode(busP.toShareCode())!!
        assertEquals(CardExtra.SCOPE_BUS, back.card!!.fxScope)
        assertTrue(busP.toJson().contains("\"fxScope\":1"))
        val voiceP = busP.copy(card = CardExtra())
        assertFalse(voiceP.toJson().contains("fxScope"))
        assertEquals(CardExtra.SCOPE_VOICE, UserPreset.fromJson(voiceP.toJson()).card!!.fxScope)
        // 旧预设（没有 card / 没有键）
        val oldJson = """{"v":2,"name":"old","mode":2,"semis":0,"fx":[-80,20],"card":{"kxOn":false}}"""
        assertEquals(CardExtra.SCOPE_VOICE, UserPreset.fromJson(oldJson).card!!.fxScope)
        val junk = """{"v":2,"name":"old","mode":2,"semis":0,"fx":[-80,20],"card":{"fxScope":7}}"""
        assertEquals(CardExtra.SCOPE_VOICE, UserPreset.fromJson(junk).card!!.fxScope)
    }
}
