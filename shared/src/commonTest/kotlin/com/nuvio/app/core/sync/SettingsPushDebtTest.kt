package com.nuvio.app.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W4 (review C2 r1 findings 2 and 3): [SettingsPushDebt], exhaustively. Two identities (A and B,
 * two accounts on one slot) × the event set — record, consume (the settle), delivered and notSent
 * on each identity's latest and previous ticket, clearAccount per account, clearAll — every
 * sequence up to [DEPTH] events. After every step:
 *  1. a recorded edit is either delivered or still owed: the entry carries the latest signature
 *     recorded since the last clear, or there is no entry and that signature was delivered;
 *  2. one identity's events never change the other identity's entry;
 *  3. a newer record supersedes an in-flight one: a ticket's report leaves a newer record Owed;
 *  4. nothing is owed to an account after its clearAccount (or after clearAll);
 *  5. consume hands out a ticket exactly when the entry was Owed, and marks it in flight.
 * Break (each shown failing): notSent always re-owes; record clears the other identity; consume of
 * an in-flight entry hands out a second ticket.
 */
class SettingsPushDebtTest {

    private val a = SettingsPullToken("user-a", 1)
    private val b = SettingsPullToken("user-b", 1)
    private val tokens = listOf(a, b)

    private sealed interface Event {
        data class Record(val token: SettingsPullToken) : Event
        data class Consume(val token: SettingsPullToken) : Event
        data class Delivered(val token: SettingsPullToken, val previous: Boolean) : Event
        data class NotSent(val token: SettingsPullToken, val previous: Boolean) : Event
        data class ClearAccount(val userId: String) : Event
        data object ClearAll : Event
    }

    private val events: List<Event> = buildList {
        tokens.forEach { t ->
            add(Event.Record(t))
            add(Event.Consume(t))
            add(Event.Delivered(t, previous = false))
            add(Event.Delivered(t, previous = true))
            add(Event.NotSent(t, previous = false))
            add(Event.NotSent(t, previous = true))
        }
        add(Event.ClearAccount(a.userId))
        add(Event.ClearAccount(b.userId))
        add(Event.ClearAll)
    }

    /** What the sequence has done so far, independent of the type under test. */
    private data class History(
        val debt: SettingsPushDebt = SettingsPushDebt(),
        /** Per token: the latest signature recorded since the last clear of its account. */
        val latestRecorded: Map<SettingsPullToken, String> = emptyMap(),
        /** Per token: the signatures a delivered report carried since the last clear. */
        val deliveredSignatures: Map<SettingsPullToken, Set<String>> = emptyMap(),
        /** Per token: issued tickets, newest last. */
        val tickets: Map<SettingsPullToken, List<SettingsPushDebt.Ticket>> = emptyMap(),
        val nextSignature: Int = 0,
        val trace: List<Event> = emptyList(),
    )

    private fun History.ticketFor(token: SettingsPullToken, previous: Boolean): SettingsPushDebt.Ticket? {
        val issued = tickets[token].orEmpty()
        return if (previous) issued.getOrNull(issued.size - 2) else issued.lastOrNull()
    }

    private fun step(h: History, event: Event): History {
        val before = h.debt
        val trace = h.trace + event
        fun check(condition: Boolean, what: String) {
            if (!condition) fail("$what after $trace: ${h.debt} -> ...")
        }
        return when (event) {
            is Event.Record -> {
                val signature = "s${h.nextSignature}"
                val after = before.record(event.token, signature)
                check(after.entryFor(event.token) == SettingsPushDebt.Entry.Owed(signature), "record owes the new signature")
                h.copy(
                    debt = after,
                    latestRecorded = h.latestRecorded + (event.token to signature),
                    nextSignature = h.nextSignature + 1,
                    trace = trace,
                )
            }
            is Event.Consume -> {
                val consumed = before.consume(event.token)
                val wasOwed = before.entryFor(event.token) as? SettingsPushDebt.Entry.Owed
                if (wasOwed == null) {
                    check(consumed.ticket == null && consumed.debt == before, "consume of a non-owed entry is a no-op")
                } else {
                    val ticket = consumed.ticket
                    check(ticket != null && ticket.signature == wasOwed.signature && ticket.token == event.token, "consume spends the owed signature")
                    check(consumed.debt.entryFor(event.token) is SettingsPushDebt.Entry.InFlight, "consume marks it in flight")
                    check(consumed.debt.owedTo(event.token) == null, "in flight is not owed")
                }
                h.copy(
                    debt = consumed.debt,
                    tickets = consumed.ticket?.let { h.tickets + (event.token to h.tickets[event.token].orEmpty() + it) } ?: h.tickets,
                    trace = trace,
                )
            }
            is Event.Delivered -> {
                val ticket = h.ticketFor(event.token, event.previous) ?: return h.copy(trace = trace)
                val after = before.delivered(ticket)
                val newerRecorded = before.entryFor(event.token) is SettingsPushDebt.Entry.Owed
                if (newerRecorded) check(after.entryFor(event.token) == before.entryFor(event.token), "a newer record survives a delivered report")
                val delivered = after.entryFor(event.token) == null && before.entryFor(event.token) != null
                h.copy(
                    debt = after,
                    deliveredSignatures = if (delivered) {
                        h.deliveredSignatures + (event.token to h.deliveredSignatures[event.token].orEmpty() + ticket.signature)
                    } else {
                        h.deliveredSignatures
                    },
                    trace = trace,
                )
            }
            is Event.NotSent -> {
                val ticket = h.ticketFor(event.token, event.previous) ?: return h.copy(trace = trace)
                val after = before.notSent(ticket)
                if (before.entryFor(event.token) is SettingsPushDebt.Entry.Owed) {
                    check(after.entryFor(event.token) == before.entryFor(event.token), "a newer record wins over a not-sent report")
                }
                h.copy(debt = after, trace = trace)
            }
            is Event.ClearAccount -> {
                val after = before.clearAccount(event.userId)
                val cleared = tokens.filter { it.userId == event.userId }
                h.copy(
                    debt = after,
                    latestRecorded = h.latestRecorded - cleared.toSet(),
                    deliveredSignatures = h.deliveredSignatures - cleared.toSet(),
                    trace = trace,
                )
            }
            Event.ClearAll -> h.copy(
                debt = before.clearAll(),
                latestRecorded = emptyMap(),
                deliveredSignatures = emptyMap(),
                trace = trace,
            )
        }.also { next -> checkInvariants(h, event, next) }
    }

