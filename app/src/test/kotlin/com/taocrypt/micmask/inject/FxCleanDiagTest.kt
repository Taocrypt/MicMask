package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch31 A（fb-1239）：清理卡参数日志行 */
class FxCleanDiagTest {
    @Test fun neutralIsOff() {
        val s = FxChain.cleanDiag(FxChain.neutral(), true)
        assertTrue(s, s.startsWith("模块=关 降噪=关 去嗡=关 门=关"))
        assertTrue(s, s.endsWith("AGC=关 RNNoise=可用"))
    }

    @Test fun cleanCardValues() {
        val a = FxChain.neutral().also {
            it[FxChain.P_DENOISE] = 0.7f; it[FxChain.P_HUM] = 1f; it[FxChain.P_GATE] = -40f
            it[FxChain.P_GATE_VAD] = 0.5f; it[FxChain.P_GATE_HP] = 150f; it[FxChain.P_AGC] = 1f
        }
        val s = FxChain.cleanDiag(a, false)
        assertTrue(s, s.contains("模块=开"))
        assertTrue(s, s.contains("降噪=70%（最多压 28 dB）"))
        assertTrue(s, s.contains("去嗡=50Hz 门=-40dB"))
        assertTrue(s, s.contains("门侧链高通=150Hz AGC=开 RNNoise=不可用"))
        assertTrue(s, s.contains("门语音阈值=0") && s.contains("50"))
    }

    @Test fun fullWetAndShortArray() {
        val a = FxChain.neutral().also { it[FxChain.P_DENOISE] = 1f }
        assertTrue(FxChain.cleanDiag(a, true).contains("降噪=100%（全湿）"))
        // 17 项旧参数补齐后照常出一行
        assertEquals(FxChain.cleanDiag(FxChain.neutral(), true), FxChain.cleanDiag(FxChain.neutral().copyOf(17), true))
    }
}
