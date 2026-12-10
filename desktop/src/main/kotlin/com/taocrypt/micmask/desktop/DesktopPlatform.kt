package com.taocrypt.micmask.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** OS/path facts shared by the desktop client; Windows behavior remains unchanged. */
object DesktopPlatform {
    val osName: String = System.getProperty("os.name").orEmpty()
    val isWindows: Boolean = osName.startsWith("Windows", ignoreCase = true)
    val isLinux: Boolean = osName.contains("linux", ignoreCase = true)
    val isMac: Boolean = osName.contains("mac", ignoreCase = true) || osName.contains("darwin", ignoreCase = true)
    val id: String = when { isWindows -> "windows"; isLinux -> "linux"; isMac -> "macos"; else -> "desktop" }

    private fun xdg(name: String, fallback: String): File {
        val supplied = System.getenv(name)?.takeIf { it.isNotBlank() && File(it).isAbsolute }
        return supplied?.let(::File) ?: File(System.getProperty("user.home"), fallback)
    }

    internal fun linuxDataDirectory(home: File, xdgDataHome: String?): File {
        val base = xdgDataHome?.takeIf { it.isNotBlank() && File(it).isAbsolute }?.let(::File)
            ?: File(home, ".local/share")
        return File(base, "micmask")
    }

    val dataDir: File by lazy {
        (if (isWindows) File(System.getenv("LOCALAPPDATA") ?: File(System.getProperty("user.home"), "AppData/Local").path, "MicMask")
        else if (isLinux) linuxDataDirectory(File(System.getProperty("user.home")), System.getenv("XDG_DATA_HOME"))
        else File(System.getProperty("user.home"), ".micmask")).also(::ensurePrivateDirectory)
    }
    /** Linux config, logs, crash reports and runtime state intentionally share one user data directory. */
    val configDir: File by lazy {
        (if (isWindows) File(System.getenv("APPDATA") ?: File(System.getProperty("user.home"), "AppData/Roaming").path, "MicMask")
        else if (isLinux) dataDir
        else File(System.getProperty("user.home"), ".micmask")).also(::ensurePrivateDirectory)
    }
    val stateDir: File by lazy { dataDir }

    /** Previous Linux XDG locations are read/copied on upgrade; sources are never removed. */
    val previousLinuxConfigDir: File by lazy { File(xdg("XDG_CONFIG_HOME", ".config"), "micmask") }
    val previousLinuxStateDir: File by lazy { File(xdg("XDG_STATE_HOME", ".local/state"), "micmask") }

    internal fun importLegacyLogFiles(sourceDirs: List<File>, destination: File) {
        if (!isLinux) return
        ensurePrivateDirectory(destination)
        for ((index, source) in sourceDirs.withIndex()) {
            if (runCatching { source.canonicalFile == destination.canonicalFile }.getOrDefault(false)) continue
            val files = source.listFiles { f ->
                f.isFile && (f.name.matches(Regex("micmask-desktop-.*\\.log")) || f.name.matches(Regex("hs_err_pid\\d+.*\\.log")))
            } ?: continue
            for (file in files) runCatching {
                val plainTarget = File(destination, file.name)
                val target = if (!plainTarget.exists()) plainTarget else File(
                    destination,
                    "${file.nameWithoutExtension}-legacy-${index + 1}-${source.canonicalPath.hashCode().toUInt().toString(16)}.${file.extension}",
                )
                if (!target.exists()) {
                    file.copyTo(target)
                    restrictFile(target)
                }
            }
        }
    }

    fun ensurePrivateDirectory(dir: File) {
        if (!dir.exists()) dir.mkdirs()
        if (isLinux) runCatching { Files.setPosixFilePermissions(dir.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)) }
    }

    fun restrictFile(file: File) {
        if (isLinux) runCatching { Files.setPosixFilePermissions(file.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)) }
    }
}

/** Linux Secret Service adapter. Pairing codes are never persisted in ordinary settings when this is unavailable. */
object LinuxSecretService {
    private const val SERVICE = "micmask-desktop"
    val available: Boolean
        get() = DesktopPlatform.isLinux && commandExists("secret-tool") && !System.getenv("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank()

    private fun commandExists(name: String): Boolean = runCatching {
        val p = ProcessBuilder("sh", "-c", "command -v '$name'").start()
        p.outputStream.close()
        p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    private fun run(args: List<String>, input: String? = null): Pair<Int, String> = runCatching {
        val p = ProcessBuilder(args).redirectErrorStream(true).start()
        if (input != null) p.outputStream.use { it.write(input.toByteArray(Charsets.UTF_8)) } else p.outputStream.close()
        val output = java.util.concurrent.CompletableFuture.supplyAsync { p.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
        if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly()
            output.cancel(true)
            -1 to "Secret Service timed out"
        } else p.exitValue() to output.get(1, java.util.concurrent.TimeUnit.SECONDS).trimEnd()
    }.getOrElse { -1 to (it.message ?: it.javaClass.simpleName) }

    fun store(key: String, value: String): Boolean {
        if (!available || key.isBlank() || value.isBlank()) return false
        val (code, _) = run(listOf("secret-tool", "store", "--label=MicMask pairing code", "service", SERVICE, "key", key), value)
        return code == 0
    }

    fun lookup(key: String): String? {
        if (!available || key.isBlank()) return null
        val (code, value) = run(listOf("secret-tool", "lookup", "service", SERVICE, "key", key))
        return value.takeIf { code == 0 && it.isNotEmpty() }
    }
}
