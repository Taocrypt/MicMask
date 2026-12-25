package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * LocalVQE 回声消除模型（软件回声消除选「LocalVQE（实验）」才用）：localvqe-v1.4-aec-200K-f32.gguf（LocalAI-io/LocalVQE，Apache-2.0，
 * 2,924,224 B，sha256 b6e43138588a83bfe903ab5e143b4020b91c1e1629f5a575ac5855ff0003c731）。
 * 和 FCPE 一样只从用户添加的模型仓库下载（清单 "pitch" 段，按文件名取），存 ModelStore.internalDir，下载过就随实时模型交给 shell。
 */
object LvqeStore {
    const val FILE = LocalVqe.MODEL
    class Missing(val noRepo: Boolean) : java.io.IOException(
        if (noRepo) tr("没有启用的模型仓库") else tr("已添加的模型仓库里没有 LocalVQE 模型"))
    fun file(ctx: Context): File? = ModelStore.locate(ctx, FILE)?.takeIf { it.length() > 0 }
    fun ready(ctx: Context) = file(ctx) != null
    fun download(ctx: Context, man: com.taocrypt.micmask.repo.ModelRepo.Manifest?, progress: (Float) -> Unit) {
        if (ready(ctx)) { progress(1f); return }
        if (man == null) throw Missing(true)
        if (!com.taocrypt.micmask.repo.ModelRepo.downloadPitch(man, FILE, File(ModelStore.internalDir(ctx), FILE), progress)) throw Missing(false)
    }
    fun delete(ctx: Context) { ModelStore.candidateDirs(ctx).forEach { File(it, FILE).delete() } }
}
