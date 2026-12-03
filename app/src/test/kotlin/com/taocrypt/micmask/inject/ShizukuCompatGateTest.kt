package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuCompatGateTest {
    private class Mem(var v: String? = null) : ShellRouteGate.Store {
        var writes = 0
        override fun get(): String? = v
        override fun set(v: String?) { this.v = v; writes++ }
    }

    private val fp = "vivo/PD2196/PD2196:15/AP3A.240905.015.A2_V000L1/compiler11211523:user/release-keys"
    private fun k(mode: String = "shizuku", ver: Int = 181, dev: String = fp, stamp: String = "none") = ShizukuCompatGate.key(dev, mode, ver, stamp)

    // vivo V2196A Android 15 alpha.31 实测日志摘录（callfail-2143）
    private val stdioTail = """
android.os.BadParcelableException: ClassNotFoundException when unmarshalling: moe.shizuku.api.BinderContainer
	at android.os.Parcel.readParcelableCreatorInternal(Parcel.java:5230)
	at android.os.Bundle.getParcelable(Bundle.java:1007)
	at com.adblanhe.cjd.shizukucompat.server.UserServiceStarter.sendBinder(r8-map-id-a742374d7f92a3c6fb80fe93b3bb4f2cc735640205cfdda6ffa1a40ac9017a6b:184)
	at com.adblanhe.cjd.shizukucompat.server.UserServiceStarter.main(r8-map-id-a742374d7f92a3c6fb80fe93b3bb4f2cc735640205cfdda6ffa1a40ac9017a6b:49)
Caused by: java.lang.ClassNotFoundException: moe.shizuku.api.BinderContainer
""".trimIndent()
    // pid 未知（死在 TX_GUARD 之前）时只按关键词抓到的 logcat
    private val logcatNoPid = """
12-03 21:30:59.310 15845 15845 D AndroidRuntime: Calling main entry com.adblanhe.cjd.shizukucompat.server.UserServiceStarter
12-03 21:30:59.518 15845 15845 I AndroidRuntime: VM exiting with result code 1.
""".trimIndent()
    // 只有 ClassNotFoundException 一行（没有 shizukucompat 字样，比如别的兼容版改了包名）
    private val cnfOnly = "12-03 21:29:30.231 14493 14493 E Parcel  : java.lang.ClassNotFoundException: moe.shizuku.api.BinderContainer"

    @Test
    fun recognisesCompatDeath() {
        assertTrue(ShizukuCompatGate.isCompatDeath(stdioTail))
        assertTrue(ShizukuCompatGate.isCompatDeath(logcatNoPid))
        assertTrue(ShizukuCompatGate.isCompatDeath(cnfOnly))
        assertTrue(ShizukuCompatGate.isCompatDeath("x ShizukuCompat y"))
        assertFalse(ShizukuCompatGate.isCompatDeath(null))
        assertFalse(ShizukuCompatGate.isCompatDeath(""))
        // 官方 Shizuku 的正常日志、其他死法不误判
        assertFalse(ShizukuCompatGate.isCompatDeath("12-03 21:29:32.552 17920 29805 I UserServiceManager: New service record 10304:com.taocrypt.micmask:com.taocrypt.micmask.inject.InjectorService"))
        assertFalse(ShizukuCompatGate.isCompatDeath("lowmemorykiller: Kill 'com.taocrypt.micmask:injector' (14493)"))
        assertFalse(ShizukuCompatGate.isCompatDeath("java.lang.ClassNotFoundException: com.example.Foo\nmoe.shizuku.api.BinderContainer received"))
    }

    @Test
    fun onlyShizukuModeIsGated() {
        assertEquals("shizuku", ShizukuCompatGate.mode(priv = false, root = false))
        assertEquals("root", ShizukuCompatGate.mode(priv = false, root = true))
        assertEquals("priv", ShizukuCompatGate.mode(priv = true, root = false))
        assertTrue(ShizukuCompatGate.gated("shizuku"))
        assertFalse(ShizukuCompatGate.gated("root") || ShizukuCompatGate.gated("priv"))
        // ROOT / 系统权限模式下即使有特征也不记
        val s = Mem()
        assertEquals(ShizukuCompatGate.Check.NONE, ShizukuCompatGate.onCompatDeath(s, k("root")))
        assertEquals(ShizukuCompatGate.Check.NONE, ShizukuCompatGate.onCompatDeath(s, k("priv")))
        assertNull(s.v)
    }

    @Test
    fun firstDeathSwitchesToSelfLaunch() {
        val s = Mem()
        assertEquals(ShizukuCompatGate.Check.NONE, ShizukuCompatGate.check(s, k()))
        assertEquals(ShizukuCompatGate.Check.SELF, ShizukuCompatGate.onCompatDeath(s, k()))
        assertEquals("self:" + k(), s.v)
        // 再死一次（同一次启动里多个注入进程）不改记录
        val w = s.writes
        assertEquals(ShizukuCompatGate.Check.SELF, ShizukuCompatGate.onCompatDeath(s, k()))
        assertEquals(ShizukuCompatGate.Check.SELF, ShizukuCompatGate.check(s, k()))
        assertEquals(w, s.writes)
    }

    @Test
    fun selfLaunchFailureBlocksAndStaysBlocked() {
        val s = Mem()
        // 没进 SELF 阶段时自启失败不算（普通的快速自启回退）
        assertFalse(ShizukuCompatGate.onSelfFailed(s, k()))
        assertNull(s.v)
        ShizukuCompatGate.onCompatDeath(s, k())
        assertTrue(ShizukuCompatGate.onSelfFailed(s, k()))
        assertEquals("block:" + k(), s.v)
        // 13 次反复点开始：每次都直接拦，不改记录
        val w = s.writes
        repeat(13) { assertEquals(ShizukuCompatGate.Check.BLOCKED, ShizukuCompatGate.check(s, k())) }
        assertEquals(w, s.writes)
        // BLOCKED 后再死 / 再自启失败都不回退
        assertEquals(ShizukuCompatGate.Check.BLOCKED, ShizukuCompatGate.onCompatDeath(s, k()))
        assertFalse(ShizukuCompatGate.onSelfFailed(s, k()))
        assertEquals("block:" + k(), s.v)
    }

    @Test
    fun lateSelfBinderUnblocks() {
        val s = Mem()
        assertFalse(ShizukuCompatGate.onSelfOk(s, k()))
        ShizukuCompatGate.onCompatDeath(s, k())
        assertFalse(ShizukuCompatGate.onSelfOk(s, k()))
        assertEquals("self:" + k(), s.v)
        ShizukuCompatGate.onSelfFailed(s, k())
        assertTrue(ShizukuCompatGate.onSelfOk(s, k()))
        assertEquals(ShizukuCompatGate.Check.SELF, ShizukuCompatGate.check(s, k()))
        // 别的钥匙下迟到的 binder 不改记录（记录作废清除）
        ShizukuCompatGate.onSelfFailed(s, k())
        assertFalse(ShizukuCompatGate.onSelfOk(s, k(ver = 182)))
        assertNull(s.v)
    }

    @Test
    fun keyChangeClears() {
        for (other in listOf(k(mode = "root"), k(mode = "priv"), k(ver = 182), k(dev = "vivo/PD2196/PD2196:15/NEW:user/release-keys"), k(stamp = "1086@1796304000000"))) {
            val s = Mem()
            ShizukuCompatGate.onCompatDeath(s, k()); ShizukuCompatGate.onSelfFailed(s, k())
            assertEquals(ShizukuCompatGate.Check.CLEARED, ShizukuCompatGate.check(s, other))
            assertNull(s.v)
            assertEquals(ShizukuCompatGate.Check.NONE, ShizukuCompatGate.check(s, other))
        }
    }

    @Test
    fun keyHasManagerStampAndEscapesSeparator() {
        val key = ShizukuCompatGate.key("a|b", "shizuku", 181, "x|y")
        assertEquals("a_b|shizuku|181|x_y", key)
        // 指纹里的冒号不影响阶段前缀解析
        val s = Mem()
        ShizukuCompatGate.onCompatDeath(s, k())
        assertTrue(fp.contains(':'))
        assertEquals(ShizukuCompatGate.Check.SELF, ShizukuCompatGate.check(s, k()))
    }

    @Test
    fun clearAndGarbage() {
        val s = Mem()
        ShizukuCompatGate.onCompatDeath(s, k()); ShizukuCompatGate.onSelfFailed(s, k())
        ShizukuCompatGate.clear(s)
        assertNull(s.v)
        assertEquals(ShizukuCompatGate.Check.NONE, ShizukuCompatGate.check(s, k()))
        // 坏记录（旧格式 / 手改）→ 清除
        s.v = k()
        assertEquals(ShizukuCompatGate.Check.CLEARED, ShizukuCompatGate.check(s, k()))
        assertNull(s.v)
        s.v = "weird:" + k()
        assertEquals(ShizukuCompatGate.Check.CLEARED, ShizukuCompatGate.check(s, k()))
        assertNull(s.v)
    }

    @Test
    fun independentOfShellRouteGate() {
        // 两个记忆各用各的 prefs 键，互不清除
        assertFalse(ShizukuCompatGate.PREF == ShellRouteGate.PREF)
        assertFalse(ShizukuCompatGate.MANUAL_HEADING == ShellRouteGate.MANUAL_HEADING)
    }

    @Test
    fun manualHasSection() {
        val f = sequenceOf("docs/manual.md", "../docs/manual.md")
            .map { java.io.File(it) }.firstOrNull { it.isFile } ?: return
        assertTrue(f.readText().contains("### " + ShizukuCompatGate.MANUAL_HEADING))
    }
}
