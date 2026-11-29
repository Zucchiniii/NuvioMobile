package com.nuvio.app.core.identity

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.build.AppBuildConfig
import com.nuvio.app.core.profile.ActiveProfileProvider
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

/*
 * The identity runtime (fork-only): the one BarrierState, its StateFlow, and the two
 * synchronous locks.
 *
 * Lock order (5.11), outermost first: IdentityBarrier lane → auth lane → apply → AddonRepository
 * profileLock → commit (reentrant on the same thread) → store-internal locks → IdentityWork
 * registry (leaf).
 *
 * Design: docs/batch-scope-identity-spec.md, sections 2, 4.1, 5.11, 5.12.
 */

/** Per-thread nesting depths of the identity locks (platform thread-locals). */
internal expect object IdentityThreadDepth {
    fun commit(): Int
    fun setCommit(value: Int)
    fun apply(): Int
    fun setApply(value: Int)
    fun registry(): Int
    fun setRegistry(value: Int)
    /** Inside IdentityWork's own invokeOnCompletion handler. */
    fun handler(): Int
    fun setHandler(value: Int)
    /** Inside a synchronous auth-window body (hook, recovery, wipe) on this thread (rule A, source 3). */
    fun inWindowBody(): Int
    fun setInWindowBody(value: Int)
    /** W3a (9.2.3): inside `AddonListOwner`'s `profileLock` section on this thread. */
    fun addonOwner(): Int
    fun setAddonOwner(value: Int)
    /**
     * W4 (10.3): the work admitted inside a nested commit section on this thread, started by the
     * outermost [IdentityLocks.withCommit] after it releases. Null when nothing is queued.
     */
    fun afterUnlock(): MutableList<() -> Unit>?
    fun setAfterUnlock(value: MutableList<() -> Unit>?)
}

internal object IdentityLocks {
    private val log = Logger.withTag("Identity")

    /** Short: decision + one local write, or a reduce + the StateFlow assignment (5.12). */
    val commit = SynchronizedObject()

    /** Synchronous apply bodies only. */
    val apply = SynchronizedObject()

    /**
     * Revision 9 (5.11 point 5): the leaf guarding IdentityWork's job set. Nothing is ever taken
     * while holding it; job removal (from any thread, inside any store lock) takes only it.
     */
    val registry = SynchronizedObject()

    /**
     * 5.11: lock-order checks, in debug builds (tests set it): apply requested inside commit; any
     * identity lock requested inside the registry leaf; commit requested from IdentityWork's
     * completion handler.
     */
    @Volatile
    var strictLockOrder: Boolean = AppBuildConfig.IS_DEBUG_BUILD

    /** How deep this thread is inside [withApply]; W2's guarded slot setter reads it. */
    val applyDepth: Int get() = IdentityThreadDepth.apply()

    /** How deep this thread is inside [withCommit]. */
    val commitDepth: Int get() = IdentityThreadDepth.commit()

    private fun checkNotUnderLeaf(name: String) {
        if (strictLockOrder && IdentityThreadDepth.registry() > 0) {
            error("[Identity] $name lock requested inside the registry leaf (lock order, 5.11)")
        }
    }

    fun <T> withCommit(block: () -> T): T {
        checkNotUnderLeaf("commit")
        if (strictLockOrder && IdentityThreadDepth.handler() > 0) {
            error("[Identity] commit lock requested from a completion handler (5.11 point 5)")
        }
        val outermost = IdentityThreadDepth.commit() == 0
        try {
            return synchronized(commit) {
                IdentityThreadDepth.setCommit(IdentityThreadDepth.commit() + 1)
                try {
                    block()
                } finally {
                    IdentityThreadDepth.setCommit(IdentityThreadDepth.commit() - 1)
                }
            }
        } finally {
            // W4 (10.3): after the outermost release, also when the block threw: work admitted in
            // a nested section was admitted (rule D), so it is started exactly as if it returned.
            if (outermost) runAfterUnlock()
        }
    }

    /**
     * W4 (10.3, r4-15 / r5-9): inside a NESTED commit section (depth above 1), hands [start] to the
     * outermost acquisition on this thread, which runs it after it releases the lock. The one
     * after-unlock queue: `IdentityWork.admit` and the nested `commitWithFollowUp` follow-ups use
     * it. Callers at depth 1 keep today's path (start after their own section) and do not call it.
     */
    fun afterOutermostUnlock(start: () -> Unit) {
        check(IdentityThreadDepth.commit() > 1) { "[Identity] after-unlock queue used outside a nested commit section" }
        val queue = IdentityThreadDepth.afterUnlock() ?: mutableListOf<() -> Unit>().also { IdentityThreadDepth.setAfterUnlock(it) }
        queue.add(start)
    }

