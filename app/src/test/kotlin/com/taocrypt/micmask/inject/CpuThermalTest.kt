package com.taocrypt.micmask.inject

import com.taocrypt.micmask.inject.CpuGroup.Thermal.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** r303b 第 4 项：温控保护（≥ SEVERE / 备选 ≥ 48°C 退出 top-app；< MODERATE 持续 60 s 再回） */
class CpuThermalTest {
    @Test fun exitOnlyWhenOursAndHot() {
        val t = CpuGroup.Thermal()
        assertEquals(Act.NONE, t.onTick(0, 2, null, true))         // MODERATE 不退
        assertEquals(Act.NONE, t.onTick(5_000, 3, null, false))    // 不是我们写进 top-app 的
        assertEquals(Act.EXIT, t.onTick(10_000, 3, null, true))
        assertTrue(t.out)
        assertEquals(Act.NONE, t.onTick(15_000, 4, null, true))    // 已退出不重复
    }

    @Test fun backAfter60sBelowModerate() {
        val t = CpuGroup.Thermal()
        t.onTick(0, 3, null, true)
        assertEquals(Act.NONE, t.onTick(5_000, 1, null, false))
        assertEquals(Act.NONE, t.onTick(30_000, 2, null, false))   // 回到 MODERATE：清零
        assertEquals(Act.NONE, t.onTick(35_000, 0, null, false))
        assertEquals(Act.NONE, t.onTick(90_000, 1, null, false))
        assertEquals(Act.BACK, t.onTick(95_000, 1, null, false))
        assertFalse(t.out)
    }

    /** 拿不到温控状态（-1）时用温度：≥ 48°C 退出，< 45°C 持续 60 s 回 */
    @Test fun tempFallback() {
        val t = CpuGroup.Thermal()
        assertEquals(Act.NONE, t.onTick(0, -1, 47.9f, true))
        assertEquals(Act.NONE, t.onTick(1, -1, null, true))
        assertEquals(Act.EXIT, t.onTick(5_000, -1, 48f, true))
        assertEquals(Act.NONE, t.onTick(10_000, -1, 46f, true))
        assertEquals(Act.NONE, t.onTick(15_000, -1, 44f, true))
        assertEquals(Act.BACK, t.onTick(75_000, -1, 44.5f, true))
        // 有状态时以状态为准，温度不看
        assertFalse(CpuGroup.Thermal().hot(1, 60f))
    }

    @Test fun origAndExitCmd() {
        val o = CpuGroup.parseOrig("wrote=1\ncpuset=/foreground\ncpu=/\n")!!
        assertTrue(o.wrote); assertEquals("/foreground", o.cpuset); assertEquals("/", o.cpu)
        assertNull(CpuGroup.parseOrig("x")); assertNull(CpuGroup.parseOrig(null))
        assertNull(CpuGroup.parseOrig("wrote=1\ncpuset=/../x\n")!!.cpuset)
        assertFalse(CpuGroup.parseOrig("wrote=0\ncpuset=/\ncpu=\n")!!.wrote)
        val c = CpuGroup.exitCmd(4321, o)
        assertTrue(c.contains("/dev/cpuset/foreground/cgroup.procs /dev/cpuset/foreground/tasks"))
        assertTrue(c.contains("for f in /dev/cpuctl/cgroup.procs /dev/cpuctl/tasks"))
        assertTrue(c.contains("echo 4321 > \$f"))
        assertFalse(c.contains("top-app/cgroup.procs"))
        val root = CpuGroup.exitCmd(4321, CpuGroup.Orig(true, null, null))
        assertTrue(root.contains("/dev/cpuset/cgroup.procs")); assertFalse(root.contains("/dev/cpuctl"))
        assertTrue(runCatching { CpuGroup.exitCmd(1, o) }.isFailure)
    }

    @Test fun thermalField() {
        val f = CpuGroup.thermalField(2, 1, 999, CpuGroup.Orig(true, "/foreground", "/"))
        val q = CpuGroup.parseThermal(f)!!
        assertEquals(2, q.seq); assertEquals(1, q.act); assertEquals(999, q.pid); assertEquals("/foreground", q.orig.cpuset); assertEquals("/", q.orig.cpu)
        assertNull(CpuGroup.parseThermal(CpuGroup.thermalField(0, 0, 999, null))!!.orig.cpuset)
        assertNull(CpuGroup.parseThermal("x"))
    }

    @Test fun launchRecordsOrig() {
        val s = CpuGroup.rootLaunch("/d/start.sh", "p:injector", true, listOf(4), "/d/cg_orig.txt")
        assertTrue(s.contains("> /d/cg_orig.txt"))
        assertTrue(s.indexOf("ocs=\$(cat /proc/\$p/cpuset") < s.indexOf("  mm_all \$p"))
        assertTrue(s.contains("mm_rec 0 \"\$ocs\" \"\$ocpu\""))
        assertTrue(s.contains("mm_rec \"\$(mm_ok)\" \"\$ocs\" \"\$ocpu\""))
        val off = CpuGroup.rootLaunch("/d/start.sh", "p:injector", false, listOf(4), "/d/cg_orig.txt")
        assertTrue(off.contains("rm -f /d/cg_orig.txt"))
        assertTrue(runCatching { CpuGroup.rootLaunch("/d/start.sh", "p", true, emptyList(), "/d/x;rm") }.isFailure)
    }
}
