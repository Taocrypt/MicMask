package com.taocrypt.micmask

import com.taocrypt.micmask.inject.FxChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** test19：调音台「回荡」= 回声（不是混响）：程度映射、开关只写回声参数、延迟范围 */
class ConsoleEchoTest {
    private fun fx(echo: Float = 0f, ms: Float = 250f, rev: Float = 0.3f) = MutableList(48) { 0f }.also { it[FxChain.P_ECHO] = echo; it[FxChain.P_ECHO_MS] = ms; it[FxChain.P_REVERB] = rev }

    @Test fun mapping() {
        assertEquals(0.5f, ConsoleEcho.amt(Float.NaN), 0f)
        assertEquals(1f, ConsoleEcho.amt(3f), 0f); assertEquals(0f, ConsoleEcho.amt(-1f), 0f)
        assertTrue(ConsoleEcho.wet(0f) > 0f)
        assertTrue(ConsoleEcho.wet(1f) > ConsoleEcho.wet(0.5f) && ConsoleEcho.wet(0.5f) > ConsoleEcho.wet(0f))
        assertTrue(ConsoleEcho.fb(1f) > ConsoleEcho.fb(0f))
        assertTrue(ConsoleEcho.fb(1f) <= 0.85f && ConsoleEcho.wet(1f) <= 1f)
        assertEquals(50, ConsoleEcho.pct(ConsoleEcho.DEFAULT))
        assertEquals(0.55f, ConsoleEcho.step(0.5f, 1), 1e-6f); assertEquals(0.45f, ConsoleEcho.step(0.5f, -1), 1e-6f)
        assertEquals(1f, ConsoleEcho.step(1f, 1), 0f); assertEquals(0f, ConsoleEcho.step(0f, -1), 0f)
    }

    @Test fun delayRange() {
        assertEquals(200f, ConsoleEcho.ms(200f), 0f)
        assertEquals(ConsoleEcho.MS_DEFAULT, ConsoleEcho.ms(400f), 0f)
        assertEquals(ConsoleEcho.MS_DEFAULT, ConsoleEcho.ms(60f), 0f)
        assertTrue(ConsoleEcho.MS_DEFAULT in 120f..250f)
    }

    @Test fun paramsNeverTouchReverb() {
        val on = ConsoleEcho.params(true, 0.5f, fx(ms = 400f)).toMap()
        assertEquals(setOf(FxChain.P_ECHO, FxChain.P_ECHO_FB, FxChain.P_ECHO_MS), on.keys)
        assertEquals(ConsoleEcho.wet(0.5f), on[FxChain.P_ECHO]!!, 0f)
        assertEquals(ConsoleEcho.MS_DEFAULT, on[FxChain.P_ECHO_MS]!!, 0f)
        val off = ConsoleEcho.params(false, 0.5f, fx(echo = 0.4f))
        assertEquals(listOf(FxChain.P_ECHO to 0f), off)
        assertFalse(off.any { it.first == FxChain.P_REVERB })
    }

    @Test fun onState() {
        assertFalse(ConsoleEcho.on(fx(echo = 0f, rev = 0.8f)))   // 只有混响不算回荡
        assertTrue(ConsoleEcho.on(fx(echo = 0.2f, rev = 0f)))
        assertFalse(ConsoleEcho.on(emptyList()))
    }
}
