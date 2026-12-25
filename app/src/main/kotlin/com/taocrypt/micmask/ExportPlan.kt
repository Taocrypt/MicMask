package com.taocrypt.micmask

import java.io.File

/**
 * 阶段 B13：文件变声结果导出（单条和历史结果多选导出共用）的纯逻辑，单测 ExportPlanTest。
 *  - 每条要做什么（[of]）：WAV 原样写进「音乐/MicMask」；选 M4A 时 WAV 先编码成同名 .m4a；本身就是 .m4a 的（历史结果里以前导出留下的）原样写，不再编码。
 *  - 只有原样写进去的 WAV 才可能记成分离复用来源（[reusable]，M4A 是有损的，不认）。
 *  - FILEVC_EXPORT 日志行（[log]）和批量进度、汇总（[Tally]）。阶段 B14：M4A 行末加「编码器=<名字>（<类别>）」。
 */
object ExportPlan {
    class Step(val src: File, val name: String, val mime: String, val encode: Boolean, val format: String)

    fun of(f: File, m4a: Boolean): Step = when {
        f.extension.equals("m4a", true) -> Step(f, f.name, "audio/mp4", false, "M4A")
        m4a -> Step(f, f.nameWithoutExtension + ".m4a", "audio/mp4", true, "M4A")
        else -> Step(f, f.name, "audio/wav", false, "WAV")
    }

    /** 导出的内容和 output/ 里的 WAV 逐字节相同（可以记进分离复用索引） */
    fun reusable(s: Step): Boolean = s.format == "WAV" && !s.encode

    /** 批量导出的计数 */
    class Tally(val total: Int) {
        var done = 0; private set
        var ok = 0; private set
        val failed get() = done - ok
        /** 正在导出第几条（1 起） */
        val current get() = minOf(done + 1, total)
        fun add(success: Boolean) { done++; if (success) ok++ }
        val finished get() = done >= total
    }

    /**
     * FILEVC_EXPORT 一行：格式、采样率、声道、时长、字节数、耗时、写到哪里、成功或失败原因、时长核对。
     * [rate] / [ch] 是导出文件的（M4A 是编码后的），[srcMs] 原文件时长、[outMs] 导出文件读出的时长（WAV 不另读，为 -1）。
     */
    fun log(index: Int, total: Int, s: Step, rate: Int, ch: Int, srcMs: Long, outMs: Long, bytes: Long, ms: Long, where: String,
            error: String?, reuse: String?, codec: String? = null): String =
        "FILEVC_EXPORT ${index}/${total} 格式=${s.format}${if (s.encode) "(由WAV编码)" else ""} 源=${s.src.name} 输出=${s.name} " +
            "采样率=${if (rate > 0) "${rate}Hz" else "?"} 声道=${if (ch > 0) ch else "?"} 时长=${fmtMs(srcMs)}" +
            (if (outMs >= 0) " 导出后时长=${fmtMs(outMs)}" else "") +
            " 字节=${if (bytes >= 0) bytes else "?"} 耗时=${ms}ms 位置=$where " +
            (if (error == null) "结果=成功" else "结果=失败（$error）") +
            (reuse?.let { " 分离复用=$it" } ?: "") +
            (codec?.let { " 编码器=$it" } ?: "")

    private fun fmtMs(ms: Long) = if (ms < 0) "?" else "%.2fs".format(ms / 1000.0)
}
