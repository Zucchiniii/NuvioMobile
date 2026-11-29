package com.nuvio.app.core.sync

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4; review C2 r1 findings 2 and 3): the settings
 * observer's deferred push debt, per identity. A user edit the settle gate skipped before an
 * identity's first pull settled is owed a push to THAT identity, and only that identity's settle
 * spends it. Pure: every transition returns a new value, and nothing else decides what is owed.
 *
 * Per [SettingsPullToken] (account, slot) an entry is either
 *  - [Entry.Owed]: recorded and not yet spent, or
 *  - [Entry.InFlight]: spent by a settle ([consume]) whose push has not reported yet.
 *
 * Events and their one outcome each:
 *  - [record]: a gated edit before the token's pull settled. The entry becomes Owed with that
 *    signature, whatever it was (a newer record supersedes an older Owed or an in-flight one).
 *  - [consume]: the token's settle. An Owed entry becomes InFlight and its [Ticket] is returned;
 *    anything else returns no ticket and changes nothing.
 *  - [report]: the ticket's push finished with one classified [Outcome] (review C2 r2 findings 1,
 *    3, 4). Only the ticket's own in-flight entry is touched; a newer record always stays Owed.
 *      - [Outcome.Delivered]: settled (removed).
 *      - [Outcome.NotDeliveredSameIdentity]: spent (removed), exactly as the base's single slot was
 *        spent on the attempt: no retry, no duplicate write.
 *      - [Outcome.IdentityUnavailable]: Owed again with the ticket's signature (10.4: a push owed to
 *        one identity that could not run or complete for it stays owed to it).
 *  - [clearAccount] / [clearAll]: the account wipe; nothing of that account (or anything) is owed.
 *
 * Production exits of `ProfileSettingsSync.pushProfileToRemoteIfCurrent` → outcome (the single
 * mapping is `ProfileSettingsSync.deferredPushOutcome`; base mode maps every non-delivered exit to
 * [Outcome.NotDeliveredSameIdentity], as the base never re-owed):
 *  - the identity changed before it ran, the gate was not Open (no stamp naming the token), or the
 *    export section was refused → [Outcome.IdentityUnavailable];
 *  - the send returned a confirmed 2xx → [Outcome.Delivered], whatever its (empty) result section does;
 *  - after the export: a refused capture, an undelivered send (failure, timeout, non-2xx) or a
 *    cancellation → [Outcome.NotDeliveredSameIdentity] if the ticket's stamp still commits when the
 *    outcome is reported (an expired-token capture refusal is this case), else
 *    [Outcome.IdentityUnavailable];
 *  - cancelled before it held the sync mutex (no attempt) → [Outcome.NotDeliveredSameIdentity].
 * Every exit that holds the sync mutex reports before releasing it, so the next pull that takes it
 * sees the outcome (review C2 r2 finding 3).
 *
 * Another token's events never touch a token's entry. With one identity in play this is exactly
 * the base's single slot: record sets it, the settle spends it, the wipe clears it. Barrier mode
 * only (review C2 r4, part B, finding 2): base mode keeps the base's single slot itself
 * ([SingleSlotPushDebt]), whose settle spends a pending edit whichever identity recorded it.
 */
