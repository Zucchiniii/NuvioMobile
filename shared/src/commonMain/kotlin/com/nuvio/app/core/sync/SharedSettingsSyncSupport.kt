package com.nuvio.app.core.sync

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionRpc
import com.nuvio.app.core.build.AppBuildConfig
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BoundScope
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Shared plumbing for the services that sync one settings JSON blob per (user, profile) under a
// shared namespace — [com.nuvio.app.features.home.HomeCatalogSettingsSyncService] and
// [com.nuvio.app.features.tracking.TrackingSourceSettingsSyncService]. Each service keeps its own
// pull/push state machine; only the account/profile identity token, the cached-remote snapshot,
// and the push merge are identical by design and live here.

/**
 * Identity a pull ran under. State captured under a stale token (account or active profile
 * switched mid-flight) must not be applied or pushed.
 */
internal data class SettingsPullToken(
    val userId: String,
    val profileId: Int,
)

/**
 * Snapshot of the shared-namespace settings blob fetched during the most recent
 * [SettingsPullToken], kept so a service's push path can merge against it without issuing a
 * second remote fetch on every push (ported from upstream `f9c13a9b`). Invalidated implicitly: a
 * push under a stale token merges remote-less rather than reading data for the wrong account.
 *
 * Knowingly imperfect, upstream-faithful tradeoff (Codex 2026-08-24): the cache is refreshed on
 * pull and after each successful push, but another client writing an unknown-to-this-client field
 * BETWEEN this session's pull and a later push gets that field overwritten with the cached value
 * (the RPCs are replace-style). The pre-`f9c13a9b` fetch-before-every-push only shrank that race
 * window, never closed it, and upstream deliberately traded it for one fewer RPC per push —
 * diverging here would fork merge semantics from upstream's apps on the same account.
 */
internal data class CachedSharedSettings(
    val token: SettingsPullToken,
    val settingsJson: JsonObject,
)

/**
 * W4 seam only (no behaviour change): test hooks for the auth state and the active slot as the
 * four sync services ([ProfileSettingsSync], [ProviderCredentialSync], the home-catalog and
 * tracking-source services) read them. Null in production, where the reads are exactly
 * `AuthRepository.state.value` and `ProfileRepository.activeProfileId`; only tests install them.
 */
internal object SettingsSyncTestHooks {
    @kotlin.concurrent.Volatile
    var authStateForTest: (() -> AuthState)? = null

    @kotlin.concurrent.Volatile
    var activeSlotForTest: (() -> Int)? = null

    fun resetForTest() {
        authStateForTest = null
        activeSlotForTest = null
    }
}

/** `AuthRepository.state.value`, or the test hook. */
internal fun settingsSyncAuthState(): AuthState =
    SettingsSyncTestHooks.authStateForTest?.invoke() ?: AuthRepository.state.value

/** `ProfileRepository.activeProfileId`, or the test hook. */
internal fun settingsSyncActiveSlot(): Int =
    SettingsSyncTestHooks.activeSlotForTest?.invoke() ?: ProfileRepository.activeProfileId

internal fun currentSettingsPullToken(
    profileId: Int = settingsSyncActiveSlot(),
): SettingsPullToken? {
    val authState = settingsSyncAuthState()
    if (authState !is AuthState.Authenticated || authState.isAnonymous) return null
    return SettingsPullToken(
        userId = authState.userId,
        profileId = profileId,
    )
}

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4): barrier mode, whether [stamp] names [token]'s
 * (account, slot). Base mode: always (base-mode sections never decide on a stamp).
 */
internal fun settingsStampNames(stamp: WorkStamp, token: SettingsPullToken): Boolean =
    !IdentityGate.barrierMode || stamp.token.scope == IdentityScope(AccountKey.Account(token.userId), token.profileId)

/** W4 (10.4): a bound settings push that was not sent or not delivered (no value, key, token or URL). */
internal class SettingsPushNotSent(reason: String) : Exception(reason)

