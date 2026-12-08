package com.taocrypt.micmask

import org.junit.Test
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.Files

/** 外部私有目录不可写（实机日志：删外部旧副本抛 AccessDeniedException）时 pth 安装仍要完成 */
class PthInstallExtTest {
    private fun stage(dir: File, voice: String, tag: String) {
        val ready = File(dir, ".pth-ready").apply { mkdirs() }
        for (s in PthInstall.suffixes) File(ready, voice + s).writeBytes(ByteArray(4096) { tag[0].code.toByte() })
        File(ready, "voice").writeText(voice)
    }

    @Test
    fun recoverFinishesWhenExternalDeleteThrows() {
        val root = Files.createTempDirectory("pthext").toFile()
        try {
            val internal = File(root, "int").apply { mkdirs() }
            val external = File(root, "ext").apply { mkdirs() }
            val voice = "塔菲"
            // 外部有同名旧副本（看得见、删不掉）
            for (s in PthInstall.suffixes) File(external, voice + s).writeBytes(ByteArray(2048) { 7 })
            stage(internal, voice, "N")
            val logs = ArrayList<String>()
            PthInstall.recover(internal, external, { logs += it }) { p -> throw AccessDeniedException(p.toString()) }
            // 内部文件就位、marker 与 ready 目录清掉
            for (s in PthInstall.suffixes) {
                val f = File(internal, voice + s)
                check(f.isFile && f.length() == 4096L && f.readBytes()[0] == 'N'.code.toByte()) { "内部文件应就位：${f.name}" }
            }
            check(!File(internal, ".pth-ready/voice").exists()) { "marker 应已删除" }
            check(!File(internal, ".pth-ready").exists()) { "ready 目录应已删除" }
            // 每个删不掉的旧副本记一行，带路径和异常类型
            check(logs.size == PthInstall.suffixes.size) { "日志行数：$logs" }
            check(logs.all { "AccessDeniedException" in it && external.path in it }) { "日志应含路径与异常类型：$logs" }
            // 外部旧副本记进清单 → 查找时优先内部
            check(PthInstall.staleExternal(internal, external) == PthInstall.suffixes.map { voice + it }.toSet())
            // 再次 recover 是空操作（不再刷「待完成的音色安装」）
            PthInstall.recover(internal, external, { logs += "again:$it" }) { error("不应再删") }
            check(logs.none { it.startsWith("again:") })
            // 外部旧副本被换掉或删掉后，清单条目自动作废
            val a = File(external, voice + PthInstall.suffixes[0])
            a.writeBytes(ByteArray(3000) { 1 })
            File(external, voice + PthInstall.suffixes[1]).delete()
            check(PthInstall.staleExternal(internal, external).isEmpty()) { "换过 / 删掉的外部文件不再算旧副本" }
            check(!File(internal, PthInstall.STALE).exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun externalDeleteFailureWithoutVisibleCopyLeavesNoList() {
        val root = Files.createTempDirectory("pthext2").toFile()
        try {
            val internal = File(root, "int").apply { mkdirs() }
            val external = File(root, "ext")   // 不存在（实机：目录读不了，exists 也是 false）
            stage(internal, "v1", "M")
            val logs = ArrayList<String>()
            PthInstall.recover(internal, external, { logs += it }) { p -> throw SecurityException("denied $p") }
            check(!File(internal, ".pth-ready").exists())
            check(PthInstall.suffixes.all { File(internal, "v1$it").length() == 4096L })
            check(logs.size == 2 && logs.all { "SecurityException" in it })
            check(!File(internal, PthInstall.STALE).exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun normalDeleteStillRemovesExternalCopy() {
        val root = Files.createTempDirectory("pthext3").toFile()
        try {
            val internal = File(root, "int").apply { mkdirs() }
            val external = File(root, "ext").apply { mkdirs() }
            for (s in PthInstall.suffixes) File(external, "v2$s").writeBytes(ByteArray(2048))
            stage(internal, "v2", "K")
            val logs = ArrayList<String>()
            PthInstall.recover(internal, external, { logs += it })
            check(logs.isEmpty()) { "$logs" }
            check(PthInstall.suffixes.none { File(external, "v2$it").exists() })
            check(!File(internal, ".pth-ready").exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun extDirProbe() {
        val root = Files.createTempDirectory("extprobe").toFile()
        try {
            check(ExtDirCheck.unwritable(null) == null)
            check(ExtDirCheck.unwritable(File(root, "missing")) == null)
            check(ExtDirCheck.unwritable(root) == null)
            check(root.list()!!.isEmpty()) { "探针文件应已删除" }
            // 跑单测的若不是 root，去掉写权限后应报不可写
            if (System.getProperty("user.name") != "root" && root.setWritable(false, false)) {
                try { check(ExtDirCheck.unwritable(root)?.contains("AccessDeniedException") == true) }
                finally { root.setWritable(true, false) }
            }
        } finally { root.deleteRecursively() }
    }
}
