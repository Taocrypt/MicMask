package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 B15：第一次编译 HuBERT 整段图时的进度文字（约 2 分钟 + 已用时间）和取消后后台继续的接线 */
class QnnHubLongStageTest {
    @Test fun stageText() {
        assertEquals("正在为 NPU 准备 HuBERT（只需一次，约 2 分钟）", QnnHubLong.genStage(0))
        assertEquals("正在为 NPU 准备 HuBERT（只需一次，约 2 分钟） · 已 1:12", QnnHubLong.genStage(72_400))
        assertEquals("0:05", QnnHubLong.mmss(5_999))
        assertEquals("2:15", QnnHubLong.mmss(135_126))
    }

    @Test fun wiring() {
        fun src(p: String) = listOf(java.io.File("src/main/kotlin/com/taocrypt/micmask/$p"), java.io.File("app/src/main/kotlin/com/taocrypt/micmask/$p")).first { it.isFile }.readText()
        val q = src("QnnHubLong.kt")
        assertTrue("编译放后台线程", q.contains("\"qnn-hubL-gen\""))
        assertTrue("取消时标 detached，后台继续", q.contains("g.detached = true"))
        assertTrue("先写 .tmp 再改名，不留半截上下文", q.contains("tmp.renameTo(ctx)"))
        assertTrue("再次开始时接着等同一个编译", q.contains("running(base)?.let"))
        assertTrue(!q.contains("tr(\"正在为 NPU 准备 HuBERT（只需一次）\")"))
        val r = src("FileVcRun.kt")
        assertTrue("等编译时的取消不当成 NPU 出错", r.contains("r.exceptionOrNull()?.let { if (it is Cancelled) throw it }"))
        assertTrue(r.contains("SvcFilePipeline.hubMaxSec(o.overlapSec, QnnHubLong.T)"))
    }
}
