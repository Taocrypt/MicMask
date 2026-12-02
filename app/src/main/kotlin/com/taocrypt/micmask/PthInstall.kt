package com.taocrypt.micmask

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** A committed pair can finish installing after process death. Both weights exist before publication starts. */
internal object PthInstall {
    val suffixes = listOf("_stream_qdq.onnx", "_stream_b50_qdq.onnx")
    private val voiceId = Regex("[\\p{L}\\p{N}_-]+")
    private val active = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, java.util.concurrent.FutureTask<String>>()
    private val conversion = Any()

    fun convertOnce(uri: String, name: String, work: () -> String): String {
        val key = uri to name
        val task = java.util.concurrent.FutureTask { synchronized(conversion) { work() } }
        val existing = active.putIfAbsent(key, task)
        if (existing != null) return awaitNativeWork { existing.get() }
        return try { task.run(); awaitNativeWork { task.get() } } finally { active.remove(key, task) }
    }

    @Synchronized fun publish(dir: File, external: File, staged: File, voice: String) {
        require(voiceId.matches(voice) && staged.parentFile == dir)
        require(suffixes.all { File(staged, voice + it).length() > 0 })
        recover(dir, external)
        File(staged, "voice").writeText(voice)
        Files.move(staged.toPath(), File(dir, ".pth-ready").toPath(), ATOMIC_MOVE)
        recover(dir, external)
    }

    @Synchronized fun recover(dir: File, external: File) {
        val ready = File(dir, ".pth-ready")
        if (!ready.isDirectory) return
        val marker = File(ready, "voice")
        if (!marker.exists() && ready.list()?.isEmpty() == true) { Files.delete(ready.toPath()); return }
        val voice = marker.readText()
        check(voiceId.matches(voice))
        for (suffix in suffixes) {
            val name = voice + suffix
            val src = File(ready, name)
            val dst = File(dir, name)
            if (src.isFile) Files.move(src.toPath(), dst.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            check(dst.isFile && dst.length() > 0) { "缺少已转换的模型 $name" }
        }
        for (suffix in suffixes) Files.deleteIfExists(File(external, voice + suffix).toPath())
        Files.delete(marker.toPath())
        Files.delete(ready.toPath())
    }
}
