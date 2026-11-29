package com.taocrypt.micmask.desktop

import java.io.File
import java.util.Properties

/**
 * 电脑版设置：%APPDATA%\MicMask\desktop.properties（非 Windows 开发机用 ~/.micmask/）。
 * 卸载 / 升级不动这个目录（MSI 只装 Program Files 下的程序；CI 升级测试 B–F 与「卸载后重装」H 实测保留，含 beacon_iid）。
 * 写入用「临时文件 + 原子替换」：旧写法直接截断原文件再写，进程在写到一半时被结束（退出时 halt、应用内更新拉起安装后退出、
 * 关机）会留下空/半截文件，下次启动读不出来 → 安装 ID（赞助绑定用）重新生成、已保存设备丢失。
 */
object Settings {
    val dir: File = (System.getenv("APPDATA")?.let { File(it, "MicMask") } ?: File(System.getProperty("user.home"), ".micmask")).apply { mkdirs() }
    private val file = File(dir, "desktop.properties")
    private val p = Properties().apply {
        // 原子替换前被打断时正式文件还在；只有正式文件不存在时才退回临时文件
        val src = if (file.isFile) file else File(dir, "desktop.properties.tmp").takeIf { it.isFile }
        src?.let { f -> runCatching { f.inputStream().use { load(it) } } }
    }

    @Synchronized fun get(k: String, def: String = ""): String = p.getProperty(k, def)
    @Synchronized fun set(k: String, v: String) { p.setProperty(k, v); save() }
    fun getBool(k: String, def: Boolean) = get(k, def.toString()).toBoolean()
    fun setBool(k: String, v: Boolean) = set(k, v.toString())
    fun getInt(k: String, def: Int) = get(k, def.toString()).toIntOrNull() ?: def
    fun setInt(k: String, v: Int) = set(k, v.toString())

    @Synchronized fun snapshot(): Map<String, String> = p.stringPropertyNames().associateWith { p.getProperty(it) }

    @Synchronized private fun save() {
        runCatching {
            val tmp = File(dir, "desktop.properties.tmp")
            java.io.FileOutputStream(tmp).use { o -> p.store(o, "MicMask desktop") }
            runCatching { java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE) }
                .recoverCatching { java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                .getOrThrow()
        }
    }
}
