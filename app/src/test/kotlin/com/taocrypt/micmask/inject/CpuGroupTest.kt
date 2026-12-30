package com.taocrypt.micmask.inject

import com.taocrypt.micmask.inject.CpuGroup.Limit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CpuGroupTest {
    @Test fun parseCgroupV1AndV2() {
        val t = "5:schedtune:/top-app\n4:memory:/\n3:cpuset:/background\n2:cpu,cpuacct:/foreground\n1:blkio:/\n0::/uid_2000/pid_123\n"
        val m = CpuGroup.parseCgroup(t)
        assertEquals("/background", m["cpuset"]); assertEquals("/foreground", m["cpu"]); assertEquals("/uid_2000/pid_123", m[""])
        assertEquals("cpuset=/background cpu=/foreground v2=/uid_2000/pid_123", CpuGroup.cgroupBrief(t))
        assertEquals("cgroup=?", CpuGroup.cgroupBrief(null))
        assertTrue(CpuGroup.inTop("/top-app")); assertTrue(CpuGroup.inTop("/top-app/main")); assertFalse(CpuGroup.inTop("/top-apps")); assertFalse(CpuGroup.inTop("/"))
    }

    @Test fun parseCpusAndStatus() {
        assertEquals(setOf(0, 1, 2, 3, 6), CpuGroup.parseCpus("0-3,6"))
        assertNull(CpuGroup.parseCpus("")); assertNull(CpuGroup.parseCpus("x"))
        assertEquals(setOf(0, 1, 2), CpuGroup.allowedFromStatus("Name:\tapp_process\nCpus_allowed:\t07\nCpus_allowed_list:\t0-2\n"))
        val stat = "123 (micmask feat) S " + (4..38).joinToString(" ") { "0" } + " 6 0 0"
        assertEquals(6, CpuGroup.lastCpu(stat))
        assertEquals(-1, CpuGroup.lastCpu("garbage"))
    }

    /** 核心受限：没有大核 / 少一半以上；不受限的 /top-app/main 3-7 也算正常 */
    @Test fun limitVerdict() {
        val big = listOf(4, 5, 6, 7)
        assertEquals(Limit.NO_BIG, CpuGroup.limit(setOf(0, 1, 2, 3), big, 8))
        assertEquals(Limit.OK, CpuGroup.limit(setOf(3, 4, 5, 6, 7), big, 8))
        assertEquals(Limit.HALF, CpuGroup.limit(setOf(0, 1, 7), big, 8))
        assertEquals(Limit.OK, CpuGroup.limit(setOf(0, 1, 6, 7), big, 8))   // 正好一半不算
        assertEquals(Limit.HALF, CpuGroup.limit(setOf(0, 1, 2), emptyList(), 8))
        assertEquals(Limit.OK, CpuGroup.limit(null, big, 8))
        assertEquals(Limit.NO_BIG, CpuGroup.parseLimit(CpuGroup.limitField(Limit.NO_BIG, 4, 8))!!.limit)
        assertEquals(4, CpuGroup.parseLimit("1:4:8")!!.allowed)
        assertNull(CpuGroup.parseLimit("9:1:1"))
    }

    @Test fun truncThreads() {
        assertNull(CpuGroup.truncThreads(3, 3, false, 8, 8))
        assertNull(CpuGroup.truncThreads(3, 3, false, 4, 8))             // 正好一半不截
        assertEquals(2 to 1, CpuGroup.truncThreads(3, 3, false, 3, 8))
        val p = CpuGroup.truncThreads(4, 2, false, 3, 8)!!
        assertEquals(3, p.first + p.second); assertTrue(p.first >= 1 && p.second >= 1)
        assertEquals(2 to 2, CpuGroup.truncThreads(4, 4, true, 2, 8))
        assertNull(CpuGroup.truncThreads(1, 2, false, 3, 8))
        assertEquals(1 to 1, CpuGroup.truncThreads(3, 3, false, 1, 8))
    }

    /** 拉起脚本：降权之前写组；cgroup.procs 优先，tasks 逐线程；stune 存在才写；最后 exec su 2000；关掉时只有降权 */
    @Test fun rootLaunchScript() {
        val s = CpuGroup.rootLaunch("/data/local/tmp/micmask-models/start.sh", "com.taocrypt.micmask:injector", true)
        val iCpuset = s.indexOf("/dev/cpuset/top-app/cgroup.procs")
        val iDrop = s.indexOf("exec su 2000 -c 'sh /data/local/tmp/micmask-models/start.sh'")
        assertTrue(iCpuset in 0 until iDrop)
        assertTrue(s.indexOf("/dev/cpuset/top-app/cgroup.procs") < s.indexOf("/dev/cpuset/top-app/tasks"))
        assertTrue(s.contains("/dev/cpuctl/top-app/cgroup.procs /dev/cpuctl/top-app/tasks"))
        assertTrue(s.contains("[ -e /dev/stune/top-app/tasks ] && mm_put stune"))
        assertTrue(s.contains("p=\$\$"))
        assertTrue(s.contains("pidof com.taocrypt.micmask:injector"))
        assertTrue(s.contains("echo \"MicMask 进组（root 外层"))
        assertTrue(s.trimEnd().endsWith("exec su 2000 -c 'sh /data/local/tmp/micmask-models/start.sh'"))
        val off = CpuGroup.rootLaunch("/data/local/tmp/micmask-models/start.sh", "com.taocrypt.micmask:injector", false)
        assertFalse(off.contains("/dev/cpuset"))
        assertTrue(off.contains("exec su 2000 -c 'sh /data/local/tmp/micmask-models/start.sh'"))
        val bad = runCatching { CpuGroup.rootLaunch("/x;rm -rf /", "p", true) }
        assertTrue(bad.isFailure)
    }

    @Test fun rewriteAndBudget() {
        val c = CpuGroup.rewriteCmd(4321)
        assertTrue(c.contains("echo 4321 > \$f")); assertTrue(c.contains("/dev/cpuset/top-app/cgroup.procs")); assertTrue(c.contains("cat /proc/4321/cpuset"))
        assertTrue(runCatching { CpuGroup.rewriteCmd(1) }.isFailure)
        val b = CpuGroup.Budget()
        assertTrue(b.take(0)); assertTrue(b.take(10_000)); assertTrue(b.take(20_000)); assertFalse(b.take(30_000))
        assertTrue(b.take(60_000))
        val m = CpuGroup.parseMove(CpuGroup.moveField(2, 999, "/background"))!!
        assertEquals(2, m.moves); assertEquals(999, m.pid); assertEquals("/background", m.path)
        assertNull(CpuGroup.parseMove("x"))
    }

    /** r303b 第 3 项：按需进组——外层 / 注入进程所在组已含全部大核就不写组；写回同理 */
    @Test fun onDemandJoinScript() {
        val s = CpuGroup.rootLaunch("/data/local/tmp/micmask-models/start.sh", "com.taocrypt.micmask:injector", true, listOf(7, 4, 5, 6))
        assertTrue(s.contains("MM_BIG=\"4 5 6 7\""))
        assertTrue(s.contains("已含大核（\$MM_BIG），不进组"))
        assertTrue(s.contains("effective_cpus cpus cpuset.effective_cpus cpuset.cpus"))
        assertTrue(s.contains("Cpus_allowed_list"))
        assertFalse(s.contains("§"))
        // 判定在写组之前
        assertTrue(s.indexOf("mm_cov \"\$c\"") in 0 until s.indexOf("  mm_all \$p"))
        val w = CpuGroup.rewriteCmd(4321, listOf(6, 7))
        assertTrue(w.contains("mm_cpus 4321")); assertTrue(w.contains("不写回"))
        assertTrue(w.indexOf("mm_cov") < w.indexOf("echo 4321 > \$f"))
        assertTrue(CpuGroup.shFuncs(emptyList()).contains("MM_BIG=\"\""))
    }

    /** 真跑一遍 sh 函数（CI / 本机有 sh 才跑） */
    @Test fun shFuncsRun() {
        val sh = listOf("/bin/sh", "/system/bin/sh").firstOrNull { java.io.File(it).canExecute() } ?: return
        fun run(big: List<Int>, body: String): String {
            val p = ProcessBuilder(sh, "-c", CpuGroup.shFuncs(big) + "\n" + body).redirectErrorStream(true).start()
            return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
        }
        assertEquals("0 1 2 3 6", run(listOf(4), "mm_exp 0-3,6"))
        assertEquals("y", run(listOf(4, 5, 6, 7), "mm_cov 0-7 && echo y || echo n"))
        assertEquals("y", run(listOf(4, 5, 6, 7), "mm_cov 3-7 && echo y || echo n"))     // top-app/main 3-7：含大核，不进组
        assertEquals("n", run(listOf(4, 5, 6, 7), "mm_cov 0-3 && echo y || echo n"))
        assertEquals("n", run(listOf(4, 5, 6, 7), "mm_cov 0-5 && echo y || echo n"))
        assertEquals("n", run(listOf(4), "mm_cov '' && echo y || echo n"))
    }
}
