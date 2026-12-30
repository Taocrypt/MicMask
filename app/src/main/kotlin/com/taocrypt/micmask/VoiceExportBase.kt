package com.taocrypt.micmask

/**
 * round7（第 5 项）：导出音色勾「同时打包基础模型」时打包哪些基础文件（纯逻辑，不调 tr()，单测 VoiceExportBaseTest）。
 * 音高算法是 RMVPE：HuBERT + RMVPE。是 FCPE（AstraF0 同理，调用方传 AstraF0 文件名）：HuBERT + FCPE + RMVPE——RMVPE 保留，因为导入方判断「还缺基础模型」仍要求 RMVPE，
 * FCPE 缺失 / 加载失败时引擎也退回 RMVPE；只打 FCPE 会让对方导入后弹「还缺基础模型」。本机没有 FCPE 文件时照旧只打 HuBERT + RMVPE（[Pick.fcpeMissing] = true，调用方写日志）。
 * 文件名由调用方传入（ModelStore.HUBERT / RMVPE / FCPE），本机没有的基础文件不打包（与原来一样）。
 */
object VoiceExportBase {
    data class Pick(val names: List<String>, val fcpeMissing: Boolean)

    fun pick(fcpe: Boolean, have: (String) -> Boolean, hubert: String, rmvpe: String, fcpeFile: String): Pick {
        val fcpeHave = fcpe && have(fcpeFile)
        val want = if (fcpeHave) listOf(hubert, fcpeFile, rmvpe) else listOf(hubert, rmvpe)
        return Pick(want.filter(have), fcpe && !fcpeHave)
    }
}
