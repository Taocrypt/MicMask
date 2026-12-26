package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ConsoleMix
import org.junit.Assert.assertEquals
import org.junit.Test

/** 旧调音台预设（test20 前保存，没有 mixV）里的音效送耳返 -60 dB 在读入时迁移成 0 dB */
class PresetMixMigrateTest {
    private val mon = ConsoleMix.idx(ConsoleMix.CH_SFX, ConsoleMix.O_MON)

    private fun mixWith(v: Float): List<Double> = ConsoleMix.defaults().toList().map { it.toDouble() }.toMutableList().also { it[mon] = v.toDouble() }

    @Test fun oldPresetMinus60BecomesZero() {
        val c = CardExtra.fromMap(mapOf("mix" to mixWith(-60f)))
        assertEquals(0f, c.mix!![mon], 0f)
    }

    @Test fun oldPresetBelowOffAlsoMigrates() {
        assertEquals(0f, CardExtra.fromMap(mapOf("mix" to mixWith(-80f))).mix!![mon], 0f)
    }

    @Test fun oldPresetUserValueKept() {
        assertEquals(-12f, CardExtra.fromMap(mapOf("mix" to mixWith(-12f))).mix!![mon], 0f)
    }

    @Test fun newPresetMinus60Kept() {
        val c = CardExtra.fromMap(mapOf("mix" to mixWith(-60f), "mixV" to CardExtra.MIX_V))
        assertEquals(-60f, c.mix!![mon], 0f)
    }

    @Test fun roundTripWritesVersion() {
        val c = CardExtra(mix = ConsoleMix.defaults().toList().toMutableList().also { it[mon] = -60f })
        val m = c.toMap()
        assertEquals(CardExtra.MIX_V, m["mixV"])
        assertEquals(-60f, CardExtra.fromMap(m).mix!![mon], 0f)
    }

    @Test fun noMixStaysNull() {
        assertEquals(null, CardExtra.fromMap(emptyMap()).mix)
    }
}
