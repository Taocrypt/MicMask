package com.taocrypt.micmask.desktop

import java.io.File
import java.util.Properties

/**
 * Desktop settings. Linux stores settings in XDG_DATA_HOME/micmask (default ~/.local/share/micmask)
 * with 0700 directory and 0600 file permissions. Old XDG and ~/.micmask settings are imported without deletion.
 */
object Settings {
    val dir: File = DesktopPlatform.configDir.also(DesktopPlatform::ensurePrivateDirectory)
    private val file = File(dir, "desktop.properties")
    private val previousXdgFile = File(DesktopPlatform.previousLinuxConfigDir, "desktop.properties")
    private val legacyFile = File(System.getProperty("user.home"), ".micmask/desktop.properties")
    private val p = Properties().apply {
        val src = listOf(file, previousXdgFile, legacyFile).firstOrNull { it.isFile }
        src?.let { f -> runCatching { f.inputStream().use { load(it) } } }
    }

    init {
        if (DesktopPlatform.isLinux) {
            val changed = sanitizeLinuxSecrets(p)
            if (changed || !file.isFile && p.isNotEmpty()) saveProperties(file, p)
            // Do not leave pairing-code plaintext in imported settings; retain each source file.
            if (changed) listOf(previousXdgFile, legacyFile).filter { it.isFile && it != file }
                .forEach { old -> runCatching { saveProperties(old, p) } }
        }
    }

    @Synchronized fun get(k: String, def: String = ""): String = p.getProperty(k, def)
    @Synchronized fun set(k: String, v: String) { p.setProperty(k, v); save() }
    fun getBool(k: String, def: Boolean) = get(k, def.toString()).toBoolean()
    fun setBool(k: String, v: Boolean) = set(k, v.toString())
    fun getInt(k: String, def: Int) = get(k, def.toString()).toIntOrNull() ?: def
    fun setInt(k: String, v: Int) = set(k, v.toString())

    @Synchronized fun snapshot(): Map<String, String> = p.stringPropertyNames().associateWith { p.getProperty(it) }

    /** Re-key legacy plaintext codes into Secret Service. If unavailable, clear them rather than save them in properties. */
    private fun sanitizeLinuxSecrets(props: Properties): Boolean {
        var changed = false
        val host = props.getProperty("link_code", "")
        if (host.isNotEmpty() && !host.startsWith(CodeStore.SECRET_PREFIX)) {
            val code = CodeStore.decodeForSystem(host, "host")
            val safe = if (code.matches(Regex("\\d{6}"))) CodeStore.encodeForSystem(code, "host") else ""
            props.setProperty("link_code", safe); changed = true
        }
        val saved = props.getProperty("saved_devs", "")
        if (saved.isNotBlank()) {
            val sanitized = runCatching {
                val a = org.json.JSONArray(saved)
                for (i in 0 until a.length()) {
                    val row = a.optJSONObject(i) ?: continue
                    val stored = row.optString("code")
                    if (stored.isEmpty() || stored.startsWith(CodeStore.SECRET_PREFIX)) continue
                    val id = row.optString("id")
                    val code = CodeStore.decodeForSystem(stored, "peer:$id")
                    row.put("code", if (id.isNotBlank() && code.matches(Regex("\\d{6}"))) CodeStore.encodeForSystem(code, "peer:$id") else "")
                    changed = true
                }
                a.toString()
            }.getOrNull()
            if (sanitized != null && sanitized != saved) props.setProperty("saved_devs", sanitized)
        }
        return changed
    }

    @Synchronized private fun save() {
        runCatching { saveProperties(file, p) }
    }

    private fun saveProperties(target: File, props: Properties) {
        DesktopPlatform.ensurePrivateDirectory(target.parentFile)
        val tmp = File(target.parentFile, target.name + ".tmp")
        java.io.FileOutputStream(tmp).use { o -> props.store(o, "MicMask desktop") }
        DesktopPlatform.restrictFile(tmp)
        runCatching { java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE) }
            .recoverCatching { java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            .getOrThrow()
        DesktopPlatform.restrictFile(target)
    }
}
