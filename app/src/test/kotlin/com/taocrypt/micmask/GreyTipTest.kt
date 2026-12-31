package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.taocrypt.micmask.GreyTip.Why as W

/** 阶段 B12：点灰开关时的原因（用户 12-22 21:49） */
class GreyTipTest {

    @Test fun sepAndKeep() {
        assertEquals(W.NO_SEP_MODEL, GreyTip.sep(ready = false, busy = false))
        assertEquals(W.NO_SEP_MODEL, GreyTip.sep(ready = false, busy = true))     // 没模型比转换中更该说
        assertEquals(W.BUSY, GreyTip.sep(ready = true, busy = true))
        assertNull(GreyTip.sep(ready = true, busy = false))
        assertEquals(W.NO_SEP_MODEL, GreyTip.keep(ready = false, sepOn = false, busy = false))
        assertEquals(W.SEP_OFF, GreyTip.keep(ready = true, sepOn = false, busy = false))
        assertEquals(W.BUSY, GreyTip.keep(ready = true, sepOn = true, busy = true))
        assertNull(GreyTip.keep(ready = true, sepOn = true, busy = false))
        // 和 SepSwitch 的置灰一致：可点 ⇔ 没有原因
        for (ready in listOf(false, true)) for (on in listOf(false, true)) for (busy in listOf(false, true)) {
            val s = SepSwitch.of(on, true, ready, busy)
            assertEquals(s.enabled, GreyTip.sep(ready, busy) == null)
            assertEquals(s.keepEnabled, GreyTip.keep(ready, s.checked, busy) == null)
        }
    }

    @Test fun npu() {
        // SVC「NPU 加速」（阶段 B14：骁龙没下载 NPU 组件 → NPU_NO_PACK）
        assertEquals(W.NPU_UNSUPPORTED, GreyTip.svcNpu(supported = false, pack = false, busy = true))
        assertEquals(W.NPU_NO_PACK, GreyTip.svcNpu(supported = true, pack = false, busy = true))     // 没组件比转换中更该说
        assertEquals(W.BUSY, GreyTip.svcNpu(supported = true, pack = true, busy = true))
        assertNull(GreyTip.svcNpu(supported = true, pack = true, busy = false))
        // 音高用 NPU：天玑不需要组件（不变）；骁龙要组件；其它不支持
        assertNull(GreyTip.f0Why(mtk = true, qnn = false, qnnPack = false))
        assertNull(GreyTip.f0Why(mtk = true, qnn = false, qnnPack = true))
        assertEquals(W.NPU_NO_PACK, GreyTip.f0Why(mtk = false, qnn = true, qnnPack = false))
        assertNull(GreyTip.f0Why(mtk = false, qnn = true, qnnPack = true))
        assertEquals(W.NPU_UNSUPPORTED, GreyTip.f0Why(mtk = false, qnn = false, qnnPack = false))
        // 阶段 B14：去掉 F0_VOICEPRINT（声纹音色时开关不显示），加 NPU_NO_PACK
        // 阶段 B15：加「开始变声」的六个原因；AstraF0：音高算法选它时「音高用 NPU」置灰（F0_ASTRA_CPU）；分离质量（nvs-p-v5）加内存不足、高质量档不支持 NPU
        assertEquals(setOf("NO_SEP_MODEL", "SEP_OFF", "NPU_UNSUPPORTED", "NPU_NO_PACK", "BUSY", "F0_ASTRA_CPU", "SEP_HQ_MEM", "SEP_HQ_NO_NPU",
            "RVC_NONE", "RVC_NOT_SELECTED", "MV2_NONE", "MV2_NOT_SELECTED", "SVC_NONE", "SVC_NOT_SELECTED"), GreyTip.Why.values().map { it.name }.toSet())
        assertEquals(W.BUSY, GreyTip.f0(null, busy = true))
        assertEquals(W.NPU_NO_PACK, GreyTip.f0(W.NPU_NO_PACK, busy = true))
        assertEquals(W.F0_ASTRA_CPU, GreyTip.f0(null, busy = true, astra = true))
        assertEquals(W.NPU_NO_PACK, GreyTip.f0(W.NPU_NO_PACK, busy = false, astra = true))
    }

