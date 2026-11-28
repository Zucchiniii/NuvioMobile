package com.nuvio.app.features.addons

import com.nuvio.app.core.identity.AccountKey

/*
 * Rule H, the add-on list's pure decision (fork-only).
 *
 * Design: docs/batch-scope-identity-spec.md, sections 9.2.3 (keys, tickets, entry order) and 9.2.4
 * (the table). This file is pure: no I/O, no coroutines, no locks, no logging, no time. The owner
 * (`AddonListOwner`, wired in `AddonRepository`) runs steps 1–3 and 7–9 of the entry order around
 * [AddonListModel.reduce]: it captures the token, takes `profileLock`, asks the gate, and passes the
 * gate's answer in as a [ListAdmission]. Steps 3 (refusal outcome), 4 (drift), 5 (ticket match),
 * 5a (closed push admission) and 6 (the row) are decided here and returned as data
 * ([ListStep.state], [ListStep.effects], [ListStep.result]); the owner executes the effects.
 *
 * Deliberately NOT here: the Serve debt-service handoff (`retryPosted` / `retryEpoch`, 9.2.3). It
 * needs the gate's live phase and epoch read after a refusal, so it stays in the owner. The model
 * only records the debt (`owedInit`, row V1) and posts one Serve after every reset (R1).
 *
 * The same table is written twice: once as [AddonListModel.reduce] (readable `when` code) and once
 * as data in [AddonListTable] (one guard and one transition per row). `AddonListModelTest` checks
 * over the whole abstract product that exactly one table line applies to every pair and that
 * `reduce` returns that line's step.
 */

// ---------------------------------------------------------------------------------------------
// Identity, keys and tickets (9.2.3)
// ---------------------------------------------------------------------------------------------

/**
 * The per-URL fields the owner's list holds. `manifestUrl` and `enabled` are what `AddonStorage`
 * persists per slot (`saveInstalledAddonUrls` / `saveAddonEnabledStates`); `userSetName` comes from
 * a server row's `name` and is carried into the push payload (g3). Manifests, refresh state and
 * errors are not list state: they live in `AddonRefreshBook` (9.2.5).
 */
internal data class AddonEntry(
    val manifestUrl: String,
    val enabled: Boolean = true,
    val userSetName: String? = null,
)

/** Whose list: the account, the effective slot, and the active profile's row id (null on composeApp). */
internal data class ListId(val account: AccountKey, val slot: Int, val rowId: String?)

internal data class ListKey(val id: ListId, val generation: Long)

internal sealed interface Hydration {
    data object None : Hydration
    data object Local : Hydration
    data object ServerApplied : Hydration
    data class Migrating(val id: Long) : Hydration
}

internal data class Reservation(val id: Long, val revisionAtStart: Long)

/** Revision 22: push admission closed for [slot] (9.2.7); [pushOwed] = a push was withheld meanwhile. */
internal data class Fence(val slot: Int, val pushOwed: Boolean = false)

internal enum class PullOutcome { Applied, Empty, Failed }

internal data class ListState(
    /** Null after a reset until the next admitted Serve sets it. */
    val key: ListKey?,
    /** Bumped by R1. */
    val generation: Long,
    val hydration: Hydration,
    val list: List<AddonEntry>,
    /** Content revision: bumped by every list replacement (R1, V2, P1, E3, E4). */
    val revision: Long,
    val server: Reservation?,
    val owedInit: Boolean,
    val lastPull: PullOutcome?,
    /** Next reservation id; advanced by every allocation (V2, B1, P4), survives R1, never reused. */
    val nextId: Long,
    val fence: Fence?,
) {
    companion object {
        /** The owner's state at process start: no key, nothing read, a bootstrap owed. */
        val Initial = ListState(
            key = null,
            generation = 0,
            hydration = Hydration.None,
            list = emptyList(),
            revision = 0,
            server = null,
            owedInit = true,
            lastPull = null,
            nextId = 1,
            fence = null,
        )
    }
}

/**
 * What an operation captured at its start, minus the identity token: the token is checked by the
 * gate before [AddonListModel.reduce] runs and arrives as the [ListAdmission]. [reservation] is the
 * pull reservation id (pull results), the `Migrating` id (migration results and dispatches), or
 * null (edits and ordinary dispatches).
 */
internal data class ListTicket(val key: ListKey, val reservation: Long? = null)

/**
 * The gate's answer for steps 3–4. Not used for [ListEvent.Reset] or [ListEvent.FencePushes],
 * which run under `profileLock` only. Account kind (Account vs Guest) is `cur.account`.
 * Named `ListAdmission` (spec: `Admission`) so it never collides with `core.identity.Admission`.
 */
internal sealed interface ListAdmission {
    data object Refused : ListAdmission
    data class Admitted(val cur: ListId, val readOnly: Boolean) : ListAdmission
}

/**
 * An edit's list operation. Called at most once per [AddonListModel.reduce], inside the section,
 * and only after E0 and E1 have been ruled out. "Unchanged" means `apply(list) == list`. An op that
 * must report why it changed nothing (an expected-list mismatch → STALE, a duplicate install →
 * "already installed") decides that itself; the model only sees the returned list.
 */
internal fun interface ListOp {
    fun apply(list: List<AddonEntry>): List<AddonEntry>
}

internal sealed interface PullData {
    /** A non-empty [list] is P1/P2. An empty one is read exactly as [Empty] (never a wipe). */
    data class Rows(val list: List<AddonEntry>) : PullData
    data object Empty : PullData
    data object Failed : PullData
    data object Cancelled : PullData
}

internal sealed interface MigrationOutcome {
    data class Ok(val revisionSent: Long) : MigrationOutcome
    data object Failed : MigrationOutcome
    data object Cancelled : MigrationOutcome
}

internal sealed interface DispatchKind {
    /** [snapshot] = the list taken at the edit (g3). */
    data class Ordinary(val snapshot: List<AddonEntry>) : DispatchKind
    data object Migration : DispatchKind
}

