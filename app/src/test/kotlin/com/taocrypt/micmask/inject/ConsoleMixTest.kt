package com.taocrypt.micmask.inject

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** test13：调音台混音增益 / 静音、伴奏延迟对齐、默认参数与 test12 逐样本一致 */
class ConsoleMixTest {
    private val sr = 48000
    private val hop = sr / 100

    private fun legacy(voice: FloatArray, sfx: FloatArray?): FloatArray {
        // test12 的 mixSfx：buf + a·g，软限幅
        val out = voice.copyOf()
        if (sfx != null) for (i in out.indices) out[i] = ConsoleMix.soft(out[i] + sfx[i])
        return out
    }

    private fun tone(n: Int, f: Double, a: Float, ph: Int = 0) = FloatArray(n) { i -> (a * sin(2 * PI * f * (i + ph) / sr)).toFloat() }

    @Test fun defaultsBitExact() {
        val c = ConsoleMix(sr)
        val mon = FloatArray(hop); val sfx = FloatArray(hop)
        for (b in 0 until 20) {
            val v = tone(hop, 220.0, 0.7f, b * hop)
            val s = tone(hop, 880.0, 0.5f, b * hop)
            val withSfx = b % 2 == 0
            val want = legacy(v, if (withSfx) s else null)
            System.arraycopy(s, 0, sfx, 0, hop)
            c.accPrepare(null, false, false, hop)
            val buf = v.copyOf()
            c.mix(buf, sfx, withSfx, mon, hop)
            assertArrayEquals("发送 = test12（块 $b）", want, buf, 0f)
            assertArrayEquals("test20：音效默认送耳返 0 dB → 耳返 = 发送", want, mon, 0f)
        }
    }