    /** 阶段 B14：FilePage 里「音高用 NPU」在声纹音色下不显示（不是置灰），「文件模式 fp32」只在 RVC 音色下显示；灰开关提示有「先下载 NPU 组件」 */
    @Test fun filePageHidesInsteadOfGrey() {
        val page = listOf(java.io.File("src/main/kotlin/com/taocrypt/micmask/ui2/FilePage.kt"), java.io.File("app/src/main/kotlin/com/taocrypt/micmask/ui2/FilePage.kt"))
            .first { it.isFile }.readText()
        // 12-31：「音高算法」挪到 SVC「NPU 加速」上面，显示条件提成 f0Shown（声纹音色不显示，同原来）
        assertTrue(page.contains("val f0Shown = st.fileEngine != micmask.core.FileVcPick.VOICEPRINT"))
        val algo = page.indexOf("title = tr(\"音高算法\")")
        val svcNpu = page.indexOf("title = com.taocrypt.micmask.SvcNpuMtk.title()")
        val f0Npu = page.indexOf("title = tr(\"音高用 NPU\")")
        val sepNpu = page.indexOf("title = tr(\"分离用 NPU\")")
        assertTrue("顺序应为 音高算法 → NPU 加速（SVC）→ 音高用 NPU → 分离用 NPU", algo in 0 until svcNpu && svcNpu < f0Npu && f0Npu < sepNpu)
        assertTrue(page.contains("if (st.fileEngine == micmask.core.FileVcPick.RVC)\n                SwitchPreference(checked = st.fileFp32"))
        assertTrue(page.contains("GreyTip.Why.NPU_NO_PACK -> tr(\"先下载 NPU 组件\")"))
        assertTrue("文件页应复用 AI 变声页的 NpuPack", page.contains("NpuPack(vm, qnnArch, qnnHave)"))
        assertTrue(!page.contains("F0_VOICEPRINT"))
        // 12-31：「分离用 NPU」开关不再挂长按（诊断测试入口已删，滑动误触）
        assertTrue(!page.contains("longPressNoClick") && !page.contains("DiagForce"))
    }

    /** 阶段 B15（用户 12-23 17:54）：「开始变声」没选到可用音色 / 模型时置灰的原因 */
    @Test fun startButton() {
        val P = micmask.core.FileVcPick
        assertNull(GreyTip.start(P.RVC, null, null))
        assertEquals(W.RVC_NOT_SELECTED, GreyTip.start(P.RVC, micmask.core.FileVcPick.Missing.NOT_SELECTED, null))
        assertEquals(W.RVC_NONE, GreyTip.start(P.RVC, micmask.core.FileVcPick.Missing.NONE_OF_KIND, null))
        assertEquals(W.MV2_NOT_SELECTED, GreyTip.start(P.VOICEPRINT, micmask.core.FileVcPick.Missing.NOT_SELECTED, null))
        assertEquals(W.MV2_NONE, GreyTip.start(P.VOICEPRINT, micmask.core.FileVcPick.Missing.NONE_OF_KIND, null))
        assertEquals(W.SVC_NOT_SELECTED, GreyTip.start(P.SVC, null, micmask.core.FileVcPick.Missing.NOT_SELECTED))
        assertEquals(W.SVC_NONE, GreyTip.start(P.SVC, null, micmask.core.FileVcPick.Missing.NONE_OF_KIND))
        // SVC 只看模型，RVC / 声纹只看音色
        assertNull(GreyTip.start(P.SVC, micmask.core.FileVcPick.Missing.NONE_OF_KIND, null))
        assertNull(GreyTip.start(P.RVC, null, micmask.core.FileVcPick.Missing.NONE_OF_KIND))
        // 和 FileVcPick 串起来：voice 为 null ⇔ 有原因
        val rvc = listOf("atri48", "yueyue")
        for (sel in listOf(null, "yueyue", "gone")) for (cur in listOf(null, "atri48", "mv2a")) for (list in listOf(rvc, emptyList())) {
            val s = sel?.takeIf { it in list }
            assertEquals(P.voice(s, cur, list) == null, GreyTip.start(P.RVC, P.missing(s, cur, list), null) != null)
        }
        // 文案：用户给的说法；每个原因都有字
        assertEquals("未选择音色，在上面选一个 RVC 音色", fileStartText(W.RVC_NOT_SELECTED))
        assertEquals("未选择音色，在上面选一个声纹音色", fileStartText(W.MV2_NOT_SELECTED))
        assertEquals("未选择 SVC 模型", fileStartText(W.SVC_NOT_SELECTED))
        for (w in listOf(W.RVC_NONE, W.MV2_NONE, W.SVC_NONE)) assertTrue(!fileStartText(w).isNullOrBlank())
        assertNull(fileStartText(W.BUSY))
    }

    /** 阶段 B15：按钮包了 GreyTap，没选输入 / 转换中照原样（不盖 Toast 层）；运行时兜底还在 */
    @Test fun startButtonWiring() {
        fun src(p: String) = listOf(java.io.File("src/main/kotlin/com/taocrypt/micmask/$p"), java.io.File("app/src/main/kotlin/com/taocrypt/micmask/$p")).first { it.isFile }.readText()
        val page = src("ui2/FilePage.kt")
        assertTrue(page.contains("val pickGrey = startWhy != null && st.srcName != null && st.srcLoading == null && !st.busy && !st.recording"))
        assertTrue(page.contains("GreyTap(!pickGrey, startWhy)"))
        assertTrue(!page.contains("请先导入 SVC 模型"))
        val run = src("FileVcRun.kt")
        assertTrue(run.contains("throw startErr(if (none(false)) GreyTip.Why.RVC_NONE else GreyTip.Why.RVC_NOT_SELECTED)"))
        assertTrue(run.contains("throw startErr(if (none(true)) GreyTip.Why.MV2_NONE else GreyTip.Why.MV2_NOT_SELECTED)"))
    }
}
