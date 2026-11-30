package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.WorkStamp

/*
 * W4 C3 (fork-only): Simkl on one credential generation, the pure types and decisions.
 *
 * Design: docs/batch-scope-identity-spec.md, 10.16.4 (revision 45). Every decision is pure: no
 * I/O, no lock, no singleton read; every input is a parameter. Tables are first match wins, in the
 * order the spec gives them. Build-order commit 3: nothing calls these yet.
 */

/** The base's expiry skew (`SimklAuthRepository.TOKEN_EXPIRY_SKEW_MS`, :50), an input of [simklCapture]. */
internal const val SIMKL_TOKEN_EXPIRY_SKEW_MS: Long = 60_000L

/** The `errorCode` of a pre-send abort for a stale identity or credential (10.16.3, Send). */
internal const val SIMKL_CREDENTIAL_REPLACED: String = "credential_replaced"

/** The `errorCode` of an authenticated request sent without a credential (10.16.3, Send). */
internal const val SIMKL_CREDENTIAL_MISSING: String = "credential_missing"

// -------------------------------------------------------------------------
// 1. Values
// -------------------------------------------------------------------------

/** One captured credential: for [stamp]'s slot ([profileId]), at credential [generation]. */
internal data class SimklCredential(
    val stamp: WorkStamp,
    val profileId: Int,
    val generation: Long,
    val accessToken: String,
) {
    init {
        require(profileId == stamp.token.scope.slot) { "SimklCredential: profileId must be the stamp's slot" }
    }

    /** The token is never printed. */
    override fun toString(): String = "SimklCredential(stamp=$stamp, profileId=$profileId, generation=$generation, accessToken=<redacted>)"
}

/** Refresh, mutations, scrobble and playback removal: the credential, the snapshot generation and the input read under the capture. */
internal data class SimklSnapshotOperation(
    val credential: SimklCredential,
    val syncGeneration: Long,
    val inputSnapshot: SimklSyncSnapshot,
)

/** The settings fetch and store, and the watermark. */
internal data class SimklAuthOperation(val credential: SimklCredential)

/** What a bound mutation overload is given: exactly one of a stamp or a supplied operation. */
internal sealed interface SimklEntry {
    /** The override took its own stamp. */
    data class Stamped(val stamp: WorkStamp?) : SimklEntry

    /** An outer adapter began the operation. */
    data class Supplied(val op: SimklSnapshotOperation) : SimklEntry
}

/** A device flow's generations: the flow generation and the profile generation at its start. */
internal data class SimklFlowGen(val flow: Long, val profile: Long)

/** What a publication step checks about the device flow. */
internal sealed interface SimklFlowCheck {
    /** Not a flow effect. */
    data object NoFlow : SimklFlowCheck

    /** A flow effect: the flow's generations at its start and its original stamp. */
    data class Expected(val gen: SimklFlowGen, val flowStamp: WorkStamp) : SimklFlowCheck

    /** The decision's flow input: [commits] is `LiveView.commits`, evaluated for the flow's original stamp. */
    fun against(current: SimklFlowGen, commits: (WorkStamp) -> Boolean): SimklFlowInput = when (this) {
        NoFlow -> SimklFlowInput.NoFlow
        is Expected -> SimklFlowInput.Compare(expected = gen, current = current, stampCommits = commits(flowStamp))
    }
}

/** The flow argument of [simklPublication]. */
internal sealed interface SimklFlowInput {
    data object NoFlow : SimklFlowInput
    data class Compare(val expected: SimklFlowGen, val current: SimklFlowGen, val stampCommits: Boolean) : SimklFlowInput
}

/** What the settings store wrote: the username, returned from the store step itself. */
internal data class SimklSettingsStored(val username: String?)

// -------------------------------------------------------------------------
// 2. The entry rule
// -------------------------------------------------------------------------

/** The entry rule: a requested profile must be the acting one; no request admits any. */
internal fun simklEntryAdmits(requested: Int?, acting: Int): Boolean = when {
    requested == null -> true
    requested == acting -> true
    else -> false
}

// -------------------------------------------------------------------------
// 3. Capture
// -------------------------------------------------------------------------

