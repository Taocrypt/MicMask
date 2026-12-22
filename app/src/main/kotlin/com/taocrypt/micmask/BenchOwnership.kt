package com.taocrypt.micmask

/** All operations and result writes are serialized on this instance by the ViewModel. */
internal class BenchOwnership {
    data class Stamp(val selection: Long, val session: Long)
    data class Ticket(val stamp: Stamp, val number: Long)

    private var selection = 0L
    private var session = 0L
    private var number = 0L
    private var active: Ticket? = null

    fun snapshot() = Stamp(selection, session)
    fun selectionChanged() { selection++ }
    fun sessionChanged() { session++ }
    fun matches(stamp: Stamp) = stamp == snapshot()

    fun begin() = Ticket(snapshot(), ++number).also { active = it }
    fun latest(ticket: Ticket) = ticket.number == number && matches(ticket.stamp)
    fun current(ticket: Ticket) = active == ticket && latest(ticket)
    fun finish(ticket: Ticket): Boolean {
        if (active != ticket) return false
        active = null
        return true
    }
}
