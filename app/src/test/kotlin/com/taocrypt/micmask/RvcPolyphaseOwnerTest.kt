package com.taocrypt.micmask

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RvcPolyphaseOwnerTest {
    private class Resource : AutoCloseable { var closes = 0; override fun close() { closes++ } }
    @Test fun independentHotOwnerCannotBlockOldVoiceAndLateVoiceCannotPublish() {
        val old = RvcPolyphaseOwner<Resource> { throw AssertionError(it) }
        val shadow = RvcPolyphaseOwner<Resource> { throw AssertionError(it) }
        val oldSource = Any(); val nextSource = Any(); val oldCandidate = Resource()
        assertTrue(old.publish(old.ticket, oldSource, oldCandidate) { true })
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        var eligible = true
        val rejected = Resource(); val ticket = shadow.ticket
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                entered.countDown(); check(finish.await(5, TimeUnit.SECONDS))
                assertFalse(shadow.publish(ticket, nextSource, rejected) { eligible })
            } catch (t: Throwable) { failure.set(t) }
        }
        worker.start(); assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(19, old.borrow(oldSource) { 19 }) // no shared owner lock/native resource
        eligible = false; shadow.cancel(); finish.countDown(); worker.join(5000)
        assertFalse(worker.isAlive); assertNull(failure.get())
        assertEquals(1, rejected.closes); assertEquals(0, oldCandidate.closes)
        old.close(); shadow.close(); assertEquals(1, oldCandidate.closes)
    }
    @Test fun cancelledLatePreparationOnlyClosesItsOwnAlternative() {
        val o = RvcPolyphaseOwner<Resource> { throw AssertionError(it) }; val source = Resource()
        val oldTicket = o.ticket; o.cancel()
        val current = Resource(); assertTrue(o.publish(o.ticket, source, current) { true })
        val late = Resource(); assertFalse(o.publish(oldTicket, Resource(), late) { true })
        assertEquals(1, late.closes); assertEquals(0, current.closes); assertEquals(0, source.closes)
        o.close(); o.close(); assertEquals(1, current.closes); assertEquals(0, source.closes)
    }
    @Test fun changedContextAndVoiceCannotBorrowOldQualification() {
        val o = RvcPolyphaseOwner<Resource> { throw AssertionError(it) }; val source = Any(); val a = Resource(); var valid = true
        o.publish(o.ticket, source, a) { valid }; assertEquals(7, o.borrow(source) { 7 })
        valid = false; assertNull(o.borrow(source) { error("invalid context executed") }); assertEquals(1, a.closes)
        val b = Resource(); o.publish(o.ticket, source, b) { true }
        assertNull(o.borrow(Any()) { error("wrong voice executed") }); assertEquals(1, b.closes)
    }
    @Test fun cancelDoesNotCloseARunningNativeBorrow() {
        val o = RvcPolyphaseOwner<Resource> { throw AssertionError(it) }; val source = Any(); val a = Resource()
        o.publish(o.ticket, source, a) { true }
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val delivered = java.util.concurrent.atomic.AtomicInteger()
        val thread = Thread {
            try {
                o.borrow(source) { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); 1 }?.let { delivered.incrementAndGet() }
            } catch (t: Throwable) { error.set(t) }
        }
        thread.start(); assertTrue(entered.await(5, TimeUnit.SECONDS)); o.cancel()
        assertEquals(0, a.closes); finish.countDown(); thread.join(5000); assertFalse(thread.isAlive)
        assertTrue(error.get() is java.util.concurrent.CancellationException); assertEquals(0, delivered.get())
        assertNull(o.borrow(source) { error("cancelled owner executed") }); assertEquals(1, a.closes)
    }
}
