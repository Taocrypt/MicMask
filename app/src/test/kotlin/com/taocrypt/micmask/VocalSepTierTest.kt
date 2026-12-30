package com.taocrypt.micmask

import micmask.core.VocalSep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 「分离质量」两档：内存档位、门槛、选模型、NPU 灰显、pref 登记、界面文字走 tr() */
class VocalSepTierTest {
    private val gib = 1L shl 30

    @Test fun memClass() {
        // totalMem 比标称小：8 GB 机器约 7.2–7.6 GiB，12 GB 约 11.2 GiB，6 GB 约 5.5 GiB
        assertEquals(8, VocalSepTier.memClassGb((7.3 * gib).toLong()))
        assertEquals(8, VocalSepTier.memClassGb(8 * gib))
        assertEquals(12, VocalSepTier.memClassGb((11.2 * gib).toLong()))
        assertEquals(6, VocalSepTier.memClassGb((5.5 * gib).toLong()))
        assertEquals(16, VocalSepTier.memClassGb((14.9 * gib).toLong()))
        assertEquals(0, VocalSepTier.memClassGb(0))
    }

    @Test fun thresholds() {
        assertFalse(VocalSepTier.hqAllowed((5.5 * gib).toLong()))      // 6 GB：灰掉
        assertFalse(VocalSepTier.hqAllowed(0))                           // 读不到：按不够处理
        assertTrue(VocalSepTier.hqAllowed((7.4 * gib).toLong()))        // 8 GB：能选
        assertTrue(VocalSepTier.hqSlow((7.4 * gib).toLong()))           // 8–12 GB：提示较慢
        assertTrue(VocalSepTier.hqSlow((9.5 * gib).toLong()))           // 10 GB
        assertFalse(VocalSepTier.hqSlow((11.2 * gib).toLong()))         // 12 GB：不提示
        assertFalse(VocalSepTier.hqSlow((5.5 * gib).toLong()))
    }

    @Test fun pick() {
        val big = 12 * gib; val small = 6 * gib
        VocalSepTier.pick(false, big, true).let { assertEquals(VocalSep.STD, it.model); assertNull(it.miss) }
        VocalSepTier.pick(true, big, true).let { assertEquals(VocalSep.HQ, it.model); assertNull(it.miss) }
        VocalSepTier.pick(true, big, false).let { assertEquals(VocalSep.STD, it.model); assertEquals(VocalSepTier.Miss.NOT_DOWNLOADED, it.miss) }
        VocalSepTier.pick(true, small, true).let { assertEquals(VocalSep.STD, it.model); assertEquals(VocalSepTier.Miss.MEM, it.miss) }
        assertTrue(VocalSepTier.hqEffective(true, big)); assertFalse(VocalSepTier.hqEffective(true, small)); assertFalse(VocalSepTier.hqEffective(false, big))
        assertEquals(VocalSepTier.STD, VocalSepTier.parse(null)); assertEquals(VocalSepTier.STD, VocalSepTier.parse("x")); assertEquals(VocalSepTier.HQ, VocalSepTier.parse("hq"))
        assertEquals(VocalSepTier.STD, VocalSepTier.DEFAULT)
    }

    @Test fun npuGreyWhenHq() {
        // 选了高质量：不管芯片，一律「高质量档暂不支持 NPU」（忙时也是这个原因）
        assertEquals(GreyTip.Why.SEP_HQ_NO_NPU, GreyTip.sepNpu(null, false, hq = true))
        assertEquals(GreyTip.Why.SEP_HQ_NO_NPU, GreyTip.sepNpu(GreyTip.Why.NPU_NO_PACK, true, hq = true))
        assertEquals(null, GreyTip.sepNpu(null, false, hq = false))
        assertEquals(GreyTip.Why.SEP_HQ_MEM, GreyTip.sepQuality(memOk = false, busy = false))
        assertEquals(GreyTip.Why.BUSY, GreyTip.sepQuality(memOk = true, busy = true))
        assertEquals(null, GreyTip.sepQuality(memOk = true, busy = false))
    }

    @Test fun prefRegistered() {
        assertEquals(VocalSepTier.PREF, FileParamKeys.SETTERS["setFileSepQuality"])
        assertTrue(VocalSepTier.PREF in FileParamKeys.KEYS)
    }

    @Test fun uiAndLogTexts() {
        fun src(rel: String) = listOf(File(rel), File("app", rel)).first { it.isFile }.readText()
        val page = src("src/main/kotlin/com/taocrypt/micmask/ui2/FilePage.kt")
        for (t in listOf("分离质量", "标准", "高质量", "高质量档暂不支持 NPU", "本机内存不足 8 GB，高质量档不可用", "下载模型", "发布页", "NOTICE", "许可协议"))
            assertTrue("FilePage 应有 tr(\"$t\")", page.contains("tr(\"$t\")"))
        // test4（用户 12-28）：高质量档下载按钮改短为「下载模型」（上方说明已写明是高质量模型），不再用会折行的「下载高质量模型」
        assertTrue("高质量档按钮不再写「下载高质量模型」", !page.contains("tr(\"下载高质量模型\")"))
        assertTrue("界面写明 CC BY-NC-SA 4.0 与非商用", page.contains("CC BY-NC-SA 4.0") && page.contains("不得商用"))
        val vm = src("src/main/kotlin/com/taocrypt/micmask/MainViewModel.kt")
        assertTrue("日志「UI 文件变声分离质量 → 标准/高质量」", vm.contains("L.i(\"UI 文件变声分离质量 → \${VocalSepTier.label(x)}"))
        assertEquals("标准", VocalSepTier.label(false)); assertEquals("高质量", VocalSepTier.label(true))
    }
}
