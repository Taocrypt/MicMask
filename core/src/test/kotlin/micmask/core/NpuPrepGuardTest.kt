package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NpuPrepGuardTest {
    @Test fun doneReturnsValue() {
        val r = NpuPrepGuard.await("t", timeoutMs = 5_000, pollMs = 5) { 42 }
        assertTrue(r is NpuPrepGuard.Outcome.Done)
        assertEquals(42, (r as NpuPrepGuard.Outcome.Done).value)
    }

    @Test fun failurePassesError() {
        val r = NpuPrepGuard.await<Int>("t", timeoutMs = 5_000, pollMs = 5) { throw IllegalStateException("x") }
        assertTrue(r is NpuPrepGuard.Outcome.Failed)
        assertEquals("x", (r as NpuPrepGuard.Outcome.Failed).error.message)
    }

    @Test fun timeoutAbandonsAndLateResultGoesToOnLate() {
        val release = CountDownLatch(1)
        val late = AtomicReference<Result<String>?>(null)
        val lateDone = CountDownLatch(1)
        val t0 = System.currentTimeMillis()
        val r = NpuPrepGuard.await("t", timeoutMs = 100, pollMs = 10,
            onLate = { res, _ -> late.set(res); lateDone.countDown() }) { release.await(); "ctx" }
        assertTrue(r is NpuPrepGuard.Outcome.Abandoned)
        assertEquals(NpuPrepGuard.KIND_TIMEOUT, (r as NpuPrepGuard.Outcome.Abandoned).kind)
        assertTrue(r.waitedMs >= 100)
        assertTrue("不能等到 block 结束才返回", System.currentTimeMillis() - t0 < 3_000)
        release.countDown()
        assertTrue(lateDone.await(5, TimeUnit.SECONDS))
        assertEquals("ctx", late.get()!!.getOrNull())
    }

    @Test fun skipAndCancelReturnImmediately() {
        val hold = CountDownLatch(1)
        var ticks = 0
        val s = NpuPrepGuard.await("t", timeoutMs = 60_000, pollMs = 5, skip = { ticks >= 3 }, onTick = { ticks++ }) { hold.await(); 1 }
        assertEquals(NpuPrepGuard.KIND_SKIP, (s as NpuPrepGuard.Outcome.Abandoned).kind)
        // 取消优先于跳过
        val c = NpuPrepGuard.await("t", timeoutMs = 60_000, pollMs = 5, cancelled = { true }, skip = { true }) { hold.await(); 1 }
        assertEquals(NpuPrepGuard.KIND_CANCEL, (c as NpuPrepGuard.Outcome.Abandoned).kind)
        hold.countDown()
    }

    @Test fun ticksReportElapsed() {
        val seen = ArrayList<Long>()
        var clock = 0L
        val hold = CountDownLatch(1)
        val r = NpuPrepGuard.await("t", timeoutMs = 3_000, pollMs = 1, now = { clock }, onTick = { seen += it; clock += 1_000 }) { hold.await(); 0 }
        hold.countDown()
        assertEquals(NpuPrepGuard.KIND_TIMEOUT, (r as NpuPrepGuard.Outcome.Abandoned).kind)
        assertEquals(listOf(0L, 1_000L, 2_000L), seen)
        assertEquals(3_000L, r.waitedMs)
    }

    @Test fun retryRules() {
        // 同版本、缓存没生成：不自动再试
        assertFalse(NpuPrepGuard.retry(NpuPrepGuard.KIND_TIMEOUT, 217, 217, ctxReady = false))
        assertFalse(NpuPrepGuard.retry(NpuPrepGuard.KIND_SKIP, 217, 217, ctxReady = false))
        // 版本变了 / 旧结论无版本 / 后台把缓存生成好了：再试
        assertTrue(NpuPrepGuard.retry(NpuPrepGuard.KIND_TIMEOUT, 216, 217, ctxReady = false))
        assertTrue(NpuPrepGuard.retry(NpuPrepGuard.KIND_CANCEL, -1, 217, ctxReady = false))
        assertTrue(NpuPrepGuard.retry(NpuPrepGuard.KIND_SKIP, 217, 217, ctxReady = true))
        // 不是准备类结论：不管
        assertFalse(NpuPrepGuard.retry("trial", 216, 217, ctxReady = true))
        assertFalse(NpuPrepGuard.retry(null, 216, 217, ctxReady = true))
    }

    @Test fun whyText() {
        assertTrue(NpuPrepGuard.why(NpuPrepGuard.KIND_TIMEOUT, 120_400).startsWith("准备超时（等了 120 秒"))
        assertTrue(NpuPrepGuard.why(NpuPrepGuard.KIND_SKIP, 41_000).contains("41 秒"))
        assertTrue(NpuPrepGuard.why(NpuPrepGuard.KIND_CANCEL, 0).startsWith("准备被取消"))
    }
}
