package com.taocrypt.micmask

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Owns one queued hot handoff. A timeout cancels only a not-yet-started install. */
internal class RvcPolyphaseInstall(private val discard: () -> Unit) {
    private val lock = Any()
    private val done = CountDownLatch(1)
    private var state = 0 // queued, installing, complete, abandoned
    private var transferred = false
    private var disposed = false
    @Volatile var failure: Throwable? = null; private set
    private fun discardOnce() {
        val clean = synchronized(lock) { if (transferred || disposed) false else { disposed = true; true } }
        if (clean) try { discard() } catch (t: Throwable) { failure?.addSuppressed(t) ?: run { failure = t } }
    }
    fun enqueue(feature: Executor, synthesis: Executor, valid: () -> Boolean, install: (() -> Unit) -> Unit) {
        try {
            feature.execute {
                try {
                    synthesis.execute {
                        try {
                            val start = synchronized(lock) { if (state != 0) false else { state = 1; true } }
                            if (start && valid()) install { synchronized(lock) { transferred = true } }
                        } catch (t: Throwable) { failure = t }
                        finally {
                            discardOnce()
                            synchronized(lock) { if (state != 3) state = 2 }
                            done.countDown()
                        }
                    }
                    // Do not admit new-feature blocks until the synthesis boundary finishes.
                    var interrupted = false
                    while (true) try { done.await(); break } catch (_: InterruptedException) { interrupted = true }
                    if (interrupted) Thread.currentThread().interrupt()
                } catch (t: Throwable) {
                    failure = t; discardOnce(); synchronized(lock) { state = 3 }; done.countDown()
                }
            }
        } catch (t: Throwable) {
            failure = t; discardOnce(); synchronized(lock) { state = 3 }; done.countDown()
        }
    }
    fun await(timeout: Long, unit: TimeUnit): Boolean {
        var interrupted = false
        try {
            val complete = try { done.await(timeout, unit) }
                catch (_: InterruptedException) { interrupted = true; false }
            if (!complete) {
                val cancelled = synchronized(lock) { if (state == 0) { state = 3; true } else false }
                if (cancelled) { discardOnce(); done.countDown(); return false }
                // A started install owns this boundary. Neither timeout nor interruption may close it early.
                while (true) try { done.await(); break } catch (_: InterruptedException) { interrupted = true }
            }
            return synchronized(lock) { transferred }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
}