    @Test fun gainsAndMute() {
        val c = ConsoleMix(sr)
        val p = ConsoleMix.defaults()
        p[ConsoleMix.idx(ConsoleMix.CH_VOICE, ConsoleMix.O_FADER)] = -6f
        p[ConsoleMix.idx(ConsoleMix.CH_VOICE, ConsoleMix.O_MON)] = ConsoleMix.OFF_DB    // 耳返里不要人声
        p[ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MUTE)] = 1f
        p[ConsoleMix.P_SEND_MASTER] = -6f
        c.set(p)
        val mon = FloatArray(hop); val sfx = FloatArray(hop) { 0.3f }
        var buf = FloatArray(hop)
        // 第一块参数从默认走到新值（块内渐变），第二块起稳定
        repeat(3) { buf = FloatArray(hop) { 0.4f }; c.accPrepare(null, false, false, hop); c.mix(buf, sfx, true, mon, hop) }
        val g = ConsoleMix.gain(-6f) * ConsoleMix.gain(-6f)
        for (i in 0 until hop) { assertEquals(0.4f * g, buf[i], 1e-5f); assertEquals(0f, mon[i], 1e-7f) }
        assertEquals(0.5012f, ConsoleMix.gain(-6f), 1e-3f)
        assertEquals(0f, ConsoleMix.gain(ConsoleMix.OFF_DB), 0f)
        assertEquals(1f, ConsoleMix.gain(0f), 0f)
    }

    /** 已知链路延迟 D：人声 = 伴奏延后 D（模拟「跟着耳返唱 + 人声链路延迟」），发送总线里伴奏与人声的冲激落在同一处（误差 ≤ 1 块，这里应为 0） */
    @Test fun delayAlignment() {
        for (d in intArrayOf(0, 1, 479, 480, 4321, 24000, 60000)) {
            val c = ConsoleMix(sr)
            val p = ConsoleMix.defaults()
            p[ConsoleMix.idx(ConsoleMix.CH_VOICE, ConsoleMix.O_SEND)] = ConsoleMix.OFF_DB   // 先只看伴奏
            c.set(p)
            c.targetDelay = d
            val t0 = 1000
            val total = t0 + d + 3 * hop
            val blocks = (total + hop - 1) / hop
            var hitAcc = -1
            val mon = FloatArray(hop); val sfx = FloatArray(hop)
            var monHit = -1
            for (b in 0 until blocks) {
                val acc = FloatArray(hop) { i -> if (b * hop + i == t0) 0.5f else 0f }
                c.accPrepare(acc, true, false, hop)
                val buf = FloatArray(hop)
                c.mix(buf, sfx, false, mon, hop)
                for (i in 0 until hop) { if (abs(buf[i]) > 0.1f && hitAcc < 0) hitAcc = b * hop + i; if (abs(mon[i]) > 0.1f && monHit < 0) monHit = b * hop + i }
            }
            val voiceAt = t0 + d   // 人声里同一拍子的位置
            assertTrue("D=$d：发送伴奏 $hitAcc vs 人声 $voiceAt", abs(hitAcc - voiceAt) <= hop)
            assertEquals("D=$d：样本级对齐", voiceAt, hitAcc)
            assertEquals("耳返里伴奏不延后", t0, monHit)
        }
    }

    /** 延迟变化时交叉淡化，不出现大跳变；稳定后对齐到新延迟 */
    @Test fun delayChangeSmooth() {
        val c = ConsoleMix(sr)
        c.targetDelay = 4800
        val mon = FloatArray(hop); val sfx = FloatArray(hop)
        var ph = 0
        var prev = 0f; var maxJump = 0f
        for (b in 0 until 200) {
            if (b == 100) c.targetDelay = 5000
            val acc = FloatArray(hop) { i -> (0.5 * sin(2 * PI * 100.0 * (ph + i) / sr)).toFloat() }; ph += hop
            c.accPrepare(acc, true, false, hop)
            val buf = FloatArray(hop)
            c.mix(buf, sfx, false, mon, hop)
            if (b > 20) for (i in 0 until hop) { maxJump = maxOf(maxJump, abs(buf[i] - prev)); prev = buf[i] } else prev = buf[hop - 1]
        }
        assertEquals(5000, c.appliedDelay)
        assertTrue("最大单样本跳变 $maxJump", maxJump < 0.05f)
    }

    @Test fun captureNotInMonitorByDefault() {
        val c = ConsoleMix(sr)
        val mon = FloatArray(hop); val sfx = FloatArray(hop)
        val acc = FloatArray(hop) { 0.25f }
        repeat(2) { c.accPrepare(acc, true, true, hop); c.mix(FloatArray(hop), sfx, false, mon, hop) }
        assertTrue(mon.all { it == 0f })
        c.capMonForce = true
        repeat(2) { c.accPrepare(acc, true, true, hop); c.mix(FloatArray(hop), sfx, false, mon, hop) }
        assertTrue(mon.all { abs(it - 0.25f) < 1e-5f })
    }

    @Test fun padAndDefault() {
        assertTrue(ConsoleMix.isDefault(FloatArray(0)))
        assertEquals(ConsoleMix.N, ConsoleMix.pad(floatArrayOf(1f)).size)
        assertEquals(0f, ConsoleMix.defaults()[ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MON)], 0f)   // test20 起 0 dB
        // test20：音效耳返增益 = 静音 ? 0 : 推子 × 送耳返 × 耳返总推子
        val d = ConsoleMix.defaults()
        assertEquals(1f, ConsoleMix.SfxMon.gain(d), 0f)
        assertEquals(0f, ConsoleMix.SfxMon.gain(d.copyOf().also { it[ConsoleMix.P_MON_MASTER] = ConsoleMix.OFF_DB }), 0f)
        assertEquals(0f, ConsoleMix.SfxMon.gain(d.copyOf().also { it[ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MON)] = ConsoleMix.OFF_DB }), 0f)
        assertEquals(0f, ConsoleMix.SfxMon.gain(d.copyOf().also { it[ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MUTE)] = 1f }), 0f)
        assertEquals(0.5f, ConsoleMix.SfxMon.gain(d.copyOf().also { it[ConsoleMix.P_MON_MASTER] = -6.0206f }), 1e-4f)
    }

    /** 总线静音：发送静音 → 发送输出全 0（注入照常，只是静音），耳返不受影响；第一块线性淡出、取消后一块淡入回原电平；旧数据（23 项）补 0 = 不静音 */
    @Test fun busMute() {
        val c = ConsoleMix(sr)
        val p = ConsoleMix.defaults()
        p[ConsoleMix.P_SEND_MASTER] = -6f
        c.set(p)
        val mon = FloatArray(hop); val sfx = FloatArray(hop)
        fun run(): FloatArray { val b = FloatArray(hop) { 0.4f }; c.accPrepare(null, false, false, hop); c.mix(b, sfx, false, mon, hop); return b }
        repeat(2) { run() }
        val g = 0.4f * ConsoleMix.gain(-6f)
        run().forEach { assertEquals(g, it, 1e-6f) }
        c.set(p.copyOf().also { it[ConsoleMix.P_SEND_MUTE] = 1f })
        val fade = run()
        assertEquals(g * (1f - 1f / hop), fade[0], 1e-5f); assertEquals(0f, fade[hop - 1], 1e-7f)
        for (i in 1 until hop) assertTrue("淡出单调", fade[i] <= fade[i - 1] + 1e-7f)
        mon.forEach { assertEquals(0.4f, it, 1e-6f) }                     // 耳返不受影响
        run().forEach { assertEquals(0f, it, 0f) }
        c.set(p.copyOf().also { it[ConsoleMix.P_MON_MUTE] = 1f })     // 取消发送静音、改静耳返
        val back = run(); assertEquals(g, back[hop - 1], 1e-6f); assertEquals(g / hop, back[0], 1e-5f)
        assertEquals(0f, mon[hop - 1], 1e-7f)
        run().forEach { assertEquals(g, it, 1e-6f) }; mon.forEach { assertEquals(0f, it, 0f) }
        // 旧数据只有 23 项：两个静音补默认 0
        val old = ConsoleMix.pad(FloatArray(23) { ConsoleMix.defaults()[it] })
        assertEquals(0f, old[ConsoleMix.P_SEND_MUTE], 0f); assertEquals(0f, old[ConsoleMix.P_MON_MUTE], 0f)
        assertEquals(0f, ConsoleMix.SfxMon.gain(ConsoleMix.defaults().also { it[ConsoleMix.P_MON_MUTE] = 1f }), 0f)
    }

    @Test fun accPlayerLoopSeekPause() {
        val n = 2000
        val bb = java.nio.ByteBuffer.allocate(n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) bb.putShort((i % 100 * 100).toShort())
        bb.flip()
        val pl = AccPlayer(sr)
        pl.load(bb.asShortBuffer())
        val dst = FloatArray(hop)
        assertTrue(!pl.read(dst, hop))       // 没按播放
        pl.play()
        assertTrue(pl.read(dst, hop))
        assertEquals(hop, pl.position)
        pl.looping = true
        repeat(10) { pl.read(dst, hop) }
        assertTrue(pl.position < n)           // 循环回绕
        pl.seek(100)
        repeat(3) { pl.read(dst, hop) }       // 渐出 → 跳转 → 渐入
        pl.pause()
        repeat(3) { pl.read(dst, hop) }
        assertTrue(!pl.read(dst, hop))
    }

    @Test fun spscKeepsFill() {
        val q = FloatSpsc(4800)
        val a = FloatArray(480) { 1f }
        repeat(8) { q.write(a, 480) }
        val d = FloatArray(480)
        q.read(d, 480, maxFill = 2400, keepFill = 960)
        assertEquals(480, q.available())
        assertEquals(480, q.read(d, 480, 2400, 960))
        assertEquals(0, q.read(d, 480, 2400, 960))
        assertTrue(d.all { it == 0f })
    }

    /** 诊断行：默认参数与改动后的开关 / 推子 */
    @Test fun diagLine() {
        val d = ConsoleMix.diag(null)
        assertTrue(d, d.startsWith("耳返混入抓取=关 伴奏进kX=关 发送M=关 耳返M=关"))
        val a = ConsoleMix.defaults()
        a[ConsoleMix.P_CAP_MON] = 1f; a[ConsoleMix.P_MON_MUTE] = 1f; a[ConsoleMix.idx(ConsoleMix.CH_ACC, ConsoleMix.O_MON)] = -6f; a[ConsoleMix.P_SEND_MASTER] = -80f
        val e = ConsoleMix.diag(a)
        assertTrue(e, e.contains("耳返混入抓取=开") && e.contains("耳返M=开") && e.contains("送耳返=-6.0dB") && e.contains("发送总推子=关dB"))
    }

    /** batch30：AI 块长 300 → 500 ms（退档）：对齐目标一次切到新值（不是 1 s 平均里分十来步），ConsoleMix 在一块内换读点 */
    @Test fun alignJumpSwitchesOnce() {
        val ms = sr / 1000
        val al = AccAlign(sr)
        val c = ConsoleMix(sr)
        // 稳态：结构项 10 + 350 + 10 ms，波动项（输出缓冲锯齿）在 100..250 ms 间
        val saw = intArrayOf(100, 130, 160, 190, 220, 250, 100, 130, 160, 190)
        for (k in 0 until 30) { val t = al.step(370 * ms, saw[k % 10] * ms, 0L, 0, c.targetDelay); if (t >= 0) c.targetDelay = t }
        val before = c.targetDelay
        assertTrue("稳态约 533 ms：$before", abs(before - 533 * ms) <= 6 * ms)
        // 退档：AI 项 350 → 550 ms
        val t = al.step(570 * ms, saw[0] * ms, 0L, 0, c.targetDelay)
        assertEquals(AccAlign.R_STEP, al.jumpReason)
        assertTrue("一次切到约 +200 ms：$before → $t", abs(t - (before + 200 * ms)) <= 20 * ms)
        c.targetDelay = t
        // 之后锯齿照常，目标在阈值内不再一步步追
        var moves = 0
        for (k in 1 until 10) { val u = al.step(570 * ms, saw[k] * ms, 0L, 0, c.targetDelay); if (u >= 0) { moves++; assertTrue(abs(u - t) <= 30 * ms) ; c.targetDelay = u } }
        assertTrue("切换后小幅调整很少：$moves", moves <= 3)
        // ConsoleMix：一块（10 ms）内交叉淡化后 appliedDelay 就是新值
        val acc = FloatArray(hop) { 0.1f }
        c.accPrepare(acc, true, false, hop)
        assertEquals(c.targetDelay, c.appliedDelay)
        // 小幅变化（结构项 +20 ms）不一次切换，走平均
        al.step(590 * ms, saw[0] * ms, 0L, 0, c.targetDelay)
        assertEquals(AccAlign.R_NONE, al.jumpReason)
    }

    /** batch30：输出缓冲一次裁掉 80 ms：目标一次降 80 ms；裁 20 ms 不触发 */
    @Test fun alignCutSwitchesOnce() {
        val ms = sr / 1000
        val al = AccAlign(sr)
        var cur = 0
        for (k in 0 until 12) { val t = al.step(370 * ms, 300 * ms, 0L, 0, cur); if (t >= 0) cur = t }
        assertEquals(670 * ms, cur)
        val t = al.step(370 * ms, 220 * ms, 80L * ms, 0, cur)
        assertEquals(AccAlign.R_CUT, al.jumpReason)
        assertEquals(590 * ms, t); cur = t
        al.step(370 * ms, 200 * ms, 100L * ms, 0, cur)
        assertEquals(AccAlign.R_NONE, al.jumpReason)
        // 计数重置（ring.clear）不算裁剪
        al.step(370 * ms, 200 * ms, 0L, 0, cur)
        assertEquals(AccAlign.R_NONE, al.jumpReason)
    }

    /** batch30：引擎重载 / 非运行态沿用上次的 AI 项，恢复运行换新值，离开 AI 模式清掉 */
    @Test fun reloadKeepsAiItem() {
        val h = AiLatHold()
        assertEquals(-1, h.value(aiMode = true, running = false, cur = -1))      // 冷启动还没跑过：没有可沿用的
        assertEquals(350, h.value(aiMode = true, running = true, cur = 350))
        assertEquals(350, h.value(aiMode = true, running = false, cur = -1))     // 重载中
        assertEquals(350, h.value(aiMode = true, running = false, cur = -1))
        assertEquals(550, h.value(aiMode = true, running = true, cur = 550))     // 恢复（换了块长）
        assertEquals(-1, h.value(aiMode = false, running = false, cur = -1))     // 切出 AI 模式
        assertEquals(-1, h.value(aiMode = true, running = false, cur = -1))      // 再进 AI 不沿用旧值
        // 对齐：重载期间结构项不变 → 不跳
        val ms = sr / 1000
        val al = AccAlign(sr); var cur = 0
        h.value(true, true, 350)
        for (k in 0 until 12) { val ai = h.value(true, k < 6, if (k < 6) 350 else -1); val t = al.step((20 + ai) * ms, 200 * ms, 0L, 0, cur); if (t >= 0) cur = t
            assertEquals(AccAlign.R_NONE, al.jumpReason) }
        assertEquals(570 * ms, cur)
    }
}
