package com.taocrypt.micmask.inject

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ph-0616 误报「上次注入进程 pid=N 异常结束（未自清理）」：先查清理记录；crash 文件按 pid 精确匹配 */
class GuardPostmortemTest {
    @Test fun selfCleaned() {
        // 新版：登记里有 exit 行（清理记录文件已被 App 导入清空）
        assertNotNull(GuardPostmortem.selfCleaned("1766786496901\nexit 1766789460079 App 进程已不在（pid=7345）\n", "", 10671))
        // 旧版注入进程：只有清理记录里的「自清理并退出」
        val log = "12-27 06:11:00.079 [pid 10671 uid 2000] 自清理并退出：App 进程已不在（pid=7345，可能被一键清理 / 强行停止 / 崩溃）；退出前注入中=true\n"
        val r = GuardPostmortem.selfCleaned("1766786496901\n", log, 10671)
        assertNotNull(r); assertTrue(r!!.contains("App 进程已不在"))
        // pid 前缀相同不算
        assertNull(GuardPostmortem.selfCleaned("1766786496901\n", log, 1067))
        // 同 pid 但不是自清理的记录（如「发现上次注入进程…」）不算
        assertNull(GuardPostmortem.selfCleaned("1766786496901\n", "12-27 06:13:48.982 [pid 9102 uid 2000] 发现上次注入进程 pid=10671 异常结束\n", 10671))
        // 什么都没有 = 真的异常结束
        assertNull(GuardPostmortem.selfCleaned("1766786496901\n", "", 10671))
    }

    @Test fun pidRegexExact() {
        val re = Regex(GuardPostmortem.pidRegex(10671))
        fun m(l: String) = re.containsMatchIn(l)
        // 这个 pid 自己的行（threadtime pid 列）
        assertTrue(m("12-27 06:10:04.461 10671 31700 I service_manager_stats: [100,79,50639]"))
        assertTrue(m("12-27 06:10:04.461  2199  2230 I ActivityManager: Process com.taocrypt.micmask:injector (pid 10671) has died: fg  FGS"))
        assertTrue(m("12-27 06:10:04.461  2199  2230 I am_kill : [0,10671,com.taocrypt.micmask:injector,0,stop]"))
        assertTrue(m("12-27 06:10:04.461  2199  2230 I am_proc_died: [0,10671,com.taocrypt.micmask:injector,0,0]"))
        assertTrue(m("12-27 06:10:04.461  2199  2230 I ActivityManager: Killing 10671:com.taocrypt.micmask:injector/2000 (adj 0): stop"))
        assertTrue(m("12-27 06:10:04.461  1234  1234 W lmkd    : kill pid=10671 uid 2000"))
        // 同号 uid / 别的数字（ph-0616：波点 uid 10671）
        assertFalse(m("12-27 06:13:39.883  2199  2199 I notification_enqueue: [10671,27721,cn.wenyu.bodian,100001,NULL,0]"))
        assertFalse(m("12-27 06:13:38.717  2199  2999 I am_app_unfrozen: [0,10671,cn.wenyu.bodian,resume top activity]"))
        assertFalse(m("12-27 06:13:38.717  2199  2999 I Foo     : uid=10671 pid 106712"))
        assertFalse(m("12-27 06:13:38.717 106712 2999 I Foo     : x"))
    }
}
