package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「分离用 NPU」开关的置灰判定与日志里的每窗耗时摘要 */
class VocalSepNpuUiTest {
    @Test fun greyReasons() {
        // 判定同「音高用 NPU」：天玑能用、骁龙要组件、其它不支持；忙时置灰
        assertEquals(null, GreyTip.sepNpu(GreyTip.f0Why(mtk = true, qnn = false, qnnPack = false), false))
        assertEquals(GreyTip.Why.NPU_NO_PACK, GreyTip.sepNpu(GreyTip.f0Why(mtk = false, qnn = true, qnnPack = false), false))
        assertEquals(null, GreyTip.sepNpu(GreyTip.f0Why(mtk = false, qnn = true, qnnPack = true), false))
        assertEquals(GreyTip.Why.NPU_UNSUPPORTED, GreyTip.sepNpu(GreyTip.f0Why(mtk = false, qnn = false, qnnPack = false), true))
        assertEquals(GreyTip.Why.BUSY, GreyTip.sepNpu(null, true))
    }

    @Test fun prefKeyRegistered() {
        assertEquals(FileVcModels.PREF_NPU_SEP, FileParamKeys.SETTERS["setFileSepNpu"])
        assertTrue(FileVcModels.PREF_NPU_SEP in FileParamKeys.KEYS)
        assertEquals(false, FileVcModels.NPU_SEP_DEFAULT)
    }

    @Test fun winStat() {
        assertEquals("-", VocalSepRun.winStat(emptyList()))
        assertEquals("首窗900ms 中位300ms 最大900ms（3窗）", VocalSepRun.winStat(listOf(900L, 300L, 200L)))
    }
}