/** The snapshot side of a capture (snapshot operations only), read in one `stateLock` step. */
internal data class SimklSnapshotSide(
    /** `loadedProfileId`. */
    val claimedProfile: Int?,
    /** `_state.value.hasLoaded`. */
    val published: Boolean,
    /** `profileGeneration`. */
    val generation: Long,
    /** The generation the operation expects (refresh: the one read at :139), or null. */
    val expected: Long?,
)

/**
 * The inputs of [simklCapture]. [afterLoad] is true on the decision made once more after a
 * [SimklCaptureOutcome.LoadThenDecide] load in the same step (row 1's "second LoadThenDecide").
 */
internal data class SimklCaptureInput(
    val requested: Int?,
    val stampSlot: Int,
    val loadedProfile: Int?,
    val token: String?,
    val expiresAtMs: Long?,
    val nowMs: Long,
    /** Null for an auth operation, so the snapshot rows cannot apply to it. */
    val snapshot: SimklSnapshotSide?,
    val afterLoad: Boolean = false,
    val expirySkewMs: Long = SIMKL_TOKEN_EXPIRY_SKEW_MS,
) {
    /** The token is never printed. */
    override fun toString(): String =
        "SimklCaptureInput(requested=$requested, stampSlot=$stampSlot, loadedProfile=$loadedProfile, " +
            "token=${if (token.isNullOrBlank()) "<absent>" else "<present>"}, expiresAtMs=$expiresAtMs, nowMs=$nowMs, " +
            "snapshot=$snapshot, afterLoad=$afterLoad, expirySkewMs=$expirySkewMs)"
}

internal enum class SimklCaptureRefusal { OtherProfile, NotLoaded }

internal sealed interface SimklCaptureOutcome {
    /** Row 0 (otherProfile) or a second row 1 (notLoaded): nothing loaded, nothing cleared. */
    data class Refused(val reason: SimklCaptureRefusal) : SimklCaptureOutcome

    /** Row 1: load the stamp's slot in this step and decide once more ([SimklCaptureInput.afterLoad]). */
    data object LoadThenDecide : SimklCaptureOutcome

    /** Row 2. */
    data object NoCredential : SimklCaptureOutcome

    /** Row 3: clear in this step (credential generation +1, `clearLocalStateFor(stampSlot)`, the base's message); no operation. */
    data object ExpiredClear : SimklCaptureOutcome

    /** Rows 4 and 6. */
    data object SnapshotMoved : SimklCaptureOutcome

    /** Row 5: a claim is not a load. */
    data object SnapshotNotLoaded : SimklCaptureOutcome

    /** Row 7, with the trimmed token the credential carries. */
    data class Capture(val accessToken: String) : SimklCaptureOutcome {
        override fun toString(): String = "Capture(accessToken=<redacted>)"
    }
}

/** 10.16.4 table 3, first matching row. */
internal fun simklCapture(input: SimklCaptureInput): SimklCaptureOutcome {
    val snapshot = input.snapshot
    val token = input.token?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        // 0
        !simklEntryAdmits(input.requested, input.stampSlot) -> SimklCaptureOutcome.Refused(SimklCaptureRefusal.OtherProfile)
        // 1
        input.loadedProfile != input.stampSlot ->
            if (input.afterLoad) SimklCaptureOutcome.Refused(SimklCaptureRefusal.NotLoaded) else SimklCaptureOutcome.LoadThenDecide
        // 2
        token == null -> SimklCaptureOutcome.NoCredential
        // 3
        input.expiresAtMs != null && input.nowMs >= input.expiresAtMs - input.expirySkewMs -> SimklCaptureOutcome.ExpiredClear
        // 4
        snapshot != null && snapshot.claimedProfile != input.stampSlot -> SimklCaptureOutcome.SnapshotMoved
        // 5
        snapshot != null && !snapshot.published -> SimklCaptureOutcome.SnapshotNotLoaded
        // 6
        snapshot != null && snapshot.expected != null && snapshot.expected != snapshot.generation -> SimklCaptureOutcome.SnapshotMoved
        // 7
        else -> SimklCaptureOutcome.Capture(token)
    }
}

// -------------------------------------------------------------------------
// 4–9. Credential checks and their mappings
// -------------------------------------------------------------------------

