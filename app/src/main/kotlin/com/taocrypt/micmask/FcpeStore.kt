package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * FCPE 音高模型（实时 AI 变声「音高算法」选 FCPE 时才用，默认仍是 RMVPE）。
 *
 *  - 模型：torchfcpe 0.0.4 自带的 fcpe_c_v001（MIT，© 2023 CN_ChiTu，https://github.com/CNChTu/FCPE），
 *    由 MicMask 导出为 ONNX 并做 INT8（静态 QDQ）量化：输入 mel [1,T,128] → 输出 salience [1,T,360]。
 *    mel 前端与解码在 core/Fcpe.kt。
 *  - 和 HuBERT / RMVPE 一样只从用户自己添加的模型仓库（设置 → 模型仓库）下载，App 里不写死地址：
 *    清单 models.json 的 "pitch" 段（见 ModelRepo），sha256 / 大小以清单为准并校验；多个仓库按仓库顺序优先、
 *    同一 sha256 的条目依次回退。不放 base 段：旧版会把 base 当成所有音色必下的基础文件。
 *    官方仓库目前的文件：14,787,314 B，sha256 46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6。
 *  - 存 ModelStore.internalDir，原文件名；实时变声开始时下载过就一起交给 shell（ModelStore.liveNames），
 *    变声中切换算法不用重传模型。
 */
object FcpeStore {
    const val FILE = ModelStore.FCPE
    /** 本地导入时按它认文件（与官方仓库同一份） */
    const val SIZE = 14_787_314L
    const val SHA256 = "46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6"

    /** 仓库里拿不到 FCPE：[noRepo] = 没添加 / 没启用任何仓库；否则是已启用的仓库清单里都没有 FCPE */
    class Missing(val noRepo: Boolean) : java.io.IOException(
        if (noRepo) tr("没有启用的模型仓库") else tr("已添加的模型仓库里没有 FCPE 模型"))

    /** 下载经 .part 改名落地，文件在即完整（下载时已按清单校验 sha256） */
    fun file(ctx: Context): File? = ModelStore.locate(ctx, FILE)?.takeIf { it.length() > 0 }
    fun ready(ctx: Context) = file(ctx) != null

    /** 从仓库清单 [man] 下载并校验（大小 + sha256）；[man] 为 null 表示没有启用的仓库。拿不到抛 [Missing]，其他失败抛异常，消息给用户看 */
    fun download(ctx: Context, man: com.taocrypt.micmask.repo.ModelRepo.Manifest?, progress: (Float) -> Unit) {
        if (ready(ctx)) { progress(1f); return }
        if (man == null) throw Missing(true)
        if (!com.taocrypt.micmask.repo.ModelRepo.downloadPitch(man, FILE, File(ModelStore.internalDir(ctx), FILE), progress)) throw Missing(false)
    }

    fun delete(ctx: Context) { ModelStore.candidateDirs(ctx).forEach { File(it, FILE).delete() } }
}
