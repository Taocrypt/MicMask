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
    private val staleLock = Any()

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

    @Synchronized fun recover(dir: File, external: File, log: (String) -> Unit = { L.w(it) },
                             del: (java.nio.file.Path) -> Boolean = Files::deleteIfExists) {
        val ready = File(dir, ".pth-ready")
        if (!ready.isDirectory) return
        val marker = File(ready, "voice")
        if (!marker.exists() && ready.list()?.isEmpty() == true) { Files.delete(ready.toPath()); return }
        // 残留的 .pth-ready 不完整（alpha.3 失败留下、文件已缺等）：记一行、整个丢弃后正常返回，不抛——
        // 否则 publish 开头的 recover 一直失败，之后导入任何音色都失败，启动时也每次刷警告（alpha.4 实机日志）
        val voice = if (marker.isFile) runCatching { marker.readText() }.getOrNull() else null
        if (voice == null || !voiceId.matches(voice)) {
            discard(ready, "音色标记${if (voice == null) "缺失 / 读不了" else "无效（$voice）"}", log); return
        }
        val bad = incomplete(dir, ready, voice)
        if (bad != null) { discard(ready, "voice=$voice 缺少 $bad", log); return }
        for (suffix in suffixes) {
            val name = voice + suffix
            val src = File(ready, name)
            val dst = File(dir, name)
            if (src.isFile) Files.move(src.toPath(), dst.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            check(dst.isFile && dst.length() > 0) { "缺少已转换的模型 $name" }
        }
        // 模型已在内部目录；外部同名旧副本删不掉（外部目录属主错乱等，EACCES）只记一行，不让整个安装失败
        for (suffix in suffixes) dropExternal(dir, external, voice + suffix, "pth 安装", log, del)
        Files.delete(marker.toPath())
        Files.delete(ready.toPath())
    }

    /**
     * 残留 ready 是否完整；不完整返回缺的文件名（null = 完整）。合法状态只有：按 [suffixes] 顺序前面几档已搬进 [dir]、
     * 其余都还在 [ready] 里（recover 中途进程被杀）。某档在 ready 和内部都没有，或后一档已不在 ready 而前一档还在
     * （只剩一档，这次安装本来就不完整），都算不完整、丢弃
     */
    private fun incomplete(dir: File, ready: File, voice: String): String? {
        var moved = true
        for (suffix in suffixes) {
            val name = voice + suffix
            val inReady = File(ready, name).let { it.isFile && it.length() > 0 }
            if (inReady) { moved = false; continue }
            if (!moved) return "$name（ready 里缺这一档，另一档仍在 ready）"
            if (!File(dir, name).let { it.isFile && it.length() > 0 }) return "$name（ready 与内部目录都没有）"
        }
        return null
    }

    /** 丢弃整个 .pth-ready（含里面残留文件）；删不掉就改名挪开，保证之后的 publish 能用 .pth-ready。都失败才抛 */
    private fun discard(ready: File, why: String, log: (String) -> Unit) {
        val left = ready.list()?.joinToString(",").orEmpty()
        val gone = ready.deleteRecursively()
        val aside = if (gone) null else File(ready.parentFile, ".pth-stale-${System.nanoTime()}")
        val moved = aside != null && runCatching { Files.move(ready.toPath(), aside.toPath(), ATOMIC_MOVE); true }.getOrDefault(false)
        val tail = if (gone) "" else if (moved) "；目录删不掉，已改名为 ${aside?.name}" else "；目录删不掉也改不了名"
        log("pth 安装：残留的待完成安装不完整，已丢弃（$why；残留文件：${left.ifEmpty { "无" }}）$tail")
        check(gone || moved) { "残留的待完成安装删不掉：${ready.path}" }
    }

    /** 内部目录下的清单：外部删不掉、但仍看得见的同名旧副本（名\t长度\t修改时间）。查找时这些名字优先用内部文件 */
    const val STALE = ".ext-stale"

    /**
     * 新文件已写进内部目录 [internal] 后，删外部目录 [external] 里的同名旧副本。
     * 删不掉（任何异常）只记一行；旧副本仍看得见就记进 [STALE]，之后 ModelStore 查找时跳过它、用内部的。
     */
    fun dropExternal(internal: File, external: File, name: String, what: String, log: (String) -> Unit = { L.w(it) },
                     del: (java.nio.file.Path) -> Boolean = Files::deleteIfExists) {
        val f = File(external, name)
        val err = try { del(f.toPath()); null } catch (e: Exception) { e }
            ?: return
        log("$what：外部旧副本删不掉，已忽略（内部目录的新文件为准）：${f.path}（${err.javaClass.simpleName}: ${err.message}）")
        val seen = try { f.isFile } catch (_: Exception) { false }
        if (!seen) return
        try {
            synchronized(staleLock) {
                val list = File(internal, STALE)
                val keep = readStale(list).filterKeys { it != name }
                val line = "$name\t${f.length()}\t${f.lastModified()}"
                list.writeText((keep.values + line).joinToString("\n", postfix = "\n"))
            }
        } catch (e: Exception) { log("$what：记录外部旧副本失败：${e.javaClass.simpleName}: ${e.message}") }
    }

    /** 外部里仍是「当时删不掉的那份」（长度、修改时间都没变）的文件名；外部文件没了或被换过的条目顺手清掉 */
    fun staleExternal(internal: File, external: File): Set<String> {
        val list = File(internal, STALE)
        if (!list.isFile) return emptySet()
        return try {
            synchronized(staleLock) {
                val all = readStale(list)
                val live = all.filter { (n, line) ->
                    val p = line.split('\t'); val f = File(external, n)
                    p.size == 3 && f.isFile && f.length().toString() == p[1] && f.lastModified().toString() == p[2]
                }
                if (live.size != all.size) {
                    if (live.isEmpty()) list.delete() else list.writeText(live.values.joinToString("\n", postfix = "\n"))
                }
                live.keys
            }
        } catch (_: Exception) { emptySet() }
    }

    private fun readStale(list: File): Map<String, String> =
        if (!list.isFile) emptyMap()
        else list.readLines().filter { it.isNotBlank() }.associateBy { it.substringBefore('\t') }
}
