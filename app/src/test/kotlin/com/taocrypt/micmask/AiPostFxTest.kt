package com.taocrypt.micmask

import com.taocrypt.micmask.backup.BackupCodec
import com.taocrypt.micmask.inject.FxChain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** after-211：AI 后期效果的参数合成、跟随、开关与备份 */
class AiPostFxTest {
    private fun fxOf(vararg kv: Pair<Int, Float>) = FxChain.neutral().also { a -> kv.forEach { (k, v) -> a[k] = v } }
    private val normal = fxOf(FxChain.P_LOW to 4f, FxChain.P_REVERB to 0.3f, FxChain.P_OUT to 2f, FxChain.P_GATE to -50f)
    private val card = fxOf(FxChain.P_COMP to 0.5f, FxChain.P_ECHO to 0.2f, FxChain.P_OUT to -3f)

    @Test fun noneIsUnchangedBehaviour() {
        val out = AiPostFx.compose(AiPostFx.NONE, 5f, normal, card)
        val want = FxChain.neutral().also { it[FxChain.P_OUT] = 5f }
        assertArrayEquals(want, out, 0f)
    }

    @Test fun normalTakesTimbreAndAddsAiGain() {
        val out = AiPostFx.compose(AiPostFx.NORMAL, 5f, normal, card)
        for (i in 0 until FxChain.N) if (i != FxChain.P_OUT) assertEquals("idx $i", normal[i], out[i], 0f)
        assertEquals(7f, out[FxChain.P_OUT], 1e-6f)
        // 不改动传入数组
        assertEquals(2f, normal[FxChain.P_OUT], 0f)
    }

    @Test fun cardTakesRackAndAddsAiGain() {
        val out = AiPostFx.compose(AiPostFx.CARD, -2f, normal, card)
        for (i in 0 until FxChain.N) if (i != FxChain.P_OUT) assertEquals("idx $i", card[i], out[i], 0f)
        assertEquals(-5f, out[FxChain.P_OUT], 1e-6f)
    }

    @Test fun badSizeOrSourceFallsBackToNone() {
        val want = FxChain.neutral().also { it[FxChain.P_OUT] = 1f }
        assertArrayEquals(want, AiPostFx.compose(AiPostFx.NORMAL, 1f, FloatArray(3), card), 0f)
        assertArrayEquals(want, AiPostFx.compose(9, 1f, normal, card), 0f)
        assertEquals(AiPostFx.NONE, AiPostFx.sanitize(9))
        assertEquals(AiPostFx.NORMAL, AiPostFx.sanitizeLast(0))
    }

    @Test fun followsOnlyWhenAiLiveAndPointingThere() {
        assertTrue(AiPostFx.follows(true, 0, AiPostFx.NORMAL, 1))
        assertTrue(AiPostFx.follows(true, 0, AiPostFx.CARD, 2))
        assertFalse(AiPostFx.follows(true, 0, AiPostFx.NORMAL, 2))
        assertFalse(AiPostFx.follows(true, 0, AiPostFx.NONE, 1))
        assertFalse(AiPostFx.follows(false, 0, AiPostFx.NORMAL, 1))
        assertFalse(AiPostFx.follows(true, 1, AiPostFx.NORMAL, 1))
    }

    @Test fun gateWarning() {
        assertEquals(-50f, AiPostFx.gateDb(AiPostFx.NORMAL, normal, card)!!, 0f)
        assertNull(AiPostFx.gateDb(AiPostFx.CARD, normal, card))
        assertNull(AiPostFx.gateDb(AiPostFx.NONE, normal, card))
        // FxChain：-79 及以下算关
        assertNull(AiPostFx.gateDb(AiPostFx.NORMAL, fxOf(FxChain.P_GATE to -79.5f), card))
    }

    @Test fun floatToggle() {
        assertEquals(AiPostFx.NORMAL, AiPostFx.cycle(AiPostFx.NONE))
        assertEquals(AiPostFx.CARD, AiPostFx.cycle(AiPostFx.NORMAL))
        assertEquals(AiPostFx.NONE, AiPostFx.cycle(AiPostFx.CARD))
        assertEquals(AiPostFx.NORMAL, AiPostFx.cycle(99))
        assertEquals(AiPostFx.NONE to AiPostFx.CARD, AiPostFx.toggle(AiPostFx.CARD, AiPostFx.NORMAL))
        assertEquals(AiPostFx.CARD to AiPostFx.CARD, AiPostFx.toggle(AiPostFx.NONE, AiPostFx.CARD))
        assertEquals(AiPostFx.NORMAL to AiPostFx.NORMAL, AiPostFx.toggle(AiPostFx.NONE, 0))
        assertEquals(AiPostFx.CARD, AiPostFx.nextLast(AiPostFx.CARD, AiPostFx.NORMAL))
        assertEquals(AiPostFx.CARD, AiPostFx.nextLast(AiPostFx.NONE, AiPostFx.CARD))
    }

    @Test fun settingsAreBackedUp() {
        assertTrue(BackupCodec.keepPrefKey("micmask", AiPostFx.KEY))
        assertTrue(BackupCodec.keepPrefKey("micmask", AiPostFx.KEY_LAST))
    }
}