internal sealed interface ListEvent {
    /** Fan-out, account hook, wipe. No admission. */
    data object Reset : ListEvent
    /** [stored] = `AddonStorage`'s list for `cur.slot`, read inside the section (V2). */
    data class Serve(val stored: List<AddonEntry>) : ListEvent
    data object BeginPull : ListEvent
    data class PullResult(val ticket: ListTicket, val data: PullData) : ListEvent
    data class MigrationDone(val ticket: ListTicket, val outcome: MigrationOutcome) : ListEvent
    data class Edit(val ticket: ListTicket, val op: ListOp, val supersede: Boolean = false) : ListEvent
    data class Dispatch(val ticket: ListTicket, val kind: DispatchKind) : ListEvent
    /** `AddonListOwner.read(token)` (9.2.6). */
    data object Read : ListEvent
    /** `AddonListOwner.checkSettled(token, generation, revision)` (9.2.6). */
    data class CheckSettled(val generation: Long, val revision: Long) : ListEvent
    /** `fencePushes(slot)` (9.2.7), under `profileLock` only. No admission. */
    data class FencePushes(val slot: Int) : ListEvent
    /** `release(fence[, afterDelete])` (9.2.7), with a fresh token's admission. */
    data class ReleaseFence(val afterDelete: Boolean) : ListEvent
}

// ---------------------------------------------------------------------------------------------
// Effects and results (data only; the owner executes effects after leaving `profileLock`, except
// Persist, which step 7 runs inside the block)
// ---------------------------------------------------------------------------------------------

internal sealed interface ListEffect {
    /** Write the list to `AddonStorage` for [slot] (= `state.key.id.slot`). */
    data class Persist(val slot: Int, val list: List<AddonEntry>) : ListEffect
    /** Refresh each enabled entry that is new to the book or has no manifest and is not refreshing. */
    data class StartRefreshes(val key: ListKey, val list: List<AddonEntry>) : ListEffect
    data class FetchServer(val ticket: ListTicket) : ListEffect
    data class MigrationPush(val ticket: ListTicket) : ListEffect
    /** An ordinary push of [snapshot]; replaces the slot's pending one (g4). */
    data class Push(val ticket: ListTicket, val snapshot: List<AddonEntry>) : ListEffect
    /** P2: the reserved pull saw an edit made while ServerApplied; begin one more pull. */
    data object RetryPull : ListEffect
    /** R1: post one Serve after the section. */
    data object PostServe : ListEffect
    data class DropPendingPushes(val oldKey: ListKey?) : ListEffect
    data class ClearBookAndHealth(val oldGeneration: Long) : ListEffect
    data class Log(val text: String) : ListEffect
}

/** Public (W3a wiring): the Swift request owners read it through `IdentitySettle.checkAddonsSettled`. */
enum class SettledCheck { Ready, Changed, IdentityChanged }

internal sealed interface ListResult {
    // Edits (E0–E4; a refused or stale edit is NotReady)
    data object ReadOnly : ListResult
    data object NotReady : ListResult
    data object Unchanged : ListResult
    data object Applied : ListResult

    // Dispatches (D1–D3). [revision] is non-null only for a migration send.
    data class Send(val list: List<AddonEntry>, val revision: Long?) : ListResult
    data object Drop : ListResult

    // Reads (9.2.6). Not ready = [NotReady].
    data class ReadReady(val list: List<AddonEntry>, val key: ListKey, val revision: Long) : ListResult
    data object IdentityChanged : ListResult
    data class Settle(val check: SettledCheck) : ListResult

    // fencePushes: true = the fence was set; the owner collects and joins the slot's push jobs.
    data class Fenced(val set: Boolean) : ListResult
}

/** The 25 rows of 9.2.4, then the rows this file adds for reads, the settle check and the fence. */
internal enum class ListRow {
    R1, V1, V2, V3, B1, B2, P1, P2, P3, P4, P5, P6, P7, M1, M2, M3, E0, E1, E2a, E2b, E3, E4, D1, D2, D3,
    /** Read: ready / not ready. */
    Q1, Q2,
    /** checkSettled: Ready / Changed. */
    C1, C2,
    /** fencePushes: set / not this slot. */
    F1, F2,
    /** release: one owed push / nothing. */
    L1, L2;

    companion object {
        val TableRows: List<ListRow> = entries.take(25)
    }
}

internal sealed interface ListOutcome {
    /** A row applied. [pushWithheld]: 5a withheld its Push and set `fence.pushOwed`. */
    data class Row(val row: ListRow, val pushWithheld: Boolean = false) : ListOutcome
    /** Step 3/8 refusal for every event but Serve (whose refusal is row V1). [m3] = the M3 exception. */
    data class Refused(val m3: Boolean = false) : ListOutcome
    /** Step 5: the ticket does not match. */
    data object Stale : ListOutcome
    /** Step 5a: push admission closed. [row] = B2 (BeginPull), P7 (PullResult) or D3 (Dispatch). */
    data class Closed(val row: ListRow) : ListOutcome
}

/** [drifted]: step 4 reset the state (R1) before [outcome] was decided against the reset state. */
internal data class ListDecision(val drifted: Boolean, val outcome: ListOutcome)

internal data class ListStep(
    val state: ListState,
    val effects: List<ListEffect>,
    val result: ListResult?,
    val decision: ListDecision,
)

// ---------------------------------------------------------------------------------------------
// Shared predicates (used by both encodings)
// ---------------------------------------------------------------------------------------------

internal object AddonListRules {
    const val LOG_STALE = "[AddonOwner] stale ticket dropped"
    const val LOG_MIGRATION_FAILED = "[AddonOwner] migration push failed; back to Local"

    fun isReservable(h: Hydration): Boolean = h == Hydration.Local || h == Hydration.ServerApplied

    /** Step 5 for PullResult: key and pull reservation id; a reservation seen with None or Migrating is stale. */
    fun pullMatches(s: ListState, t: ListTicket): Boolean =
        s.key != null && t.key == s.key && t.reservation != null &&
            s.server != null && t.reservation == s.server.id && isReservable(s.hydration)

