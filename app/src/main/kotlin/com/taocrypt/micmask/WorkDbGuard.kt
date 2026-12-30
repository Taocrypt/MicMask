package com.taocrypt.micmask

import android.content.Context
import java.io.File

/**
 * fb-crash-2240：WorkManager（LiteRT 经 ai-delivery / asset-delivery 间接带进来，MicMask 自己不用）的数据库
 * no_backup/androidx.work.workdb 存在但本 App 读不了（属主 / SELinux 标签不对，多见于重装后用备份工具恢复数据），
 * 旧版启动时 WorkManager 自动初始化，读不了就抛异常把进程带崩，App 打不开。
 *
 * 现在：清单里去掉 WorkManagerInitializer（改为按需初始化，MicMaskApp 提供只记日志的初始化异常处理）；
 * 启动时检查 workdb* 有不可读的就整组删掉（下次按需初始化时重建），删不掉就在首页提示「数据目录异常，请清除数据或重装」。
 */
object WorkDbGuard {
    const val PREFIX = "androidx.work.workdb"
    const val HINT = "数据目录异常，请清除数据或重装"

    /** 有删不掉的不可读 workdb 文件（首页提示） */
    @Volatile var broken = false
        private set

    data class Result(val unreadable: List<String>, val deleted: List<String>, val failed: List<String>) {
        val acted get() = unreadable.isNotEmpty()
    }

    /** 纯逻辑：[files] 里 workdb* 有任一不可读 → 整组（含 -wal / -shm）删掉；全部可读什么也不做 */
    fun check(files: List<File>, canRead: (File) -> Boolean, delete: (File) -> Boolean): Result {
        val db = files.filter { it.name.startsWith(PREFIX) }.sortedBy { it.name }
        val bad = db.filter { !canRead(it) }
        if (bad.isEmpty()) return Result(emptyList(), emptyList(), emptyList())
        val deleted = ArrayList<String>(); val failed = ArrayList<String>()
        for (f in db) if (delete(f)) deleted += f.name else failed += f.name
        return Result(bad.map { it.name }, deleted, failed)
    }

    /** 真的打开读一下（access() 可能放行而 open 被 SELinux 拒） */
    private fun readable(f: File): Boolean = runCatching { java.io.FileInputStream(f).use { it.read() }; true }.getOrDefault(false)

    /** 主进程启动时调用（同步，只列一个目录） */
    fun run(app: Context) {
        val dir = runCatching { app.noBackupFilesDir }.getOrNull() ?: return
        val files = runCatching { dir.listFiles()?.toList() }.getOrNull() ?: return
        val r = check(files, ::readable) { f -> runCatching { f.delete() || !f.exists() }.getOrDefault(false) }
        if (!r.acted) return
        broken = r.failed.isNotEmpty()
        runCatching { L.init(app) }
        if (broken) L.e("WorkManager 数据库不可读（${r.unreadable.joinToString(",")}），删除失败：${r.failed.joinToString(",")}（已删 ${r.deleted.joinToString(",").ifEmpty { "无" }}）；首页提示清除数据或重装")
        else L.w("WorkManager 数据库不可读（${r.unreadable.joinToString(",")}），已删除 ${r.deleted.joinToString(",")}，下次按需初始化时重建")
    }
}
