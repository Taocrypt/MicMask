package com.taocrypt.micmask.kx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * batch36 D：插件列表 / kX 机架悬浮窗 / 载入日志显示用户在 .kx 里给插件起的名字，类型名作副标题或括注；
 * 没有微码被跳过的插件显示它的名字（不再是 GUID 前 8 位），说明「第三方插件，暂不支持，已直通」。样本手写。
 */
class KxLabelTest {
    private val lib get() = KxEngineTest.lib
    private val sample = """
        [pgm_1]
        guid=79b68b0b-cd7e-4856-ba97-31189a6ae8e9
        name=干声放大
        flag=3
        conn_4000=-1 0x2200
        conn_4001=-1 0x2201
        [pgm_2]
        guid=12345678-aaaa-bbbb-cccc-1234567890ab
        name=SuperGate
        flag=3
        conn_4000=1 0x8000
        conn_4001=1 0x8001
        [pgm_3]
        guid=79b68b0b-cd7e-4856-ba97-31189a6ae8e9
        name=gain
        flag=3
        conn_4000=2 0x8000
        conn_4001=2 0x8001
        [pgm_4]
        guid=79b68b0b-cd7e-4856-ba97-31189a6ae8e9
        name=
        flag=3
        [microcode]
        mc_0=1
        mc_1=2
        mc_2=3
        mc_3=4
    """.trimIndent()

    @Test fun labelsUseInstanceNameAndTypeTag() {
        val r = KxRack.fromDoc("t", KxFile.parseText(sample), lib)
        val a = r.slot(1)!!; val skip = r.slot(2)!!; val same = r.slot(3)!!; val blank = r.slot(4)!!
        assertEquals("干声放大", a.label); assertEquals("gain", a.typeTag)
        assertEquals("SuperGate", skip.label); assertEquals("", skip.typeTag); assertEquals(KxRack.SKIP, skip.status)
        assertEquals("第三方插件，暂不支持，已直通", skip.note); assertEquals(KxRack.SKIP_NOTE, skip.note)
        assertEquals("起的名字与类型名相同时不重复括注", "", same.typeTag); assertEquals("gain", same.label)
        assertEquals("没起名时用类型名", "gain", blank.label)
        // 搜索仍能按类型名找到
        assertTrue(KxSearch.matches(a, "gain"))
    }

    @Test fun describeUsesLabels() {
        val r = KxRack.fromDoc("t", KxFile.parseText(sample), lib)
        val c = r.compile()
        val lines = KxCheck.describe(r, c.outName, KxCheck.static(c.image, c.outName))
        assertTrue(lines[1], lines[1].contains("「干声放大（gain）」已支持"))
        assertTrue(lines[2], lines[2].contains("「SuperGate」跳过") && !lines[2].contains("12345678"))
        assertTrue(lines[3], lines[3].contains("「gain」已支持"))
    }
}