    /** Step 5 for MigrationDone and Dispatch(Migration). */
    fun migrationMatches(s: ListState, t: ListTicket): Boolean {
        val h = s.hydration
        return s.key != null && t.key == s.key && h is Hydration.Migrating && t.reservation == h.id
    }

    /** Step 5 for Edit and Dispatch(Ordinary). */
    fun keyMatches(s: ListState, t: ListTicket): Boolean = s.key != null && t.key == s.key

    /** Step 5a. */
    fun isFenced(s: ListState): Boolean = s.fence != null && s.key != null && s.fence.slot == s.key.id.slot

    /** Step 4. */
    fun drifts(s: ListState, cur: ListId): Boolean = s.key != null && cur != s.key.id

    fun pullData(d: PullData): PullData = if (d is PullData.Rows && d.list.isEmpty()) PullData.Empty else d

    // Derived values (9.2.5).
    fun isInitialized(s: ListState): Boolean = s.hydration != Hydration.None
    fun serverPullSettled(s: ListState): Boolean = s.lastPull != null
    fun seedingAllowed(s: ListState, account: AccountKey): Boolean = account !is AccountKey.Account || s.lastPull != null
}

// ---------------------------------------------------------------------------------------------
// The decision, as code
// ---------------------------------------------------------------------------------------------

internal object AddonListModel {
    private val R = AddonListRules

    /**
     * Steps 3–6 of the entry order. [admission] is ignored for [ListEvent.Reset] and
     * [ListEvent.FencePushes] (pass null) and required for every other event.
     */
    fun reduce(state: ListState, admission: ListAdmission?, event: ListEvent): ListStep {
        when (event) {
            ListEvent.Reset -> {
                val (s, fx) = reset(state)
                return ListStep(s, fx, null, row(ListRow.R1))
            }
            is ListEvent.FencePushes -> return fencePushes(state, event.slot)
            else -> Unit
        }
        val adm = requireNotNull(admission) { "$event needs an admission" }
        if (adm is ListAdmission.Refused) return refused(state, event)
        adm as ListAdmission.Admitted
        if (!R.drifts(state, adm.cur)) return admitted(state, adm, event)
        val (resetState, resetEffects) = reset(state)
        val body = admitted(resetState, adm, event)
        return body.copy(effects = resetEffects + body.effects, decision = body.decision.copy(drifted = true))
    }

    private fun row(r: ListRow, withheld: Boolean = false) = ListDecision(false, ListOutcome.Row(r, withheld))

    /** R1. */
    private fun reset(s: ListState): Pair<ListState, List<ListEffect>> =
        s.copy(
            key = null,
            generation = s.generation + 1,
            hydration = Hydration.None,
            list = emptyList(),
            revision = s.revision + 1,
            server = null,
            lastPull = null,
            owedInit = true,
            fence = null,
        ) to listOf(
            ListEffect.DropPendingPushes(s.key),
            ListEffect.ClearBookAndHealth(s.generation),
            ListEffect.PostServe,
        )

    /** Step 8: the refusal outcome, nothing read, reset or launched. */
    private fun refused(s: ListState, event: ListEvent): ListStep {
        val refused = ListDecision(false, ListOutcome.Refused())
        return when (event) {
            is ListEvent.Serve -> ListStep(
                if (s.hydration == Hydration.None) s.copy(owedInit = true) else s,
                emptyList(), null, row(ListRow.V1),
            )
            ListEvent.BeginPull -> ListStep(s, emptyList(), null, refused)
            is ListEvent.PullResult -> ListStep(
                if (R.pullMatches(s, event.ticket)) s.copy(server = null) else s,
                emptyList(), null, refused,
            )
            is ListEvent.MigrationDone ->
                if (R.migrationMatches(s, event.ticket)) {
                    ListStep(
                        s.copy(hydration = Hydration.Local, lastPull = s.lastPull ?: PullOutcome.Failed),
                        emptyList(), null, ListDecision(false, ListOutcome.Refused(m3 = true)),
                    )
                } else {
                    ListStep(s, emptyList(), null, refused)
                }
            is ListEvent.Edit -> ListStep(s, emptyList(), ListResult.NotReady, refused)
            is ListEvent.Dispatch -> ListStep(s, emptyList(), ListResult.Drop, refused)
            ListEvent.Read -> ListStep(s, emptyList(), ListResult.IdentityChanged, refused)
            is ListEvent.CheckSettled -> ListStep(s, emptyList(), ListResult.Settle(SettledCheck.IdentityChanged), refused)
            // The fence is reopened even when the fresh token is refused; nothing is pushed for it.
            is ListEvent.ReleaseFence -> ListStep(s.copy(fence = null), emptyList(), null, refused)
            ListEvent.Reset, is ListEvent.FencePushes -> error("unreachable")
        }
    }

    private fun stale(s: ListState, result: ListResult?) =
        ListStep(s, listOf(ListEffect.Log(AddonListRules.LOG_STALE)), result, ListDecision(false, ListOutcome.Stale))

    private fun closed(s: ListState, r: ListRow, result: ListResult?) =
        ListStep(s, emptyList(), result, ListDecision(false, ListOutcome.Closed(r)))

    /** A row whose effects include an ordinary [push]: 5a withholds it while the slot is fenced. */
    private fun withPush(
        s: ListState,
        next: ListState,
        before: List<ListEffect>,
        push: ListEffect.Push,
        r: ListRow,
        result: ListResult?,
    ): ListStep =
        if (R.isFenced(s)) {
            ListStep(next.copy(fence = next.fence?.copy(pushOwed = true)), before, result, row(r, withheld = true))
        } else {
            ListStep(next, before + push, result, row(r))
        }

    private fun admitted(s: ListState, adm: ListAdmission.Admitted, event: ListEvent): ListStep = when (event) {
        is ListEvent.Serve -> serve(s, adm.cur, event.stored)
        ListEvent.BeginPull -> beginPull(s, adm.cur)
        is ListEvent.PullResult -> pullResult(s, adm.readOnly, event.ticket, event.data)
        is ListEvent.MigrationDone -> migrationDone(s, event.ticket, event.outcome)
        is ListEvent.Edit -> edit(s, adm.readOnly, event)
        is ListEvent.Dispatch -> dispatch(s, adm.readOnly, event)
        ListEvent.Read -> read(s)
        is ListEvent.CheckSettled -> checkSettled(s, event)
        is ListEvent.ReleaseFence -> release(s, adm.readOnly, event.afterDelete)
        ListEvent.Reset, is ListEvent.FencePushes -> error("unreachable")
    }

