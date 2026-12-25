package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * DeepFilterNet3 输出降噪模型（实时 AI 变声「输出降噪 → DeepFilterNet3（实验）」才用，默认仍是谱门限）。
 *
 *  - 模型：DeepFilterNet v0.5.6 checkpoint（MIT / Apache-2.0，Rikorose/DeepFilterNet），用 marmalade-stt-android 的
 *    tools/df3-export（Apache-2.0）导出的有状态单图 df3_stream.onnx（48 kHz，STFT 在图内），推理在 core/Df3Stream.kt。
 *  - 和 FCPE 一样只从用户添加的模型仓库下载：清单 models.json 的 "pitch" 段（可选模型段，按文件名取），sha256 / 大小以清单为准并校验。
 *    MicMask 导出的文件：8,784,321 B，sha256 a2045a17d65d5231a92cc38bbf1594c47ad7f9b325a4d8ee5afa5d11cd3a107e。
 *  - 存 ModelStore.internalDir，原文件名；下载过就随实时模型一起交给 shell（ModelStore.liveNames），变声中切换不用重传。
 */
object Df3Store {
    const val FILE = micmask.core.Df3Stream.FILE

    class Missing(val noRepo: Boolean) : java.io.IOException(
        if (noRepo) tr("没有启用的模型仓库") else tr("已添加的模型仓库里没有 DeepFilterNet3 模型"))

    fun file(ctx: Context): File? = ModelStore.locate(ctx, FILE)?.takeIf { it.length() > 0 }
    fun ready(ctx: Context) = file(ctx) != null

    fun download(ctx: Context, man: com.taocrypt.micmask.repo.ModelRepo.Manifest?, progress: (Float) -> Unit) {
        if (ready(ctx)) { progress(1f); return }
        if (man == null) throw Missing(true)
        if (!com.taocrypt.micmask.repo.ModelRepo.downloadPitch(man, FILE, File(ModelStore.internalDir(ctx), FILE), progress)) throw Missing(false)
    }

    fun delete(ctx: Context) { ModelStore.candidateDirs(ctx).forEach { File(it, FILE).delete() } }
}
