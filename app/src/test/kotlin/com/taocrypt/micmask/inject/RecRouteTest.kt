package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch31（fb-1241 游戏无声）：修法 1–5 的决策逻辑 */
class RecRouteTest {
    private val ms = 1_000_000L

    /** 修法 1：目标没在录，本机录音连续 2 次（200 ms 一查）挂在注入通道才请求换源；源 7 = 1，非源 7 = 3 */
    @Test fun ownLoopNeedsTwoHits() {
        val w = RecRoute.OwnLoopWatch()
        assertEquals(0, w.feed(0, 25, 7, false, false))
        assertEquals(1, w.feed(200 * ms, 25, 7, false, false))
        // 请求过后 1.5 s 内不再请求
        assertEquals(0, w.feed(400 * ms, 25, 7, false, false)); assertEquals(0, w.feed(600 * ms, 25, 7, false, false))
        assertEquals(3, w.feed(1800 * ms, 25, 6, false, false))   // 过了 1.5 s 仍挂着；此时本机已是源 6 → 非通话源换法
    }

    @Test fun ownLoopResetsOnRealMicAndRespectsPending() {
        val w = RecRoute.OwnLoopWatch()
        assertEquals(0, w.feed(0, 25, 7, false, false))
        assertEquals(0, w.feed(200 * ms, 22, 7, false, false))     // 中间回到 USB 麦：重新计数
        assertEquals(0, w.feed(400 * ms, 25, 7, false, false))
        assertEquals(0, w.feed(600 * ms, 25, 7, true, false))      // 已有未处理的请求：不叠加
        assertEquals(1, w.feed(800 * ms, 25, 7, false, false))
        val g = RecRoute.OwnLoopWatch()
        g.feed(0, 25, 9, false, true)
        assertEquals(0, g.feed(200 * ms, 25, 9, false, true))      // 非源 7 已试完可换的源：交给重新注册策略
        assertEquals(0, g.feed(400 * ms, null, 7, false, false))   // 取不到设备 = 不判
    }

    /** 修法 2：开局避开源 7 只限 vivo（有任一记录）与写着本机型号的记录 */
    @Test fun avoidAtStart() {
        val rec = "vivo/V2546A sdk=36 实测 本机与目标都是源 7 时本机录音被路由到设备 25\n"
        assertTrue(RecRoute.avoidVoipAtStart(7, true, rec, null, "vivo", "V2546A"))
        assertTrue(RecRoute.avoidVoipAtStart(7, true, "OtherBrand/X1 sdk=34 x\n", null, "vivo", "V2546A"))   // vivo：任一记录
        assertFalse(RecRoute.avoidVoipAtStart(1, true, rec, null, "vivo", "V2546A"))                        // 本来就不是源 7
        assertFalse(RecRoute.avoidVoipAtStart(7, true, null, null, "vivo", "V2546A"))                       // 没有记录
        val op = "OnePlus/PKR110 sdk=37 抢占\n"
        assertTrue(RecRoute.avoidVoipAtStart(7, false, null, op, "OnePlus", "PKR110"))                     // 非 vivo：本机型号的记录
        assertFalse(RecRoute.avoidVoipAtStart(7, false, null, op, "OnePlus", "PKR111"))                    // 别的机型（备份恢复过来的）不算
        assertEquals("OnePlus/PKR110", RecRoute.recModel(op))
        assertEquals("", RecRoute.recModel(null))
    }

    /** 修法 4：本机录音设备变化日志，变了才记，变成注入通道标 W，每分钟最多 20 行 */
    @Test fun devChangeLog() {
        val d = RecRoute.DevChange()
        assertNull(d.feed(0, 22))                       // 第一次只记基线
        assertNull(d.feed(200, 22))
        val (l, w) = d.feed(400, 25)!!
        assertTrue(l, l.contains("22(USB 耳机) → 25(注入通道)")); assertTrue(w)
        assertFalse(d.feed(600, 22)!!.second)
        repeat(40) { i -> d.feed(1000L + i, if (i % 2 == 0) 25 else 22) }
        val after = d.feed(70_000, 15)!!.first
        assertTrue(after, after.contains("另有") && after.contains("15(机身麦)"))
    }

    /** 修法 3 / 4：回调跟踪目标会话，几十毫秒就结束的记下存活时长 */
    @Test fun sessTrackerShort() {
        val t = RecRoute.SessTracker()
        val g = RecRoute.Sess(77, 10365, 7)
        val d1 = t.feed(1000, listOf(g))
        assertEquals(listOf(g), d1.started); assertTrue(d1.shortEnded.isEmpty())
        val d2 = t.feed(1017, emptyList())               // fb-1241：游戏轨道 17 ms 就被移除
        assertEquals(1, d2.shortEnded.size); assertEquals(17L, d2.shortEnded[0].second)
        t.feed(2000, listOf(g)); val d3 = t.feed(5000, emptyList())   // 正常 3 s 开麦不记
        assertTrue(d3.shortEnded.isEmpty())
        val q = RecRoute.Sess(5, 10322, 1)
        t.feed(6000, listOf(q)); val d4 = t.feed(6100, listOf(q, g))  // 同一回调里新出现的会话
        assertEquals(listOf(g), d4.started)
    }

    @Test fun rateGate() {
        val r = RecRoute.RateGate(2)
        assertEquals(0, r.allow(0)); assertEquals(0, r.allow(1)); assertEquals(-1, r.allow(2)); assertEquals(-1, r.allow(3))
        assertEquals(2, r.allow(60_000))
    }

    /** 修法 5：游戏目标 + AI 自动 / 省电档才建议低延迟档 */
    @Test fun gameLowLatHint() {
        val uam = listOf("com.tencent.mf.uam", "com.tencent.mm")
        assertTrue(GamePkgs.suggestLowLat(uam, 0, false))
        assertTrue(GamePkgs.suggestLowLat(listOf("com.tencent.tmgp.pubgmhd"), 2, false))
        assertFalse(GamePkgs.suggestLowLat(uam, 1, false))          // 已是标准 0.3s
        assertFalse(GamePkgs.suggestLowLat(uam, 3, false))          // 已是高级 0.25s
        assertFalse(GamePkgs.suggestLowLat(uam, 0, true))           // 声纹音色不分档
        assertFalse(GamePkgs.suggestLowLat(listOf("com.tencent.mm", "com.tencent.mobileqq"), 0, false))
    }
}
