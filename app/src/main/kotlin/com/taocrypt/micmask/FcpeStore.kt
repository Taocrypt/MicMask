package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * FCPE 音高模型（实时 AI 变声「音高算法」选 FCPE 时才用，默认仍是 RMVPE）。
 *
 *  - 模型：torchfcpe 0.0.4 自带的 fcpe_c_v001（MIT，© 2023 CN_ChiTu，https://github.com/CNChTu/FCPE），
 *    由 MicMask 导出为 ONNX 并做 INT8（静态 QDQ）量化：输入 mel [1,T,128] → 输出 salience [1,T,360]。
 *    mel 前端与解码在 core/Fcpe.kt。
 *  - 不进 models.json 的 base 列表（ModelRepo 会给所有用户自动下载 base），只在用户选 FCPE 时按需下载，
 *    地址、大小、sha256 钉死在这里；重新量化要同步改 [SHA256] / [SIZE]。
 *  - 存 ModelStore.internalDir，原文件名；实时变声开始时下载过就一起交给 shell（ModelStore.liveNames），
 *    变声中切换算法不用重传模型。
 */
object FcpeStore {
    const val FILE = ModelStore.FCPE
    const val SIZE = 14_787_314L
    const val SHA256 = "46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6"

    /** 按顺序试：CNB 国内 / 国际（LFS 对象，oid = sha256）→ GitHub Release 附件（2.1.1-alpha.27 起） */
    val URLS = listOf(
        "https://cnb.cool/taocrypt/MicMask/-/lfs/$SHA256?name=fcpe_q8.onnx",
        "https://cnb.build/taocrypt/MicMask/-/lfs/$SHA256?name=fcpe_q8.onnx",
        "https://github.com/Taocrypt/MicMask/releases/download/v2.1.1-alpha.27/fcpe_q8.onnx",
    )

    fun file(ctx: Context): File? = ModelStore.locate(ctx, FILE)?.takeIf { it.length() == SIZE }
    fun ready(ctx: Context) = file(ctx) != null

    /** 下载并校验（大小 + sha256）；失败抛异常，消息给用户看 */
    fun download(ctx: Context, progress: (Float) -> Unit) {
        if (ready(ctx)) { progress(1f); return }
        com.taocrypt.micmask.repo.ModelRepo.downloadDirect(URLS, File(ModelStore.internalDir(ctx), FILE), SHA256, SIZE, progress)
    }

    fun delete(ctx: Context) { ModelStore.candidateDirs(ctx).forEach { File(it, FILE).delete() } }
}
