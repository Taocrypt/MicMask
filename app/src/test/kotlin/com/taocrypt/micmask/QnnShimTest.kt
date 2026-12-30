package com.taocrypt.micmask

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** feat/qnn-shim：缓存标记、进程级读写锁（设变量 → 建会话 → 清变量）与 SNR 小工具 */
class QnnShimTest {
    private val env = Collections.synchronizedMap(HashMap<String, String?>())
    private val events = Collections.synchronizedList(ArrayList<String>())
    private lateinit var oldEnv: (String, String?) -> Unit
    private lateinit var oldLog: (String) -> Unit

    @Before fun setUp() {
        oldEnv = QnnShim.setEnv; oldLog = QnnShim.log
        QnnShim.setEnv = { k, v -> env[k] = v; events += "env $k=$v" }
        QnnShim.log = {}
    }
    @After fun tearDown() { QnnShim.setEnv = oldEnv; QnnShim.log = oldLog }

    @Test fun tags() {
        assertEquals("", QnnShim.tag(null))
        assertEquals("", QnnShim.tag(" "))
        assertEquals("_g150", QnnShim.tag("15=0"))
        assertEquals("_g161", QnnShim.tag(QnnShim.CFG_HPSIG))
        assertEquals("_g150-161", QnnShim.tag("15=0, 16=1"))
    }

    @Test fun hubCfgFollowsSwitch() {
        val old = QnnShim.hubNoFuse
        try {
            QnnShim.hubNoFuse = false; assertNull(QnnShim.hubCfg())
            QnnShim.hubNoFuse = true; assertEquals("15=0", QnnShim.hubCfg())
        } finally { QnnShim.hubNoFuse = old }
    }

    @Test fun writerSetsAndClearsEnv() {
        val seen = QnnShim.locked("16=1", "t") { env[QnnShim.ENV_CFG] }
        assertEquals("16=1", seen)
        assertNull(env[QnnShim.ENV_CFG])
        assertFalse(QnnShim.busy())
    }

    @Test fun writerClearsEnvOnException() {
        runCatching { QnnShim.locked("15=0", "t") { throw IllegalStateException("x") } }
        assertNull(env[QnnShim.ENV_CFG])
        assertTrue(events.last().endsWith("=null"))
        assertFalse(QnnShim.busy())
    }

    @Test fun readerDoesNotTouchEnv() {
        QnnShim.locked(null, "r") { assertTrue(QnnShim.busy()) }
        assertTrue(events.isEmpty())
    }

    @Test fun readersRunTogether() {
        val inside = CountDownLatch(2); val release = CountDownLatch(1)
        val ts = List(2) { Thread { QnnShim.locked(null, "r$it") { inside.countDown(); release.await(5, TimeUnit.SECONDS) } }.apply { start() } }
        assertTrue("两个不带配置的会话应能同时在临界区里", inside.await(3, TimeUnit.SECONDS))
        release.countDown(); ts.forEach { it.join(5000) }
    }

    @Test fun writerWaitsForReader() {
        val readerIn = CountDownLatch(1); val releaseReader = CountDownLatch(1)
        val order = Collections.synchronizedList(ArrayList<String>())
        val r = Thread { QnnShim.locked(null, "reader") { readerIn.countDown(); releaseReader.await(5, TimeUnit.SECONDS); order += "reader-done" } }.apply { start() }
        assertTrue(readerIn.await(3, TimeUnit.SECONDS))
        val w = Thread { QnnShim.locked("15=0", "writer") { order += "writer-in env=${env[QnnShim.ENV_CFG]}" } }.apply { start() }
        Thread.sleep(200)
        assertTrue("读锁还在时写锁不能进", order.isEmpty())
        releaseReader.countDown(); r.join(5000); w.join(5000)
        assertEquals(listOf("reader-done", "writer-in env=15=0"), order)
        assertNull(env[QnnShim.ENV_CFG])
    }

    @Test fun readerWaitsForWriter() {
        val writerIn = CountDownLatch(1); val releaseWriter = CountDownLatch(1)
        val seen = Collections.synchronizedList(ArrayList<String?>())
        val w = Thread { QnnShim.locked("16=1", "writer") { writerIn.countDown(); releaseWriter.await(5, TimeUnit.SECONDS) } }.apply { start() }
        assertTrue(writerIn.await(3, TimeUnit.SECONDS))
        val r = Thread { QnnShim.locked(null, "reader") { seen += env[QnnShim.ENV_CFG] } }.apply { start() }
        Thread.sleep(200)
        assertTrue("变量设着时不带配置的会话要等", seen.isEmpty())
        releaseWriter.countDown(); w.join(5000); r.join(5000)
        assertEquals(listOf<String?>(null), seen)
    }

    @Test fun writeInsideReadThrows() {
        val e = runCatching { QnnShim.locked(null, "r") { QnnShim.locked("15=0", "w") { } } }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
        assertFalse(QnnShim.busy())
    }

    @Test fun snr() {
        val a = FloatArray(100) { kotlin.math.sin(it * 0.1).toFloat() }
        assertEquals(200.0, QnnShimUse.snrDb(a, a.copyOf()), 1e-9)
        val b = FloatArray(100) { a[it] * 1.1f }
        assertEquals(20.0, QnnShimUse.snrDb(a, b), 1e-3)
        assertEquals(6, QnnShimUse.flat(arrayOf(floatArrayOf(1f, 2f), floatArrayOf(3f, 4f, 5f, 6f))).size)
    }
}