    private fun serve(s: ListState, cur: ListId, stored: List<AddonEntry>): ListStep {
        if (s.hydration != Hydration.None) return ListStep(s.copy(owedInit = false), emptyList(), null, row(ListRow.V3))
        val key = ListKey(cur, s.generation)
        val revision = s.revision + 1
        val reserve = cur.account is AccountKey.Account
        val next = s.copy(
            key = key,
            hydration = Hydration.Local,
            list = stored,
            revision = revision,
            owedInit = false,
            server = if (reserve) Reservation(s.nextId, revision) else s.server,
            nextId = if (reserve) s.nextId + 1 else s.nextId,
        )
        val fx = buildList {
            add(ListEffect.StartRefreshes(key, stored))
            if (reserve) add(ListEffect.FetchServer(ListTicket(key, s.nextId)))
        }
        return ListStep(next, fx, null, row(ListRow.V2))
    }

    private fun beginPull(s: ListState, cur: ListId): ListStep {
        if (R.isFenced(s)) return closed(s, ListRow.B2, null)
        val key = s.key
        if (key == null || cur.account !is AccountKey.Account || !R.isReservable(s.hydration) || s.server != null) {
            return ListStep(s, emptyList(), null, row(ListRow.B2))
        }
        val next = s.copy(server = Reservation(s.nextId, s.revision), nextId = s.nextId + 1)
        return ListStep(next, listOf(ListEffect.FetchServer(ListTicket(key, s.nextId))), null, row(ListRow.B1))
    }

    private fun pullResult(s: ListState, readOnly: Boolean, t: ListTicket, raw: PullData): ListStep {
        if (!R.pullMatches(s, t)) return stale(s, null)
        val reserved = s.server!!
        val key = s.key!!
        val c = s.copy(server = null)
        if (R.isFenced(s)) return closed(c, ListRow.P7, null)
        return when (val d = R.pullData(raw)) {
            is PullData.Rows ->
                if (s.hydration == Hydration.Local || reserved.revisionAtStart == s.revision) {
                    ListStep(
                        c.copy(list = d.list, hydration = Hydration.ServerApplied, revision = s.revision + 1, lastPull = PullOutcome.Applied),
                        listOf(ListEffect.Persist(key.id.slot, d.list), ListEffect.StartRefreshes(key, d.list)),
                        null, row(ListRow.P1),
                    )
                } else {
                    ListStep(c, listOf(ListEffect.RetryPull), null, row(ListRow.P2))
                }
            PullData.Empty -> when {
                s.list.isEmpty() ->
                    ListStep(c.copy(hydration = Hydration.ServerApplied, lastPull = PullOutcome.Empty), emptyList(), null, row(ListRow.P3))
                // W3a review r1 #2: a sharing secondary never migrates (P20j); its empty pull is P5.
                s.hydration == Hydration.Local && !readOnly ->
                    ListStep(
                        c.copy(hydration = Hydration.Migrating(s.nextId), nextId = s.nextId + 1),
                        listOf(ListEffect.MigrationPush(ListTicket(key, s.nextId))),
                        null, row(ListRow.P4),
                    )
                else -> ListStep(c.copy(lastPull = PullOutcome.Empty), emptyList(), null, row(ListRow.P5))
            }
            PullData.Failed -> ListStep(c.copy(lastPull = s.lastPull ?: PullOutcome.Failed), emptyList(), null, row(ListRow.P6))
            PullData.Cancelled -> ListStep(c, emptyList(), null, row(ListRow.P7))
        }
    }

    private fun migrationDone(s: ListState, t: ListTicket, outcome: MigrationOutcome): ListStep {
        if (!R.migrationMatches(s, t)) return stale(s, null)
        return when (outcome) {
            is MigrationOutcome.Ok -> {
                val next = s.copy(hydration = Hydration.ServerApplied, lastPull = PullOutcome.Empty)
                if (outcome.revisionSent == s.revision) {
                    ListStep(next, emptyList(), null, row(ListRow.M1))
                } else {
                    withPush(s, next, emptyList(), ListEffect.Push(ListTicket(s.key!!), s.list), ListRow.M2, null)
                }
            }
            MigrationOutcome.Failed, MigrationOutcome.Cancelled -> ListStep(
                s.copy(hydration = Hydration.Local, lastPull = s.lastPull ?: PullOutcome.Failed),
                listOf(ListEffect.Log(AddonListRules.LOG_MIGRATION_FAILED)),
                null, row(ListRow.M3),
            )
        }
    }

    private fun edit(s: ListState, readOnly: Boolean, e: ListEvent.Edit): ListStep {
        if (!R.keyMatches(s, e.ticket)) return stale(s, ListResult.NotReady)
        if (readOnly) return ListStep(s, emptyList(), ListResult.ReadOnly, row(ListRow.E0))
        if (s.hydration == Hydration.None) return ListStep(s, emptyList(), ListResult.NotReady, row(ListRow.E1))
        val key = s.key!!
        val edited = e.op.apply(s.list)
        if (edited == s.list) {
            return if (e.supersede && s.hydration == Hydration.ServerApplied) {
                withPush(s, s, emptyList(), ListEffect.Push(ListTicket(key), s.list), ListRow.E2b, ListResult.Unchanged)
            } else {
                ListStep(s, emptyList(), ListResult.Unchanged, row(ListRow.E2a))
            }
        }
        val next = s.copy(list = edited, revision = s.revision + 1)
        val local = listOf(ListEffect.Persist(key.id.slot, edited), ListEffect.StartRefreshes(key, edited))
        return if (s.hydration == Hydration.ServerApplied) {
            withPush(s, next, local, ListEffect.Push(ListTicket(key), edited), ListRow.E3, ListResult.Applied)
        } else {
            ListStep(next, local, ListResult.Applied, row(ListRow.E4))
        }
    }