/**
 * W4 (10.4 path (ii)), the home-catalog and tracking-source sends. Base mode ([IdentityGate.barrierMode]
 * off: composeApp and most tests): [libraryPush], exactly as before. Barrier mode: the session
 * captured for [stamp] (`SessionBoundRpc.capture` + `post`, error classification off: the base
 * reports no settings push failure). A refused capture or an undelivered send throws
 * [SettingsPushNotSent], so every call site handles it exactly as a failed library send.
 * [beforeCapture] is a test hold point (null in production).
 */
internal suspend fun sendBoundSettingsPush(
    stamp: WorkStamp,
    rpc: SessionRpc,
    params: JsonObject,
    slot: Int,
    sender: SessionBoundRpc,
    beforeCapture: (suspend () -> Unit)?,
    libraryPush: suspend (JsonObject) -> Unit,
) {
    if (!IdentityGate.barrierMode) {
        libraryPush(params)
        return
    }
    beforeCapture?.invoke()
    val capture = sender.capture(stamp.token) ?: run {
        settingsSyncLog.i { "[SettingsSync] push refused slot=$slot reason=capture" }
        throw SettingsPushNotSent("capture refused")
    }
    val outcome = sender.post(capture, rpc, params, label = "slot=$slot")
    if (outcome !is PushOutcome.Delivered) throw SettingsPushNotSent("not delivered")
}

/**
 * W4 (review C2 r4, part C, finding 3): what a delivered write's bookkeeping outside its result
 * section is guarded by: the service's account wipe. [runIfUnwiped] runs [block] only if no wipe
 * has happened since [generation()][generation] returned `sentAt`, atomically with the wipe, so the
 * bookkeeping can never recreate state in an account state cleared after the send started.
 */
internal interface SettingsWipeGuard {
    fun generation(): Long
    fun runIfUnwiped(sentAt: Long, block: () -> Unit): Boolean
}

/**
 * The [SettingsWipeGuard] the home-catalog and tracking-source services use: a generation bumped,
 * under the same lock, by the service's own clear path ([clear]).
 */
internal class SettingsAccountGeneration : SettingsWipeGuard {
    private val lock = SynchronizedObject()
    private var value = 0L

    override fun generation(): Long = synchronized(lock) { value }

    /** The service's account-state clear, run under the guard's lock with the generation bumped first. */
    fun clear(block: () -> Unit): Unit = synchronized(lock) {
        value++
        block()
    }

    override fun runIfUnwiped(sentAt: Long, block: () -> Unit): Boolean = synchronized(lock) {
        if (value != sentAt) return@synchronized false
        block()
        true
    }
}

/**
 * The bookkeeping a confirmed settings write owes when its result section is refused: [block],
 * run under [guard] with the generation read when the send started ([sentAt]). [block] itself
 * must be keyed to the send's captured identity (its token / account and slot) and must only
 * settle debts that existed when the send started, never one recorded after it.
 */
internal class GuardedDeliveredBookkeeping(
    val guard: SettingsWipeGuard,
    val sentAt: Long,
    val block: () -> Unit,
)

/** How [completeConfirmedSettingsWrite] settled a confirmed write. */
internal enum class ConfirmedWriteSettled {
    /** The result section committed: [inSection] ran, exactly the base's bookkeeping. */
    InSection,
    /** The result section was refused and the guarded delivered bookkeeping ran. */
    GuardedOutsideSection,
    /** The result section was refused and the account was wiped since the send started (or nothing was owed): nothing ran. */
    Dropped,
}

/**
 * W4 (review C2 r4, part C, finding 3): the ONE completion of a bound settings write whose send was
 * confirmed (a 2xx from the session-bound path, or a library call that returned). The write is
 * delivered whatever happens to its result section, as in the base: [inSection] (the base's result
 * bookkeeping, unchanged) runs in the result section on [stamp]; if that section is refused, the
 * caller's delivered bookkeeping still runs, but only as [whenRefused]: keyed to the send's
 * identity, guarded by the account wipe, and unable to erase a debt recorded after the send
 * started. Callers report the write as delivered in every case; a failed send never comes here.
 *
 * The home-catalog and tracking-source services complete every bound write here. Another bound
 * settings write (ProfileSettingsSync, ProviderCredentialSync) can adopt it by calling it after
 * its confirmed send with its result section's body as [inSection] and its own identity-guarded
 * delivered path as [whenRefused] (its wipe generation behind a [SettingsWipeGuard]).
 */
