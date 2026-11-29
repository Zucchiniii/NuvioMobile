package com.nuvio.app.core.identity

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/*
 * The public identity gate (fork-only): tokens, checks and commits. Every decision reads the
 * barrier state and the live auth serial inside the commit lock.
 *
 * Design: docs/batch-scope-identity-spec.md, section 4.2.
 */

sealed interface CommitResult<out T> {
    data class Committed<T>(val value: T) : CommitResult<T>
    data class Rejected(val reason: RejectReason) : CommitResult<Nothing>
}

sealed interface PersistedResult<out T> {
    data class Recorded<T>(val value: T) : PersistedResult<T>
    data object Parked : PersistedResult<Nothing>
    data class Dropped(val reason: DropReason) : PersistedResult<Nothing>
}

/**
 * Rule D: the remote follow-up of a committed local write, admitted in the commit's own section.
 * [onCompletion] (W3a review r3 #2) is installed on the job at its admission, before it can start,
 * so it also runs for a job cancelled before its [block] ran. It runs on the completing (or
 * cancelling) thread, possibly under a caller's lock: it must take no identity lock (5.11 point 5)
 * and should only hand work off (post it to a scope).
 */
class FollowUp(
    val name: String,
    val scope: CoroutineScope,
    val onCompletion: ((Throwable?) -> Unit)? = null,
    val block: suspend CoroutineScope.() -> Unit,
)

/**
 * W4 (10.3): what deferred work carries from the moment it starts: the identity token it was
 * stamped with. Every section of the work (`commitBound`) decides on it, and its sends capture
 * the session for it.
 */
data class WorkStamp(val token: IdentityToken)

/** W4 (10.3): what a bound section's block receives; [stamp] is passed to nested calls. */
class BoundScope internal constructor(val stamp: WorkStamp)

/**
 * W4 C3 (10.16.3): what a Simkl publication may rely on, read under the commit lock. Valid only
 * inside the [IdentityGate.withLiveView] block that made it.
 */
class LiveView internal constructor(val slot: Int?) {
    @Volatile
    internal var expired: Boolean = false

    /** Whether work stamped [stamp] may make a local write now (CommitDecision, R1–R8), as `commitBound` decides it. */
    fun commits(stamp: WorkStamp): Boolean {
        if (IdentityLocks.strictLockOrder && (expired || IdentityLocks.commitDepth == 0)) {
            error("[Identity] LiveView.commits called outside its withLiveView block (10.16.3)")
        }
        return IdentityGate.decideLocked(stamp.token, CommitKind.LocalWrite) == Verdict.Commit
    }
}

object IdentityGate {
    private val log = Logger.withTag("Identity")
    private const val UNNAMED_SITE = "unnamed"

    val state: StateFlow<IdentityState> get() = IdentityRuntime.state

    /** W4: true on tvOS; an upsert without a captured token is refused (10, item 2). */
    @Volatile
    var requireTokenedSessions: Boolean = false

    /**
     * W4 (10.3): set once, by `TvOsProviderInstaller` where it installs the barrier router. Off
     * (composeApp, and tests that do not set it) every primitive call ([stamp], [commitBound],
     * [commitBoundWithFollowUp]) takes the base code path: no lock held across the block and no
     * new check.
     */
    @Volatile
    var barrierMode: Boolean = false

    /** Rejections already logged for the current epoch: "<site>|<reason>". Under the commit lock. */
    private val loggedRejects = mutableSetOf<String>()
    private var loggedEpoch: IdentityEpoch = IdentityEpoch.Initial

    /**
     * Null unless phase is Open (decision H: no new work starts during a barrier). W4 (10.3, r4-1):
     * never called inside a commit section on the calling thread (DEBUG assertion); sections take
     * their stamp from outside, and [stamp] reads the lock-held snapshot instead.
     */
    fun currentToken(): IdentityToken? {
        IdentityLocks.assertNotInCommit("currentToken")
        return IdentityLocks.withCommit { tokenLocked() }
    }

    /** Under the commit lock: the body [currentToken] runs, without its assertion (10.3). */
    internal fun tokenLocked(): IdentityToken? {
        val model = IdentityRuntime.snapshot()
        return if (model.phase is IdentityPhase.Open) {
            IdentityToken(model.scope, model.epoch, IdentityRuntime.authSerial())
        } else {
            null
        }
    }