/** Whether [captured] is still the loaded credential (profile, generation, trimmed token). */
internal fun simklCredentialCurrent(captured: SimklCredential, loadedProfile: Int?, generation: Long, token: String?): Boolean =
    loadedProfile == captured.profileId && generation == captured.generation && token?.trim() == captured.accessToken

internal enum class SimklProceed { Proceed, StaleIdentity, StaleCredential }

/** Shared by the pre-send check, the 401 rule and both sink verdicts (table 5). */
internal fun simklProceed(identityCommits: Boolean, credentialCurrent: Boolean): SimklProceed = when {
    !identityCommits -> SimklProceed.StaleIdentity
    !credentialCurrent -> SimklProceed.StaleCredential
    else -> SimklProceed.Proceed
}

/** Which check made an operation stale. */
internal enum class SimklStaleReason { Identity, Credential }

internal sealed interface SimklPreSend {
    data object Send : SimklPreSend
    data class Abort(val code: String, val reason: SimklStaleReason) : SimklPreSend
}

/** Table 6. A missing credential never reaches it (`credential_missing` at the call site). */
internal fun simklPreSend(proceed: SimklProceed): SimklPreSend = when (proceed) {
    SimklProceed.Proceed -> SimklPreSend.Send
    SimklProceed.StaleIdentity -> SimklPreSend.Abort(SIMKL_CREDENTIAL_REPLACED, SimklStaleReason.Identity)
    SimklProceed.StaleCredential -> SimklPreSend.Abort(SIMKL_CREDENTIAL_REPLACED, SimklStaleReason.Credential)
}

internal sealed interface SimklUnauthorizedAction {
    data object Invalidate : SimklUnauthorizedAction
    data class Drop(val reason: SimklStaleReason) : SimklUnauthorizedAction
}

/** Table 7, the 401 rule. */
internal fun simklUnauthorized(proceed: SimklProceed): SimklUnauthorizedAction = when (proceed) {
    SimklProceed.Proceed -> SimklUnauthorizedAction.Invalidate
    SimklProceed.StaleIdentity -> SimklUnauthorizedAction.Drop(SimklStaleReason.Identity)
    SimklProceed.StaleCredential -> SimklUnauthorizedAction.Drop(SimklStaleReason.Credential)
}

internal enum class SimklAuthSinkVerdict { Commit, RefusedIdentity, RefusedCredential }

/** Table 8. */
internal fun simklAuthSinkVerdict(proceed: SimklProceed): SimklAuthSinkVerdict = when (proceed) {
    SimklProceed.Proceed -> SimklAuthSinkVerdict.Commit
    SimklProceed.StaleIdentity -> SimklAuthSinkVerdict.RefusedIdentity
    SimklProceed.StaleCredential -> SimklAuthSinkVerdict.RefusedCredential
}

internal enum class SimklSnapshotSinkVerdict { Commit, RefusedIdentity, RefusedCredential, RefusedSnapshot }

/** Table 9. */
internal fun simklSnapshotSinkVerdict(proceed: SimklProceed, snapshotCurrent: Boolean): SimklSnapshotSinkVerdict = when (proceed) {
    SimklProceed.StaleIdentity -> SimklSnapshotSinkVerdict.RefusedIdentity
    SimklProceed.StaleCredential -> SimklSnapshotSinkVerdict.RefusedCredential
    SimklProceed.Proceed -> if (snapshotCurrent) SimklSnapshotSinkVerdict.Commit else SimklSnapshotSinkVerdict.RefusedSnapshot
}

// -------------------------------------------------------------------------
// 10. The publication step's decision
// -------------------------------------------------------------------------

/** One per `Drop` row of [simklPublication]. */
internal enum class SimklDropReason { Closed, OtherProfile, StaleFlowIdentity, FlowReplaced }

internal sealed interface SimklPublication {
    data object Apply : SimklPublication
    data class Drop(val reason: SimklDropReason) : SimklPublication
}

