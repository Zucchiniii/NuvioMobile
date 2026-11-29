package com.nuvio.app.core.sync

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionRpc
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.features.profiles.ProfileRepository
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
