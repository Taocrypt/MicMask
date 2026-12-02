package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoGuardTest {
    @Test fun outputKinds() {
        assertEquals(EchoPolicy.Out.SPEAKER, EchoPolicy.outKind(EchoPolicy.T_SPEAKER))
        assertEquals(EchoPolicy.Out.SPEAKER, EchoPolicy.outKind(EchoPolicy.T_SPEAKER_SAFE))
        assertEquals(EchoPolicy.Out.EARPIECE, EchoPolicy.outKind(EchoPolicy.T_EARPIECE))
        assertEquals(EchoPolicy.Out.WIRED, EchoPolicy.outKind(EchoPolicy.T_WIRED_HEADPHONES))
        assertEquals(EchoPolicy.Out.BT, EchoPolicy.outKind(EchoPolicy.T_BT_A2DP))
        assertEquals(EchoPolicy.Out.BT, EchoPolicy.outKind(EchoPolicy.T_BLE_HEADSET))
        assertEquals(EchoPolicy.Out.USB, EchoPolicy.outKind(EchoPolicy.T_USB_HEADSET))
        assertEquals(EchoPolicy.Out.OTHER, EchoPolicy.outKind(25))   // remote submix
        // 只有机身：扬声器；插耳机 / 连蓝牙优先
        assertEquals(EchoPolicy.Out.SPEAKER, EchoPolicy.guessFromConnected(listOf(1, 2, 25)))
        assertEquals(EchoPolicy.Out.WIRED, EchoPolicy.guessFromConnected(listOf(1, 2, 3)))
        assertEquals(EchoPolicy.Out.BT, EchoPolicy.guessFromConnected(listOf(1, 2, 22, 8)))
        assertEquals(EchoPolicy.Out.UNKNOWN, EchoPolicy.guessFromConnected(emptyList()))
    }

    @Test fun sysAecBypassOnlyWhenReallyOn() {
        assertTrue(EchoPolicy.sysAecBypass(7, true))
        assertFalse(EchoPolicy.sysAecBypass(7, false))   // vivo A16：创建失败 / 已开=null → 软件 AEC3 照常
        assertFalse(EchoPolicy.sysAecBypass(6, true))
        assertFalse(EchoPolicy.sysAecBypass(1, false))
    }

    @Test fun agcCapOnlyOnSpeaker() {
        assertEquals(6f, EchoPolicy.agcMaxDb(EchoPolicy.Out.SPEAKER), 0f)
        for (o in listOf(EchoPolicy.Out.WIRED, EchoPolicy.Out.BT, EchoPolicy.Out.USB, EchoPolicy.Out.EARPIECE, EchoPolicy.Out.UNKNOWN))
            assertEquals(30f, EchoPolicy.agcMaxDb(o), 0f)
        // SoftAgc：上限压到 6 dB 后增益每帧最多降 1 dB，很快降到 ≤ 6
        val agc = SoftAgc()
        agc.start(-26f, 20f)
        assertEquals(20f, agc.gainNowDb(), 0.01f)
        agc.maxGainDb = 6f
        val buf = ShortArray(480) { i -> (3000 * Math.sin(i * 0.2)).toInt().toShort() }
        repeat(30) { agc.process(buf.copyOf(), 480) }
        assertTrue(agc.gainNowDb() <= 6.01f)
        // 新开始时初始增益也受上限约束
        agc.start(-26f, 20f)
        assertTrue(agc.gainNowDb() <= 6.01f)
    }

    @Test fun otherPlayers() {
        val mine = setOf(2000, 10111)
        assertTrue(EchoPolicy.isOtherPlayer(10283, 2, mine))
        assertFalse(EchoPolicy.isOtherPlayer(10283, 1, mine))   // 空闲
        assertFalse(EchoPolicy.isOtherPlayer(2000, 2, mine))    // 我们的注入 / 耳返
        assertFalse(EchoPolicy.isOtherPlayer(10111, 2, mine))   // MicMask App
        assertFalse(EchoPolicy.isOtherPlayer(1000, 2, mine))    // 系统
        assertFalse(EchoPolicy.isOtherPlayer(-1, 2, mine))      // 系统藏了 uid
    }

    @Test fun hintOncePerSessionAfterSustain() {
        val h = EchoHint(8)
        repeat(7) { assertFalse(h.step(true, true, true)) }
        assertFalse(h.step(true, false, true))                  // 中断就重新计时
        repeat(7) { assertFalse(h.step(true, true, true)) }
        assertTrue(h.step(true, true, true))
        repeat(20) { assertFalse(h.step(true, true, true)) }    // 本次变声只提示一次
        h.reset()
        repeat(30) { assertFalse(h.step(false, true, true)) }   // 耳机：不提示
        repeat(30) { assertFalse(h.step(true, true, false)) }   // 没有其他应用在播放：不提示
    }

    @Test fun focusFallsBackToGateOnlyOnSpeakerWithPrint() {
        val f = FocusGateFallback(2)
        assertEquals(FocusGateFallback.Act.NONE, f.step(false, true, 5, true))   // 耳机
        assertEquals(FocusGateFallback.Act.NONE, f.step(true, true, 1, true))    // 只降过 1 次
        assertEquals(FocusGateFallback.Act.NONE, f.step(true, false, 5, true))   // 聚焦没开
        assertEquals(FocusGateFallback.Act.TO_GATE, f.step(true, true, 2, true))
        assertTrue(f.active)
        assertEquals(FocusGateFallback.Act.NONE, f.step(true, true, 3, true))
        assertEquals(FocusGateFallback.Act.RESTORE, f.step(false, true, 3, true)) // 戴上耳机 → 还原
        assertFalse(f.active)
        val n = FocusGateFallback(2)
        assertEquals(FocusGateFallback.Act.NO_PRINT, n.step(true, true, 2, false)) // 没录声纹：只记一次，不改
        assertEquals(FocusGateFallback.Act.NONE, n.step(true, true, 4, false))
        assertFalse(n.active)
    }
}
