package com.nuvio.app.features.addons

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.PushCapture
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.build.AppBuildConfig
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.FollowUp
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityState
import com.nuvio.app.core.identity.IdentityThreadDepth
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.identity.IdentityWork
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/*
 * Rule H: the one owner of the add-on list (fork-only, scope identity W3a).
 *
 * Design: docs/batch-scope-identity-spec.md 9.2.3 (entry order, gate table, debt rule, effects
 * after the locks, main-thread rule), 9.2.5 (wiring), 9.2.6 (reads), 9.2.7 (fence). The decision
 * is [AddonListModel.reduce] (pure); this class runs the entry order around it:
 *
 *   1. [IdentityLocks.assertCommitNotHeld] (DEBUG), `nowToken = currentToken()`, before any lock;
 *   2. `profileLock`;
 *   3. the gate function of the table (`IdentityGate.commit` / `commitWithFollowUp`, never
 *      `check`) with the admission token; steps 4–7 run INSIDE its block;
 *   4. `cur` from the admitted token's account and the profile context; drift → R1 (the model);
 *   5./5a./6. the model;
 *   7. in the block: the V2 storage read, `Persist`, the owner snapshot, then under the book's lock
 *      the detach (or the R1 clear) and the composition; a push is the follow-up the factory
 *      returns to `commitWithFollowUp`;
 *   8. refused: the model's refusal outcome under `profileLock` only (no read, reset or launch);
 *      for Serve, the debt rule (`retryPosted` / `retryEpoch`);
 *   9. after `profileLock`: launches (fetch, refresh starts, posted Serves, job cancels).
 *
 * Lock line (5.11): auth lane → profileLock → commit → refreshJobsLock (the book) → pushJobsLock
 * → registry. Nothing here suspends under a lock; every entry is non-suspend.
 */

/** What a stream search or the settle wait reads (9.2.6). [revision] is the list's content revision. */
internal sealed interface AddonRead {
    data class Ready(val addons: List<ManagedAddon>, val key: ListKey, val revision: Long) : AddonRead
    data object NotReady : AddonRead
    data object IdentityChanged : AddonRead
}

/** An operation's start: the token (captured before any lock) and the model's ticket (null = no key yet). */
internal data class OwnerTicket(val token: IdentityToken?, val list: ListTicket?)

/** The delete fence handle (9.2.7): returned by [AddonListOwner.fencePushes] when the slot was the owner's. */
internal data class AddonPushFence(val slot: Int, val generation: Long)

/**
 * Review r1 #1: whose list a slot's stored add-ons are. Profile slots are reused (a deleted profile's
 * number goes to the next one created), so a stored list is stamped with the profile row id that
 * wrote it. [rowId] is the reader's row, null when there is none to check (composeApp, P20d; a
 * sharing secondary reading the primary's slot). Pure.
 */
internal object AddonSlotStamp {
    enum class Read {
        /** The reader's own list (or nothing to check): use it. */
        Own,
        /** Written before the stamp existed: the current row takes it, and stamps it. */
        Adopt,
        /** Another row's list (a deleted profile's, or a replaced row): reads as empty. */
        Foreign,
    }

    fun read(stamp: String?, rowId: String?): Read = when {
        rowId == null -> Read.Own
        stamp == null -> Read.Adopt
        stamp == rowId -> Read.Own
        else -> Read.Foreign
    }

    /** The row a section's storage access is stamped with: none while read-only (the slot is the primary's). */
    fun rowFor(cur: ListId, readOnly: Boolean): String? = if (readOnly) null else cur.rowId
}

