package com.taocrypt.micmask.backup

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.taocrypt.micmask.BuildConfig
import com.taocrypt.micmask.L
import com.taocrypt.micmask.SoundBoard
import com.taocrypt.micmask.TtsLibrary
import com.taocrypt.micmask.tr
import java.io.File

/**
 * 设置 →「备份与恢复」的 Android 侧：收集 / 写回 SharedPreferences 与用户内容目录，读写 SAF 选的文件。
 * 打包 / 解包、键过滤、路径穿越检查都在纯函数 [BackupCodec] 里（有单测）。纯本地，不联网。
 *
 * 日志只记数量、字节数、版本号，不记键值、文件名等内容。
 */
object BackupManager {

    /** 默认文件名：MicMask-备份-yyyyMMdd-HHmm.zip（英文界面为 MicMask-Backup-…） */
    fun defaultName(now: Long = System.currentTimeMillis()): String =
        tr("MicMask-备份") + "-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date(now)) + ".zip"

    /** 用户内容根目录 → 本机目录 */
    fun rootDir(ctx: Context, root: String): File? = when (root) {
        "sounds" -> SoundBoard.dir(ctx)
        "voiceprint" -> File(ctx.filesDir, "voiceprint")
        "tts_library" -> TtsLibrary.dir(ctx)
        else -> null
    }

    private fun listRoot(dir: File): List<Pair<String, File>> {
        if (!dir.isDirectory) return emptyList()
        val base = dir.canonicalFile
        return base.walkTopDown().filter { it.isFile }.mapNotNull { f ->
            val rel = f.canonicalFile.path.removePrefix(base.path + File.separator)
            if (rel == f.canonicalFile.path) null else rel.replace(File.separatorChar, '/') to f
        }.toList()
    }

    class Done(val manifest: BackupCodec.Manifest, val bytes: Long)

