package com.taocrypt.micmask.inject

import com.taocrypt.micmask.CardExtra
import com.taocrypt.micmask.UserPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** feat/airwindows：插槽设置的 JSON 与预设兼容（纯 Kotlin，不加载原生库） */
class AwCfgTest {
    private val cfg = AwCfg(listOf(
        AwSlot("ToTape9", true, listOf(0.5f, 0.25f, 1f)),
        AwSlot("", false, emptyList()),
        AwSlot("kPlate140", false, listOf(0.3f)),
    ))

    @Test fun jsonRoundTrip() {
        val back = AwCfg.fromJson(cfg.toJson())
        assertEquals(cfg, back)
        assertTrue(back.anyOn)
        assertEquals(1, back.slots.count { it.active })
    }

    @Test fun badInputFallsBackOrIsClamped() {
        assertEquals(AwCfg.OFF, AwCfg.fromJson(null))
        assertEquals(AwCfg.OFF, AwCfg.fromJson("not json"))
        assertEquals(AwCfg.OFF, AwCfg.fromJson("""{"v":1}"""))
        val c = AwCfg.fromJson("""{"v":1,"slots":[{"fx":"../evil","on":true,"p":[2,-1]},{"fx":"Air4","on":true,"p":[${(0 until 40).joinToString(",") { "0.5" }}]}]}""")
        assertEquals(AwCfg.SLOTS, c.slots.size)
        assertEquals("", c.slot(0).fx); assertFalse(c.slot(0).on)       // 非法名字丢弃，插槽关闭
        assertEquals(listOf(1f, 0f), c.slot(0).p)                       // 参数钳到 0..1
        assertEquals(AwCfg.MAX_PARAMS, c.slot(1).p.size)                // 多于 32 项丢弃
        assertFalse(c.slot(2).on)
    }

    @Test fun presetCarriesSlotsAndOldPresetHasNone() {
        val p = UserPreset("aw", 2, 0f, FxChain.neutral().toList(), CardExtra(aw = cfg.toJson()))
        val back = UserPreset.fromJson(p.toJson())
        assertEquals(cfg, AwCfg.fromJson(back.card!!.aw))
        // 分享码同样带上
        val code = UserPreset.fromShareCode(p.toShareCode())!!
        assertEquals(cfg, AwCfg.fromJson(code.card!!.aw))
        // 旧 v2 预设（没有 aw 键）：aw = null → 套用时全部关闭
        val old = UserPreset.fromJson("""{"v":2,"name":"旧","mode":2,"semis":0,"fx":[0.1],"card":{"modBak":{},"jdsp":null,"kxOn":false,"kx":null,"files":[]}}""")
        assertNull(old.card!!.aw)
        assertEquals(AwCfg.OFF, AwCfg.fromJson(old.card!!.aw))
    }

    @Test fun stageWithoutNativeLibIsPassThrough() {
        // JVM 单测里加载不了 libmicmask_aw.so：available = false，插槽开着也只能原样通过，不抛异常
        val st = AwStage(48000)
        val x = FloatArray(480) { kotlin.math.sin(it * 0.05f) * 0.5f }; val ref = x.copyOf()
        st.process(x, 480, 0.9f)
        st.set(cfg)
        repeat(20) { st.process(x, 480, 0.9f); Thread.sleep(5) }
        assertTrue(x.contentEquals(ref))
        st.set(AwCfg.OFF); st.process(x, 480, 0.9f)
        assertTrue(x.contentEquals(ref))
    }
}
