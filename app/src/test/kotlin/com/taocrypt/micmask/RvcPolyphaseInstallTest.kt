package com.taocrypt.micmask

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RvcPolyphaseInstallTest {
    private val direct = Executor { it.run() }
    private class Queue : Executor {
        val jobs = ArrayList<Runnable>()
        override fun execute(command: Runnable) { jobs += command }
        fun drain() { while (jobs.isNotEmpty()) jobs.removeAt(0).run() }
    }
    @Test fun queuedInterruptAbandonsOnceAndRestoresInterruptWithoutLateInstallation() {
        val feature = Queue(); var discarded = 0; var installs = 0
        val handoff = RvcPolyphaseInstall { discarded++ }
        handoff.enqueue(feature, direct, { true }) { transfer -> installs++; transfer() }
        val result = java.util.concurrent.atomic.AtomicReference<Pair<Boolean, Boolean>>()
        val waiter = Thread {
            Thread.currentThread().interrupt()
            result.set(handoff.await(10, TimeUnit.SECONDS) to Thread.currentThread().isInterrupted)
        }
        waiter.start(); waiter.join(2000); assertFalse(waiter.isAlive)
        assertEquals(false to true, result.get()); assertEquals(1, discarded)
        feature.drain(); assertEquals(0, installs); assertEquals(1, discarded)
    }
    @Test fun startedInterruptWaitsForTransferWithoutClosingRunningInstall() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val returned = java.util.concurrent.CountDownLatch(1)
        val discarded = java.util.concurrent.atomic.AtomicInteger()
        val synthesis = java.util.concurrent.Executors.newSingleThreadExecutor()
        val feature = java.util.concurrent.Executors.newSingleThreadExecutor()
        val handoff = RvcPolyphaseInstall { discarded.incrementAndGet() }
        val result = java.util.concurrent.atomic.AtomicReference<Pair<Boolean, Boolean>>()
        try {
            handoff.enqueue(feature, synthesis, { true }) { transfer ->
                entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); transfer()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val waiter = Thread {
                Thread.currentThread().interrupt()
                result.set(handoff.await(10, TimeUnit.SECONDS) to Thread.currentThread().isInterrupted)
                returned.countDown()
            }
            waiter.start(); assertFalse(returned.await(50, TimeUnit.MILLISECONDS))
            assertEquals(0, discarded.get()); release.countDown()
            assertTrue(returned.await(2, TimeUnit.SECONDS)); waiter.join(2000)
            assertEquals(true to true, result.get()); assertEquals(0, discarded.get())
        } finally { release.countDown(); feature.shutdown(); synthesis.shutdown() }
    }
    @Test fun featureAndSynthesisRejectionReleaseWaitingAndDiscardOnlyOnce() {
        val reject = Executor { throw RejectedExecutionException("stopped") }
        for ((feature, synthesis) in listOf(reject to direct, direct to reject)) {
            var discarded = 0
            val handoff = RvcPolyphaseInstall { discarded++ }
            handoff.enqueue(feature, synthesis, { true }) { error("rejected install ran") }
            assertFalse(handoff.await(1, TimeUnit.SECONDS))
            assertEquals(1, discarded); assertTrue(handoff.failure is RejectedExecutionException)
        }
    }
    @Test fun proofOrInstallFailureUnblocksButTransferredCallbackFailureDoesNotCloseNewOwner() {
        for (proofFails in listOf(true, false)) {
            var discarded = 0
            val handoff = RvcPolyphaseInstall { discarded++ }
            handoff.enqueue(direct, direct, { if (proofFails) error("stat failed"); true }) { error("before transfer") }
            assertFalse(handoff.await(1, TimeUnit.SECONDS)); assertEquals(1, discarded)
            assertNotNull(handoff.failure)
        }
        var discarded = 0
        val handoff = RvcPolyphaseInstall { discarded++ }
        handoff.enqueue(direct, direct, { true }) { transfer -> transfer(); error("onConfig failed") }
        assertTrue(handoff.await(1, TimeUnit.SECONDS)); assertEquals(0, discarded)
        assertNotNull(handoff.failure)
    }
    @Test fun timeoutBeforeFeatureExecutionCannotInstallLateOrDoubleClose() {
        val feature = Queue(); var discarded = 0; var installs = 0
        val handoff = RvcPolyphaseInstall { discarded++ }
        handoff.enqueue(feature, direct, { true }) { transfer -> installs++; transfer() }
        assertFalse(handoff.await(1, TimeUnit.MILLISECONDS)); assertEquals(1, discarded)
        feature.drain()
        assertEquals(0, installs); assertEquals(1, discarded)
        assertFalse(handoff.await(1, TimeUnit.MILLISECONDS))
    }
    @Test fun timeoutWhileSynthesisQueuedReleasesFeatureAndRejectsLateInstall() {
        val synthesis = Queue(); var discarded = 0; var installs = 0
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val handoff = RvcPolyphaseInstall { discarded++ }
            val queued = java.util.concurrent.CountDownLatch(1)
            val observed = Executor { synthesis.execute(it); queued.countDown() }
            handoff.enqueue(worker, observed, { true }) { transfer -> installs++; transfer() }
            assertTrue(queued.await(2, TimeUnit.SECONDS))
            assertFalse(handoff.await(1, TimeUnit.MILLISECONDS))
            synthesis.drain(); worker.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(0, installs); assertEquals(1, discarded)
        } finally { worker.shutdown() }
    }
}