    /** Whether this thread is inside a nested commit section (an admission here starts after the outermost unlock). */
    val commitNested: Boolean get() = IdentityThreadDepth.commit() > 1

    /** At depth 0: every queued start runs; one that throws is logged and the rest still run. */
    private fun runAfterUnlock() {
        while (true) {
            val queue = IdentityThreadDepth.afterUnlock() ?: return
            IdentityThreadDepth.setAfterUnlock(null)
            queue.forEach { start ->
                try {
                    start()
                } catch (t: Throwable) {
                    log.e(t) { "[Identity] a start admitted in a nested section threw; the rest still start" }
                }
            }
        }
    }

    /**
     * W4 (10.3, r4-1): DEBUG check that a public token read is not made inside a commit section on
     * this thread (a section receives its stamp from outside; `stamp()` reads the lock-held snapshot).
     */
    fun assertNotInCommit(name: String) {
        if (strictLockOrder && IdentityThreadDepth.commit() > 0) {
            error("[Identity] $name called inside a commit section on this thread (r4-1)")
        }
    }

    /**
     * W3a (9.2.3 step 1): DEBUG check that this thread does not hold the commit lock (the
     * thread-local depth [withCommit] maintains). The add-on owner calls it before any lock.
     */
    fun assertCommitNotHeld() {
        if (strictLockOrder && IdentityThreadDepth.commit() > 0) {
            error("[Identity] commit lock held on entry to an owner section (lock order, 5.11 / 9.2.3)")
        }
    }

    fun <T> withApply(block: () -> T): T {
        checkNotUnderLeaf("apply")
        if (strictLockOrder && IdentityThreadDepth.commit() > 0) {
            error("[Identity] apply lock requested inside the commit lock (lock order, 5.11)")
        }
        return synchronized(apply) {
            IdentityThreadDepth.setApply(IdentityThreadDepth.apply() + 1)
            try {
                block()
            } finally {
                IdentityThreadDepth.setApply(IdentityThreadDepth.apply() - 1)
            }
        }
    }

    /** The leaf: [block] must take no lock and call nothing that might. */
    fun <T> withRegistry(block: () -> T): T {
        checkNotUnderLeaf("registry")
        return synchronized(registry) {
            IdentityThreadDepth.setRegistry(IdentityThreadDepth.registry() + 1)
            try {
                block()
            } finally {
                IdentityThreadDepth.setRegistry(IdentityThreadDepth.registry() - 1)
            }
        }
    }

    /** Marks this thread as inside a synchronous auth-window body for [block] (rule A, source 3). */
    fun <T> inWindowBody(block: () -> T): T {
        IdentityThreadDepth.setInWindowBody(IdentityThreadDepth.inWindowBody() + 1)
        try {
            return block()
        } finally {
            IdentityThreadDepth.setInWindowBody(IdentityThreadDepth.inWindowBody() - 1)
        }
    }

    /** Whether this thread is inside a window body. */
    val windowBodyDepth: Int get() = IdentityThreadDepth.inWindowBody()

    /** Marks this thread as inside IdentityWork's completion handler for [block]. */
    fun <T> inCompletionHandler(block: () -> T): T {
        IdentityThreadDepth.setHandler(IdentityThreadDepth.handler() + 1)
        try {
            return block()
        } finally {
            IdentityThreadDepth.setHandler(IdentityThreadDepth.handler() - 1)
        }
    }
}

internal object IdentityRuntime {
    /** Read and written only under [IdentityLocks.commit]. */
    private var model: BarrierState = BarrierState.initial(slot = 1)
    private val _state = MutableStateFlow(model.toPublic())
    val state: StateFlow<IdentityState> = _state.asStateFlow()

    @Volatile
    var authSerial: () -> Long = { AuthRepository.sessionTicket().serial }

    @Volatile
    var activeSlot: () -> Int = { ActiveProfileProvider.activeProfileId }

    /** The account of the last Open period; a settle to Open with another account fires afterAccountOpen (4.5, revision 8). */
    private var lastOpenAccount: AccountKey = model.scope.account

