package com.taocrypt.micmask

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CancellationException

internal object RvcPolyphaseFailure {
    fun cancellation(t: Throwable): CancellationException? {
        val cause = generateSequence(t) { it.cause }.firstOrNull { it is CancellationException || it is InterruptedException }
            ?: return null
        return cause as? CancellationException ?: CancellationException("polyphase_interrupted").also { it.initCause(cause) }
    }
    fun rethrowCancellationOrFatal(t: Throwable) {
        cancellation(t)?.let { throw it }
        if (Thread.currentThread().isInterrupted) throw CancellationException("polyphase_interrupted").also { it.initCause(t) }
        if (t is VirtualMachineError && t !is OutOfMemoryError) throw t
    }
    fun <T> experimentalOrOriginal(experimental: () -> T, original: () -> T, rejected: (Throwable) -> Unit): T {
        try { return experimental() } catch (t: Throwable) {
            rethrowCancellationOrFatal(t); rejected(t)
        }
        // Original failure propagates once, outside the experiment catch.
        return original()
    }
    fun <T : Any> infer(candidate: () -> T?, failed: (Throwable) -> Unit, original: () -> T): T {
        val value = try { candidate() } catch (t: Throwable) {
            failed(t); rethrowCancellationOrFatal(t); null
        }
        return value ?: original()
    }
}

/** Owns only alternatives. A borrow holds the monitor through native run; cancel only changes the epoch. */
internal class RvcPolyphaseOwner<T : AutoCloseable>(private val closeFailure: (Throwable) -> Unit) : AutoCloseable {
    private val epoch = AtomicLong()
    val ticket get() = epoch.get()
    private var item: T? = null
    private var source: Any? = null
    private var installed = -1L
    private var valid: () -> Boolean = { false }
    fun cancel() { epoch.incrementAndGet() }
    @Synchronized fun publish(ticket: Long, source: Any, candidate: T, valid: () -> Boolean): Boolean {
        if (ticket != epoch.get() || !valid()) { dispose(candidate); return false }
        retire(); this.item = candidate; this.source = source; this.installed = ticket; this.valid = valid
        return true
    }
    /** Null means no usable alternative. The source is identity-only and is never closed here. */
    @Synchronized fun <R : Any> borrow(source: Any, run: (T) -> R): R? {
        val current = item ?: return null
        if (this.source !== source || installed != epoch.get() || !valid()) { retire(); return null }
        val result = run(current)
        if (installed != epoch.get() || !valid()) {
            retire()
            throw CancellationException("polyphase_late_output")
        }
        return result
    }
    @Synchronized fun retire() {
        val old = item; item = null; source = null; valid = { false }
        if (old != null) dispose(old)
    }
    private fun dispose(value: T) { try { value.close() } catch (t: Throwable) { closeFailure(t) } }
    @Synchronized override fun close() { cancel(); retire() }
}