internal fun completeConfirmedSettingsWrite(
    stamp: WorkStamp,
    site: String,
    what: String,
    slot: Int,
    inSection: () -> Unit,
    whenRefused: GuardedDeliveredBookkeeping?,
): ConfirmedWriteSettled {
    val result = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, site) { _ -> inSection() }
    logSettingsSectionRefused(what, slot, result)
    if (result is CommitResult.Committed) return ConfirmedWriteSettled.InSection
    val ran = whenRefused?.let { it.guard.runIfUnwiped(it.sentAt, it.block) } ?: false
    settingsSyncLog.i { "[SettingsSync] $what delivered outside its section slot=$slot settled=$ran" }
    return if (ran) ConfirmedWriteSettled.GuardedOutsideSection else ConfirmedWriteSettled.Dropped
}

/**
 * W4 (spec 10.6; review C2 r5, part B, finding 1): a settings pull's APPLY section, on [stamp] (a
 * [CommitKind.LocalWrite] [IdentityGate.commitBound]), run IN PLACE on the caller, synchronously,
 * with no dispatch and no suspension between the response and the apply, exactly as the base
 * applied: a main-thread user edit queued after the response can never run before the apply and
 * then be overwritten by it. (Round 4 dispatched the section to `Dispatchers.Default`; that
 * suspended a main caller and opened exactly that window.)
 *
 * The rule that an apply never runs on the main thread (it holds the commit lock and reaches code,
 * such as a changed TMDB language's `MetaDetailsRepository.clear()`, whose `Main.immediate` launch
 * would run inline inside it) is now a CHECK, not a thread move: in barrier mode, when
 * [SettingsApplyThreadCheck.enabled] (debug builds; tests set it), a caller whose coroutine
 * context's interceptor is a [MainCoroutineDispatcher] (`Dispatchers.Main`, `Main.immediate`, a
 * test's `setMain`) is a programming error, logged at error level with the site. The check reads
 * only the caller's context: it never touches `Dispatchers.Main`, so it cannot throw on a platform
 * or test without a main dispatcher. In every build the section then runs in place. Base mode:
 * on the caller, as before, no check.
 */
internal suspend fun <T> commitSettingsApplyInPlace(stamp: WorkStamp?, site: String, block: (BoundScope) -> T): CommitResult<T> {
    if (IdentityGate.barrierMode && SettingsApplyThreadCheck.enabled &&
        currentCoroutineContext()[ContinuationInterceptor] is MainCoroutineDispatcher
    ) {
        settingsSyncLog.e { "[SettingsSync] apply section entered on the main dispatcher site=$site: call the pull off the main thread" }
        SettingsApplyThreadCheck.reportedForTest?.invoke(site)
    }
    return IdentityGate.commitBound(stamp, CommitKind.LocalWrite, site, block)
}

/** W4 (review C2 r5, part B, finding 1): the debug check of [commitSettingsApplyInPlace]. */
internal object SettingsApplyThreadCheck {
    /** On in debug builds; tests set it. */
    @Volatile
    var enabled: Boolean = AppBuildConfig.IS_DEBUG_BUILD

    /** Test hook: called with the site whenever the check reports. Null in production. */
    @Volatile
    var reportedForTest: ((site: String) -> Unit)? = null
}

/** W4 (10.4): one console line for a section refused on its stamp; no value, key, token or URL. */
internal fun logSettingsSectionRefused(what: String, slot: Int, result: CommitResult<*>) {
    if (result is CommitResult.Rejected) settingsSyncLog.i { "[SettingsSync] $what refused slot=$slot reason=${result.reason}" }
}

private val settingsSyncLog = Logger.withTag("SettingsSync")

/**
 * Pure merge of the shared-namespace remote blob with this client's local payload: remote entries
 * first, local overwrites on key collision — so unknown remote fields survive a push. Kept
 * top-level so it is unit-testable without touching the services' network/auth state.
 */
internal fun mergeSharedSettingsJson(
    remoteJson: JsonObject?,
    localJson: JsonObject,
): JsonObject = buildJsonObject {
    remoteJson?.forEach { (key, value) -> put(key, value) }
    localJson.forEach { (key, value) -> put(key, value) }
}
