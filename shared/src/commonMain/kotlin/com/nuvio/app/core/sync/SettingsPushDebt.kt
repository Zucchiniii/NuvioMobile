package com.nuvio.app.core.sync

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
 *  - [delivered]: the ticket's push reached the server (or the settle decided it is not needed).
 *    The entry is removed if it is still that ticket's in-flight entry; a newer record stays owed.
 *  - [notSent]: ANY failure after [consume] (refused before export, refused or failed at capture,
 *    an undelivered send, a refused result section, a cancellation). The entry is Owed again with
 *    the ticket's signature if it is still that ticket's in-flight entry; a newer record wins.
 *  - [clearAccount] / [clearAll]: the account wipe; nothing of that account (or anything) is owed.
 *
 * Another token's events never touch a token's entry. With one identity in play this is exactly
 * the single `KeyedSignature` slot it replaces: record sets it, the settle reads and clears it, a
 * barrier-mode failure puts it back unless a newer one was recorded, the wipe clears it.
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

    fun delivered(ticket: Ticket): SettingsPushDebt =
        if (isInFlight(ticket)) copy(entries = entries - ticket.token) else this

    fun notSent(ticket: Ticket): SettingsPushDebt =
        if (isInFlight(ticket)) copy(entries = entries + (ticket.token to Entry.Owed(ticket.signature))) else this

    fun clearAccount(userId: String): SettingsPushDebt =
        copy(entries = entries.filterKeys { it.userId != userId })

    fun clearAll(): SettingsPushDebt = copy(entries = emptyMap())

    private fun isInFlight(ticket: Ticket): Boolean {
        val entry = entries[ticket.token] as? Entry.InFlight ?: return false
        return entry.generation == ticket.generation
    }
}
