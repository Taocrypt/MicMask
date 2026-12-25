package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 阶段 B13：导出（单条和历史结果多选）的步骤、进度计数和 FILEVC_EXPORT 日志行 */
class ExportPlanTest {
    @Test fun steps() {
        val w = File("/o/心照_micmask_1_inst.wav")
        ExportPlan.of(w, m4a = false).let { assertEquals("心照_micmask_1_inst.wav", it.name); assertEquals("audio/wav", it.mime); assertFalse(it.encode); assertTrue(ExportPlan.reusable(it)) }
        ExportPlan.of(w, m4a = true).let { assertEquals("心照_micmask_1_inst.m4a", it.name); assertEquals("audio/mp4", it.mime); assertTrue(it.encode); assertFalse(ExportPlan.reusable(it)) }
        // 历史结果里本身就是 m4a 的：原样写，不再编码，也不当成 WAV
        val m = File("/o/a.m4a")
        for (b in listOf(true, false)) ExportPlan.of(m, b).let { assertEquals("audio/mp4", it.mime); assertFalse(it.encode); assertEquals("M4A", it.format); assertFalse(ExportPlan.reusable(it)) }
    }

    @Test fun batchTally() {
        val t = ExportPlan.Tally(4)
        assertEquals(1, t.current)
        t.add(true); t.add(false); assertEquals(3, t.current); assertFalse(t.finished)
        t.add(true); t.add(true)
        assertTrue(t.finished); assertEquals(3, t.ok); assertEquals(1, t.failed); assertEquals(4, t.current)
    }

    @Test fun logLine() {
        val s = ExportPlan.of(File("/o/x_mix.wav"), true)
        val ok = ExportPlan.log(2, 4, s, 44100, 2, 226_827, 226_850, 3_650_000, 2300, "音乐/MicMask/x_mix.m4a", null, null)
        assertTrue(ok.startsWith("FILEVC_EXPORT 2/4 格式=M4A(由WAV编码) 源=x_mix.wav 输出=x_mix.m4a 采样率=44100Hz 声道=2 时长=226.83s 导出后时长=226.85s 字节=3650000 耗时=2300ms"))
        assertTrue(ok.endsWith("位置=音乐/MicMask/x_mix.m4a 结果=成功"))
        val bad = ExportPlan.log(1, 1, ExportPlan.of(File("/o/y_vocal_orig.wav"), false), -1, -1, -1, -1, -1, 5, "-", "媒体库拒绝新建文件", null)
        assertTrue(bad.contains("采样率=? 声道=? 时长=? 字节=?")); assertTrue(bad.endsWith("结果=失败（媒体库拒绝新建文件）"))
        assertTrue(ExportPlan.log(1, 1, ExportPlan.of(File("/o/y_vocal_orig.wav"), false), 44100, 2, 1000, -1, 10, 1, "w", null, "原人声已记").endsWith("分离复用=原人声已记"))
    }
}