/** Table 10, first matching row. [gateSlot] is `LiveView.slot` (null for a window or a recovery hold). */
internal fun simklPublication(effectProfile: Int, gateSlot: Int?, flow: SimklFlowInput): SimklPublication = when {
    // 1
    gateSlot == null -> SimklPublication.Drop(SimklDropReason.Closed)
    // 2
    gateSlot != effectProfile -> SimklPublication.Drop(SimklDropReason.OtherProfile)
    // 3
    flow is SimklFlowInput.Compare && !flow.stampCommits -> SimklPublication.Drop(SimklDropReason.StaleFlowIdentity)
    // 4
    flow is SimklFlowInput.Compare && flow.expected != flow.current -> SimklPublication.Drop(SimklDropReason.FlowReplaced)
    // 5
    else -> SimklPublication.Apply
}

// -------------------------------------------------------------------------
// 11. Retired-flow hygiene
// -------------------------------------------------------------------------

internal enum class SimklHygieneLeave { GateClosed, NothingStored, FlowLive, Replaced, ProfileNotLive }

internal sealed interface SimklHygiene {
    data object Clear : SimklHygiene
    data class Leave(val reason: SimklHygieneLeave) : SimklHygiene
}

/** Table 11, first matching row. */
internal fun simklFlowHygiene(
    gateLive: Boolean,
    stored: Boolean,
    storedStampCommits: Boolean,
    isRetiringJob: Boolean,
    liveIsFlowProfile: Boolean,
): SimklHygiene = when {
    // 1
    !gateLive -> SimklHygiene.Leave(SimklHygieneLeave.GateClosed)
    // 2
    !stored -> SimklHygiene.Leave(SimklHygieneLeave.NothingStored)
    // 3
    storedStampCommits -> SimklHygiene.Leave(SimklHygieneLeave.FlowLive)
    // 4
    !isRetiringJob -> SimklHygiene.Leave(SimklHygieneLeave.Replaced)
    // 5
    !liveIsFlowProfile -> SimklHygiene.Leave(SimklHygieneLeave.ProfileNotLive)
    // 6
    else -> SimklHygiene.Clear
}

// -------------------------------------------------------------------------
// 12. The publication step's result
// -------------------------------------------------------------------------

internal sealed interface SimklAdmitted<out T> {
    data class Applied<T>(val value: T) : SimklAdmitted<T>
    data class Dropped(val reason: SimklDropReason) : SimklAdmitted<Nothing>

    fun valueOrNull(): T? = when (this) {
        is Applied -> value
        is Dropped -> null
    }
}

// -------------------------------------------------------------------------
// 13. The snapshot loader's claim (W4 C3 fix round 2, review A3)
// -------------------------------------------------------------------------

/** Where the snapshot loader asks whether its claim is still its own. */
internal enum class SimklLoaderStage {
    /** Under `saveLock`, right before the storage read. */
    BeforeRead,

    /** In the live-view step that publishes the bytes read. */
    AtPublication,

    /** The loader's `finally`: every exit, published or not. */
    OnExit,
}

/** What the loader may do with its claim at a [SimklLoaderStage]. */
internal enum class SimklLoaderAction { Read, Publish, Release, Nothing }

/**
 * The claim rule, one decision for the whole loader. A claim is the loader's own iff the CURRENT
 * claim id is the one it was issued ([mine], unique per claim, issued under `stateLock`), the
 * snapshot generation has not moved since (every reset and the install bump it, so a moved
 * generation means the claim was reset or released by someone else), and nothing has published
 * over it ([published]). An owner reads, then publishes iff the gate is live on its profile and
 * releases otherwise; on exit it releases iff it still owns the claim (so a claim is released at
 * most once: a release clears the current id). A loader that does not own the claim does nothing,
 * whatever its profile and generation: a later claim on the same profile and generation is
 * another id.
 */
internal fun simklLoaderClaim(
    stage: SimklLoaderStage,
    mine: Long,
    current: Long?,
    published: Boolean,
    liveOnProfile: Boolean,
    generationMoved: Boolean,
): SimklLoaderAction {
    val owns = current == mine && !generationMoved && !published
    if (!owns) return SimklLoaderAction.Nothing
    return when (stage) {
        SimklLoaderStage.BeforeRead -> SimklLoaderAction.Read
        SimklLoaderStage.AtPublication -> if (liveOnProfile) SimklLoaderAction.Publish else SimklLoaderAction.Release
        SimklLoaderStage.OnExit -> SimklLoaderAction.Release
    }
}
