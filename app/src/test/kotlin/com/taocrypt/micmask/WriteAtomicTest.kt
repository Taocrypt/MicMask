package com.taocrypt.micmask

import org.junit.Test
import java.io.File
import java.nio.file.Files

class WriteAtomicTest {
    @Test
    fun fixedPartNameAndLegacySweep() {
        val dir = Files.createTempDirectory("wa").toFile()
        try {
            // alpha.28 随机名残留：旧的删，新的（可能别的进程正在写）留
            val cache = File(dir, ".ortcache").apply { mkdirs() }
            val stale = File(dir, "profile-123.tmp").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 3_600_000L) }
            val staleCache = File(cache, "profile-9.tmp").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 3_600_000L) }
            val fresh = File(dir, "profile-456.tmp").apply { writeText("y") }
            val other = File(dir, "keep.tmp").apply { writeText("z"); setLastModified(System.currentTimeMillis() - 3_600_000L) }
            val target = File(dir, "a.onnx")
            var seen: File? = null
            writeAtomic(target) { tmp -> seen = tmp; check(tmp.isFile && tmp.length() == 0L); tmp.writeText("one") }
            check(seen!!.name == "a.onnx.part") { "临时文件应为固定名：${seen!!.name}" }
            check(target.readText() == "one" && !File(dir, "a.onnx.part").exists())
            check(!stale.exists() && !staleCache.exists() && fresh.exists() && other.exists())
            check(sweepAtomicLeftovers(dir) == 0) { "每个目录每进程只扫一次" }
            // 写到一半失败：目标不变，.part 不留
            val r = runCatching { writeAtomic(target) { tmp -> tmp.writeText("half"); error("boom") } }
            check(r.isFailure && target.readText() == "one" && !File(dir, "a.onnx.part").exists())
            // 上次被杀留下的 .part：下次写同一目标直接覆盖
            File(dir, "a.onnx.part").writeText("killed-midway-garbage")
            writeAtomic(target) { tmp -> check(tmp.length() == 0L); tmp.writeText("two") }
            check(target.readText() == "two" && dir.listFiles()!!.none { it.name.endsWith(".part") })
            println("writeAtomic: fixed .part name, failure cleanup, overwrite of killed leftovers and legacy profile-*.tmp sweep passed.")
        } finally { dir.deleteRecursively() }
    }
}
