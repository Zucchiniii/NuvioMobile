package com.nuvio.app.features.simkl

import co.touchlab.kermit.Logger
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityState
import com.nuvio.app.core.identity.LiveView
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import io.ktor.http.encodeURLParameter
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Simkl authentication for the tvOS fork.
 *
 * Upstream's `SimklAuthRepository` runs redirect OAuth2 + PKCE against a `nuvio://auth/simkl`
 * custom-scheme callback. tvOS can neither hand off to a browser nor receive a URL-scheme callback,
 * so that repository is not ported — this is fork-authored code implementing Simkl's **PIN flow**,
 * the one Simkl publishes for TVs. See `SimklAuthModels.kt` for the wire format and for why Trakt's
 * status-code polling ladder does not apply (Simkl signals state in the body of an HTTP 200).
 *
 * Structurally this mirrors `TraktAuthRepository`: same [SupervisorJob] + [Dispatchers.Default] +
 * [uncaughtCoroutineLogger] scope, same `onStartDeviceFlow` / `runDeviceFlow` /
 * `cancelDeviceFlowInternal` shape, same per-profile credential isolation, same
 * `runCatching { … }.onFailure { if (it is CancellationException) throw it; … }` idiom.
 *
 * Threading note (inherited from Trakt and from upstream Simkl): in base mode the mutable auth
 * fields are not guarded by a lock. `authorizedAccessToken` / `onUnauthorizedResponse` are
 * non-suspend because `SimklApiClient` takes them as plain function references, and they are only
 * ever reached from the sync spine's single serialized request path.
 *
 * W4 C3 (docs/batch-scope-identity-spec.md, 10.16.3), tvOS barrier mode (`IdentityGate.barrierMode`):
 * the auth state, the UI state and the credential generation are read and written only under
 * [authLock], and written only inside one publication step ([admitted]: the commit lock, then
 * [authLock], deciding with `simklPublication`). Lock order: commit → [authLock] →
 * `SimklSyncRepository.saveLock` → `stateLock` → storage. Requests carry a captured
 * [SimklCredential]; a 401, an expiry and a disconnect touch only that credential's profile and
 * generation. Every changed entry branches at its top; the base bodies are today's.
 */
object SimklAuthRepository : TrackingAuthProvider {
    private const val PIN_PATH = "/oauth/pin"
    private const val TOKEN_EXPIRY_SKEW_MS = SIMKL_TOKEN_EXPIRY_SKEW_MS