    private fun touches(event: Event, token: SettingsPullToken): Boolean = when (event) {
        is Event.Record -> event.token == token
        is Event.Consume -> event.token == token
        is Event.Delivered -> event.token == token
        is Event.NotSent -> event.token == token
        is Event.ClearAccount -> event.userId == token.userId
        Event.ClearAll -> true
    }

    private fun checkInvariants(before: History, event: Event, after: History) {
        for (t in tokens) {
            val entry = after.debt.entryFor(t)
            // 2. one identity's events never change the other's entry.
            if (!touches(event, t)) {
                if (entry != before.debt.entryFor(t)) fail("$event changed $t's entry after ${after.trace}")
            }
            // 1. never lost, never replaced by an older edit.
            val latest = after.latestRecorded[t]
            if (latest == null) {
                if (entry != null) fail("$t has an entry with nothing recorded since its clear after ${after.trace}")
            } else if (entry == null) {
                if (latest !in after.deliveredSignatures[t].orEmpty()) fail("$t's latest edit $latest was lost after ${after.trace}")
            } else if (entry.signature != latest) {
                fail("$t carries ${entry.signature}, not its latest edit $latest, after ${after.trace}")
            }
        }
        // 4. nothing owed after a clear.
        when (event) {
            is Event.ClearAccount -> tokens.filter { it.userId == event.userId }.forEach {
                if (after.debt.entryFor(it) != null) fail("$it still owed after clearAccount, ${after.trace}")
            }
            Event.ClearAll -> if (after.debt.tokens.isNotEmpty()) fail("owed after clearAll, ${after.trace}")
            else -> Unit
        }
    }

    private var visited = 0L

    private fun explore(h: History, depth: Int) {
        visited++
        if (depth == 0) return
        for (event in events) explore(step(h, event), depth - 1)
    }

    @Test
    fun everySequenceUpToTheBoundKeepsTheProperties() {
        explore(History(), DEPTH)
        // 15 events, sequences of length 0..5: 1 + 15 + 15^2 + ... + 15^5 states visited.
        assertEquals((0..DEPTH).sumOf { pow(events.size.toLong(), it) }, visited)
        assertEquals(15, events.size)
    }

    private fun pow(base: Long, exponent: Int): Long = (1..exponent).fold(1L) { acc, _ -> acc * base }

    // ---- the named cases the service relies on

    @Test
    fun aRecordedEditIsSpentByItsSettleAndSettledWhenDelivered() {
        val consumed = SettingsPushDebt().record(a, "s").consume(a)
        val ticket = assertNotNull(consumed.ticket)
        assertNull(consumed.debt.owedTo(a))
        assertTrue(consumed.debt.delivered(ticket).tokens.isEmpty())
    }

    @Test
    fun aNotSentPushIsOwedAgain() {
        val consumed = SettingsPushDebt().record(a, "s").consume(a)
        assertEquals("s", consumed.debt.notSent(assertNotNull(consumed.ticket)).owedTo(a))
    }

    @Test
    fun aNewerRecordSupersedesAnInFlightOneOnEitherReport() {
        val consumed = SettingsPushDebt().record(a, "old").consume(a)
        val ticket = assertNotNull(consumed.ticket)
        val newer = consumed.debt.record(a, "new")
        assertEquals("new", newer.notSent(ticket).owedTo(a))
        assertEquals("new", newer.delivered(ticket).owedTo(a))
    }

    @Test
    fun anotherIdentitysRecordNeverReplacesADebt() {
        val consumed = SettingsPushDebt().record(a, "a").consume(a)
        val both = consumed.debt.record(b, "b").notSent(assertNotNull(consumed.ticket))
        assertEquals("a", both.owedTo(a))
        assertEquals("b", both.owedTo(b))
        assertNull(both.consume(b).debt.owedTo(b))
        assertEquals("a", both.consume(b).debt.owedTo(a))
    }

    @Test
    fun aReportAfterTheWipeOwesNothing() {
        val consumed = SettingsPushDebt().record(a, "a").consume(a)
        assertTrue(consumed.debt.clearAccount(a.userId).notSent(assertNotNull(consumed.ticket)).tokens.isEmpty())
        assertTrue(consumed.debt.clearAll().notSent(consumed.ticket!!).tokens.isEmpty())
    }

    private companion object {
        const val DEPTH = 5
    }
}
