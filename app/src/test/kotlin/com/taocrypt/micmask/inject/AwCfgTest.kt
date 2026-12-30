package com.taocrypt.micmask.inject

import com.taocrypt.micmask.CardExtra
import com.taocrypt.micmask.UserPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** feat/airwindows：插槽设置（0–8 个）的 JSON、预设 / 分享码、Binder 段（新旧格式互通）与注入端直通（纯 Kotlin，不加载原生库） */
class AwCfgTest {
    private val cfg3 = AwCfg(listOf(
        AwSlot("ToTape9", true, listOf(0.5f, 0.25f, 1f), 1),
        AwSlot("Air4", false, emptyList(), 2),
        AwSlot("kPlate140", false, listOf(0.3f), 5),
    ))
    private val cfg8 = AwCfg(List(8) { AwSlot(if (it % 2 == 0) "ToTape9" else "TakeCare", it != 3, listOf(it / 10f), 8 - it) })

    /** 内存版 Binder 段：按写入顺序存，读时按位置取（模拟 Parcel 的 dataPosition / dataAvail，位置以「项」计，一项按 4 字节算） */
    private class Wire : AwWire.Out, AwWire.In {
        val items = ArrayList<Any?>()
        var p = 0
        override fun int(v: Int) { items.add(v) }
        override fun str(v: String?) { items.add(v) }
        override fun flt(v: Float) { items.add(v) }
        override fun avail() = (items.size - p) * 4
        override fun pos() = p
        override fun seek(p: Int) { this.p = p }
        override fun int(): Int = items[p++] as Int
        override fun str(): String? = items[p++] as String?
        override fun flt(): Float = items[p++] as Float
    }

    /** 旧注入进程（固定 3 插槽版）的读法，原样照抄自 1dfa484 的 readAwCfg */
    private fun oldReader(d: Wire): List<AwSlot>? {
        if (d.avail() < 8) return null
        val pos = d.pos()
        if (d.int() != AwCfg.MAGIC) { d.seek(pos); return null }
        val n = d.int().coerceIn(0, 8)
        val l = List(n) {
            val fx = d.str().orEmpty().take(40); val on = d.int() != 0; val np = d.int().coerceIn(0, 32)
            AwSlot(fx, on && fx.isNotEmpty(), List(np) { d.flt() })
        }
        return List(3) { l.getOrElse(it) { AwSlot() } }
    }

    @Test fun jsonRoundTrip0_3_8() {
        for (c in listOf(AwCfg.OFF, cfg3, cfg8)) {
            val back = AwCfg.fromJson(c.toJson())
            assertEquals(c, back)
        }
        assertEquals(0, AwCfg.fromJson(AwCfg.OFF.toJson()).size)
        assertTrue(AwCfg.fromJson(cfg3.toJson()).anyOn)
        assertEquals(8, AwCfg.fromJson(cfg8.toJson()).size)
        assertTrue(cfg8.toJson().contains("\"v\":2"))
    }

    @Test fun oldV1JsonDropsEmptySlotsAndGetsIds() {
        // 旧版固定 3 个插槽（含空插槽、没有 id）
        val c = AwCfg.fromJson("""{"v":1,"slots":[{"fx":"","on":false,"p":[]},{"fx":"ToTape9","on":true,"p":[0.5]},{"fx":"Air4","on":false,"p":[]}]}""")
        assertEquals(2, c.size)
        assertEquals(listOf("ToTape9", "Air4"), c.slots.map { it.fx })
        assertTrue(c.slot(0).active); assertFalse(c.slot(1).active)
        assertEquals(c.slots.map { it.id }.toSet().size, 2)
        assertTrue(c.slots.all { it.id > 0 })
        // 全空的旧设置 = 0 个插槽
        assertEquals(0, AwCfg.fromJson("""{"v":1,"slots":[{"fx":"","on":false,"p":[]},{"fx":"","on":false,"p":[]},{"fx":"","on":false,"p":[]}]}""").size)
    }

    @Test fun badInputFallsBackOrIsClamped() {
        assertEquals(AwCfg.OFF, AwCfg.fromJson(null))
        assertEquals(AwCfg.OFF, AwCfg.fromJson("not json"))
        assertEquals(AwCfg.OFF, AwCfg.fromJson("""{"v":2}"""))
        val c = AwCfg.fromJson("""{"v":2,"slots":[{"id":3,"fx":"../evil","on":true,"p":[2,-1]},{"id":3,"fx":"Air4","on":true,"p":[${(0 until 40).joinToString(",") { "0.5" }}]}]}""")
        assertEquals(2, c.size)
        assertEquals("", c.slot(0).fx); assertFalse(c.slot(0).on)       // 非法名字丢弃，插槽关闭
        assertEquals(listOf(1f, 0f), c.slot(0).p)                       // 参数钳到 0..1
        assertEquals(AwCfg.MAX_PARAMS, c.slot(1).p.size)                // 多于 32 项丢弃
        assertTrue(c.slot(0).id != c.slot(1).id)                        // 重复 id 重新编号
        // 多于 8 个只取前 8 个
        val many = AwCfg.fromJson("""{"v":2,"slots":[${(1..12).joinToString(",") { """{"id":$it,"fx":"Air4","on":true,"p":[]}""" }}]}""")
        assertEquals(AwCfg.MAX_SLOTS, many.size)
    }