    private fun dispatch(s: ListState, readOnly: Boolean, e: ListEvent.Dispatch): ListStep {
        val matched = when (e.kind) {
            DispatchKind.Migration -> R.migrationMatches(s, e.ticket)
            is DispatchKind.Ordinary -> R.keyMatches(s, e.ticket)
        }
        if (!matched) return stale(s, ListResult.Drop)
        if (R.isFenced(s)) return closed(s, ListRow.D3, ListResult.Drop)
        return when (val k = e.kind) {
            DispatchKind.Migration ->
                if (!readOnly) {
                    ListStep(s, emptyList(), ListResult.Send(s.list, s.revision), row(ListRow.D1))
                } else {
                    ListStep(s, emptyList(), ListResult.Drop, row(ListRow.D3))
                }
            is DispatchKind.Ordinary ->
                if (s.hydration == Hydration.ServerApplied && !readOnly) {
                    ListStep(s, emptyList(), ListResult.Send(k.snapshot, null), row(ListRow.D2))
                } else {
                    ListStep(s, emptyList(), ListResult.Drop, row(ListRow.D3))
                }
        }
    }

    private fun read(s: ListState): ListStep {
        val key = s.key
        return if (key == null || s.hydration == Hydration.None) {
            ListStep(s, emptyList(), ListResult.NotReady, row(ListRow.Q2))
        } else {
            ListStep(s, emptyList(), ListResult.ReadReady(s.list, key, s.revision), row(ListRow.Q1))
        }
    }

    private fun checkSettled(s: ListState, e: ListEvent.CheckSettled): ListStep {
        val key = s.key
        val ready = key != null && s.hydration != Hydration.None && key.generation == e.generation && s.revision == e.revision
        return if (ready) {
            ListStep(s, emptyList(), ListResult.Settle(SettledCheck.Ready), row(ListRow.C1))
        } else {
            ListStep(s, emptyList(), ListResult.Settle(SettledCheck.Changed), row(ListRow.C2))
        }
    }

    private fun fencePushes(s: ListState, slot: Int): ListStep =
        if (s.key?.id?.slot == slot) {
            ListStep(s.copy(fence = Fence(slot, pushOwed = s.fence?.pushOwed == true)), emptyList(), ListResult.Fenced(true), row(ListRow.F1))
        } else {
            ListStep(s, emptyList(), ListResult.Fenced(false), row(ListRow.F2))
        }