    private val log = Logger.withTag("SimklAuth")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("SimklAuthRepository"))

    private val _uiState = MutableStateFlow(SimklAuthUiState())
    val uiState: StateFlow<SimklAuthUiState> = _uiState.asStateFlow()

    private val _isAuthenticated = MutableStateFlow(false)
    override val isAuthenticated: StateFlow<Boolean> = _isAuthenticated.asStateFlow()

    // Same capability set as upstream's Simkl descriptor (no COMMENTS, no RECOMMENDATIONS — Simkl
    // exposes neither), under TrackingProviderId.SIMKL.
    override val descriptor = TrackingProviderDescriptor(
        id = TrackingProviderId.SIMKL,
        displayName = "Simkl",
        capabilities = setOf(
            TrackingCapability.AUTHENTICATION,
            TrackingCapability.LIBRARY_READ,
            TrackingCapability.LIBRARY_WRITE,
            TrackingCapability.WATCHED_READ,
            TrackingCapability.WATCHED_WRITE,
            TrackingCapability.PROGRESS_READ,
            TrackingCapability.PROGRESS_WRITE,
            TrackingCapability.SCROBBLE,
        ),
    )

    init {
        TrackingProviderRegistry.register(this)
    }

    private var hasLoaded = false
    private var currentProfileId: Int = 1
    private var profileGeneration: Long = 0L
    private var authState = SimklAuthState()

    private var deviceFlowJob: Job? = null
    private var deviceFlowGeneration: Long = 0L
    private var deviceUserCode: String? = null
    private var deviceVerificationUrl: String? = null
    private var deviceExpiresAtMillis: Long? = null

    /**
     * Barrier mode (10.16.3, revision 44): the stamp and profile of the flow whose fields are
     * stored, set by the start step and cleared with the fields. In memory only; under [authLock].
     */
    private var deviceFlowStamp: WorkStamp? = null
    private var deviceFlowProfile: Int? = null

    // TrackingAuthProvider speaks the provider-neutral (no-argument) lifecycle; the fork's
    // per-profile auth isolation lives in the `profileId` overloads below, which stay the
    // authoritative entry points. The no-argument overrides resolve the active profile and
    // delegate, so registry-driven calls cannot silently load another profile's credentials.
    override fun ensureLoaded() {
        ensureLoaded(ProfileRepository.activeProfileId)
    }

    override fun ensureLoaded(profileId: Int) {
        if (IdentityGate.barrierMode) {
            ensureLoadedBarrier(profileId)
            return
        }
        if (hasLoaded && currentProfileId == profileId) return
        loadFromDisk(profileId)
    }

    override fun onProfileChanged() {
        onProfileChanged(ProfileRepository.activeProfileId)
    }

    fun onProfileChanged(profileId: Int) {
        if (IdentityGate.barrierMode) {
            onProfileChangedBarrier(profileId)
            return
        }
        loadFromDisk(profileId)
    }

    override fun clearLocalState() {
        if (IdentityGate.barrierMode) {
            clearLocalStateBarrier()
            return
        }
        cancelDeviceFlowInternal()
        hasLoaded = false
        currentProfileId = 1
        profileGeneration += 1L
        authState = SimklAuthState()
        publish(isLoading = false, statusMessage = null, errorMessage = null)
    }

    override fun removeStoredProfile(profileId: Int) {
        SimklAuthStorage.removeProfile(profileId)
    }

    fun snapshot(profileId: Int = ProfileRepository.activeProfileId): SimklAuthUiState {
        if (IdentityGate.barrierMode) return snapshotBarrier(profileId)
        ensureLoaded(profileId)
        return _uiState.value
    }

    /** The PIN flow authenticates with a client id alone — there is no secret to configure. */
    fun hasRequiredCredentials(): Boolean =
        (SimklTestHooks.clientIdForTest ?: SimklConfig.CLIENT_ID).isNotBlank()

    // ---------------------------------------------------------------------
    // PIN flow
    // ---------------------------------------------------------------------

    /**
     * Starts Simkl's PIN flow: requests a user code, publishes it via
     * [SimklAuthUiState.deviceUserCode] / [SimklAuthUiState.deviceVerificationUrl], then polls
     * `/oauth/pin/{user_code}` until the user approves it or the code expires.
     */
    fun onStartDeviceFlow(profileId: Int = ProfileRepository.activeProfileId) {
        if (IdentityGate.barrierMode) {
            onStartDeviceFlowBarrier(profileId)
            return
        }
        ensureLoaded(profileId)
        if (!hasRequiredCredentials()) {
            publish(isLoading = false, errorMessage = "Missing Simkl client ID")
            return
        }
        if (deviceFlowJob?.isActive == true) return
        // Captured here, not inside the coroutine: the body starts on another dispatcher, and a
        // generation read there could already reflect a cancel that happened in between.
        deviceFlowGeneration += 1L
        val flowGeneration = deviceFlowGeneration
        val startProfileGeneration = profileGeneration
        deviceFlowJob = scope.launch {
            runDeviceFlow(profileId, flowGeneration, startProfileGeneration)
        }
    }

    fun onCancelDeviceFlow(profileId: Int = ProfileRepository.activeProfileId) {
        if (IdentityGate.barrierMode) {
            onCancelDeviceFlowBarrier(profileId)
            return
        }
        cancelDeviceFlowInternal()
        ensureLoaded(profileId)
        publish(isLoading = false, statusMessage = null, errorMessage = null)
    }

    private suspend fun runDeviceFlow(
        profileId: Int,
        flowGeneration: Long,
        startProfileGeneration: Long,
    ) {
        publish(isLoading = true, statusMessage = null, errorMessage = null)

        val headers = simklRequestHeaders()

        val pinResponse = runCatching {
            httpRequestRaw(
                method = "GET",
                url = pinRequestUrl(),
                headers = headers,
                body = "",
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Simkl PIN request failed: ${error.message}" }
        }.getOrNull()

        val session = pinResponse
            ?.takeIf { response -> response.status in 200..299 }
            ?.let { response ->
                runCatching { json.decodeFromString<SimklPinRequestResponse>(response.body) }
                    .onFailure { error -> log.w { "Invalid Simkl PIN response: ${error.message}" } }
                    .getOrNull()
            }
            ?.let { parsed -> simklPinSession(parsed, SimklPlatformClock.nowEpochMs()) }

        if (!isCurrentDeviceFlow(flowGeneration, startProfileGeneration)) return

        if (session == null) {
            clearDeviceFlowState()
            publish(
                isLoading = false,
                statusMessage = null,
                errorMessage = "Could not start Simkl sign in. Try again.",
            )
            return
        }

        deviceUserCode = session.userCode
        deviceVerificationUrl = session.verificationUrl
        deviceExpiresAtMillis = session.expiresAtEpochMs
        publish(isLoading = false, statusMessage = null, errorMessage = null)

        // Poll cadence comes from Simkl's `interval` (5s); the loop is bounded client-side by
        // `expires_in` (900s). Simkl documents no "denied" state, so nothing short of a token or
        // the deadline ends this loop.
        var intervalSeconds = session.intervalSeconds
        val pollUrl = pinPollUrl(session.userCode)

        while (SimklPlatformClock.nowEpochMs() < session.expiresAtEpochMs) {
            delay(intervalSeconds * 1_000L)
            if (!isCurrentDeviceFlow(flowGeneration, startProfileGeneration)) return

            val poll = runCatching {
                httpRequestRaw(
                    method = "GET",
                    url = pollUrl,
                    headers = headers,
                    body = "",
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                log.w { "Simkl PIN poll failed: ${error.message}" }
            }.getOrNull()

            if (!isCurrentDeviceFlow(flowGeneration, startProfileGeneration)) return

            // The state lives in the JSON body of an HTTP 200 — this is the one place where the
            // Trakt template must not be copied. Status codes only carry transport-level signals:
            // 429 is a back-off hint, anything else non-2xx is transient and bounded by expiry.
            val outcome = when {
                poll == null -> SimklPinPollOutcome.Pending
                poll.status == 429 -> SimklPinPollOutcome.SlowDown
                poll.status == 401 || poll.status == 403 -> SimklPinPollOutcome.Rejected(poll.status)
                poll.status !in 200..299 -> SimklPinPollOutcome.Pending
                else -> simklPinPollOutcome(
                    runCatching { json.decodeFromString<SimklPinPollResponse>(poll.body) }
                        .onFailure { error -> log.w { "Invalid Simkl PIN poll response: ${error.message}" } }
                        .getOrNull(),
                )
            }

            when (outcome) {
                is SimklPinPollOutcome.Authorized -> {
                    clearDeviceFlowState()
                    applyAuthorizedToken(outcome, profileId)
                    return
                }

                SimklPinPollOutcome.SlowDown -> {
                    intervalSeconds = (intervalSeconds + 1).coerceAtMost(SIMKL_PIN_MAX_INTERVAL_SECONDS)
                }

                is SimklPinPollOutcome.Rejected -> {
                    log.w { "Simkl rejected the PIN poll credentials (HTTP ${outcome.status})" }
                    clearDeviceFlowState()
                    publish(
                        isLoading = false,
                        statusMessage = null,
                        errorMessage = "Simkl refused the connection. Check the Simkl client ID and try again.",
                    )
                    return
                }

                SimklPinPollOutcome.Pending -> Unit
            }
        }

        clearDeviceFlowState()
        publish(
            isLoading = false,
            statusMessage = null,
            errorMessage = "The Simkl code expired. Start again to get a new one.",
        )
    }

    private fun cancelDeviceFlowInternal() {
        deviceFlowGeneration += 1L
        deviceFlowJob?.cancel()
        deviceFlowJob = null
        clearDeviceFlowState()
    }

    private fun clearDeviceFlowState() {
        deviceUserCode = null
        deviceVerificationUrl = null
        deviceExpiresAtMillis = null
    }

    /**
     * True while the in-flight poll loop is still the current one. Guards every mutation after a
     * suspension point so a cancelled flow (profile switch, `clearLocalState`, explicit cancel)
     * cannot publish over the state its replacement just installed.
     */
    private fun isCurrentDeviceFlow(flowGeneration: Long, startProfileGeneration: Long): Boolean =
        flowGeneration == deviceFlowGeneration && startProfileGeneration == profileGeneration

    private suspend fun applyAuthorizedToken(
        outcome: SimklPinPollOutcome.Authorized,
        profileId: Int = currentProfileId,
    ) {
        val nowEpochMs = SimklPlatformClock.nowEpochMs()
        authState = SimklAuthState(
            accessToken = outcome.accessToken,
            tokenType = outcome.tokenType,
            // Simkl's PIN success payload normally omits `expires_in`; honour it when present.
            tokenExpiresAtEpochMs = outcome.expiresInSeconds
                ?.let { seconds -> nowEpochMs + seconds * 1_000L },
            connectedAtEpochMs = nowEpochMs,
        )
        persist(profileId)
        publish(
            isLoading = false,
            statusMessage = "Connected to Simkl",
            errorMessage = null,
        )
        fetchAndStoreUserSettings(profileId)
        SimklSyncRepository.refreshAsync(
            intent = TrackingRefreshIntent.INVALIDATED,
            origin = SimklRefreshOrigin.AUTHORIZATION,
        )
    }

    // ---------------------------------------------------------------------
    // Token access / invalidation (SimklApiClient wiring)
    // ---------------------------------------------------------------------

    /** Passed to `SimklApiClient` as its `accessToken: () -> String?` — must stay non-suspend. */
    internal fun authorizedAccessToken(): String? {
        ensureLoaded()
        val token = authState.accessToken?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val expiresAt = authState.tokenExpiresAtEpochMs
        if (expiresAt != null && SimklPlatformClock.nowEpochMs() >= expiresAt - TOKEN_EXPIRY_SKEW_MS) {
            invalidateCredentials("Your Simkl authorization expired. Connect Simkl again.")
            return null
        }
        return token
    }

    /** Passed to `SimklApiClient` as its `onUnauthorized: () -> Unit` — must stay non-suspend. */
    internal fun onUnauthorizedResponse() {
        invalidateCredentials("Simkl rejected the saved authorization. Connect Simkl again.")
    }

    private fun invalidateCredentials(message: String) {
        val profileId = currentProfileId
        cancelDeviceFlowInternal()
        authState = SimklAuthState()
        persist(profileId)
        SimklSyncRepository.clearLocalState()
        publish(isLoading = false, statusMessage = null, errorMessage = message)
    }

    // ---------------------------------------------------------------------
    // Account
    // ---------------------------------------------------------------------

    /**
     * There is no Simkl revoke endpoint for PIN-issued tokens (and no refresh token to invalidate),
     * so disconnecting is purely local — unlike Trakt's, this needs no coroutine.
     */
    fun onDisconnectRequested(profileId: Int = ProfileRepository.activeProfileId) {
        if (IdentityGate.barrierMode) {
            onDisconnectRequestedBarrier(profileId)
            return
        }
        ensureLoaded(profileId)
        cancelDeviceFlowInternal()
        authState = SimklAuthState()
        persist(profileId)
        SimklSyncRepository.clearLocalState()
        publish(
            isLoading = false,
            statusMessage = "Disconnected from Simkl",
            errorMessage = null,
        )
    }

    suspend fun refreshUserSettings(profileId: Int = ProfileRepository.activeProfileId): String? {
        if (IdentityGate.barrierMode) return refreshUserSettingsBarrier(profileId)
        ensureLoaded(profileId)
        authorizedAccessToken() ?: return null
        return if (fetchAndStoreUserSettings(profileId)) authState.username else null
    }

    /**
     * Called by the sync spine with the `activities` settings watermark, so `/users/settings` is
     * only re-read when Simkl says the account actually changed.
     */
    internal suspend fun synchronizeUserSettings(activityWatermark: String?, op: SimklAuthOperation? = null) {
        if (IdentityGate.barrierMode) {
            synchronizeUserSettingsBarrier(activityWatermark, op)
            return
        }
        authorizedAccessToken() ?: return
        val profileId = currentProfileId
        when (simklSettingsRefreshAction(authState, activityWatermark)) {
            SimklSettingsRefreshAction.NONE -> Unit

            SimklSettingsRefreshAction.RECORD_WATERMARK -> {
                authState = authState.copy(settingsActivityWatermark = activityWatermark)
                persist(profileId)
            }

            SimklSettingsRefreshAction.FETCH -> {
                fetchAndStoreUserSettings(profileId, activityWatermark)
            }
        }
    }

    private suspend fun fetchAndStoreUserSettings(
        profileId: Int = currentProfileId,
        activityWatermark: String? = null,
    ): Boolean {
        if (IdentityGate.barrierMode) {
            // W4 C3 (10.16.3): a null operation at an inner function begins one here.
            val op = beginAuthOperation(IdentityGate.stamp(), requested = null, site = "simklSettingsFetch") ?: return false
            return fetchAndStoreUserSettings(op, activityWatermark) != null
        }
        val requestedGeneration = profileGeneration
        val response = try {
            SimklApi.client.execute(
                SimklApiRequest(
                    method = SimklHttpMethod.POST,
                    path = "/users/settings",
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w { "Failed to fetch Simkl user settings: ${error.message}" }
            return false
        }

        if (requestedGeneration != profileGeneration) return false

        val settings = runCatching { json.decodeFromString<SimklUserSettingsResponse>(response.body) }
            .onFailure { error -> log.w { "Invalid Simkl user settings response: ${error.message}" } }
            .getOrNull() ?: return false

        authState = authState.copy(
            username = settings.user?.name,
            accountId = settings.account?.id,
            hasFetchedUserSettings = true,
            settingsActivityWatermark = activityWatermark ?: authState.settingsActivityWatermark,
        )
        persist(profileId)
        publish()
        return true
    }

    // ---------------------------------------------------------------------
    // W4 C3: barrier mode (docs/batch-scope-identity-spec.md, 10.16.3)
    // ---------------------------------------------------------------------

    private const val EXPIRED_MESSAGE = "Your Simkl authorization expired. Connect Simkl again."
    private const val REJECTED_MESSAGE = "Simkl rejected the saved authorization. Connect Simkl again."

    /**
     * Barrier mode: guards [hasLoaded], [currentProfileId], [authState], the device-flow fields,
     * [credentialGeneration] and every [publish]. Taken only inside the commit lock or alone (the
     * account wipe); nothing under it takes the commit lock or suspends.
     */
    private val authLock = SynchronizedObject()

    /**
     * Barrier mode: moves by one under [authLock] at every credential change (10.16.3 generation
     * table): profile load, 401 clear, expiry clear, disconnect, account wipe (and, with the device
     * flow, install). A captured [SimklCredential] is current only while it is unchanged.
     */
    private var credentialGeneration: Long = 0L

    /** "<site>|<reason>|<credential generation>" already logged. Under [authLock]. */
    private val loggedOnce = mutableSetOf<String>()

    private fun logOnceLocked(key: String, message: () -> String) {
        if (loggedOnce.add("$key|$credentialGeneration")) log.i { message() }
    }

    private fun logOnce(key: String, message: () -> String) {
        synchronized(authLock) { logOnceLocked(key, message) }
    }

    /**
     * The publication step (10.16.3): [effect] runs under the commit lock and [authLock] iff
     * `simklPublication` applies for [effectProfile] against the gate's live slot (and, for a flow
     * effect, the flow's generations and original stamp). [effect] must not suspend, take the commit
     * lock or call [admitted]; it calls only `*Locked` helpers, [persist] and [publish]. Never call
     * this while holding [authLock] or a sync lock.
     */
    private fun <T> admitted(effectProfile: Int, flow: SimklFlowCheck, site: String, effect: () -> T): SimklAdmitted<T> =
        admittedInView(effectProfile, flow, site) { effect() }

    /**
     * [admitted], with the step's [LiveView] handed to [effect] (the retired-flow check in load and
     * start steps reads it). The view is valid only inside [effect].
     */
    private fun <T> admittedInView(effectProfile: Int, flow: SimklFlowCheck, site: String, effect: (LiveView) -> T): SimklAdmitted<T> =
        IdentityGate.withLiveView { view ->
            synchronized(authLock) {
                val current = SimklFlowGen(flow = deviceFlowGeneration, profile = profileGeneration)
                when (val decision = simklPublication(effectProfile, view.slot, flow.against(current, view::commits))) {
                    SimklPublication.Apply -> SimklAdmitted.Applied(effect(view))
                    is SimklPublication.Drop -> {
                        // Fix round 2 (review B2): a dropped LOAD is routine, so it is silent for a
                        // profile with no Simkl credential and no flow; every other drop is logged.
                        if (!isRoutineLoadSite(site) || mayHaveCredentialOrFlowLocked(effectProfile)) {
                            logOnceLocked("$site|${decision.reason}") {
                                "[Simkl] $site dropped profile=$effectProfile reason=${decision.reason}"
                            }
                        }
                        SimklAdmitted.Dropped(decision.reason)
                    }
                }
            }
        }

    private fun <T> CommitResult<T>.committedOrNull(): T? = (this as? CommitResult.Committed)?.value

    /** The load sites whose drop (a closed gate during a load) is routine (fix round 2, review B2). */
    private fun isRoutineLoadSite(site: String): Boolean =
        site == "simklLoad" || site == "simklReload" || site == "simklSnapshot"

    /**
     * Best-effort, for quieting routine log lines only (fix round 2, review B2): false when
     * [profileId] has no Simkl credential (the loaded state, or else its stored payload) and no
     * device flow is in progress. Takes [authLock] alone; never call it under a sync lock.
     */
    internal fun mayHaveCredentialOrFlow(profileId: Int): Boolean =
        synchronized(authLock) { mayHaveCredentialOrFlowLocked(profileId) }

    /** [mayHaveCredentialOrFlow] under [authLock] (reads the profile's stored payload when it is not loaded). */
    private fun mayHaveCredentialOrFlowLocked(profileId: Int): Boolean {
        if (deviceFlowJob?.isActive == true || deviceFlowStamp != null) return true
        if (hasLoaded && currentProfileId == profileId) return !authState.accessToken.isNullOrBlank()
        val payload = SimklAuthStorage.loadPayload(profileId)?.trim().orEmpty()
        if (payload.isEmpty()) return false
        val stored = runCatching { json.decodeFromString<SimklAuthState>(payload) }.getOrNull() ?: return true
        return !stored.accessToken.isNullOrBlank()
    }

    /** The loaded profile as the capture and credential checks see it. Under [authLock]. */
    private fun loadedProfileLocked(): Int? = if (hasLoaded) currentProfileId else null

    /** Whether [credential] is still the loaded one (profile, generation, token). Under [authLock]. */
    private fun credentialCurrentLocked(credential: SimklCredential): Boolean =
        simklCredentialCurrent(credential, loadedProfileLocked(), credentialGeneration, authState.accessToken)

    /**
     * Runs [block] under [authLock] with whether [credential] is current (10.16.3,
     * `withCurrentCredential`). A read: no write. Called inside a bound section (commit → [authLock]);
     * [block] may take `SimklSyncRepository.stateLock` and nothing else.
     */
    internal fun <T> withCurrentCredential(credential: SimklCredential, block: (Boolean) -> T): T =
        synchronized(authLock) { block(credentialCurrentLocked(credential)) }

    /** today's `loadFromDisk`, plus the credential-generation bump. Inside a publication step. */
    private fun loadLocked(profileId: Int) {
        loadFromDisk(profileId)
        // loadFromDisk cancelled the flow and cleared its fields; the stored flow identity goes with them.
        deviceFlowStamp = null
        deviceFlowProfile = null
        credentialGeneration += 1L
    }

    /** today's `invalidateCredentials` with an explicit destination and the bump. Inside a publication step. */
    private fun invalidateLocked(profileId: Int, message: String) {
        cancelDeviceFlowInternalLocked()
        authState = SimklAuthState()
        credentialGeneration += 1L
        persist(profileId)
        SimklSyncRepository.clearLocalStateFor(profileId)
        publish(isLoading = false, statusMessage = null, errorMessage = message)
    }

    // --- Capture -----------------------------------------------------------

    /**
     * The capture section (10.16.3, Capture): `commitBound(stamp, RemoteSend)`, then the publication
     * step for the stamp's slot, then [captureLocked]. [readSnapshot] (snapshot operations only) runs
     * inside that step under [authLock] and must take only `SimklSyncRepository.stateLock`: it
     * returns the snapshot rows' inputs and, read in the same `stateLock` hold, the operation's input
     * ([SimklSnapshotRead.value]). Null on any outcome but `Capture` (logged once per site and reason).
     */
    internal fun <S> beginCapture(
        stamp: WorkStamp?,
        requested: Int?,
        site: String,
        readSnapshot: (() -> SimklSnapshotRead<S>)?,
    ): SimklCaptured<S>? {
        if (stamp == null) {
            // Fix round 3 (review r3 finding 2): silent for a profile with no credential and no flow.
            if (mayHaveCredentialOrFlow(requested ?: ProfileRepository.activeProfileId)) {
                logOnce("$site|noStamp") { "[Simkl] $site refused reason=noStamp" }
            }
            return null
        }
        // Simkl simply not connected (row 2, NoCredential) is the normal state of a disconnected
        // profile, not a refusal: it logs nothing (10.16.8 S1: no `[Simkl]` line at all).
        var noCredential = false
        val captured = IdentityGate.commitBound(stamp, CommitKind.RemoteSend, site) { scope ->
            admitted(scope.stamp.token.scope.slot, SimklFlowCheck.NoFlow, site) {
                captureLocked(scope.stamp, requested, site, readSnapshot) { noCredential = true }
            }.valueOrNull()
        }.committedOrNull()
        // Fix round 3 (review r3 finding 2): a refusal before the token row (a stale stamp in a window)
        // is silent for a profile with no credential and no flow; checked with no lock held.
        if (captured == null && !noCredential && mayHaveCredentialOrFlow(stamp.token.scope.slot)) {
            logOnce("$site|refused") { "[Simkl] $site capture refused profile=${stamp.token.scope.slot}" }
        }
        return captured
    }

    /** [beginCapture] for the settings fetch and store and the watermark (no snapshot rows). */
    internal fun beginAuthOperation(stamp: WorkStamp?, requested: Int?, site: String): SimklAuthOperation? =
        beginCapture<Unit>(stamp, requested, site, readSnapshot = null)?.let { SimklAuthOperation(it.credential) }

    /**
     * `simklCapture` applied inside the publication step: row 0 refuses another requested profile;
     * row 1 loads the stamp's slot here and decides once more; an expired token is cleared in this
     * same step (F10). Under the commit lock and [authLock].
     */
    private fun <S> captureLocked(
        stamp: WorkStamp,
        requested: Int?,
        site: String,
        readSnapshot: (() -> SimklSnapshotRead<S>)?,
        onNoCredential: () -> Unit,
    ): SimklCaptured<S>? {
        val slot = stamp.token.scope.slot
        var afterLoad = false
        while (true) {
            val read = readSnapshot?.invoke()
            val outcome = simklCapture(
                SimklCaptureInput(
                    requested = requested,
                    stampSlot = slot,
                    loadedProfile = loadedProfileLocked(),
                    token = authState.accessToken,
                    expiresAtMs = authState.tokenExpiresAtEpochMs,
                    nowMs = SimklPlatformClock.nowEpochMs(),
                    snapshot = read?.side,
                    afterLoad = afterLoad,
                    expirySkewMs = TOKEN_EXPIRY_SKEW_MS,
                ),
            )
            when (outcome) {
                SimklCaptureOutcome.LoadThenDecide -> {
                    loadLocked(slot)
                    afterLoad = true
                }

                SimklCaptureOutcome.ExpiredClear -> {
                    SimklTestHooks.pause(SimklTestHooks.AFTER_EXPIRY_DECISION)
                    invalidateLocked(slot, EXPIRED_MESSAGE)
                    logOnceLocked("$site|expired") { "[Simkl] $site expired credential cleared profile=$slot" }
                    return null
                }

                is SimklCaptureOutcome.Capture ->
                    return SimklCaptured(SimklCredential(stamp, slot, credentialGeneration, outcome.accessToken), read?.value)

                SimklCaptureOutcome.NoCredential -> {
                    // Not connected: no log line (beginCapture is told, so it prints none either).
                    onNoCredential()
                    return null
                }

                else -> {
                    logOnceLocked("$site|$outcome") { "[Simkl] $site refused profile=$slot reason=$outcome" }
                    return null
                }
            }
        }
    }

    /**
     * The client's capture for an authenticated request sent without an operation (10.16.3: a null
     * operation at an inner function begins one there, `requested = null`).
     */
    internal fun captureForRequest(): SimklCredential? =
        beginAuthOperation(IdentityGate.stamp(), requested = null, site = "simklRequest")?.credential

    // --- Send and 401 --------------------------------------------------------

    /**
     * The pre-send check (10.16.3, Send): the stamp commits for a remote send and [credential] is
     * still the loaded one. A read under [authLock]; no write.
     */
    internal fun preSendCheck(credential: SimklCredential): SimklPreSend {
        var current = false
        val committed = IdentityGate.commitBound(credential.stamp, CommitKind.RemoteSend, "simklPreSend") {
            current = withCurrentCredential(credential) { it }
        } is CommitResult.Committed
        val decision = simklPreSend(simklProceed(identityCommits = committed, credentialCurrent = current))
        if (decision is SimklPreSend.Abort) {
            logOnce("simklPreSend|${decision.reason}") {
                "[Simkl] request aborted profile=${credential.profileId} reason=${decision.reason}"
            }
        }
        return decision
    }

    /**
     * The 401 rule (10.16.3): invalidate only [credential]'s generation on its own profile, in one
     * publication step; a stale credential or identity (decision BQ (a): a profile no longer active)
     * is dropped and logged.
     */
    internal fun onCredentialUnauthorized(credential: SimklCredential) {
        var action: SimklUnauthorizedAction = SimklUnauthorizedAction.Drop(SimklStaleReason.Identity)
        IdentityGate.commitBound(credential.stamp, CommitKind.LocalWrite, "simklUnauthorized") {
            admitted(credential.profileId, SimklFlowCheck.NoFlow, "simklUnauthorized") {
                action = simklUnauthorized(simklProceed(identityCommits = true, credentialCurrent = credentialCurrentLocked(credential)))
                if (action == SimklUnauthorizedAction.Invalidate) invalidateLocked(credential.profileId, REJECTED_MESSAGE)
            }
        }
        val dropped = action
        if (dropped is SimklUnauthorizedAction.Drop) {
            logOnce("simklUnauthorized|${dropped.reason}") {
                "[Simkl] unauthorized dropped profile=${credential.profileId} reason=${dropped.reason}"
            }
        }
    }

    // --- Loads (load table) ----------------------------------------------------

    private fun ensureLoadedBarrier(profileId: Int) {
        SimklTestHooks.pause(SimklTestHooks.BEFORE_LOAD_STEP)
        admittedInView(profileId, SimklFlowCheck.NoFlow, "simklLoad") { view ->
            SimklTestHooks.pause(SimklTestHooks.INSIDE_LOAD_STEP)
            flowHygieneLocked(view, retiring = null)
            if (!(hasLoaded && currentProfileId == profileId)) loadLocked(profileId)
        }
    }

    private fun onProfileChangedBarrier(profileId: Int) {
        SimklTestHooks.pause(SimklTestHooks.BEFORE_LOAD_STEP)
        admittedInView(profileId, SimklFlowCheck.NoFlow, "simklReload") { view ->
            SimklTestHooks.pause(SimklTestHooks.INSIDE_LOAD_STEP)
            flowHygieneLocked(view, retiring = null)
            loadLocked(profileId)
        }
    }

    /** The value is read inside the step that admitted it; a refusal returns the neutral default. */
    private fun snapshotBarrier(profileId: Int): SimklAuthUiState =
        admittedInView(profileId, SimklFlowCheck.NoFlow, "simklSnapshot") { view ->
            flowHygieneLocked(view, retiring = null)
            if (!(hasLoaded && currentProfileId == profileId)) loadLocked(profileId)
            SimklTestHooks.pause(SimklTestHooks.BEFORE_SNAPSHOT_RETURN)
            _uiState.value
        }.valueOrNull() ?: SimklAuthUiState()

    /** The account wipe: unconditional, under [authLock] (10.16.3, the one write outside [admitted]). */
    private fun clearLocalStateBarrier() {
        synchronized(authLock) {
            cancelDeviceFlowInternalLocked()
            hasLoaded = false
            currentProfileId = 1
            profileGeneration += 1L
            credentialGeneration += 1L
            authState = SimklAuthState()
            publish(isLoading = false, statusMessage = null, errorMessage = null)
        }
    }

    // --- Device flow (flow table) ---------------------------------------------

    /** Before a PIN session exists, a retired flow's wait is bounded by this (10.16.3, `retireFlow`). */
    private const val FLOW_RETIRE_PRE_SESSION_MS = 15L * 60L * 1_000L

    /** today's `cancelDeviceFlowInternal`, plus the stored flow identity. Inside a step (or the wipe). */
    /** Tests only: the stored flow job (the device-flow tests cancel or join it). */
    internal fun deviceFlowJobForTest(): Job? = synchronized(authLock) { deviceFlowJob }

    private fun cancelDeviceFlowInternalLocked() {
        cancelDeviceFlowInternal()
        deviceFlowStamp = null
        deviceFlowProfile = null
    }

    /** today's `clearDeviceFlowState`, plus the stored flow identity. Inside a step. */
    private fun clearDeviceFlowStateLocked() {
        clearDeviceFlowState()
        deviceFlowStamp = null
        deviceFlowProfile = null
    }

    /** The flow job being retired, as the hygiene compares it (10.16.3, retired-flow hygiene). */
    private class RetiringFlow(val stamp: WorkStamp, val generation: Long, val job: Job?)

    /**
     * The retired-flow hygiene (10.16.3, revisions 44–45; best-effort, P11n): `simklFlowHygiene` over
     * the stored flow, read in this step. [retiring] is the job that retires; null for the fallback
     * callers (load and start steps), for which the retiring flow is the stored one. Under the
     * commit lock and [authLock] ([view] is the step's); no suspension, no credential, no storage.
     */
    private fun flowHygieneLocked(view: LiveView, retiring: RetiringFlow?): SimklHygiene {
        val stored = deviceFlowStamp
        val gateLive = view.slot != null
        val decision = simklFlowHygiene(
            gateLive = gateLive,
            stored = stored != null,
            storedStampCommits = gateLive && stored != null && view.commits(stored),
            isRetiringJob = retiring == null || (stored == retiring.stamp && deviceFlowGeneration == retiring.generation),
            liveIsFlowProfile = gateLive && view.slot == deviceFlowProfile && hasLoaded && currentProfileId == deviceFlowProfile,
        )
        if (decision == SimklHygiene.Clear) {
            val job = deviceFlowJob
            if (retiring == null) {
                // The stored flow's stamp no longer commits, so none of its effects can apply; a job
                // still running for it (not yet at its next check) is ended here.
                job?.cancel()
                deviceFlowJob = null
            } else if (job === retiring.job) {
                deviceFlowJob = null
            }
            clearDeviceFlowStateLocked()
            publish(isLoading = false, statusMessage = null, errorMessage = null)
            logOnceLocked("simklFlowHygiene|clear|${stored.hashCode()}") { "[Simkl] retired flow cleared profile=${view.slot}" }
        }
        return decision
    }

    private fun onStartDeviceFlowBarrier(profileId: Int) {
        val stamp = IdentityGate.stamp()
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        if (stamp == null || !simklEntryAdmits(requested = profileId, acting = stamp.token.scope.slot)) {
            logOnce("simklFlowStart|entry") { "[Simkl] flow start refused profile=$profileId reason=entry" }
            return
        }
        val done = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "simklFlowStart") {
            admittedInView(profileId, SimklFlowCheck.NoFlow, "simklFlowStart") { view ->
                if (!(hasLoaded && currentProfileId == profileId)) loadLocked(profileId)
                flowHygieneLocked(view, retiring = null)
                if (!hasRequiredCredentials()) {
                    publish(isLoading = false, errorMessage = "Missing Simkl client ID")
                    return@admittedInView
                }
                if (deviceFlowJob?.isActive == true) return@admittedInView
                // No job is active, so any stored code, URL and expiry belong to an ended (possibly
                // retired) flow: cleared before the loading publication, which cannot republish them.
                clearDeviceFlowStateLocked()
                deviceFlowGeneration += 1L
                val flowGeneration = deviceFlowGeneration
                val startProfileGeneration = profileGeneration
                deviceFlowStamp = stamp
                deviceFlowProfile = profileId
                publish(isLoading = true, statusMessage = null, errorMessage = null)
                SimklTestHooks.pause(SimklTestHooks.INSIDE_FLOW_START)
                val startedAt = SimklPlatformClock.nowEpochMs()
                deviceFlowJob = scope.launch {
                    runDeviceFlowBarrier(profileId, flowGeneration, startProfileGeneration, flowStamp = stamp, startedAtMs = startedAt)
                }
            }.valueOrNull()
        }.committedOrNull()
        if (done == null) logOnce("simklFlowStart|refused") { "[Simkl] flow start refused profile=$profileId" }
    }

    private fun onCancelDeviceFlowBarrier(profileId: Int) {
        val stamp = IdentityGate.stamp()
        SimklTestHooks.pause(SimklTestHooks.BEFORE_FLOW_CANCEL)
        if (stamp == null || !simklEntryAdmits(requested = profileId, acting = stamp.token.scope.slot)) {
            logOnce("simklFlowCancel|entry") { "[Simkl] flow cancel refused profile=$profileId reason=entry" }
            return
        }
        val done = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "simklFlowCancel") {
            admitted(profileId, SimklFlowCheck.NoFlow, "simklFlowCancel") {
                if (!(hasLoaded && currentProfileId == profileId)) {
                    logOnceLocked("simklFlowCancel|notLoaded") { "[Simkl] flow cancel refused profile=$profileId reason=notLoaded" }
                    return@admitted false
                }
                cancelDeviceFlowInternalLocked()
                publish(isLoading = false, statusMessage = null, errorMessage = null)
                true
            }.valueOrNull()
        }.committedOrNull()
        if (done == null) logOnce("simklFlowCancel|refused") { "[Simkl] flow cancel refused profile=$profileId" }
    }

    /** The PIN endpoints: `httpRequestRaw`, or the test engine when one is set. */
    private suspend fun pinRequest(url: String, headers: Map<String, String>) =
        SimklTestHooks.pinEngineForTest?.execute("GET", url, headers, "")
            ?: httpRequestRaw(method = "GET", url = url, headers = headers, body = "")

    /**
     * today's `runDeviceFlow` (barrier mode, 10.16.3 flow table): every flow-state effect is one
     * [admitted] step carrying the flow's generations and original stamp; a dropped step ends the
     * job through [retireFlow]. Nothing is held across the delay or a request. The loading
     * publication moved into the start step.
     */
    private suspend fun runDeviceFlowBarrier(
        profileId: Int,
        flowGeneration: Long,
        startProfileGeneration: Long,
        flowStamp: WorkStamp,
        startedAtMs: Long,
    ) {
        val expected = SimklFlowCheck.Expected(SimklFlowGen(flowGeneration, startProfileGeneration), flowStamp)
        var deadline = startedAtMs + FLOW_RETIRE_PRE_SESSION_MS

        fun <T> flowStep(site: String, effect: () -> T): SimklAdmitted<T> {
            SimklTestHooks.pause(SimklTestHooks.BEFORE_FLOW_EFFECT)
            return admitted(profileId, expected, site) {
                SimklTestHooks.pause(SimklTestHooks.AFTER_FLOW_CHECK)
                effect()
            }
        }

        suspend fun retire(site: String, result: SimklAdmitted<*>): Boolean {
            val dropped = result as? SimklAdmitted.Dropped ?: return false
            retireFlow(flowStamp, flowGeneration, profileId, deadline, site, dropped.reason)
            return true
        }

        val headers = simklRequestHeaders()

        val pinResponse = runCatching {
            pinRequest(pinRequestUrl(), headers)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Simkl PIN request failed: ${error.message}" }
        }.getOrNull()

        val session = pinResponse
            ?.takeIf { response -> response.status in 200..299 }
            ?.let { response ->
                runCatching { json.decodeFromString<SimklPinRequestResponse>(response.body) }
                    .onFailure { error -> log.w { "Invalid Simkl PIN response: ${error.message}" } }
                    .getOrNull()
            }
            ?.let { parsed -> simklPinSession(parsed, SimklPlatformClock.nowEpochMs()) }

        if (session == null) {
            retire("simklFlowNoSession", flowStep("simklFlowNoSession") {
                clearDeviceFlowStateLocked()
                publish(
                    isLoading = false,
                    statusMessage = null,
                    errorMessage = "Could not start Simkl sign in. Try again.",
                )
            })
            return
        }

        val published = flowStep("simklFlowCode") {
            deviceUserCode = session.userCode
            deviceVerificationUrl = session.verificationUrl
            deviceExpiresAtMillis = session.expiresAtEpochMs
            publish(isLoading = false, statusMessage = null, errorMessage = null)
        }
        deadline = session.expiresAtEpochMs
        if (retire("simklFlowCode", published)) return

        var intervalSeconds = session.intervalSeconds
        val pollUrl = pinPollUrl(session.userCode)

        while (SimklPlatformClock.nowEpochMs() < session.expiresAtEpochMs) {
            delay(intervalSeconds * 1_000L)
            if (retire("simklFlowLoop", flowStep("simklFlowLoop") { true })) return

            val poll = runCatching {
                pinRequest(pollUrl, headers)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                log.w { "Simkl PIN poll failed: ${error.message}" }
            }.getOrNull()

            if (retire("simklFlowPoll", flowStep("simklFlowPoll") { true })) return

            val outcome = when {
                poll == null -> SimklPinPollOutcome.Pending
                poll.status == 429 -> SimklPinPollOutcome.SlowDown
                poll.status == 401 || poll.status == 403 -> SimklPinPollOutcome.Rejected(poll.status)
                poll.status !in 200..299 -> SimklPinPollOutcome.Pending
                else -> simklPinPollOutcome(
                    runCatching { json.decodeFromString<SimklPinPollResponse>(poll.body) }
                        .onFailure { error -> log.w { "Invalid Simkl PIN poll response: ${error.message}" } }
                        .getOrNull(),
                )
            }

            when (outcome) {
                is SimklPinPollOutcome.Authorized -> {
                    val credential = installAuthorizedToken(outcome, profileId, expected)
                    if (credential == null) {
                        logOnce("simklInstall|refused") { "[Simkl] install refused profile=$profileId" }
                        retire("simklInstallRefused", flowStep("simklInstallRefused") {
                            clearDeviceFlowStateLocked()
                            publish(isLoading = false)
                        })
                        return
                    }
                    fetchAndStoreUserSettings(SimklAuthOperation(credential))
                    val refreshStamp = IdentityGate.stamp()
                    scope.launch {
                        SimklSyncRepository.refreshStamped(
                            intent = TrackingRefreshIntent.INVALIDATED,
                            origin = SimklRefreshOrigin.AUTHORIZATION,
                            requested = profileId,
                            stamp = refreshStamp,
                        )
                    }
                    return
                }

                SimklPinPollOutcome.SlowDown -> {
                    intervalSeconds = (intervalSeconds + 1).coerceAtMost(SIMKL_PIN_MAX_INTERVAL_SECONDS)
                }

                is SimklPinPollOutcome.Rejected -> {
                    log.w { "Simkl rejected the PIN poll credentials (HTTP ${outcome.status})" }
                    retire("simklFlowRejected", flowStep("simklFlowRejected") {
                        clearDeviceFlowStateLocked()
                        publish(
                            isLoading = false,
                            statusMessage = null,
                            errorMessage = "Simkl refused the connection. Check the Simkl client ID and try again.",
                        )
                    })
                    return
                }

                SimklPinPollOutcome.Pending -> Unit
            }
        }

        retire("simklFlowExpired", flowStep("simklFlowExpired") {
            clearDeviceFlowStateLocked()
            publish(
                isLoading = false,
                statusMessage = null,
                errorMessage = "The Simkl code expired. Start again to get a new one.",
            )
        })
    }

    /**
     * The install (10.16.3 flow table; today's `applyAuthorizedToken` :346–359): one bound
     * publication step under the flow's original stamp with its flow check. Inside it: the flow
     * cleared, the token stored and persisted to [profileId], "Connected" published, then both
     * generation bumps (the credential's here, the snapshot's through
     * `SimklSyncRepository.bumpGenerationForInstall`, commit → [authLock] → `saveLock` →
     * `stateLock`). Returns the new credential, or null when the install was refused.
     */
    private fun installAuthorizedToken(
        outcome: SimklPinPollOutcome.Authorized,
        profileId: Int,
        expected: SimklFlowCheck.Expected,
    ): SimklCredential? {
        SimklTestHooks.pause(SimklTestHooks.BEFORE_FLOW_EFFECT)
        return IdentityGate.commitBound(expected.flowStamp, CommitKind.LocalWrite, "simklInstall") {
            admitted(profileId, expected, "simklInstall") {
                SimklTestHooks.pause(SimklTestHooks.AFTER_FLOW_CHECK)
                clearDeviceFlowStateLocked()
                val nowEpochMs = SimklPlatformClock.nowEpochMs()
                authState = SimklAuthState(
                    accessToken = outcome.accessToken,
                    tokenType = outcome.tokenType,
                    tokenExpiresAtEpochMs = outcome.expiresInSeconds
                        ?.let { seconds -> nowEpochMs + seconds * 1_000L },
                    connectedAtEpochMs = nowEpochMs,
                )
                persist(profileId)
                publish(
                    isLoading = false,
                    statusMessage = "Connected to Simkl",
                    errorMessage = null,
                )
                credentialGeneration += 1L
                SimklSyncRepository.bumpGenerationForInstall()
                SimklCredential(expected.flowStamp, profileId, credentialGeneration, outcome.accessToken.trim())
            }.valueOrNull()
        }.committedOrNull()
    }

    /**
     * The one exit of a flow job whose step was dropped (10.16.3, `retireFlow`; best-effort, P11n):
     * wait with no lock held until the barrier is Open (bounded by [deadlineMs]), run the hygiene
     * step, retry while the step finds the gate closed again; stop on `Clear`, a terminal `Leave`,
     * cancellation of the job, or the deadline (the load and start fallback covers what remains).
     */
    private suspend fun retireFlow(
        flowStamp: WorkStamp,
        flowGeneration: Long,
        profileId: Int,
        deadlineMs: Long,
        site: String,
        reason: SimklDropReason,
    ) {
        logOnce("simklFlowRetire|$site|$reason") { "[Simkl] flow retired profile=$profileId site=$site reason=$reason" }
        val retiring = RetiringFlow(flowStamp, flowGeneration, currentCoroutineContext()[Job])
        SimklTestHooks.pause(SimklTestHooks.BEFORE_RETIRE_WAIT)
        var lastWake: IdentityState? = null
        while (true) {
            val remaining = deadlineMs - SimklPlatformClock.nowEpochMs()
            val woke = if (remaining <= 0L) {
                null
            } else {
                withTimeoutOrNull(remaining) {
                    IdentityGate.state.first { state -> state.phase is IdentityPhase.Open && state != lastWake }
                }
            }
            if (woke == null) {
                logOnce("simklFlowRetire|deadline") { "[Simkl] retired flow left at its deadline profile=$profileId" }
                return
            }
            lastWake = woke
            SimklTestHooks.pause(SimklTestHooks.AFTER_RETIRE_WAKE)
            SimklTestHooks.pause(SimklTestHooks.BEFORE_FLOW_HYGIENE)
            val outcome = IdentityGate.withLiveView { view ->
                synchronized(authLock) { flowHygieneLocked(view, retiring) }
            }
            if (outcome == SimklHygiene.Leave(SimklHygieneLeave.GateClosed)) continue
            return
        }
    }

    // --- Disconnect ---------------------------------------------------------

    /**
     * What a disconnect was asked to remove (fix round 2, review B1): the profile, the identity
     * stamp and the credential generation, captured together in ONE hold ([captureDisconnectRequest]).
     */
    private class SimklDisconnectRequest(val profileId: Int, val stamp: WorkStamp, val credentialGeneration: Long)

    /**
     * The disconnect's request, as the first thing its entry does, in ONE live-view hold (the
     * commit lock, then [authLock]): the stamp is taken, the entry rule applied and, in the stamped
     * publication step nested in the same hold, the slot loaded if it is not and its credential
     * generation read. Nothing can land between "stamp taken" and "generation read": a replacement
     * credential (an install, a reload) needs the commit lock, so it lands before the stamp (and is
     * the generation read) or after the whole capture (and the clear step drops). Null when refused
     * (logged once, outside the hold).
     */
    private fun captureDisconnectRequest(profileId: Int): SimklDisconnectRequest? {
        var entryRefused = false
        val request = IdentityGate.withLiveView { _ ->
            val stamp = IdentityGate.stamp()
            if (stamp == null || !simklEntryAdmits(requested = profileId, acting = stamp.token.scope.slot)) {
                entryRefused = true
                null
            } else {
                SimklTestHooks.pause(SimklTestHooks.INSIDE_DISCONNECT_CAPTURE)
                IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "simklDisconnect") {
                    admitted(profileId, SimklFlowCheck.NoFlow, "simklDisconnect") {
                        if (!(hasLoaded && currentProfileId == profileId)) loadLocked(profileId)
                        SimklDisconnectRequest(profileId, stamp, credentialGeneration)
                    }.valueOrNull()
                }.committedOrNull()
            }
        }
        if (entryRefused) {
            logOnce("simklDisconnect|entry") { "[Simkl] disconnect refused profile=$profileId reason=entry" }
        } else if (request == null) {
            logOnce("simklDisconnect|refused") { "[Simkl] disconnect refused profile=$profileId" }
        }
        return request
    }

    private fun onDisconnectRequestedBarrier(profileId: Int) {
        // Fix round 2 (review B1): the request (profile, stamp, credential generation) is one value
        // captured in one hold; the clear step below compares the stamp (it commits) and that
        // generation under authLock before either store is cleared.
        val request = captureDisconnectRequest(profileId) ?: return
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        SimklTestHooks.pause(SimklTestHooks.BEFORE_DISCONNECT_STEP)
        val done = IdentityGate.commitBound(request.stamp, CommitKind.LocalWrite, "simklDisconnect") {
            admitted(request.profileId, SimklFlowCheck.NoFlow, "simklDisconnect") {
                if (!(hasLoaded && currentProfileId == request.profileId) || credentialGeneration != request.credentialGeneration) {
                    // Compared under authLock before either store is cleared: the credential this
                    // disconnect was asked to remove was replaced (or the profile reloaded).
                    logOnceLocked("simklDisconnect|credential") {
                        "[Simkl] simklDisconnect dropped profile=${request.profileId} reason=credential"
                    }
                    false
                } else {
                    SimklTestHooks.pause(SimklTestHooks.BEFORE_DISCONNECT_CLEAR)
                    cancelDeviceFlowInternalLocked()
                    authState = SimklAuthState()
                    credentialGeneration += 1L
                    persist(request.profileId)
                    SimklSyncRepository.clearLocalStateFor(request.profileId)
                    publish(
                        isLoading = false,
                        statusMessage = "Disconnected from Simkl",
                        errorMessage = null,
                    )
                    true
                }
            }.valueOrNull()
        }.committedOrNull()
        if (done == null) logOnce("simklDisconnect|refused") { "[Simkl] disconnect refused profile=${request.profileId}" }
    }

    // --- Settings (auth sinks) ------------------------------------------------

    private suspend fun refreshUserSettingsBarrier(profileId: Int): String? {
        val stamp = IdentityGate.stamp()
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        val op = beginAuthOperation(stamp, requested = profileId, site = "simklRefreshUserSettings") ?: return null
        return fetchAndStoreUserSettings(op)?.username
    }

    /** The settings decision and watermark sink; a FETCH runs [fetchAndStoreUserSettings] after the step. */
    private suspend fun synchronizeUserSettingsBarrier(activityWatermark: String?, op: SimklAuthOperation?) {
        val authOp = op ?: beginAuthOperation(IdentityGate.stamp(), requested = null, site = "simklSettingsSync") ?: return
        val credential = authOp.credential
        val fetch = IdentityGate.commitBound(credential.stamp, CommitKind.LocalWrite, "simklSettingsWatermark") {
            admitted(credential.profileId, SimklFlowCheck.NoFlow, "simklSettingsWatermark") {
                val verdict = simklAuthSinkVerdict(simklProceed(identityCommits = true, credentialCurrent = credentialCurrentLocked(credential)))
                SimklTestHooks.pause(SimklTestHooks.INSIDE_VERDICT)
                if (verdict != SimklAuthSinkVerdict.Commit) {
                    logOnceLocked("simklSettingsWatermark|$verdict") {
                        "[Simkl] simklSettingsWatermark refused profile=${credential.profileId} reason=$verdict"
                    }
                    false
                } else {
                    when (simklSettingsRefreshAction(authState, activityWatermark)) {
                        SimklSettingsRefreshAction.NONE -> false

                        SimklSettingsRefreshAction.RECORD_WATERMARK -> {
                            authState = authState.copy(settingsActivityWatermark = activityWatermark)
                            persist(credential.profileId)
                            false
                        }

                        SimklSettingsRefreshAction.FETCH -> true
                    }
                }
            }.valueOrNull()
        }.committedOrNull() ?: false
        if (fetch) fetchAndStoreUserSettings(authOp, activityWatermark)
    }

    /**
     * The settings fetch and store for [op] (10.16.3, auth sinks): the request carries [op]'s
     * credential; the store is one publication step that commits only while that credential is
     * current, and returns the username it wrote. Null when the request failed or the store was refused.
     */
    internal suspend fun fetchAndStoreUserSettings(op: SimklAuthOperation, activityWatermark: String? = null): SimklSettingsStored? {
        val credential = op.credential
        val response = try {
            SimklApi.client.execute(
                SimklApiRequest(
                    method = SimklHttpMethod.POST,
                    path = "/users/settings",
                ),
                credential,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w { "Failed to fetch Simkl user settings: ${error.message}" }
            return null
        }

        val settings = runCatching { json.decodeFromString<SimklUserSettingsResponse>(response.body) }
            .onFailure { error -> log.w { "Invalid Simkl user settings response: ${error.message}" } }
            .getOrNull() ?: return null

        val stored = IdentityGate.commitBound(credential.stamp, CommitKind.LocalWrite, "simklSettingsStore") {
            admitted(credential.profileId, SimklFlowCheck.NoFlow, "simklSettingsStore") {
                val verdict = simklAuthSinkVerdict(simklProceed(identityCommits = true, credentialCurrent = credentialCurrentLocked(credential)))
                SimklTestHooks.pause(SimklTestHooks.INSIDE_VERDICT)
                if (verdict != SimklAuthSinkVerdict.Commit) {
                    logOnceLocked("simklSettingsStore|$verdict") {
                        "[Simkl] simklSettingsStore refused profile=${credential.profileId} reason=$verdict"
                    }
                    null
                } else {
                    authState = authState.copy(
                        username = settings.user?.name,
                        accountId = settings.account?.id,
                        hasFetchedUserSettings = true,
                        settingsActivityWatermark = activityWatermark ?: authState.settingsActivityWatermark,
                    )
                    persist(credential.profileId)
                    publish()
                    SimklTestHooks.pause(SimklTestHooks.BEFORE_SETTINGS_RETURN)
                    SimklSettingsStored(settings.user?.name)
                }
            }.valueOrNull()
        }.committedOrNull()
        return stored
    }

    // ---------------------------------------------------------------------
    // Persistence / publishing
    // ---------------------------------------------------------------------

    private fun loadFromDisk(profileId: Int) {
        cancelDeviceFlowInternal()
        currentProfileId = profileId
        profileGeneration += 1L
        hasLoaded = true

        val payload = SimklAuthStorage.loadPayload(profileId).orEmpty().trim()
        authState = if (payload.isEmpty()) {
            SimklAuthState()
        } else {
            runCatching { json.decodeFromString<SimklAuthState>(payload) }
                .getOrElse { error ->
                    log.w { "Failed to parse Simkl auth payload: ${error.message}" }
                    SimklAuthState()
                }
        }

        val expiresAt = authState.tokenExpiresAtEpochMs
        if (authState.isAuthenticated &&
            expiresAt != null &&
            SimklPlatformClock.nowEpochMs() >= expiresAt - TOKEN_EXPIRY_SKEW_MS
        ) {
            authState = SimklAuthState()
            persist(profileId)
        }

        publish(isLoading = false, statusMessage = null, errorMessage = null)
    }

    private fun persist(profileId: Int = currentProfileId) {
        SimklAuthStorage.savePayload(profileId, json.encodeToString(authState))
    }

    private fun publish(
        isLoading: Boolean = _uiState.value.isLoading,
        statusMessage: String? = _uiState.value.statusMessage,
        errorMessage: String? = _uiState.value.errorMessage,
    ) {
        val authenticated = authState.isAuthenticated
        val mode = when {
            authenticated -> SimklConnectionMode.CONNECTED
            !deviceUserCode.isNullOrBlank() -> SimklConnectionMode.AWAITING_APPROVAL
            else -> SimklConnectionMode.DISCONNECTED
        }

        _isAuthenticated.value = authenticated
        _uiState.value = SimklAuthUiState(
            mode = mode,
            credentialsConfigured = hasRequiredCredentials(),
            isLoading = isLoading,
            username = authState.username,
            deviceUserCode = deviceUserCode,
            deviceVerificationUrl = deviceVerificationUrl,
            deviceExpiresAtMillis = deviceExpiresAtMillis,
            statusMessage = statusMessage,
            errorMessage = errorMessage,
        )
    }

    // ---------------------------------------------------------------------
    // URLs
    // ---------------------------------------------------------------------

    // Built by hand rather than through `buildSimklApiUrl`: the PIN endpoints take `client_id` and
    // nothing else, and the app-name/app-version parameters that helper appends are untested there.
    private fun pinRequestUrl(): String =
        "$SIMKL_API_BASE_URL$PIN_PATH?client_id=${SimklConfig.CLIENT_ID.encodeURLParameter()}"

    private fun pinPollUrl(userCode: String): String =
        "$SIMKL_API_BASE_URL$PIN_PATH/${userCode.trim().encodeURLParameter()}" +
            "?client_id=${SimklConfig.CLIENT_ID.encodeURLParameter()}"
}

@Serializable
private data class SimklUserSettingsResponse(
    val user: SimklUserDto? = null,
    val account: SimklAccountDto? = null,
)

@Serializable
private data class SimklUserDto(
    val name: String? = null,
)

@Serializable
private data class SimklAccountDto(
    val id: Long? = null,
)

/** W4 C3: what a snapshot operation's capture reads under `stateLock` inside the capture step. */
internal class SimklSnapshotRead<out S>(val side: SimklSnapshotSide, val value: S)

/** W4 C3: a captured credential and what the capture step read with it. */
internal class SimklCaptured<out S>(val credential: SimklCredential, val read: S?)
