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
