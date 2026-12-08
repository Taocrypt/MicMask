package com.taocrypt.micmask

import org.junit.Test
import java.io.File
import java.nio.file.Files

/** alpha.4 实机：alpha.3 失败残留的 .pth-ready（voice=塔菲）文件已缺，recover 一直抛 → 之后导入任何音色都失败（纯逻辑，不调 tr()） */
class PthStaleReadyTest {
    private fun tmp(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("pthstale").toFile()
        try { block(File(root, "int").apply { mkdirs() }, File(root, "ext").apply { mkdirs() }) } finally { root.deleteRecursively() }
    }

    private fun staged(dir: File, voice: String, tag: Byte): File {
        val st = Files.createTempDirectory(dir.toPath(), ".pth-stage-").toFile()
        for (s in PthInstall.suffixes) File(st, voice + s).writeBytes(ByteArray(4096) { tag })
        return st
    }

    @Test
    fun staleReadyMissingEverywhereIsDiscardedThenPublishSucceeds() = tmp { internal, external ->
        // 残留：marker=塔菲，ready 里只有省电档，标准档在 ready 和内部目录都没有（实机日志的情形）
        val ready = File(internal, ".pth-ready").apply { mkdirs() }
        File(ready, "voice").writeText("塔菲")
        File(ready, "塔菲" + PthInstall.suffixes[1]).writeBytes(ByteArray(4096) { 3 })
        val logs = ArrayList<String>()
        PthInstall.recover(internal, external, { logs += it })   // 不抛
        check(!ready.exists()) { "残留 ready 应整个删掉" }
        check(PthInstall.suffixes.none { File(internal, "塔菲$it").exists() }) { "不完整的残留不应装进内部目录" }
        check(logs.size == 1 && "塔菲" in logs[0] && "塔菲" + PthInstall.suffixes[0] in logs[0]) { "应记一行含 voice 与缺的文件：$logs" }
        // 再 recover 是空操作（启动时不再反复刷）
        PthInstall.recover(internal, external, { logs += "again:$it" })
        check(logs.none { it.startsWith("again:") })
        // 之后导入别的音色正常完成
        PthInstall.publish(internal, external, staged(internal, "高松灯", 9), "高松灯")
        check(PthInstall.suffixes.all { File(internal, "高松灯$it").length() == 4096L })
        check(!File(internal, ".pth-ready").exists())
    }

    @Test
    fun publishSucceedsWithStaleReadyStillPresent() = tmp { internal, external ->
        // publish 开头的 recover 遇到残留：残留被丢弃，新导入（同名塔菲）照常完成
        val ready = File(internal, ".pth-ready").apply { mkdirs() }
        File(ready, "voice").writeText("塔菲")
        val logs = ArrayList<String>()
        L.sink = { _, m -> synchronized(logs) { logs += m } }   // publish 走默认 L.w，JVM 上不碰 android.util.Log
        try { PthInstall.publish(internal, external, staged(internal, "塔菲", 5), "塔菲") } finally { L.sink = null }
        check(PthInstall.suffixes.all { File(internal, "塔菲$it").let { f -> f.length() == 4096L && f.readBytes()[0] == 5.toByte() } })
        check(!File(internal, ".pth-ready").exists())
        check(logs.size == 1 && "已丢弃" in logs[0] && "voice=塔菲" in logs[0]) { "$logs" }
    }

    @Test
    fun onlySecondTierLeftWhileFirstStillInReadyIsDiscarded() = tmp { internal, external ->
        // 标准档在 ready、省电档 ready 里没有（即使内部目录有旧的省电档）：不是合法的中途状态，丢弃；内部旧文件不动
        val ready = File(internal, ".pth-ready").apply { mkdirs() }
        File(ready, "voice").writeText("v3")
        File(ready, "v3" + PthInstall.suffixes[0]).writeBytes(ByteArray(4096) { 1 })
        File(internal, "v3" + PthInstall.suffixes[1]).writeBytes(ByteArray(2048) { 2 })
        val logs = ArrayList<String>()
        PthInstall.recover(internal, external, { logs += it })
        check(!ready.exists())
        check(!File(internal, "v3" + PthInstall.suffixes[0]).exists())
        check(File(internal, "v3" + PthInstall.suffixes[1]).length() == 2048L) { "内部已有文件不应被删" }
        check(logs.size == 1 && "v3" + PthInstall.suffixes[1] in logs[0]) { "$logs" }
    }

    @Test
    fun midMoveCrashStillRecovers() = tmp { internal, external ->
        // 合法中途状态：标准档已搬进内部、省电档仍在 ready → 照常装完
        val ready = File(internal, ".pth-ready").apply { mkdirs() }
        File(ready, "voice").writeText("v4")
        File(internal, "v4" + PthInstall.suffixes[0]).writeBytes(ByteArray(4096) { 1 })
        File(ready, "v4" + PthInstall.suffixes[1]).writeBytes(ByteArray(4096) { 2 })
        val logs = ArrayList<String>()
        PthInstall.recover(internal, external, { logs += it })
        check(!ready.exists())
        check(PthInstall.suffixes.all { File(internal, "v4$it").length() == 4096L })
        check(logs.isEmpty()) { "$logs" }
    }

    @Test
    fun readyWithoutMarkerButFilesIsDiscarded() = tmp { internal, external ->
        val ready = File(internal, ".pth-ready").apply { mkdirs() }
        File(ready, "x" + PthInstall.suffixes[0]).writeBytes(ByteArray(10))
        val logs = ArrayList<String>()
        PthInstall.recover(internal, external, { logs += it })
        check(!ready.exists())
        check(logs.size == 1 && "音色标记" in logs[0]) { "$logs" }
    }
}