internal data class SettingsPushDebt(
    private val entries: Map<SettingsPullToken, Entry> = emptyMap(),
    private val nextGeneration: Long = 0L,
) {
    sealed interface Entry {
        val signature: String

        data class Owed(override val signature: String) : Entry

        data class InFlight(override val signature: String, val generation: Long) : Entry
    }

    /** How a spent debt's push finished; see the class doc for which exits map to which. */
    enum class Outcome { Delivered, NotDeliveredSameIdentity, IdentityUnavailable }

    /** One spent debt: the push that carries it reports back with this. */
    data class Ticket(
        val token: SettingsPullToken,
        val signature: String,
        val generation: Long,
    )

    data class Consumed(val debt: SettingsPushDebt, val ticket: Ticket?)

    /** The entry recorded for [token], if any. */
    fun entryFor(token: SettingsPullToken): Entry? = entries[token]

    /** The signature owed to [token] and not yet spent, if any. */
    fun owedTo(token: SettingsPullToken): String? = (entries[token] as? Entry.Owed)?.signature

    /** Every token with an entry (tests and logs; no signatures). */
    val tokens: Set<SettingsPullToken> get() = entries.keys

    fun record(token: SettingsPullToken, signature: String): SettingsPushDebt =
        copy(entries = entries + (token to Entry.Owed(signature)))

    fun consume(token: SettingsPullToken): Consumed {
        val owed = entries[token] as? Entry.Owed ?: return Consumed(this, null)
        val ticket = Ticket(token, owed.signature, nextGeneration)
        return Consumed(
            debt = copy(
                entries = entries + (token to Entry.InFlight(owed.signature, nextGeneration)),
                nextGeneration = nextGeneration + 1,
            ),
            ticket = ticket,
        )
    }

    fun report(ticket: Ticket, outcome: Outcome): SettingsPushDebt {
        if (!isInFlight(ticket)) return this
        return when (outcome) {
            Outcome.Delivered, Outcome.NotDeliveredSameIdentity -> copy(entries = entries - ticket.token)
            Outcome.IdentityUnavailable -> copy(entries = entries + (ticket.token to Entry.Owed(ticket.signature)))
        }
    }

    fun clearAccount(userId: String): SettingsPushDebt =
        copy(entries = entries.filterKeys { it.userId != userId })

    fun clearAll(): SettingsPushDebt = copy(entries = emptyMap())

    private fun isInFlight(ticket: Ticket): Boolean {
        val entry = entries[ticket.token] as? Entry.InFlight ?: return false
        return entry.generation == ticket.generation
    }
}

/**
 * W4 (review C2 r4, part B, finding 2): where the settings observer's deferred push debt is kept.
 * Two stores, and ONE place that picks between them (`ProfileSettingsSync.pushDebtStore`):
 *  - base mode (the Compose app): [SingleSlotPushDebt], the base's single pending signature with
 *    the base's consumption: any identity's settle spends whatever is pending;
 *  - barrier mode (tvOS): [PerIdentityPushDebt], the per-identity [SettingsPushDebt].
 */
internal interface SettingsPushDebtStore {
    /** A gated edit for [token] before its pull settled. */
    fun record(token: SettingsPullToken, signature: String)

    /** [token]'s settle: the debt it spends, or null when it spends nothing. */
    fun consume(token: SettingsPullToken): SettingsPushDebt.Ticket?

    /** How a spent debt's push finished. */
    fun report(ticket: SettingsPushDebt.Ticket, outcome: SettingsPushDebt.Outcome)

    /** The account wipe: nothing is owed. */
    fun clearAll()
}

/**
 * The base's `pendingGatedPushSignature`, unchanged: one slot for every identity. A record
 * overwrites it; the next settle, whoever it is for, takes it (the base cleared it once tested,
 * pushed or not); a report changes nothing (the base never re-owed).
 */
internal class SingleSlotPushDebt : SettingsPushDebtStore {
    private val lock = SynchronizedObject()
    private var pending: String? = null

    override fun record(token: SettingsPullToken, signature: String) = synchronized(lock) { pending = signature }

    override fun consume(token: SettingsPullToken): SettingsPushDebt.Ticket? = synchronized(lock) {
        val signature = pending ?: return@synchronized null
        pending = null
        SettingsPushDebt.Ticket(token, signature, generation = 0L)
    }

    override fun report(ticket: SettingsPushDebt.Ticket, outcome: SettingsPushDebt.Outcome) = Unit

    override fun clearAll() = synchronized(lock) { pending = null }
}

/** The per-identity [SettingsPushDebt]; every transition under one lock. */
internal class PerIdentityPushDebt : SettingsPushDebtStore {
    private val lock = SynchronizedObject()
    private var debt = SettingsPushDebt()

    /** Tests only: the debt as it stands. */
    fun snapshot(): SettingsPushDebt = synchronized(lock) { debt }

    override fun record(token: SettingsPullToken, signature: String) = synchronized(lock) { debt = debt.record(token, signature) }

    override fun consume(token: SettingsPullToken): SettingsPushDebt.Ticket? = synchronized(lock) {
        val consumed = debt.consume(token)
        debt = consumed.debt
        consumed.ticket
    }

    override fun report(ticket: SettingsPushDebt.Ticket, outcome: SettingsPushDebt.Outcome) = synchronized(lock) {
        debt = debt.report(ticket, outcome)
    }

    override fun clearAll() = synchronized(lock) { debt = debt.clearAll() }
}