    /**
     * Reduces AND publishes under the commit lock, so the StateFlow sees states in reduction order
     * and a delayed publish can never overwrite a later one. Returns the effects; the job
     * cancellation and the afterAccountOpen launch run after the lock is released.
     * (Tests use this; the driver and the auth windows go through [reduceStep] + IdentityEffects.)
     */
    fun reduce(event: BarrierEvent): List<BarrierEffect> {
        val reduced = reduceStep(event)
        IdentityEffects.run(reduced)
        return reduced.step.effects
    }

    /**
     * One reducing section: the reduce, the publish, the cancellation snapshot of every
     * CancelJobs effect (4.3a point 5) and the account-open check, all under the commit lock.
     * Reentrant: IdentityWork calls it inside its own commit section (tryEndDrain, beginTransition).
     */
    fun reduceStep(event: BarrierEvent): Reduced = IdentityLocks.withCommit {
        var filled = event.withSlot(activeSlot())
        if (filled is BarrierEvent.ApplyGate) filled = filled.copy(effectsBusy = IdentityWork.effectsInFlightLocked() > 0)
        val step = BarrierModel.reduce(model, filled, authSerial())
        model = step.state
        step.published?.let { _state.value = it }
        val toCancel = step.effects.filterIsInstance<BarrierEffect.CancelJobs>()
            .flatMap { IdentityWork.cancelSnapshotLocked(it.kind, it.logNames) }
        // Rule C (revision 10): a step with a revoke or a cancel, even an empty snapshot, raises
        // effects-in-flight in this same section; IdentityEffects.run clears it once the revoke
        // returned and the cancels were issued. No drain ends and no apply starts meanwhile.
        val inFlight = step.effects.any { it is BarrierEffect.Revoke || it is BarrierEffect.CancelJobs }
        if (inFlight) IdentityWork.raiseEffectsInFlightLocked()
        var accountOpened = false
        var tokenSettled: AccountToken? = null
        val published = step.published
        if (published != null && published.phase is IdentityPhase.Open) {
            if (published.scope.account != lastOpenAccount) accountOpened = true
            lastOpenAccount = published.scope.account
            // Review r7 #5: no latch. Every publication of Open hands its token to the restamp, which
            // re-derives staleness from the list itself (a no-op when the list already carries it),
            // so a restamp refused by an operation that then failed is redone at the next Open.
            tokenSettled = AccountToken(step.state.latestAccount, authSerial())
        }
        Reduced(step, toCancel, accountOpened, inFlight, tokenSettled)
    }

    fun snapshot(): BarrierState = IdentityLocks.withCommit { model }

    /** Boot, before the first reduce: the slot the restored profile cache made active. */
    fun seedSlot(slot: Int) {
        IdentityLocks.withCommit {
            if (model.phase !is IdentityPhase.Open || model.version != 0L) return@withCommit
            model = model.copy(scope = model.scope.copy(slot = slot))
            _state.value = model.toPublic()
            lastOpenAccount = model.scope.account
        }
    }

    /** Tests only: a fresh Open state. */
    internal fun resetForTest(slot: Int = 1, serial: Long = 0, activeSlot: (() -> Int)? = null) {
        IdentityLocks.withCommit {
            model = BarrierState.initial(slot)
            _state.value = model.toPublic()
            lastOpenAccount = model.scope.account
        }
        authSerial = { serial }
        this.activeSlot = activeSlot ?: { slot }
    }

    /** Tests only: replace the model (a concrete state for the gate tests). */
    internal fun setForTest(state: BarrierState) {
        IdentityLocks.withCommit {
            model = state
            _state.value = state.toPublic()
            lastOpenAccount = state.scope.account
        }
    }
}

/** One reducing section's output: the step, the jobs to cancel after the lock, and whether an account change reached Open. */
internal class Reduced(
    val step: BarrierStep,
    val toCancel: List<CancelTarget>,
    val accountOpened: Boolean,
    /** This section raised effects-in-flight; IdentityEffects.run must clear it exactly once. */
    val inFlight: Boolean = false,
    /** Audit #3, review r7 #5: the account token of a publication of Open (every one). */
    val tokenSettled: AccountToken? = null,
) {
    val state: BarrierState get() = step.state
    val effects: List<BarrierEffect> get() = step.effects
}

/** A job picked for cancellation inside a reducing section. */
internal class CancelTarget(val job: kotlinx.coroutines.Job, val name: String, val logName: Boolean)