    /**
     * W4 (10.3): the stamp deferred work takes when it starts. Barrier mode: null unless Open,
     * read once under the commit lock from the internal snapshot ([tokenLocked]); it never calls
     * [currentToken], so it is allowed inside a section. Base mode: never null and no lock (the
     * published state); base-mode sections never decide on it.
     */
    fun stamp(): WorkStamp? {
        if (!barrierMode) return baseStamp()
        return IdentityLocks.withCommit { tokenLocked() }?.let(::WorkStamp)
    }

    /** Base mode: the published scope and epoch, no lock and no phase check. */
    private fun baseStamp(): WorkStamp {
        val published = IdentityRuntime.state.value
        return WorkStamp(IdentityToken(published.scope, published.epoch, IdentityRuntime.authSerial()))
    }

    /**
     * W4 (10.3): one bound section. Barrier mode: [block] runs under the commit lock iff
     * `CommitDecision.decide(stamp.token, kind)` commits (R1–R8; a null stamp is refused); the slot
     * is the token's slot. Base mode: [block] runs at once, with no lock and no check, and the
     * result is Committed. [block] is synchronous.
     */
    fun <T> commitBound(stamp: WorkStamp?, kind: CommitKind, site: String, block: (BoundScope) -> T): CommitResult<T> {
        if (!barrierMode) return CommitResult.Committed(block(BoundScope(stamp ?: baseStamp())))
        return commit(stamp?.token, kind, site) { block(BoundScope(stamp!!)) }
    }

    /**
     * W4 (10.3): [commitWithFollowUp] on a stamp. Barrier mode: rule D (the follow-up admitted in
     * the section; nested, it starts after the outermost unlock). Base mode: [block] runs at once,
     * then the follow-up is launched on its scope as an ordinary job (no registration, no check).
     */
    fun <T> commitBoundWithFollowUp(
        stamp: WorkStamp?,
        kind: CommitKind,
        site: String,
        block: (BoundScope) -> T,
        followUp: (T, BoundScope) -> FollowUp?,
    ): CommitResult<T> {
        if (!barrierMode) {
            val scope = BoundScope(stamp ?: baseStamp())
            val value = block(scope)
            followUp(value, scope)?.let { launchBase(it) }
            return CommitResult.Committed(value)
        }
        val scope = stamp?.let(::BoundScope)
        return commitWithFollowUp(stamp?.token, kind, site, { block(scope!!) }) { value -> followUp(value, scope!!) }
    }

    /** Base mode's follow-up: a plain launch on its own scope, its completion handler kept. */
    private fun launchBase(followUp: FollowUp) {
        val job = followUp.scope.launch(block = followUp.block)
        followUp.onCompletion?.let { handler -> job.invokeOnCompletion { cause -> handler(cause) } }
    }

    /** Null while an account hold is closed (a window, Recovery, or an account kind past its drain; 3.5). */
    fun currentAccountToken(): AccountToken? = IdentityLocks.withCommit {
        val model = IdentityRuntime.snapshot()
        val closed = model.window != null || model.recovery != null || model.drained?.let {
            it.kind.isAccountKind && it.stage != DrainedStage.Draining
        } == true
        if (closed) null else AccountToken(model.latestAccount, IdentityRuntime.authSerial())
    }

    /**
     * Audit #2: whether [token] is the current account token for a read-only picker action (PIN
     * verification): the same check admission makes, so it also holds in Recovery(FailedApply),
     * where the picker is on screen and a select is the retry (B20a). No window, no drained
     * transition, no other recovery reason.
     */
    fun holdsForSelection(token: AccountToken?): Boolean = token != null && IdentityLocks.withCommit {
        val model = IdentityRuntime.snapshot()
        model.window == null && model.drained == null &&
            (model.recovery == null || model.recovery == RecoveryReason.FailedApply) &&
            token == AccountToken(model.latestAccount, IdentityRuntime.authSerial())
    }

    fun currentEpoch(): IdentityEpoch = IdentityRuntime.snapshot().epoch

    /** Null token → Reject(WritesClosed). */
    fun check(token: IdentityToken?, kind: CommitKind): Verdict = check(token, kind, UNNAMED_SITE)

    /** [check] with the call-site name used for the once-per-epoch rejection log (4.2). */
    fun check(token: IdentityToken?, kind: CommitKind, site: String): Verdict =
        IdentityLocks.withCommit { decideLocked(token, kind) }.also { logVerdict(it, site) }

    fun checkAccount(token: AccountToken?): Verdict = checkAccount(token, UNNAMED_SITE)

    fun checkAccount(token: AccountToken?, site: String): Verdict =
        IdentityLocks.withCommit { decideAccountLocked(token) }.also { logVerdict(it, site) }

