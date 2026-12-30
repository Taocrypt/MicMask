package com.taocrypt.micmask

import micmask.core.CpuPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** r303b 第 5 项：测速配置记录测速时允许核（旁路 .cpus 文件），旧配置没有 → 全部核数；「核心受限」和它比 */
class ProfileCalCpusTest {
    private val key = "a".repeat(64)
    private fun dir() = Files.createTempDirectory("calcpus").toFile()
    private val base = RvcProfile("net_g_b30_fp16.onnx", 300, "ORT", 2, 2, false, CpuPolicy.SYSTEM)

    @Test fun roundTrip() {
        val d = dir()
        RvcProfileCache.write(d, key, base.copy(calCpus = setOf(3, 4, 5, 6, 7), startupHoldMs = 40))
        val r = RvcProfileCache.read(d, key)!!
        assertEquals(setOf(3, 4, 5, 6, 7), r.calCpus); assertEquals(40, r.startupHoldMs)
        // 主体格式不变（旧版照样读得到）：仍是 7~8 段，不含核列表
        val body = File(File(d, "rvc-profiles"), "$key.txt").readText()
        assertEquals(8, body.split('|').size)
        assertEquals("5|3,4,5,6,7", File(File(d, "rvc-profiles"), "$key.cpus").readText())
        RvcProfileCache.forget(d, key)
        assertTrue(!File(File(d, "rvc-profiles"), "$key.cpus").exists())
        assertNull(RvcProfileCache.read(d, key))
    }

    /** 旧配置（没有 .cpus）→ calCpus = null；写一份没有核记录的会删掉旧的旁路文件 */
    @Test fun oldProfileHasNoCpus() {
        val d = dir()
        File(d, "rvc-profiles").mkdirs()
        File(File(d, "rvc-profiles"), "$key.txt").writeText(base.encode())
        assertNull(RvcProfileCache.read(d, key)!!.calCpus)
        RvcProfileCache.write(d, key, base.copy(calCpus = setOf(0, 1)))
        RvcProfileCache.write(d, key, base)
        assertNull(RvcProfileCache.read(d, key)!!.calCpus)
        // 坏的旁路文件不影响主体
        File(File(d, "rvc-profiles"), "$key.cpus").writeText("9|0,1")
        val r = RvcProfileCache.read(d, key)!!
        assertNull(r.calCpus); assertEquals(base, r)
    }

    @Test fun codec() {
        assertEquals("3|0,2,5", RvcProfileCache.encodeCpus(setOf(5, 0, 2)))
        assertEquals(setOf(0, 2, 5), RvcProfileCache.decodeCpus("3|0,2,5"))
        assertNull(RvcProfileCache.decodeCpus("2|0,2,5")); assertNull(RvcProfileCache.decodeCpus("x")); assertNull(RvcProfileCache.decodeCpus(null))
    }

    /** top-app/main 3-7：测速时也是 5 核 → 不再按「比全部 8 核少一半」误报；旧配置退回全部核数 */
    @Test fun limitAgainstCalCpus() {
        val big = listOf(6, 7)
        assertEquals(5, com.taocrypt.micmask.inject.CpuGroup.refCount(5, 8))
        assertEquals(8, com.taocrypt.micmask.inject.CpuGroup.refCount(null, 8))
        assertEquals(8, com.taocrypt.micmask.inject.CpuGroup.refCount(0, 8))
        // 测速时 5 核、现在 3 核（6,7 + 一个小核）：3*2 ≥ 5 不算受限；按全部 8 核会误报
        assertEquals(com.taocrypt.micmask.inject.CpuGroup.Limit.OK, com.taocrypt.micmask.inject.CpuGroup.limit(setOf(5, 6, 7), big, com.taocrypt.micmask.inject.CpuGroup.refCount(5, 8)))
        assertEquals(com.taocrypt.micmask.inject.CpuGroup.Limit.HALF, com.taocrypt.micmask.inject.CpuGroup.limit(setOf(5, 6, 7), big, com.taocrypt.micmask.inject.CpuGroup.refCount(null, 8)))
        // 截断同理
        assertNull(com.taocrypt.micmask.inject.CpuGroup.truncThreads(2, 2, false, 3, 5))
    }
}