    private fun release(s: ListState, readOnly: Boolean, afterDelete: Boolean): ListStep {
        val opened = s.copy(fence = null)
        val key = s.key
        return if (!afterDelete && s.fence?.pushOwed == true && key != null &&
            s.hydration == Hydration.ServerApplied && !readOnly
        ) {
            ListStep(opened, listOf(ListEffect.Push(ListTicket(key), s.list)), null, row(ListRow.L1))
        } else {
            ListStep(opened, emptyList(), null, row(ListRow.L2))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// The decision, as data: one line per table row (and per step 3 / 5 / 5a outcome), each a guard
// written from the row's Event and Condition columns and a transition written from its Next state
// and Effects columns. Step 4 (drift) is the R1 line applied first.
// ---------------------------------------------------------------------------------------------

internal object AddonListTable {
    private val R = AddonListRules

    class Ctx(val s: ListState, val adm: ListAdmission?, val ev: ListEvent) {
        val admitted: ListAdmission.Admitted? get() = adm as? ListAdmission.Admitted
        val refused: Boolean get() = adm is ListAdmission.Refused
        val isAdm: Boolean get() = adm is ListAdmission.Admitted
        val readOnly: Boolean get() = admitted?.readOnly == true
        val cur: ListId get() = admitted!!.cur
        val h: Hydration get() = s.hydration
        val fenced: Boolean get() = R.isFenced(s)
    }

    class Line(val name: String, val applies: (Ctx) -> Boolean, val step: (Ctx) -> ListStep)

    private fun d(r: ListRow, withheld: Boolean = false) = ListDecision(false, ListOutcome.Row(r, withheld))
    private val refusedD = ListDecision(false, ListOutcome.Refused())
    private val staleD = ListDecision(false, ListOutcome.Stale)
    private val staleLog = listOf<ListEffect>(ListEffect.Log(AddonListRules.LOG_STALE))

    private inline fun <reified E : ListEvent> Ctx.evAs(): E? = ev as? E

    private fun pullOf(c: Ctx) = c.ev as? ListEvent.PullResult
    private fun migOf(c: Ctx) = c.ev as? ListEvent.MigrationDone
    private fun editOf(c: Ctx) = c.ev as? ListEvent.Edit
    private fun dispOf(c: Ctx) = c.ev as? ListEvent.Dispatch

    private fun pullMatched(c: Ctx) = pullOf(c)?.let { R.pullMatches(c.s, it.ticket) } == true
    private fun migMatched(c: Ctx) = migOf(c)?.let { R.migrationMatches(c.s, it.ticket) } == true
    private fun editMatched(c: Ctx) = editOf(c)?.let { R.keyMatches(c.s, it.ticket) } == true
    private fun dispMatched(c: Ctx) = dispOf(c)?.let {
        if (it.kind == DispatchKind.Migration) R.migrationMatches(c.s, it.ticket) else R.keyMatches(c.s, it.ticket)
    } == true
    private fun pdata(c: Ctx) = R.pullData(pullOf(c)!!.data)
    private fun editChanged(c: Ctx) = editOf(c)!!.op.apply(c.s.list) != c.s.list
    private fun mustPush(c: Ctx, next: ListState, before: List<ListEffect>, snapshot: List<AddonEntry>, r: ListRow, res: ListResult?) =
        if (c.fenced) {
            ListStep(next.copy(fence = next.fence?.copy(pushOwed = true)), before, res, d(r, true))
        } else {
            ListStep(next, before + ListEffect.Push(ListTicket(c.s.key!!), snapshot), res, d(r))
        }

    val resetLine = Line("R1", { it.ev == ListEvent.Reset }) { c ->
        ListStep(
            c.s.copy(
                key = null, generation = c.s.generation + 1, hydration = Hydration.None, list = emptyList(),
                revision = c.s.revision + 1, server = null, lastPull = null, owedInit = true, fence = null,
            ),
            listOf(ListEffect.DropPendingPushes(c.s.key), ListEffect.ClearBookAndHealth(c.s.generation), ListEffect.PostServe),
            null, d(ListRow.R1),
        )
    }

    val lines: List<Line> = listOf(
        resetLine,

        // fencePushes (no admission)
        Line("F1", { c -> c.evAs<ListEvent.FencePushes>()?.let { c.s.key?.id?.slot == it.slot } == true }) { c ->
            val slot = (c.ev as ListEvent.FencePushes).slot
            ListStep(c.s.copy(fence = Fence(slot, c.s.fence?.pushOwed == true)), emptyList(), ListResult.Fenced(true), d(ListRow.F1))
        },
        Line("F2", { c -> c.evAs<ListEvent.FencePushes>()?.let { c.s.key?.id?.slot != it.slot } == true }) { c ->
            ListStep(c.s, emptyList(), ListResult.Fenced(false), d(ListRow.F2))
        },

        // ---- step 3 refusal (step 8 outcome) ----
        Line("V1", { c -> c.refused && c.ev is ListEvent.Serve }) { c ->
            ListStep(c.s.copy(owedInit = c.s.owedInit || c.h == Hydration.None), emptyList(), null, d(ListRow.V1))
        },
        Line("S3.BeginPull", { c -> c.refused && c.ev == ListEvent.BeginPull }) { c -> ListStep(c.s, emptyList(), null, refusedD) },
        Line("S3.PullResult", { c -> c.refused && c.ev is ListEvent.PullResult }) { c ->
            ListStep(if (pullMatched(c)) c.s.copy(server = null) else c.s, emptyList(), null, refusedD)
        },
        Line("S3.MigrationDone.m3", { c -> c.refused && migMatched(c) }) { c ->
            ListStep(
                c.s.copy(hydration = Hydration.Local, lastPull = c.s.lastPull ?: PullOutcome.Failed),
                emptyList(), null, ListDecision(false, ListOutcome.Refused(m3 = true)),
            )
        },
        Line("S3.MigrationDone", { c -> c.refused && c.ev is ListEvent.MigrationDone && !migMatched(c) }) { c ->
            ListStep(c.s, emptyList(), null, refusedD)
        },
        Line("S3.Edit", { c -> c.refused && c.ev is ListEvent.Edit }) { c -> ListStep(c.s, emptyList(), ListResult.NotReady, refusedD) },
        Line("S3.Dispatch", { c -> c.refused && c.ev is ListEvent.Dispatch }) { c -> ListStep(c.s, emptyList(), ListResult.Drop, refusedD) },
        Line("S3.Read", { c -> c.refused && c.ev == ListEvent.Read }) { c -> ListStep(c.s, emptyList(), ListResult.IdentityChanged, refusedD) },
        Line("S3.Check", { c -> c.refused && c.ev is ListEvent.CheckSettled }) { c ->
            ListStep(c.s, emptyList(), ListResult.Settle(SettledCheck.IdentityChanged), refusedD)
        },
        Line("S3.Release", { c -> c.refused && c.ev is ListEvent.ReleaseFence }) { c ->
            ListStep(c.s.copy(fence = null), emptyList(), null, refusedD)
        },

        // ---- Serve ----
        Line("V2", { c -> c.isAdm && c.ev is ListEvent.Serve && c.h == Hydration.None }) { c ->
            val stored = (c.ev as ListEvent.Serve).stored
            val key = ListKey(c.cur, c.s.generation)
            val reserve = c.cur.account is AccountKey.Account
            val rev = c.s.revision + 1
            ListStep(
                c.s.copy(
                    key = key, list = stored, hydration = Hydration.Local, revision = rev, owedInit = false,
                    server = if (reserve) Reservation(c.s.nextId, rev) else c.s.server,
                    nextId = c.s.nextId + (if (reserve) 1 else 0),
                ),
                listOf(ListEffect.StartRefreshes(key, stored)) +
                    (if (reserve) listOf(ListEffect.FetchServer(ListTicket(key, c.s.nextId))) else emptyList()),
                null, d(ListRow.V2),
            )
        },
        Line("V3", { c -> c.isAdm && c.ev is ListEvent.Serve && c.h != Hydration.None }) { c ->
            ListStep(c.s.copy(owedInit = false), emptyList(), null, d(ListRow.V3))
        },

        // ---- BeginPull ----
        Line("S5a.BeginPull", { c -> c.isAdm && c.ev == ListEvent.BeginPull && c.fenced }) { c ->
            ListStep(c.s, emptyList(), null, ListDecision(false, ListOutcome.Closed(ListRow.B2)))
        },
        Line("B1", { c ->
            c.isAdm && c.ev == ListEvent.BeginPull && !c.fenced && c.s.key != null &&
                c.cur.account is AccountKey.Account && R.isReservable(c.h) && c.s.server == null
        }) { c ->
            ListStep(
                c.s.copy(server = Reservation(c.s.nextId, c.s.revision), nextId = c.s.nextId + 1),
                listOf(ListEffect.FetchServer(ListTicket(c.s.key!!, c.s.nextId))), null, d(ListRow.B1),
            )
        },
        Line("B2", { c ->
            c.isAdm && c.ev == ListEvent.BeginPull && !c.fenced && !(c.s.key != null &&
                c.cur.account is AccountKey.Account && R.isReservable(c.h) && c.s.server == null)
        }) { c -> ListStep(c.s, emptyList(), null, d(ListRow.B2)) },

        // ---- PullResult (every matched row clears the reservation) ----
        Line("S5.PullResult", { c -> c.isAdm && c.ev is ListEvent.PullResult && !pullMatched(c) }) { c ->
            ListStep(c.s, staleLog, null, staleD)
        },
        Line("S5a.PullResult", { c -> c.isAdm && pullMatched(c) && c.fenced }) { c ->
            ListStep(c.s.copy(server = null), emptyList(), null, ListDecision(false, ListOutcome.Closed(ListRow.P7)))
        },
        Line("P1", { c ->
            c.isAdm && pullMatched(c) && !c.fenced && pdata(c) is PullData.Rows &&
                (c.h == Hydration.Local || (c.h == Hydration.ServerApplied && c.s.server!!.revisionAtStart == c.s.revision))
        }) { c ->
            val e = (pdata(c) as PullData.Rows).list
            ListStep(
                c.s.copy(server = null, list = e, hydration = Hydration.ServerApplied, revision = c.s.revision + 1, lastPull = PullOutcome.Applied),
                listOf(ListEffect.Persist(c.s.key!!.id.slot, e), ListEffect.StartRefreshes(c.s.key, e)), null, d(ListRow.P1),
            )
        },
        Line("P2", { c ->
            c.isAdm && pullMatched(c) && !c.fenced && pdata(c) is PullData.Rows &&
                c.h == Hydration.ServerApplied && c.s.server!!.revisionAtStart != c.s.revision
        }) { c -> ListStep(c.s.copy(server = null), listOf(ListEffect.RetryPull), null, d(ListRow.P2)) },
        Line("P3", { c -> c.isAdm && pullMatched(c) && !c.fenced && pdata(c) == PullData.Empty && c.s.list.isEmpty() }) { c ->
            ListStep(c.s.copy(server = null, hydration = Hydration.ServerApplied, lastPull = PullOutcome.Empty), emptyList(), null, d(ListRow.P3))
        },
        Line("P4", { c ->
            c.isAdm && pullMatched(c) && !c.fenced && pdata(c) == PullData.Empty && c.s.list.isNotEmpty() && c.h == Hydration.Local &&
                !c.readOnly
        }) { c ->
            ListStep(
                c.s.copy(server = null, hydration = Hydration.Migrating(c.s.nextId), nextId = c.s.nextId + 1),
                listOf(ListEffect.MigrationPush(ListTicket(c.s.key!!, c.s.nextId))), null, d(ListRow.P4),
            )
        },
        Line("P5", { c ->
            c.isAdm && pullMatched(c) && !c.fenced && pdata(c) == PullData.Empty && c.s.list.isNotEmpty() &&
                (c.h == Hydration.ServerApplied || (c.h == Hydration.Local && c.readOnly))
        }) { c -> ListStep(c.s.copy(server = null, lastPull = PullOutcome.Empty), emptyList(), null, d(ListRow.P5)) },
        Line("P6", { c -> c.isAdm && pullMatched(c) && !c.fenced && pdata(c) == PullData.Failed }) { c ->
            ListStep(c.s.copy(server = null, lastPull = c.s.lastPull ?: PullOutcome.Failed), emptyList(), null, d(ListRow.P6))
        },
        Line("P7", { c -> c.isAdm && pullMatched(c) && !c.fenced && pdata(c) == PullData.Cancelled }) { c ->
            ListStep(c.s.copy(server = null), emptyList(), null, d(ListRow.P7))
        },

        // ---- MigrationDone ----
        Line("S5.MigrationDone", { c -> c.isAdm && c.ev is ListEvent.MigrationDone && !migMatched(c) }) { c ->
            ListStep(c.s, staleLog, null, staleD)
        },
        Line("M1", { c -> c.isAdm && migMatched(c) && (migOf(c)!!.outcome as? MigrationOutcome.Ok)?.revisionSent == c.s.revision }) { c ->
            ListStep(c.s.copy(hydration = Hydration.ServerApplied, lastPull = PullOutcome.Empty), emptyList(), null, d(ListRow.M1))
        },
        Line("M2", { c ->
            c.isAdm && migMatched(c) && (migOf(c)!!.outcome as? MigrationOutcome.Ok)?.let { it.revisionSent != c.s.revision } == true
        }) { c ->
            mustPush(c, c.s.copy(hydration = Hydration.ServerApplied, lastPull = PullOutcome.Empty), emptyList(), c.s.list, ListRow.M2, null)
        },
        Line("M3", { c -> c.isAdm && migMatched(c) && migOf(c)!!.outcome !is MigrationOutcome.Ok }) { c ->
            ListStep(
                c.s.copy(hydration = Hydration.Local, lastPull = c.s.lastPull ?: PullOutcome.Failed),
                listOf(ListEffect.Log(AddonListRules.LOG_MIGRATION_FAILED)), null, d(ListRow.M3),
            )
        },

        // ---- Edit ----
        Line("S5.Edit", { c -> c.isAdm && c.ev is ListEvent.Edit && !editMatched(c) }) { c ->
            ListStep(c.s, staleLog, ListResult.NotReady, staleD)
        },
        Line("E0", { c -> c.isAdm && editMatched(c) && c.readOnly }) { c -> ListStep(c.s, emptyList(), ListResult.ReadOnly, d(ListRow.E0)) },
        Line("E1", { c -> c.isAdm && editMatched(c) && !c.readOnly && c.h == Hydration.None }) { c ->
            ListStep(c.s, emptyList(), ListResult.NotReady, d(ListRow.E1))
        },
        Line("E2a", { c ->
            c.isAdm && editMatched(c) && !c.readOnly && c.h != Hydration.None && !editChanged(c) &&
                !(editOf(c)!!.supersede && c.h == Hydration.ServerApplied)
        }) { c -> ListStep(c.s, emptyList(), ListResult.Unchanged, d(ListRow.E2a)) },
        Line("E2b", { c ->
            c.isAdm && editMatched(c) && !c.readOnly && !editChanged(c) && editOf(c)!!.supersede && c.h == Hydration.ServerApplied
        }) { c -> mustPush(c, c.s, emptyList(), c.s.list, ListRow.E2b, ListResult.Unchanged) },
        Line("E3", { c -> c.isAdm && editMatched(c) && !c.readOnly && editChanged(c) && c.h == Hydration.ServerApplied }) { c ->
            val e = editOf(c)!!.op.apply(c.s.list)
            mustPush(
                c, c.s.copy(list = e, revision = c.s.revision + 1),
                listOf(ListEffect.Persist(c.s.key!!.id.slot, e), ListEffect.StartRefreshes(c.s.key, e)),
                e, ListRow.E3, ListResult.Applied,
            )
        },
        Line("E4", { c ->
            c.isAdm && editMatched(c) && !c.readOnly && editChanged(c) && (c.h == Hydration.Local || c.h is Hydration.Migrating)
        }) { c ->
            val e = editOf(c)!!.op.apply(c.s.list)
            ListStep(
                c.s.copy(list = e, revision = c.s.revision + 1),
                listOf(ListEffect.Persist(c.s.key!!.id.slot, e), ListEffect.StartRefreshes(c.s.key, e)),
                ListResult.Applied, d(ListRow.E4),
            )
        },

        // ---- Dispatch ----
        Line("S5.Dispatch", { c -> c.isAdm && c.ev is ListEvent.Dispatch && !dispMatched(c) }) { c ->
            ListStep(c.s, staleLog, ListResult.Drop, staleD)
        },
        Line("S5a.Dispatch", { c -> c.isAdm && dispMatched(c) && c.fenced }) { c ->
            ListStep(c.s, emptyList(), ListResult.Drop, ListDecision(false, ListOutcome.Closed(ListRow.D3)))
        },
        Line("D1", { c -> c.isAdm && dispMatched(c) && !c.fenced && dispOf(c)!!.kind == DispatchKind.Migration && !c.readOnly }) { c ->
            ListStep(c.s, emptyList(), ListResult.Send(c.s.list, c.s.revision), d(ListRow.D1))
        },
        Line("D2", { c ->
            c.isAdm && dispMatched(c) && !c.fenced && dispOf(c)!!.kind is DispatchKind.Ordinary &&
                c.h == Hydration.ServerApplied && !c.readOnly
        }) { c -> ListStep(c.s, emptyList(), ListResult.Send((dispOf(c)!!.kind as DispatchKind.Ordinary).snapshot, null), d(ListRow.D2)) },
        Line("D3", { c ->
            c.isAdm && dispMatched(c) && !c.fenced && (
                (dispOf(c)!!.kind is DispatchKind.Ordinary && !(c.h == Hydration.ServerApplied && !c.readOnly)) ||
                    (dispOf(c)!!.kind == DispatchKind.Migration && c.readOnly)
                )
        }) { c -> ListStep(c.s, emptyList(), ListResult.Drop, d(ListRow.D3)) },

        // ---- reads, the settle check, release ----
        Line("Q1", { c -> c.isAdm && c.ev == ListEvent.Read && c.s.key != null && c.h != Hydration.None }) { c ->
            ListStep(c.s, emptyList(), ListResult.ReadReady(c.s.list, c.s.key!!, c.s.revision), d(ListRow.Q1))
        },
        Line("Q2", { c -> c.isAdm && c.ev == ListEvent.Read && (c.s.key == null || c.h == Hydration.None) }) { c ->
            ListStep(c.s, emptyList(), ListResult.NotReady, d(ListRow.Q2))
        },
        Line("C1", { c ->
            c.isAdm && c.evAs<ListEvent.CheckSettled>()?.let {
                c.s.key != null && c.h != Hydration.None && c.s.key.generation == it.generation && c.s.revision == it.revision
            } == true
        }) { c -> ListStep(c.s, emptyList(), ListResult.Settle(SettledCheck.Ready), d(ListRow.C1)) },
        Line("C2", { c ->
            c.isAdm && c.evAs<ListEvent.CheckSettled>()?.let {
                !(c.s.key != null && c.h != Hydration.None && c.s.key.generation == it.generation && c.s.revision == it.revision)
            } == true
        }) { c -> ListStep(c.s, emptyList(), ListResult.Settle(SettledCheck.Changed), d(ListRow.C2)) },
        Line("L1", { c ->
            c.isAdm && c.evAs<ListEvent.ReleaseFence>()?.let {
                !it.afterDelete && c.s.fence?.pushOwed == true && c.s.key != null && c.h == Hydration.ServerApplied && !c.readOnly
            } == true
        }) { c -> ListStep(c.s.copy(fence = null), listOf(ListEffect.Push(ListTicket(c.s.key!!), c.s.list)), null, d(ListRow.L1)) },
        Line("L2", { c ->
            c.isAdm && c.evAs<ListEvent.ReleaseFence>()?.let {
                !(!it.afterDelete && c.s.fence?.pushOwed == true && c.s.key != null && c.h == Hydration.ServerApplied && !c.readOnly)
            } == true
        }) { c -> ListStep(c.s.copy(fence = null), emptyList(), null, d(ListRow.L2)) },
    )

    /** Every line whose guard holds, against the post-drift state (step 4 applied first). */
    fun matching(state: ListState, admission: ListAdmission?, event: ListEvent): Pair<Ctx, List<Line>> {
        val noAdmission = event == ListEvent.Reset || event is ListEvent.FencePushes
        val adm = if (noAdmission) null else admission
        val a = adm as? ListAdmission.Admitted
        val drifted = a != null && R.drifts(state, a.cur)
        val s = if (drifted) resetLine.step(Ctx(state, null, ListEvent.Reset)).state else state
        val ctx = Ctx(s, adm, event)
        return ctx to lines.filter { it.applies(ctx) }
    }

    /** The table's step; requires exactly one line. */
    fun step(state: ListState, admission: ListAdmission?, event: ListEvent): ListStep {
        val noAdmission = event == ListEvent.Reset || event is ListEvent.FencePushes
        val a = (if (noAdmission) null else admission) as? ListAdmission.Admitted
        val drifted = a != null && R.drifts(state, a.cur)
        val (ctx, found) = matching(state, admission, event)
        check(found.size == 1) { "expected exactly one line for $event, found ${found.map { it.name }}" }
        val body = found.single().step(ctx)
        if (!drifted) return body
        val reset = resetLine.step(Ctx(state, null, ListEvent.Reset))
        return body.copy(effects = reset.effects + body.effects, decision = body.decision.copy(drifted = true))
    }
}