/** Everything the owner reaches outside itself; real in [AddonRepository], fakes in the wiring tests. */
internal interface AddonOwnerPorts {
    /** `Dispatchers.Default`, never Unconfined: a started job never runs inline under `profileLock`. */
    val scope: CoroutineScope
    fun currentToken(): IdentityToken? = IdentityGate.currentToken()
    fun gateState(): IdentityState = IdentityGate.state.value
    fun context(): AddonProfileContext
    /**
     * The stored list of [slot] (dedupe and enabled flags applied), read as [AddonSlotStamp.read]
     * says for [rowId] (an unstamped list is stamped with it). Called inside the section (V2).
     */
    fun loadStored(slot: Int, rowId: String?): List<AddonEntry>
    /** Writes [slot]'s list; a non-null [rowId] stamps it (null leaves the stamp as it is). */
    fun persist(slot: Int, list: List<AddonEntry>, rowId: String?)
    /** Review r1 #1: removes [slot]'s stored list and stamp (a deleted profile's slot). */
    fun eraseStored(slot: Int)
    /** The server's rows for [slot]; a failure is [PullData.Failed]; cancellation propagates. */
    suspend fun fetch(slot: Int): PullData
    suspend fun capture(token: IdentityToken): PushCapture?
    suspend fun post(capture: PushCapture, slot: Int, items: List<AddonPushItem>): PushOutcome
    /** Starts a (non-forced) refresh of [url]; the refresh code checks membership itself. */
    fun startRefresh(url: String)
}

