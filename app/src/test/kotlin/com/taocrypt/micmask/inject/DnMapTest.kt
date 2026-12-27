package com.taocrypt.micmask.inject

import com.taocrypt.micmask.CardExtra
import com.taocrypt.micmask.UserPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.sqrt

/** batch31 C（fb-1239）：降噪强度 = 最大衰减量（DnMap）与旧干湿混合值的迁移 */
class DnMapTest {
    private fun db(a: Float) = 20f * log10(a)

    @Test fun floorMapping() {
        assertEquals(1f, DnMap.floorAmp(0f), 0f)
        assertEquals(0f, DnMap.floorAmp(1f), 0f)                  // 100% = 全湿
        assertEquals(-20f, db(DnMap.floorAmp(0.5f)), 0.01f)
        assertEquals(-28f, db(DnMap.floorAmp(0.7f)), 0.01f)       // 旧 70% 只有约 -10.5 dB
        assertEquals(-39.6f, db(DnMap.floorAmp(0.99f)), 0.01f)
        assertEquals(28f, DnMap.maxAttDb(0.7f), 1e-4f)
        assertTrue(DnMap.maxAttDb(1f).isInfinite())
    }

    /** 模拟一帧：wet = g·dry（RNNoise 把这一帧压成 g 倍），输出 = wet + c·dry，c 由 extraDry 给 */
    private fun frameGain(g: Float, s: Float): Float {
        val n = 480; val dry = FloatArray(n) { (Math.sin(it * 0.37) * 0.01).toFloat() }
        val wet = FloatArray(n) { dry[it] * g }
        var ew = 0f; var ed = 0f; for (i in 0 until n) { ew += wet[i] * wet[i]; ed += dry[i] * dry[i] }
        val c = DnMap.extraDry(ew, ed, DnMap.floorAmp(s))
        var eo = 0f; for (i in 0 until n) { val o = wet[i] + c * dry[i]; eo += o * o }
        return sqrt(eo / ed)
    }

    @Test fun noiseFrameLimitedToFloor() {
        // RNNoise 压了 60 dB 的底噪帧：50% 时只压 20 dB，70% 压 28 dB，100% 照 RNNoise 的 60 dB
        assertEquals(-20f, db(frameGain(0.001f, 0.5f)), 0.05f)
        assertEquals(-28f, db(frameGain(0.001f, 0.7f)), 0.05f)
        assertEquals(-60f, db(frameGain(0.001f, 1f)), 0.05f)
    }

    @Test fun speechFramePassesWetOnly() {
        // 说话帧 RNNoise 几乎不压（g = 0.9）：不补干声，输出就是 RNNoise 输出（旧版 70% 还会混 30% 干声）
        val n = 480; val dry = FloatArray(n) { 0.3f }; var ew = 0f; var ed = 0f
        for (i in 0 until n) { val w = dry[i] * 0.9f; ew += w * w; ed += dry[i] * dry[i] }
        assertEquals(0f, DnMap.extraDry(ew, ed, DnMap.floorAmp(0.7f)), 0f)
        assertEquals(0f, DnMap.extraDry(0f, 0f, DnMap.floorAmp(0.7f)), 0f)   // 数字静音不补
    }

    @Test fun migrateKeepsSilenceAttenuation() {
        assertEquals(0.26f, DnMap.migrateOld(0.7f), 1e-6f)
        assertEquals(0.08f, DnMap.migrateOld(0.3f), 1e-6f)
        assertEquals(0.11f, DnMap.migrateOld(0.4f), 1e-6f)
        assertEquals(0.15f, DnMap.migrateOld(0.5f), 1e-6f)
        assertEquals(0.5f, DnMap.migrateOld(0.9f), 1e-6f)
        assertEquals(1f, DnMap.migrateOld(1f), 0f)
        assertEquals(0f, DnMap.migrateOld(0f), 0f)
        // 迁移前后静音段最大衰减相差 ≤ 0.5 dB（两位小数取整）
        for (o in listOf(0.1f, 0.3f, 0.5f, 0.7f, 0.8f, 0.9f, 0.95f)) {
            val old = -db(1f - o); val new = DnMap.maxAttDb(DnMap.migrateOld(o))
            assertTrue("$o: $old vs $new", kotlin.math.abs(old - new) <= 0.5f)
        }
    }

    @Test fun modBakMigrates() {
        assertEquals("0.26,1.0,-40.0,150.0,0.5", DnMap.migrateModBak("0.7,1.0,-40.0,150.0,0.5"))
        assertEquals("garbage", DnMap.migrateModBak("garbage"))
    }

    private fun presetMap(dn: Float, dnV: Int?): Map<String, Any?> {
        val fx = FxChain.neutral().also { it[FxChain.P_DENOISE] = dn }.map { it.toDouble() }
        val m = linkedMapOf<String, Any?>("v" to 2, "name" to "x", "mode" to 2, "semis" to 0.0, "fx" to fx,
            "card" to mapOf("modBak" to mapOf(DnMap.MOD_KEY to "0.7,0.0,-80.0,20.0,0.0")))
        if (dnV != null) m["dnV"] = dnV
        return m
    }

    @Test fun oldPresetMigratedOnRead() {
        val p = UserPreset.fromMap(presetMap(0.7f, null))
        assertEquals(0.26f, p.fx[FxChain.P_DENOISE], 1e-6f)
        assertEquals("0.26,0.0,-80.0,20.0,0.0", p.card!!.modBak[DnMap.MOD_KEY])
    }

    @Test fun newPresetUntouchedAndRoundTrip() {
        val p = UserPreset.fromMap(presetMap(0.7f, DnMap.VERSION))
        assertEquals(0.7f, p.fx[FxChain.P_DENOISE], 1e-6f)
        val m = p.toMap()
        assertEquals(DnMap.VERSION, m["dnV"])
        assertEquals(0.7f, UserPreset.fromJson(p.toJson()).fx[FxChain.P_DENOISE], 1e-6f)   // 不会二次迁移
        assertEquals(p.card!!.modBak, CardExtra.fromMap(p.card.toMap()).modBak)
    }
}