    /** NOT inline: [block] cannot suspend. Runs [block] under the commit lock iff the verdict is Commit. */
    fun <T> commit(token: IdentityToken?, kind: CommitKind, site: String = UNNAMED_SITE, block: () -> T): CommitResult<T> {
        var verdict: Verdict = Verdict.Commit
        val result = IdentityLocks.withCommit {
            verdict = decideLocked(token, kind)
            when (val v = verdict) {
                Verdict.Commit -> CommitResult.Committed(block())
                is Verdict.Reject -> CommitResult.Rejected(v.reason)
            }
        }
        logVerdict(verdict, site)
        return result
    }

    fun <T> commitAccount(token: AccountToken?, site: String = UNNAMED_SITE, block: () -> T): CommitResult<T> {
        var verdict: Verdict = Verdict.Commit
        val result = IdentityLocks.withCommit {
            verdict = decideAccountLocked(token)
            when (val v = verdict) {
                Verdict.Commit -> CommitResult.Committed(block())
                is Verdict.Reject -> CommitResult.Rejected(v.reason)
            }
        }
        logVerdict(verdict, site)
        return result
    }

    /**
     * Decision, token minting and the caller's block are ONE step under the commit lock. [block]
     * receives the token valid at that instant; it consumes the session and does the local write
     * synchronously; remote follow-ups are launched with that token afterwards.
     */
    fun <T> commitPersisted(
        sessionAccountKey: String?,
        sessionSlot: Int,
        block: (IdentityToken) -> T,
    ): PersistedResult<T> = IdentityLocks.withCommit {
        val model = IdentityRuntime.snapshot()
        when (val verdict = PersistedClaimDecision.decide(sessionAccountKey, sessionSlot, model.phase, model.scope)) {
            ClaimVerdict.Record ->
                PersistedResult.Recorded(block(IdentityToken(model.scope, model.epoch, IdentityRuntime.authSerial())))
            ClaimVerdict.Park -> PersistedResult.Parked
            is ClaimVerdict.Drop -> PersistedResult.Dropped(verdict.reason)
        }
    }

    /** Tests only: runs between a follow-up's admission section and its start (rule D interleavings). */
    internal var afterFollowUpAdmitted: () -> Unit = {}

    /**
     * Rule D: one commit section decides, runs [block], then creates (LAZY) and registers the
     * follow-up as RemoteSend work of the token's class; the job starts after the section, so a
     * drain that begins afterwards counts it and no drain can end between the local commit and the
     * admission. Refused: neither runs. [block] throws: the exception propagates, nothing is
     * admitted. [followUp] returns null: nothing is admitted.
     */
    fun <T> commitWithFollowUp(
        token: IdentityToken?,
        kind: CommitKind,
        site: String,
        block: () -> T,
        followUp: (T) -> FollowUp?,
    ): CommitResult<T> {
        var verdict: Verdict = Verdict.Commit
        var admitted: Job? = null
        val result = IdentityLocks.withCommit {
            verdict = decideLocked(token, kind)
            when (val v = verdict) {
                Verdict.Commit -> {
                    val value = block()
                    followUp(value)?.let { admitted = queueIfNested(admitFollowUpLocked(token!!, it)) }
                    CommitResult.Committed(value)
                }
                is Verdict.Reject -> CommitResult.Rejected(v.reason)
            }
        }
        admitted?.let { startFollowUp(it) } // first: nothing after the section may leave it unstarted
        logVerdict(verdict, site)
        return result
    }

    /** Rule D for the persisted claim (3.3): decision, token, local write and follow-up admission in one section. */
    fun <T> commitPersistedWithFollowUp(
        sessionAccountKey: String?,
        sessionSlot: Int,
        site: String,
        block: (IdentityToken) -> T,
        followUp: (T, IdentityToken) -> FollowUp?,
    ): PersistedResult<T> {
        var admitted: Job? = null
        val result = IdentityLocks.withCommit {
            val model = IdentityRuntime.snapshot()
            when (val verdict = PersistedClaimDecision.decide(sessionAccountKey, sessionSlot, model.phase, model.scope)) {
                ClaimVerdict.Record -> {
                    val token = IdentityToken(model.scope, model.epoch, IdentityRuntime.authSerial())
                    val value = block(token)
                    followUp(value, token)?.let { admitted = queueIfNested(admitFollowUpLocked(token, it)) }
                    PersistedResult.Recorded(value)
                }
                ClaimVerdict.Park -> PersistedResult.Parked
                is ClaimVerdict.Drop -> PersistedResult.Dropped(verdict.reason)
            }
        }
        admitted?.let { startFollowUp(it) } // first: nothing after the section may leave it unstarted
        if (result !is PersistedResult.Recorded) log.i { "[Identity] persisted claim $site: ${result::class.simpleName}" }
        return result
    }