    /** 备份到 SAF 文件（阻塞，IO 线程调用）。失败抛异常 */
    fun backup(ctx: Context, uri: Uri): Done {
        val t0 = System.currentTimeMillis()
        val prefs = BackupCodec.PREF_FILES.associateWith { ctx.getSharedPreferences(it, 0).all }
        val files = BackupCodec.ROOTS.flatMap { r ->
            val d = rootDir(ctx, r) ?: return@flatMap emptyList()
            listRoot(d).map { (rel, f) -> BackupCodec.FileItem(r, rel, f) }
        }
        val created = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US).format(java.util.Date(t0))
        val counter = CountingOut((runCatching { ctx.contentResolver.openOutputStream(uri, "wt") }.getOrNull() ?: ctx.contentResolver.openOutputStream(uri))
            ?: throw java.io.IOException("openOutputStream null"))   // 有的文档提供方不支持 "wt"（截断）模式
        val m = counter.use { o ->
            BackupCodec.pack(o, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), t0, created, prefs, files)
        }
        L.i("备份与恢复：备份完成 配置键=${m.prefs.values.sum()} 文件=${m.roots.values.sumOf { it.files }} 包大小=${counter.n}B 耗时=${System.currentTimeMillis() - t0}ms")
        return Done(m, counter.n)
    }

    private class CountingOut(val o: java.io.OutputStream) : java.io.FilterOutputStream(o) {
        var n = 0L
        override fun write(b: Int) { o.write(b); n++ }
        override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, len); n += len }
    }

    private fun stagingDir(ctx: Context) = File(ctx.cacheDir, "backup-restore")

    /** 读备份文件：解包到缓存里的暂存目录并校验（阻塞）。失败抛异常（[BackupCodec.BadBackup] = 不是 / 损坏的备份） */
    fun inspect(ctx: Context, uri: Uri): BackupCodec.Unpacked {
        val st = stagingDir(ctx); st.deleteRecursively(); st.mkdirs()
        try {
            val u = (ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("openInputStream null")).use { BackupCodec.unpack(it, st) }
            L.i("备份与恢复：读取备份 格式v${u.manifest.formatVersion} 来自 ${u.manifest.appVersionName}(${u.manifest.appVersionCode}) 配置键=${u.prefs.values.sumOf { it.size }} 文件=${u.files.values.sumOf { it.size }} 忽略条目=${u.ignored}")
            return u
        } catch (e: Throwable) { st.deleteRecursively(); throw e }
    }

    fun discard(ctx: Context) { stagingDir(ctx).deleteRecursively() }

    /** 备份来自比本机更新的版本 */
    fun fromNewer(m: BackupCodec.Manifest) = m.appVersionCode > BuildConfig.VERSION_CODE.toLong() || m.formatVersion > BackupCodec.FORMAT_VERSION

    /**
     * 覆盖写入（阻塞）：
     *  - prefs：备份里有的文件，先删本机该文件里所有「会备份的键」，再写备份里的键；排除的键（设备标识等）保留本机的。
     *    本机已有同名键但类型不同的跳过（防读取时 ClassCastException）。
     *  - 目录：manifest 列出的根整体覆盖：删本机该根下的用户文件（预设音效等排除项保留），再拷暂存的文件。
     */
    fun apply(ctx: Context, u: BackupCodec.Unpacked) {
        val t0 = System.currentTimeMillis()
        var keys = 0; var skipped = 0
        for ((name, map) in u.prefs) {
            val sp = ctx.getSharedPreferences(name, 0)
            val cur = sp.all
            val e = sp.edit()
            for (k in cur.keys) if (BackupCodec.keepPrefKey(name, k)) e.remove(k)
            for ((k, v) in map) {
                val old = cur[k]
                if (old != null && !sameType(old, v)) { skipped++; continue }
                when (v) {
                    is String -> e.putString(k, v); is Int -> e.putInt(k, v); is Long -> e.putLong(k, v)
                    is Float -> e.putFloat(k, v); is Boolean -> e.putBoolean(k, v)
                    is Set<*> -> e.putStringSet(k, v.filterIsInstance<String>().toSet())
                    else -> { skipped++; continue }
                }
                keys++
            }
            if (!e.commit()) throw java.io.IOException("prefs commit failed: $name")
        }
        var files = 0
        val roots = (u.manifest.roots.keys + u.files.keys).filter { it in BackupCodec.ROOTS }.distinct()
        for (r in roots) {
            val dst = rootDir(ctx, r) ?: continue
            dst.mkdirs()
            for ((rel, f) in listRoot(dst)) if (BackupCodec.keepFile(r, rel)) f.delete()
            val src = File(u.staging, r)
            for (rel in u.files[r].orEmpty()) {
                val s = File(src, rel); val d = File(dst, rel)
                if (!d.canonicalPath.startsWith(dst.canonicalPath + File.separator)) continue
                d.parentFile?.mkdirs()
                s.copyTo(d, overwrite = true); files++
            }
            // 清掉删空的子目录（如某个音效分组）
            dst.walkBottomUp().filter { it != dst && it.isDirectory && it.list()?.isEmpty() == true }.forEach { it.delete() }
        }
        discard(ctx)
        L.i("备份与恢复：恢复完成 配置键=$keys 跳过=$skipped 文件=$files 耗时=${System.currentTimeMillis() - t0}ms")
    }

    private fun sameType(a: Any, b: Any): Boolean = when (a) {
        is String -> b is String; is Int -> b is Int; is Long -> b is Long; is Float -> b is Float
        is Boolean -> b is Boolean; is Set<*> -> b is Set<*>; else -> false
    }

    /** 恢复后重启：结束本 App 其他进程（:ts 等），重开主界面并结束当前进程，让所有设置从磁盘重新读取 */
    fun restart(ctx: Context) {
        L.i("备份与恢复：重启 App")
        val app = ctx.applicationContext
        runCatching {
            app.getSystemService(ActivityManager::class.java)?.runningAppProcesses?.forEach { p ->
                if (p.pid != android.os.Process.myPid() && p.uid == android.os.Process.myUid()) android.os.Process.killProcess(p.pid)
            }
        }
        runCatching {
            val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)?.component
            if (launch != null) app.startActivity(Intent.makeRestartActivityTask(launch))
        }.onFailure { L.w("备份与恢复：重开主界面失败：${it.message}") }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
            Runtime.getRuntime().exit(0)
        }, 300)
    }
}
