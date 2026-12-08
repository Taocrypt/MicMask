package com.taocrypt.micmask

import java.io.File

/**
 * 建目录的公共逻辑（NPU 组件下载 ENOENT 之后补）：File.mkdirs() 失败只返回 false、拿不到原因，
 * 外部目录 Android/data/<包名>/files 下的子目录被清理软件删掉后可能静默建不出来，后面写文件才报 ENOENT。
 */
object Dirs {
    /** 建目录（java.nio Files.createDirectories）；成功返回 null，失败返回真实原因（异常类名 + 信息） */
    fun mkdirsWhy(dir: File): String? {
        if (dir.isDirectory) return null
        return try {
            java.nio.file.Files.createDirectories(dir.toPath())
            if (dir.isDirectory) null else "createDirectories 未报错但目录仍不存在"
        } catch (t: Throwable) {
            if (dir.isDirectory) null else "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    /**
     * 只给 App 进程自己读写的目录用（TTS、音色模型：读取和送进注入进程都由 App 完成）：
     * 外部目录建得出就用外部，建不出记下原因并改用内部目录（这两处的查找本来就认内部目录）。
     */
    fun extOrInternal(ext: File, internal: File, what: String, log: (String) -> Unit = { L.w(it) }): File {
        val why = mkdirsWhy(ext) ?: return ext
        log("$what：外部目录 ${ext.path} 建不出（$why），改用内部目录 ${internal.path}")
        mkdirsWhy(internal)?.let { log("$what：内部目录 ${internal.path} 也建不出（$it）") }
        return internal
    }
}

/**
 * 外部私有目录（getExternalFilesDir，Android/data/com.taocrypt.micmask/files）存在但写不进：
 * 常见于清除数据 / 重装后目录属主错乱、或被 root / shell 进程写过（日志里 qq_pending.txt、tts 与 models 下的文件全是 EACCES）。
 * App 启动时查一次：每个进程只记一行日志；提示只给一次（存 prefs），目录恢复可写后清掉记录，再坏会再提示一次。
 */
object ExtDirCheck {
    private const val KEY = "ext_unwritable_hinted"
    @Volatile private var checked = false

    /** 目录存在且写得进 / 目录不存在 → null；存在但写不进 → 原因（异常类名 + 信息） */
    fun unwritable(dir: java.io.File?): String? {
        if (dir == null || !dir.isDirectory) return null
        val probe = java.io.File(dir, ".mm-write-probe")
        return try {
            java.nio.file.Files.write(probe.toPath(), byteArrayOf(1))
            java.nio.file.Files.deleteIfExists(probe.toPath())
            null
        } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}" }
    }

    /** 本进程第一次调用时检查；需要提示用户时返回提示文案（只返回一次），否则 null。会做磁盘 IO，别在主线程调 */
    fun onAppStart(ctx: android.content.Context): String? {
        if (checked) return null
        checked = true
        val dir = ctx.getExternalFilesDir(null)
        val why = unwritable(dir)
        val sp = ctx.getSharedPreferences("ext_dir", 0)
        if (why == null) {
            if (sp.getBoolean(KEY, false)) { sp.edit().remove(KEY).apply(); L.i("外部数据目录已恢复可写：${dir?.path}") }
            return null
        }
        val first = !sp.getBoolean(KEY, false)
        L.w("外部数据目录不可写：${dir?.path}（$why）；依赖它的功能（QQ 待发录音、TTS 文本、录音 / 输出、外部模型目录）可能失败；${if (first) "已提示用户" else "之前已提示过，本次不再提示"}")
        if (!first) return null
        sp.edit().putBoolean(KEY, true).apply()
        return tr("App 外部数据目录（Android/data/com.taocrypt.micmask）无法写入，部分功能可能失败。可用文件管理器或 root 删除该目录后重启 App")
    }
}
