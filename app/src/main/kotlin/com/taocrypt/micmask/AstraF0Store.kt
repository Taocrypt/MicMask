package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * AstraF0 音高模型（实时 AI 变声 / 文件变声「音高算法」选 AstraF0 时才用，默认仍是 RMVPE）。
 *
 *  - 模型：AstraF0（KdaiP/AstraF0，PyPI astraf0 0.1.0，MIT，https://github.com/KdaiP/AstraF0）自带权重，
 *    由 MicMask 导出为 fp32 ONNX（不量化：量化版 V/UV 抖动更多，fp32 也只有约 4.4 MB）：输入 mel [1,128,T] → 输出概率 [1,T,360]。
 *    mel 前端与解码在 core/AstraF0.kt。只走 CPU，不做 NPU。
 *  - 和 FCPE 一样只从用户自己添加的模型仓库下载（清单 models.json 的 "pitch" 段，按文件名取），App 里不写死地址，
 *    sha256 / 大小以清单为准并校验；多个仓库按仓库顺序优先、同一 sha256 的条目依次回退。
 *    官方仓库目前的文件：4,392,090 B，sha256 1031225996741a6a8bbef2169bcf4b75d5077bee1a35163c86f85cd1137c88b8。
 *  - 存 ModelStore.internalDir，原文件名；实时变声开始时下载过就一起交给 shell（ModelStore.liveNames），变声中切换算法不用重传模型。
 */
object AstraF0Store {
    const val FILE = ModelStore.ASTRAF0
    /** 本地导入时按它认文件（与官方仓库同一份） */
    const val SIZE = 4_392_090L
    const val SHA256 = "1031225996741a6a8bbef2169bcf4b75d5077bee1a35163c86f85cd1137c88b8"

    /** 仓库里拿不到 AstraF0：[noRepo] = 没添加 / 没启用任何仓库；否则是已启用的仓库清单里都没有 */
    class Missing(val noRepo: Boolean) : java.io.IOException(
        if (noRepo) tr("没有启用的模型仓库") else tr("已添加的模型仓库里没有 AstraF0 模型"))

    fun file(ctx: Context): File? = ModelStore.locate(ctx, FILE)?.takeIf { it.length() > 0 }
    fun ready(ctx: Context) = file(ctx) != null

    fun download(ctx: Context, man: com.taocrypt.micmask.repo.ModelRepo.Manifest?, progress: (Float) -> Unit) {
        if (ready(ctx)) { progress(1f); return }
        if (man == null) throw Missing(true)
        if (!com.taocrypt.micmask.repo.ModelRepo.downloadPitch(man, FILE, File(ModelStore.internalDir(ctx), FILE), progress)) throw Missing(false)
    }

    fun delete(ctx: Context) { ModelStore.candidateDirs(ctx).forEach { File(it, FILE).delete() } }
}
