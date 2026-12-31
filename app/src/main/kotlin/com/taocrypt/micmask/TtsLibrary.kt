package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * 旧「常用语音」收藏的目录（tts_library/：合成结果的 wav 副本 + index.tsv）。
 * 2026-12-31 用户要求移除这个功能：TTS 页不再显示、合成后不再自动收录。
 * 目录里已有的文件不删（只是合成结果的副本，但仍随「备份与恢复」打包，见 backup/BackupManager），这里只留目录位置给备份用。
 */
object TtsLibrary {
    fun dir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tts_library").also { it.mkdirs() }
}