    private fun admitFollowUpLocked(token: IdentityToken, followUp: FollowUp): Job {
        val job = IdentityWork.registerLocked(
            followUp.name, followUp.scope, IdentityJobElement(token, followUp.name), WorkClass.Profile(token.scope), followUp.block,
        )
        followUp.onCompletion?.let { handler ->
            job.invokeOnCompletion { cause -> IdentityLocks.inCompletionHandler { handler(cause) } }
        }
        return job
    }

    /**
     * W4 (10.3, r5-9): a follow-up admitted inside a NESTED section starts after the outermost
     * unlock (the one after-unlock queue); null is returned so the caller does not start it again.
     * At depth 1 the job is returned and started after the caller's own section, as before.
     */
    private fun queueIfNested(job: Job): Job? {
        if (!IdentityLocks.commitNested) return job
        IdentityLocks.afterOutermostUnlock { startFollowUp(job) }
        return null
    }

    private fun startFollowUp(job: Job) {
        try {
            afterFollowUpAdmitted()
        } finally {
            IdentityWork.startAdmitted(job) // always started: a LAZY job is never left unstarted
        }
    }

    /** Under the commit lock. */
    internal fun decideLocked(token: IdentityToken?, kind: CommitKind): Verdict {
        if (token == null) return Verdict.Reject(RejectReason.WritesClosed)
        val model = IdentityRuntime.snapshot()
        return CommitDecision.decide(token, model.phase, model.scope, model.epoch, IdentityRuntime.authSerial(), kind)
    }

    /**
     * W4 C3 (10.16.3): [block] under the commit lock with the live view. Read-only: it writes no
     * state and logs nothing; the block may take a store lock inside it (commit → store order).
     */
    fun <T> withLiveView(block: (LiveView) -> T): T = IdentityLocks.withCommit {
        val view = LiveView(liveSlotLocked())
        try {
            block(view)
        } finally {
            view.expired = true
        }
    }

    /**
     * W4 C3 (10.16.3, truth table): the slot a Simkl publication may act for, decided on the hold
     * fields, not on `phase` (which reports Applying while a window or a recovery hold overlaps a
     * profile apply). Null while an auth window or a recovery hold is set, in Preempted, and in an
     * account-kind Applying; otherwise the active slot (Open, Draining, profile-kind Applying).
     * Under the commit lock (reentrant).
     */
    internal fun liveSlotLocked(): Int? {
        val m = IdentityRuntime.snapshot()
        if (m.window != null || m.recovery != null) return null
        val d = m.drained ?: return IdentityRuntime.activeSlot()
        return when (d.stage) {
            DrainedStage.Draining -> IdentityRuntime.activeSlot()
            DrainedStage.Applying -> if (d.kind.isProfileKind) IdentityRuntime.activeSlot() else null
            DrainedStage.Preempted -> null
        }
    }

    /** Under the commit lock. */
    internal fun decideAccountLocked(token: AccountToken?): Verdict {
        if (token == null) return Verdict.Reject(RejectReason.WritesClosed)
        val model = IdentityRuntime.snapshot()
        return CommitDecision.decideAccountLevel(
            token, model.drained, model.window, model.recovery, model.latestAccount, IdentityRuntime.authSerial(),
        )
    }

    /** Info once per (site, reason) per epoch; Impossible at error level always. */
    internal fun logVerdict(verdict: Verdict, site: String) {
        if (verdict !is Verdict.Reject) return
        if (verdict.reason == RejectReason.Impossible) {
            log.e { "[Identity] reject ${verdict.reason} $site" }
            return
        }
        val first = IdentityLocks.withCommit {
            val epoch = IdentityRuntime.snapshot().epoch
            if (epoch != loggedEpoch) {
                loggedEpoch = epoch
                loggedRejects.clear()
            }
            loggedRejects.add("$site|${verdict.reason}")
        }
        if (first) log.i { "[Identity] reject ${verdict.reason} $site" }
    }

    /** Tests only. */
    internal fun resetForTest() {
        IdentityLocks.withCommit {
            loggedRejects.clear()
            loggedEpoch = IdentityEpoch.Initial
        }
        requireTokenedSessions = false
        barrierMode = false
    }
}