internal class AddonListOwner(
    private val ports: AddonOwnerPorts,
    val book: AddonRefreshBook,
    private val ui: MutableStateFlow<AddonsUiState>,
) {
    private val log = Logger.withTag("AddonOwner")

    private val profileLock = SynchronizedObject()

    // ---- under profileLock ----
    private var state: ListState = ListState.Initial
    private var retryPosted = false
    private var retryEpoch: IdentityEpoch? = null
    /**
     * Review r1 #4: the completion handle of the reserved pull (`state.server`), created in the
     * section that reserves it and completed when its fetch job ends (after its PullResult) or its
     * launch is refused. A BeginPull that meets the reservation returns this handle.
     */
    private var pullHandle: PullHandle? = null
    private class PullHandle(val reservation: Long, val done: CompletableJob)

    /** The owner's published view, read by the refresh code and the composition (9.2.5). */
    @Volatile
    var snapshot: OwnerSnapshot = OwnerSnapshot.Initial
        private set

    // ---- under pushJobsLock ----
    private val pushJobsLock = SynchronizedObject()
    private class PushEntry(val seq: Long, val job: Job?)
    private val pushJobs = mutableMapOf<Int, PushEntry>()
    private var pushSeq = 0L
    private class MigrationEntry(val slot: Int, val job: Job?)
    private var migration: MigrationEntry? = null

    private val _initialized = MutableStateFlow(false)
    val initializedState: StateFlow<Boolean> = _initialized.asStateFlow()
    private val _serverPullSettled = MutableStateFlow(false)
    val serverPullSettled: StateFlow<Boolean> = _serverPullSettled.asStateFlow()

    /** Bumped on every composition (owner or refresh side); the settle wait re-reads on each. */
    private val _publications = MutableStateFlow(0L)
    val publications: StateFlow<Long> = _publications.asStateFlow()

    /** Tests: sections that took over 8 ms (the wiring suite asserts it stays 0). */
    @Volatile
    var slowSections: Int = 0
        private set

    /** Tests: every Serve the debt rule posted. */
    @Volatile
    var retriesPosted: Int = 0
        private set

    // -----------------------------------------------------------------------------------------
    // Entries
    // -----------------------------------------------------------------------------------------

    /** Collects `IdentityGate.state` on the owner's scope: every Open emission serves the debt. */
    fun start(): Job = ports.scope.launch {
        IdentityGate.state.filter { it.phase is IdentityPhase.Open }.collect { serve() }
    }

    /** `Serve` (initialize, a gate emission, the router hook, a posted retry, a reset's post). */
    fun serve() = serveInternal(fromRetry = false)

    private fun serveInternal(fromRetry: Boolean) {
        if (fromRetry) synchronized(profileLock) { retryPosted = false }
        gated(
            name = "Serve",
            token = null,
            useNowToken = true,
            kind = CommitKind.Publish,
            site = "addonServe",
            followUp = false,
            refusedEvent = ListEvent.Serve(emptyList()),
            onRefused = { fx -> serveDebt(fromRetry, fx) },
        ) { cur, readOnly, s ->
            // V2's local read, inside the section, only when V2 can apply (None, or a drift reset).
            val stored = if (s.hydration == Hydration.None || AddonListRules.drifts(s, cur)) {
                ports.loadStored(cur.slot, AddonSlotStamp.rowFor(cur, readOnly))
            } else {
                emptyList()
            }
            ListEvent.Serve(stored)
        }
    }

    /** The debt rule (9.2.3): one retry per epoch, handed off through [retryPosted] / [retryEpoch]. Under profileLock. */
    private fun serveDebt(fromRetry: Boolean, fx: Deferred) {
        val gate = ports.gateState()
        if (gate.phase !is IdentityPhase.Open) return
        val post = !retryPosted && (!fromRetry || gate.epoch != retryEpoch)
        if (!post) return
        retryPosted = true
        retryEpoch = gate.epoch
        retriesPosted++
        fx.launches += { ports.scope.launch { serveInternal(fromRetry = true) } }
    }

    /**
     * `BeginPull` (SyncManager's pulls). Returns the completion of the pull it reserved, or (review
     * r1 #4) of the pull already reserved (the bootstrap's V2, or an earlier BeginPull), so a caller
     * that joins it waits for that fetch and its PullResult. Null when no pull is reserved.
     */
    fun beginPull(requestedSlot: Int? = null): Job? {
        var differs = false
        var existing: Job? = null
        val ran = gated(
            name = "BeginPull", token = null, useNowToken = true, kind = CommitKind.Start, site = "addonBeginPull",
            followUp = false, refusedEvent = ListEvent.BeginPull,
        ) { cur, _, s ->
            differs = requestedSlot != null && requestedSlot != cur.slot
            existing = pullHandle?.takeIf { it.reservation == s.server?.id }?.done
            ListEvent.BeginPull
        }
        if (differs) log.i { "[AddonOwner] pull requested for another slot; pulling the owner's slot" }
        ran.deferred.fetchJob?.let { return it }
        val outcome = ran.step.decision
        return if (!outcome.drifted && (outcome.outcome as? ListOutcome.Row)?.row == ListRow.B2) existing else null
    }

    /** `Reset` (fan-out, wipe, account hook): no admission, `profileLock` only. */
    fun reset() {
        IdentityLocks.assertCommitNotHeld()
        val mark = TimeSource.Monotonic.markNow()
        val fx = Deferred()
        synchronized(profileLock) {
            enterSection()
            try {
                val step = AddonListModel.reduce(state, null, ListEvent.Reset)
                applyStep(step, null, fx, seeds = emptyMap(), stampRow = null)
            } finally {
                exitSection()
            }
        }
        slowCheck(mark, "Reset")
        execute(fx)
    }

    /** A ticket for an operation that suspends before its edit (an install's manifest fetch). */
    fun ticket(): OwnerTicket {
        val token = ports.currentToken()
        val key = synchronized(profileLock) { state.key }
        return OwnerTicket(token, key?.let { ListTicket(it) })
    }

    /**
     * `Edit` with a ticket taken now (a synchronous edit). [seeds]: manifests written to the book in
     * the edit's own section when it applies (an install's fetched manifest).
     */
    fun edit(op: ListOp, supersede: Boolean = false, seeds: Map<String, AddonManifest> = emptyMap()): ListResult =
        editWith(null, op, supersede, seeds)

    /** `Edit` with a ticket captured earlier ([ticket]). */
    fun edit(ticket: OwnerTicket, op: ListOp, supersede: Boolean = false, seeds: Map<String, AddonManifest> = emptyMap()): ListResult {
        if (ticket.list == null) {
            log.i { AddonListRules.LOG_STALE }
            return ListResult.NotReady
        }
        return editWith(ticket, op, supersede, seeds)
    }

    private fun editWith(ticket: OwnerTicket?, op: ListOp, supersede: Boolean, seeds: Map<String, AddonManifest>): ListResult {
        val ran = gated(
            name = "Edit", token = ticket?.token, useNowToken = ticket == null, kind = CommitKind.LocalWrite, site = "addonEdit",
            followUp = true, refusedEvent = ListEvent.Edit(ListTicket(ListKey(PLACEHOLDER_ID, -1)), op, supersede), seeds = seeds,
        ) { _, _, s ->
            // A ticket taken now names the key as it is at the start of this section; a drift then
            // resets the state and the edit is stale (step 5).
            val listTicket = ticket?.list ?: s.key?.let { ListTicket(it) } ?: ListTicket(ListKey(PLACEHOLDER_ID, -1))
            ListEvent.Edit(listTicket, op, supersede)
        }
        return ran.step.result ?: ListResult.NotReady
    }

    /** `read(token)` (9.2.6): one admission, nothing written unless a drift resets. */
    fun read(token: IdentityToken? = ports.currentToken()): AddonRead {
        val ran = gated(
            name = "Read", token = token, useNowToken = false, kind = CommitKind.Publish, site = "addonRead",
            followUp = false, refusedEvent = ListEvent.Read,
        ) { _, _, _ -> ListEvent.Read }
        return when (val r = ran.step.result) {
            is ListResult.ReadReady -> AddonRead.Ready(ran.composed ?: emptyList(), r.key, r.revision)
            ListResult.IdentityChanged -> AddonRead.IdentityChanged
            else -> AddonRead.NotReady
        }
    }

    /** `checkSettled` (9.2.6): Ready only for the same generation and content revision, under [token]. */
    fun checkSettled(token: IdentityToken?, generation: Long, revision: Long): SettledCheck {
        val ran = gated(
            name = "CheckSettled", token = token, useNowToken = false, kind = CommitKind.Publish, site = "addonCheckSettled",
            followUp = false, refusedEvent = ListEvent.CheckSettled(generation, revision),
        ) { _, _, _ -> ListEvent.CheckSettled(generation, revision) }
        return (ran.step.result as? ListResult.Settle)?.check ?: SettledCheck.Changed
    }

    /** Derived (9.2.5): guests and signed-out sessions seed at once; an account after its first settled pull. */
    fun seedingAllowed(): Boolean = synchronized(profileLock) {
        val account = state.key?.id?.account ?: ports.gateState().scope.account
        AddonListRules.seedingAllowed(state, account)
    }

    /**
     * Review r1 #1: after a successful profile delete, inside its fence (before `release`), erase
     * [slot]'s stored list and stamp in one `profileLock` section, so no Persist interleaves and a
     * profile created later in the slot starts from nothing. The owner's in-memory list is left to
     * the delete's own transition (its Reset); an edit made before that persists under the deleted
     * row's stamp, which the next row reads as empty.
     */
    fun eraseStored(slot: Int) {
        IdentityLocks.assertCommitNotHeld()
        synchronized(profileLock) {
            enterSection()
            try {
                ports.eraseStored(slot)
            } finally {
                exitSection()
            }
        }
        log.i { "[AddonOwner] stored list erased slot=$slot" }
    }

    /**
     * 9.2.7 step 1: in ONE `profileLock` section, close push admission for [slot] when it is the
     * owner's slot and collect that slot's registered push jobs; then, outside every lock, cancel
     * and join them, bounded by 2 s. Null when the slot is not the owner's (nothing touched).
     */
    suspend fun fencePushes(slot: Int): AddonPushFence? {
        IdentityLocks.assertCommitNotHeld()
        var fence: AddonPushFence? = null
        val collected = mutableListOf<Job>()
        synchronized(profileLock) {
            enterSection()
            try {
                val step = AddonListModel.reduce(state, null, ListEvent.FencePushes(slot))
                state = step.state
                if ((step.result as? ListResult.Fenced)?.set == true) {
                    fence = AddonPushFence(slot, state.generation)
                    synchronized(pushJobsLock) {
                        pushJobs[slot]?.job?.let(collected::add)
                        migration?.takeIf { it.slot == slot }?.job?.let(collected::add)
                    }
                }
            } finally {
                exitSection()
            }
        }
        if (fence == null) return null
        assertNoOwnerLocks()
        log.i { "[AddonOwner] fence slot=$slot jobs=${collected.size}" }
        collected.forEach { it.cancel() }
        val joined = withTimeoutOrNull(FENCE_JOIN_MS) { collected.joinAll() }
        if (joined == null) log.w { "[AddonOwner] fence join timed out slot=$slot; delete proceeds" }
        return fence
    }

    /**
     * 9.2.7: reopen push admission. After a failed delete ([afterDelete] false), one ordinary push
     * of the current list when a push was withheld meanwhile (L1), with a fresh token.
     */
    fun release(fence: AddonPushFence, afterDelete: Boolean = false) {
        gated(
            name = "ReleaseFence", token = null, useNowToken = true, kind = CommitKind.LocalWrite, site = "addonReleaseFence",
            followUp = true, refusedEvent = ListEvent.ReleaseFence(afterDelete),
        ) { _, _, _ -> ListEvent.ReleaseFence(afterDelete) }
        log.i { "[AddonOwner] fence released slot=${fence.slot} afterDelete=$afterDelete" }
    }

    // ---- completions (internal: the follow-ups and the wiring tests) ----

    fun pullResult(ticket: OwnerTicket, data: PullData) {
        val list = ticket.list ?: return
        gated(
            name = "PullResult", token = ticket.token, useNowToken = false, kind = CommitKind.Publish, site = "addonPullResult",
            followUp = true, refusedEvent = ListEvent.PullResult(list, data),
        ) { _, _, _ -> ListEvent.PullResult(list, data) }
    }

    fun migrationDone(ticket: OwnerTicket, outcome: MigrationOutcome) {
        val list = ticket.list ?: return
        gated(
            name = "MigrationDone", token = ticket.token, useNowToken = false, kind = CommitKind.Publish, site = "addonMigrationDone",
            followUp = true, refusedEvent = ListEvent.MigrationDone(list, outcome),
        ) { _, _, _ -> ListEvent.MigrationDone(list, outcome) }
    }

    fun dispatch(ticket: OwnerTicket, kind: DispatchKind): ListResult {
        val list = ticket.list ?: return ListResult.Drop
        val ran = gated(
            name = "Dispatch", token = ticket.token, useNowToken = false, kind = CommitKind.RemoteSend, site = "addonDispatch",
            followUp = false, refusedEvent = ListEvent.Dispatch(list, kind),
        ) { _, _, _ -> ListEvent.Dispatch(list, kind) }
        return ran.step.result ?: ListResult.Drop
    }

    /** Tests only. */
    internal fun stateForTest(): ListState = synchronized(profileLock) { state }

    // -----------------------------------------------------------------------------------------
    // The entry order
    // -----------------------------------------------------------------------------------------

    /** Work for step 9, collected inside the section and run after `profileLock`. */
    private class Deferred {
        val launches = mutableListOf<() -> Unit>()
        val cancels = mutableListOf<Job>()
        val logs = mutableListOf<String>()
        var fetchJob: Job? = null
    }

    private class Ran(val step: ListStep, val deferred: Deferred, val composed: List<ManagedAddon>?)

    /**
     * Steps 1–9 for one gated event. [token] is the admission token; [useNowToken] takes the token
     * captured in step 1 instead. [makeEvent] runs inside the block with `cur`, `readOnly` and the
     * state before the reduce.
     */
    private fun gated(
        name: String,
        token: IdentityToken?,
        useNowToken: Boolean,
        kind: CommitKind,
        site: String,
        followUp: Boolean,
        refusedEvent: ListEvent,
        seeds: Map<String, AddonManifest> = emptyMap(),
        onRefused: (Deferred) -> Unit = {},
        makeEvent: (ListId, Boolean, ListState) -> ListEvent,
    ): Ran {
        // Step 1.
        IdentityLocks.assertCommitNotHeld()
        val nowToken = if (useNowToken) ports.currentToken() else null
        val admission = if (useNowToken) nowToken else token
        val mark = TimeSource.Monotonic.markNow()
        val fx = Deferred()
        var composed: List<ManagedAddon>? = null
        val step: ListStep = synchronized(profileLock) { // Step 2.
            enterSection()
            try {
                // Steps 4–7, inside the gate's block.
                val block: () -> ListStep = {
                    val admitted = admission!! // a null token is refused before the block runs
                    val ctx = ports.context()
                    val cur = ListId(admitted.scope.account, effectiveSlot(ctx), ctx.activeProfileRowId)
                    val readOnly = readOnly(ctx)
                    val event = makeEvent(cur, readOnly, state)
                    val reduced = AddonListModel.reduce(state, ListAdmission.Admitted(cur, readOnly), event)
                    composed = applyStep(reduced, admitted, fx, seeds, AddonSlotStamp.rowFor(cur, readOnly))
                    reduced
                }
                // Step 3.
                val result: CommitResult<ListStep> = if (followUp) {
                    IdentityGate.commitWithFollowUp(admission, kind, site, block) { reduced -> followUpFor(reduced, admission!!, fx) }
                } else {
                    IdentityGate.commit(admission, kind, site, block)
                }
                when (result) {
                    is CommitResult.Committed -> result.value
                    is CommitResult.Rejected -> {
                        // Step 8: only the refusal outcome; nothing read, reset or launched.
                        val refused = AddonListModel.reduce(state, ListAdmission.Refused, refusedEvent)
                        state = refused.state
                        if (refusedEvent is ListEvent.Serve) onRefused(fx)
                        refused
                    }
                }
            } finally {
                exitSection()
            }
        }
        slowCheck(mark, name)
        execute(fx) // Step 9.
        return Ran(step, fx, composed)
    }

    /**
     * Step 7 (inside the section): the state, the in-block effects, the snapshot, the book and the
     * composition. Returns the composed list for a ready read. [token] is null for Reset. [stampRow]:
     * the row a Persist stamps (review r1 #1; null for Reset, composeApp and read-only).
     */
    private fun applyStep(
        step: ListStep,
        token: IdentityToken?,
        fx: Deferred,
        seeds: Map<String, AddonManifest>,
        stampRow: String?,
    ): List<ManagedAddon>? {
        val before = state
        state = step.state
        var clear = false
        for (effect in step.effects) {
            when (effect) {
                is ListEffect.Persist -> ports.persist(effect.slot, effect.list, stampRow)
                is ListEffect.StartRefreshes -> fx.launches += { startRefreshes(effect.key, effect.list) }
                is ListEffect.FetchServer -> {
                    val ticket = OwnerTicket(token, effect.ticket)
                    val done = Job()
                    effect.ticket.reservation?.let { pullHandle = PullHandle(it, done) }
                    fx.fetchJob = done
                    fx.launches += {
                        val job = launchFetch(ticket)
                        if (job == null) done.complete() else job.invokeOnCompletion { done.complete() }
                    }
                }
                // Registered by the follow-up factory (commitWithFollowUp), in this same section.
                is ListEffect.MigrationPush, is ListEffect.Push -> Unit
                ListEffect.RetryPull -> fx.launches += { ports.scope.launch { beginPull() } }
                ListEffect.PostServe -> fx.launches += { ports.scope.launch { serve() } }
                is ListEffect.DropPendingPushes -> fx.cancels += takeAllPushJobs()
                is ListEffect.ClearBookAndHealth -> clear = true
                is ListEffect.Log -> fx.logs += effect.text
            }
        }
        val applied = (step.decision.outcome as? ListOutcome.Row)?.row.let { it == ListRow.E3 || it == ListRow.E4 }
        val seedNow = if (applied) seeds else emptyMap()
        val changed = step.state != before || clear || seedNow.isNotEmpty()
        val readReady = step.result as? ListResult.ReadReady
        if (!changed && readReady == null) return null
        val snap = OwnerSnapshot(state.generation, state.key, state.list, AddonListRules.isInitialized(state))
        snapshot = snap
        var composedList: List<ManagedAddon>? = null
        synchronized(book.lock) {
            if (changed) {
                if (clear) {
                    fx.cancels += book.clearLocked()
                    AddonHealthTracker.clear()
                } else {
                    val listed = snap.list.mapTo(HashSet()) { it.manifestUrl }
                    if (before.generation == snap.generation) {
                        before.list.forEach { if (it.manifestUrl !in listed) AddonHealthTracker.forget(it.manifestUrl) }
                    }
                    seedNow.forEach { (url, manifest) ->
                        if (url in listed) book.seedLocked(url, snap.generation, manifest)?.let(fx.cancels::add)
                    }
                    fx.cancels += book.detachLocked(snap.generation, listed)
                }
                publishLocked()
            }
            if (readReady != null) composedList = AddonComposition.compose(snap, book.entriesLocked()).addons
        }
        if (changed) {
            _initialized.value = snap.initialized
            _serverPullSettled.value = AddonListRules.serverPullSettled(state)
        }
        return composedList
    }

    /** Under the book's lock: the composition of the current snapshot and the book. */
    fun recomposeLocked() = publishLocked()

    private fun publishLocked() {
        ui.value = AddonComposition.compose(snapshot, book.entriesLocked())
        _publications.update { it + 1 }
    }

    /** Under commit (the factory of `commitWithFollowUp`): the Push or MigrationPush of the row, registered here. */
    private fun followUpFor(step: ListStep, token: IdentityToken, fx: Deferred): FollowUp? {
        var migrationPush: ListEffect.MigrationPush? = null
        var push: ListEffect.Push? = null
        for (effect in step.effects) {
            if (effect is ListEffect.MigrationPush) migrationPush = effect
            if (effect is ListEffect.Push) push = effect
        }
        if (migrationPush != null) {
            val listTicket: ListTicket = migrationPush.ticket
            val slot: Int = listTicket.key.id.slot
            synchronized(pushJobsLock) { migration = MigrationEntry(slot, null) }
            val ticket = OwnerTicket(token, listTicket)
            return FollowUp("addonMigrationPush", ports.scope) { runMigration(ticket, slot) }
        }
        if (push != null) {
            val listTicket: ListTicket = push.ticket
            val snapshotList: List<AddonEntry> = push.snapshot
            val slot: Int = listTicket.key.id.slot
            var replaced: Job? = null
            var seq = 0L
            synchronized(pushJobsLock) {
                pushSeq += 1
                seq = pushSeq
                replaced = pushJobs.put(slot, PushEntry(seq, null))?.job // g4: replaces the pending one
            }
            replaced?.let { fx.cancels.add(it) }
            val ticket = OwnerTicket(token, listTicket)
            val mySeq = seq
            return FollowUp("addonPush", ports.scope) { runPush(ticket, snapshotList, slot, mySeq) }
        }
        return null
    }

    /** Step 9. */
    private fun execute(fx: Deferred) {
        if (fx.launches.isEmpty() && fx.cancels.isEmpty() && fx.logs.isEmpty()) return
        assertNoOwnerLocks()
        fx.logs.forEach { text -> log.i { text } }
        fx.cancels.forEach(Job::cancel)
        fx.launches.forEach { it() }
    }

    // -----------------------------------------------------------------------------------------
    // Effect executors (after both locks)
    // -----------------------------------------------------------------------------------------

    private fun startRefreshes(key: ListKey, list: List<AddonEntry>) {
        assertNoOwnerLocks()
        val due = synchronized(book.lock) {
            list.filter { AddonComposition.needsRefresh(it, book.entryLocked(it.manifestUrl), key.generation) }.map { it.manifestUrl }
        }
        due.forEach(ports::startRefresh)
    }

    /** 9.2.5 Fetch: registered RemoteSend work of the ticket's token; every exit is a `PullResult`. */
    private fun launchFetch(ticket: OwnerTicket): Job? {
        assertNoOwnerLocks()
        val slot = ticket.list!!.key.id.slot
        val job = IdentityWork.launch(ticket.token, "addonPull", ports.scope, CommitKind.RemoteSend) {
            var data: PullData = PullData.Cancelled
            try {
                data = ports.fetch(slot)
            } catch (error: CancellationException) {
                data = PullData.Cancelled
                throw error
            } catch (error: Throwable) {
                log.w { "[AddonOwner] pull failed type=${error::class.simpleName}" }
                data = PullData.Failed
            } finally {
                withContext(NonCancellable) { pullResult(ticket, data) }
            }
        }
        if (job == null) pullResult(ticket, PullData.Cancelled)
        return job
    }

    /** An ordinary push (9.2.5): debounce, capture, Dispatch, post. Its failures are logged only (P20g). */
    private suspend fun runPush(ticket: OwnerTicket, snapshotList: List<AddonEntry>, slot: Int, seq: Long) {
        val self = currentCoroutineContext()[Job]
        val mine = synchronized(pushJobsLock) {
            val entry = pushJobs[slot]
            if (entry?.seq == seq) {
                pushJobs[slot] = PushEntry(seq, self)
                true
            } else {
                false
            }
        }
        if (!mine) return
        try {
            delay(ADDON_PUSH_DEBOUNCE_MS)
            assertNoOwnerLocks()
            val token = ticket.token ?: return
            val capture = ports.capture(token)
            if (capture == null) {
                log.i { "[AddonOwner] push dropped slot=$slot reason=capture" }
                return
            }
            val send = dispatch(ticket, DispatchKind.Ordinary(snapshotList)) as? ListResult.Send
            if (send == null) {
                log.i { "[AddonOwner] push dropped slot=$slot reason=dispatch" }
                return
            }
            ports.post(capture, slot, pushItems(send.list))
        } catch (error: CancellationException) {
            log.i { "[AddonOwner] push cancelled slot=$slot" }
            throw error
        } finally {
            synchronized(pushJobsLock) { if (pushJobs[slot]?.seq == seq) pushJobs.remove(slot) }
        }
    }

    /** The migration push (9.2.5): every exit ends in `MigrationDone`. */
    private suspend fun runMigration(ticket: OwnerTicket, slot: Int) {
        val self = currentCoroutineContext()[Job]
        synchronized(pushJobsLock) { if (migration?.slot == slot && migration?.job == null) migration = MigrationEntry(slot, self) }
        var outcome: MigrationOutcome = MigrationOutcome.Failed
        try {
            delay(ADDON_PUSH_DEBOUNCE_MS)
            assertNoOwnerLocks()
            val token = ticket.token ?: return
            val capture = ports.capture(token)
            if (capture == null) {
                log.i { "[AddonOwner] migration dropped slot=$slot reason=capture" }
                return
            }
            val send = dispatch(ticket, DispatchKind.Migration) as? ListResult.Send
            if (send == null) {
                log.i { "[AddonOwner] migration dropped slot=$slot reason=dispatch" }
                return
            }
            val result = ports.post(capture, slot, pushItems(send.list))
            if (result is PushOutcome.Delivered) outcome = MigrationOutcome.Ok(send.revision ?: -1)
        } catch (error: CancellationException) {
            outcome = MigrationOutcome.Cancelled
            throw error
        } finally {
            synchronized(pushJobsLock) { if (migration?.job === self) migration = null }
            withContext(NonCancellable) { migrationDone(ticket, outcome) }
        }
    }

    private fun pushItems(list: List<AddonEntry>): List<AddonPushItem> {
        val generation = snapshot.generation
        return synchronized(book.lock) { AddonComposition.pushItems(list, book.entriesLocked(), generation) }
    }

    /** R1's DropPendingPushes, inside the section: every push and migration job leaves the map. */
    private fun takeAllPushJobs(): List<Job> = synchronized(pushJobsLock) {
        val jobs = pushJobs.values.mapNotNull { it.job } + listOfNotNull(migration?.job)
        pushJobs.clear()
        migration = null
        jobs
    }

    // -----------------------------------------------------------------------------------------
    // Section bookkeeping
    // -----------------------------------------------------------------------------------------

    private fun enterSection() = IdentityThreadDepth.setAddonOwner(IdentityThreadDepth.addonOwner() + 1)

    private fun exitSection() = IdentityThreadDepth.setAddonOwner(IdentityThreadDepth.addonOwner() - 1)

    private fun slowCheck(mark: TimeSource.Monotonic.ValueTimeMark, name: String) {
        if (!AppBuildConfig.IS_DEBUG_BUILD && !IdentityLocks.strictLockOrder) return
        val ms = mark.elapsedNow().inWholeMilliseconds
        if (ms > SLOW_SECTION_MS) {
            slowSections++
            log.w { "[AddonOwner] slow section $ms $name" }
        }
    }

    companion object {
        internal const val ADDON_PUSH_DEBOUNCE_MS = 500L
        internal const val FENCE_JOIN_MS = 2_000L
        internal const val SLOW_SECTION_MS = 8L
        private val PLACEHOLDER_ID = ListId(com.nuvio.app.core.identity.AccountKey.None, -1, null)

        /** DEBUG (9.2.3): no effect executor runs inside an owner section or under the commit lock. */
        fun assertNoOwnerLocks() {
            if (IdentityLocks.strictLockOrder && IdentityThreadDepth.addonOwner() > 0) {
                error("[AddonOwner] effect executed inside the owner's section (9.2.3: effects run after both locks)")
            }
            IdentityLocks.assertCommitNotHeld()
        }

        /** The effective slot (`AR` :910–913): a secondary that uses the primary's add-ons reads slot 1. */
        fun effectiveSlot(ctx: AddonProfileContext): Int = if (readOnly(ctx)) 1 else ctx.activeProfileId

        /** `isUsingPrimaryAddonsFromSecondaryProfile()` (`AR` :915). */
        fun readOnly(ctx: AddonProfileContext): Boolean =
            ctx.activeProfileIndex != null && ctx.activeProfileIndex != 1 && ctx.usesPrimaryAddons
    }
}