    @Test fun addRemoveMoveKeepIds() {
        var c = AwCfg.OFF
        repeat(10) { c = c.add(AwSlot("Air4", true)) }
        assertEquals(AwCfg.MAX_SLOTS, c.size)                           // 最多 8 个
        assertEquals((1..8).toList(), c.slots.map { it.id })
        c = c.removeId(3)
        assertEquals(7, c.size)
        c = c.add(AwSlot("ToTape9", true))
        assertEquals(9, c.slots.last().id)                               // 新 id 不复用
        val ids = c.slots.map { it.id }
        val m = c.move(0, 7)
        assertEquals(ids.drop(1) + ids.first(), m.slots.map { it.id })
        assertEquals(c, c.move(0, 0)); assertEquals(c, c.move(-1, 2))
        assertEquals("Air4", c.withId(9) { it.copy(fx = "Air4") }.slots.last().fx)
        assertEquals(9, c.with(7, AwSlot("X", true, emptyList(), 99)).slots.last().id)   // with 保留原 id
    }

    @Test fun binderNewToNew0_3_8() {
        for (c in listOf(AwCfg.OFF, cfg3, cfg8)) {
            val w = Wire(); c.writeTo(w)
            w.items.add(12345)   // 段后还有别的数据也不受影响
            assertEquals(c, readAwCfg(w))
            assertEquals(12345, w.int())
        }
    }

    @Test fun binderNewToOldInjectorGetsFirstThree() {
        val w = Wire(); cfg8.writeTo(w)
        val old = oldReader(w)!!
        assertEquals(cfg8.slots.take(3).map { it.fx to it.active }, old.map { it.fx to it.active })
        // 0 个插槽：旧注入进程读到 3 个空插槽 = 全关
        val w0 = Wire(); AwCfg.OFF.writeTo(w0)
        assertTrue(oldReader(w0)!!.none { it.active })
    }

    @Test fun binderOldAppToNewInjector() {
        // 旧 App 只写 AWX1：固定 3 个插槽（含空插槽）
        val w = Wire()
        w.int(AwCfg.MAGIC); w.int(3)
        for (s in listOf(AwSlot("ToTape9", true, listOf(0.5f)), AwSlot(), AwSlot("TakeCare", false, listOf(0.1f, 0.2f)))) {
            w.str(s.fx); w.int(if (s.on) 1 else 0); w.int(s.p.size); s.p.forEach { w.flt(it) }
        }
        val c = readAwCfg(w)!!
        assertEquals(listOf("ToTape9", "TakeCare"), c.slots.map { it.fx })
        assertEquals(listOf(1, 3), c.slots.map { it.id })               // id = 旧插槽位置
        assertTrue(c.slot(0).active); assertFalse(c.slot(1).active)
        // 没有 airwindows 段（更旧的 App）→ null，注入端保持原状
        assertNull(readAwCfg(Wire()))
        val other = Wire(); other.int(7); other.int(8)
        assertNull(readAwCfg(other)); assertEquals(0, other.pos())
    }

    @Test fun autoOffEncodeParse() {
        val l = listOf(AwAutoOff(3, "TakeCare", 1320, 3930, 3500), AwAutoOff(7, "ToTape9", 1200, 3800, 3500))
        assertEquals(l, AwAutoOff.parse(l.joinToString(",") { it.encode() }))
        assertTrue(AwAutoOff.parse("").isEmpty())
        assertTrue(AwAutoOff.parse("x:y").isEmpty())
    }

    @Test fun presetCarriesSlotsAndOldPresetHasNone() {
        for (c in listOf(AwCfg.OFF, cfg3, cfg8)) {
            val p = UserPreset("aw", 2, 0f, FxChain.neutral().toList(), CardExtra(aw = c.toJson()))
            val back = UserPreset.fromJson(p.toJson())
            assertEquals(c, AwCfg.fromJson(back.card!!.aw))
            // 分享码同样带上
            val code = UserPreset.fromShareCode(p.toShareCode())!!
            assertEquals(c, AwCfg.fromJson(code.card!!.aw))
        }
        // 旧 v2 预设（没有 aw 键）：aw = null → 套用时没有插槽
        val old = UserPreset.fromJson("""{"v":2,"name":"旧","mode":2,"semis":0,"fx":[0.1],"card":{"modBak":{},"jdsp":null,"kxOn":false,"kx":null,"files":[]}}""")
        assertNull(old.card!!.aw)
        assertEquals(AwCfg.OFF, AwCfg.fromJson(old.card!!.aw))
    }

    @Test fun stageWithoutNativeLibIsPassThrough() {
        // JVM 单测里加载不了 libmicmask_aw.so：available = false，插槽开着也只能原样通过，不抛异常；0 / 3 / 8 个插槽、排序、删除都一样
        val st = AwStage(48000)
        val x = FloatArray(480) { kotlin.math.sin(it * 0.05f) * 0.5f }; val ref = x.copyOf()
        st.process(x, 480, 0.9f)
        for (c in listOf(cfg3, cfg8, cfg8.move(0, 7), cfg8.removeId(2), AwCfg.OFF)) {
            st.set(c)
            repeat(10) { st.process(x, 480, 0.9f); Thread.sleep(2) }
            assertTrue(x.contentEquals(ref))
        }
        assertEquals("", st.autoOffStatus())
    }
}
