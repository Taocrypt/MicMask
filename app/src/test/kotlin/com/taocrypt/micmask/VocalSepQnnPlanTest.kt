package com.taocrypt.micmask

import micmask.core.VocalSepNpuGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.0.2-alpha.3：骁龙人声分离首选 s5-mask + 16=1，垫片不可用 / 带配置编译出错时回退 as-mask；诊断汇总每个计划项一行 */
class VocalSepQnnPlanTest {
    @Test fun plans() {
        assertEquals("s5-mask_g161", VocalSepQnn.PRIMARY.tag)
        assertEquals(QnnShim.CFG_HPSIG, VocalSepQnn.PRIMARY.cfg)
        assertEquals("as-mask", VocalSepQnn.FALLBACK.tag)
        assertNull(VocalSepQnn.FALLBACK.cfg)
        assertEquals(VocalSepNpuGraph.DEFAULT.tag, VocalSepNpu.NPU_VARIANT.tag)
    }

    @Test fun fallbackWhy() {
        var probed = 0
        val ok = { probed++; null as String? }
        // 缓存已在：不探测垫片，直接用首选
        assertNull(VocalSepQnn.fallbackWhy(true, null, ok)); assertEquals(0, probed)
        // 没缓存、垫片就绪：首选
        assertNull(VocalSepQnn.fallbackWhy(false, null, ok)); assertEquals(1, probed)
        // 没缓存、垫片不可用：回退，原因带上垫片的说法
        val w = VocalSepQnn.fallbackWhy(false, null) { "dlopen failed" }
        assertTrue(w!!.contains("QNN 垫片不可用") && w.contains("dlopen failed"))
        // 上次带配置编译出错：回退，即使缓存在、垫片就绪也不再试
        val w2 = VocalSepQnn.fallbackWhy(true, "生成 QNN 上下文失败") { null }
        assertTrue(w2!!.contains("上次带图配置编译没成功"))
    }

    @Test fun diagPlanAndRoles() {
        val plan = VocalSepNpuDiag.qnnPlan().map { it.tag }
        assertEquals(listOf("n", "as-mask", "as", "t", "s5+g161", "s5-mask+g161", "as-mask+g161", "n+g150"), plan)
        val rows = VocalSepNpuDiag.qnnPlan()
        assertEquals(tr("正常路径"), rows.first { it.tag == "s5-mask+g161" }.let { VocalSepNpuDiag.roleOf(it.v, it.cfg) })
        assertEquals(tr("垫片不可用时的回退"), rows.first { it.tag == "as-mask" }.let { VocalSepNpuDiag.roleOf(it.v, it.cfg) })
        assertNull(rows.first { it.tag == "s5+g161" }.let { VocalSepNpuDiag.roleOf(it.v, it.cfg) })
        assertNull(rows.first { it.tag == "as-mask+g161" }.let { VocalSepNpuDiag.roleOf(it.v, it.cfg) })
    }

    @Test fun diagTableHasEveryRow() {
        val plan = VocalSepNpuDiag.qnnPlan().map { it.tag }
        val done = linkedMapOf("s5-mask+g161" to "B", "n" to "A", "s5+g161" to "S")
        val t = VocalSepNpuDiag.table(plan, done) { "$it 未跑" }
        assertEquals(plan.size, t.size)
        assertEquals("A", t[0]); assertEquals("S", t[4]); assertEquals("B", t[5])
        assertEquals("n+g150 未跑", t.last())
    }
}
