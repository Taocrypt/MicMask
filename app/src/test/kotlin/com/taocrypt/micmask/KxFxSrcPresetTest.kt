package com.taocrypt.micmask

import com.taocrypt.micmask.inject.ConsoleMix
import com.taocrypt.micmask.inject.FxChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch33 A：效果来源随预设的 kX 段保存；旧预设 / 旧分享码没有该字段 = kX 机架；新码多出的键旧版本按未知键忽略 */
class KxFxSrcPresetTest {
    private val rack = """{"v":2,"name":"R","out":0,"pgms":[{"id":1,"g":"g-1","n":"Reverb","f":3,"p":[10],"p0":[10],"c":[]}]}"""
    private fun preset(fx: Int?): UserPreset {
        val ref = KxRef("R", KxRef.rackSig(rack), "kx/R.kxrack", KxRef.stateOf(rack), "", fxSrc = fx ?: KxRef.FX_KX)
        return UserPreset("p", 2, 0f, FxChain.neutral().toList(), CardExtra(kxOn = true, kx = ref, mix = ConsoleMix.defaults().toList()))
    }

    @Test fun roundTrip() {
        val a = UserPreset.fromJson(preset(KxRef.FX_APP).toJson())
        assertEquals(KxRef.FX_APP, a.card!!.kx!!.fxSrc)
        val code = preset(KxRef.FX_APP).toShareCode()
        assertEquals(KxRef.FX_APP, UserPreset.fromShareCode(code)!!.card!!.kx!!.fxSrc)
        assertEquals(KxRef.FX_KX, UserPreset.fromJson(preset(null).toJson()).card!!.kx!!.fxSrc)
    }

    @Test fun oldPresetDefaultsToKx() {
        // 旧预设：kx 段没有 fxSrc；调音台只有 25 项
        val m = preset(KxRef.FX_APP).card!!.kx!!.toMap(); m.remove("fxSrc")
        assertEquals(KxRef.FX_KX, KxRef.fromMap(m).fxSrc)
        val bad = LinkedHashMap(m).also { it["fxSrc"] = "x" }
        assertEquals(KxRef.FX_KX, KxRef.fromMap(bad).fxSrc)
        val mix = CardExtra.mixFrom(List(25) { ConsoleMix.defaults()[it] })
        assertEquals(ConsoleMix.N, mix.size); assertEquals(0f, mix[ConsoleMix.P_FX_SRC], 0f)
    }

    @Test fun newKeyIsAdditive() {
        // 新码只是 kx 段多一个数字键 fxSrc（旧版本 KxRef.fromMap 只取认识的键）
        val m = preset(KxRef.FX_APP).card!!.kx!!.toMap()
        assertEquals(setOf("name", "sig", "file", "state", "pins", "fxSrc"), m.keys)
        assertTrue(m["fxSrc"] is Int)
    }
}
