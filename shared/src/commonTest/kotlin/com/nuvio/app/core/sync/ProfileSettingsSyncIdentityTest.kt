package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.LaneSession
import com.nuvio.app.core.auth.PushEndpoint
import com.nuvio.app.core.auth.PushTransport
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionLane
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.home.HomeCatalogSettingsSyncService
import com.nuvio.app.features.home.SupabaseHomeCatalogSettingsBlob
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationRequest
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationScheduler
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationSchedulerProvider
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.tracking.TrackingSourceSettingsSyncService
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktCommentsStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4 paths (i) and (ii), 10.9): `ProfileSettingsSync` on
 * tvOS (`IdentityGate.barrierMode` on). The pull runs on the library client through the seam; every
 * settings write is sent through a session-bound sender whose lane and transport are fakes, so each
 * request shows which session (bearer) it carried. Identity changes are driven as the identity
 * tests drive them (`IdentityRuntime.setForTest`), with the auth state and the lane's session moved
 * with them. Real time, as the characterisation test (the observer debounces 1.5 s).
 *
 * Method names carry the spec's test names (T1, T2, T4–T7, PullHeldSessionSwapTest,
 * LegacySeedHandOffTest).
 */
class ProfileSettingsSyncIdentityTest {

    private class SettingsRemote : ProfileSettingsSync.Remote {
        val calls = mutableListOf<String>()
        val blobs = mutableMapOf<String, JsonObject?>()
        @Volatile var pullGate: CompletableDeferred<Unit>? = null
        @Volatile var pullEntered: CompletableDeferred<Unit>? = null
        @Volatile var responseGate: CompletableDeferred<Unit>? = null
        @Volatile var responseReady: CompletableDeferred<Unit>? = null

        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            // Read the gate before signalling: a test that swaps the gate once it sees "entered"
            // must not be able to make THIS pull wait on the next pull's gate.
            val gate = pullGate
            pullEntered?.complete(Unit)
            gate?.await()
            calls += "pull ${if (platform == SyncPlatformProvider.platform) "own" else platform}"
            val response = blobs[platform]
            val respGate = responseGate
            responseReady?.complete(Unit)
            respGate?.await()
            return response
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "library push" // never in barrier mode
        }
    }

    /** The lane the sender captures in: the live session, an optional hold, a scripted cancellation. */
    private class Lane : SessionLane {
        @Volatile var session: LaneSession? = null
        @Volatile var hold: CompletableDeferred<Unit>? = null
        @Volatile var entered: CompletableDeferred<Unit>? = null
        @Volatile var cancelNext = false

        override suspend fun <T> run(block: (LaneSession?) -> T): T {
            entered?.complete(Unit)
            hold?.await()
            if (cancelNext) {
                cancelNext = false
                throw CancellationException("scripted cancellation before the send")
            }
            return block(session)
        }
    }

    /** Records each raw settings push: platform, profile, the bearer it carried, and two settings. */
    private class Transport : PushTransport {
        val sent = mutableListOf<String>()
        /** The settings blob the last push carried. */
        @Volatile var lastSettings: JsonObject? = null
        /** Scripted requests that outlive the sender's timeout (an ordinary timeout). */
        @Volatile var hangNext = 0
        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val parameters = Json.parseToJsonElement(body).jsonObject
            lastSettings = parameters["p_settings_json"]!!.jsonObject
            if (hangNext > 0) {
                hangNext--
                sent += "timed out"
                delay(5_000)
            }
            val features = parameters["p_settings_json"]!!.jsonObject["features"]!!.jsonObject
            val comments = features["trakt_comments_settings"]?.jsonObject?.decodeSyncBoolean("comments_enabled")
            val key = features["mdblist_settings"]?.jsonObject?.decodeSyncString("mdblist_api_key")
            val platform = if (parameters["p_platform"]!!.jsonPrimitive.content == SyncPlatformProvider.platform) "own" else "other"
            sent += "push $platform p${parameters["p_profile_id"]!!.jsonPrimitive.content} " +
                "${headers["Authorization"]!!.removePrefix("Bearer ")} comments=${comments ?: "-"} mdblistKey=${key ?: "-"}"
            return RawHttpResponse(204, "", url, "", emptyMap())
        }
    }

    private class CredentialRemote : ProviderCredentialSync.Remote {
        val calls = mutableListOf<String>()
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> = emptyList<SupabaseProviderCredential>().also { calls += "pull $profileId" }
        override suspend fun seed(parameters: JsonObject) {
            calls += "seed " + (parameters["p_credentials"] as JsonArray).size
        }
        override suspend fun push(parameters: JsonObject) {
            calls += "push"
        }
    }

    private class SilentTrackingRemote : TrackingSourceSettingsSyncService.Remote {
        override suspend fun pullSettingsJson(profileId: Int): JsonObject? = null
        override suspend fun push(parameters: JsonObject) = Unit
    }

    private class SilentHomeRemote : HomeCatalogSettingsSyncService.Remote {
        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? = null
        override suspend fun push(parameters: JsonObject) = Unit
    }

    private val remote = SettingsRemote()
    private val credentials = CredentialRemote()
    private val lane = Lane()
    private val transport = Transport()
    private var savedLegacyPlatforms: List<String> = emptyList()
    private var slot = 1
    private var epoch = IdentityEpoch(4)
    private val userA = AccountKey.Account("user-a")
    private val userB = AccountKey.Account("user-b")

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.activeSlotForTest = null
        slot = settingsSyncActiveSlot()
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        openAs(userA, serial = 1)
        ProfileSettingsSync.clearAccountState()
        ProfileSettingsSync.remoteForTest = remote
        ProfileSettingsSync.sessionRpcForTest = SessionBoundRpc(
            lane = lane,
            transport = transport,
            rateLimit = BackendRateLimitCoordinator(),
            endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "publishable") },
            userAgent = { "test" },
            timeoutMs = 1_000,
        )
        ProviderCredentialSync.remoteForTest = credentials
        TrackingSourceSettingsSyncService.remoteForTest = SilentTrackingRemote()
        HomeCatalogSettingsSyncService.remoteForTest = SilentHomeRemote()
        savedLegacyPlatforms = SyncPlatformProvider.legacySettingsPlatforms
        SyncPlatformProvider.legacySettingsPlatforms = emptyList()
        resetStores()
    }

    @AfterTest
    fun tearDown() {
        ProfileSettingsSync.clearAccountState()
        ProfileSettingsSync.gatePauseForTest = null
        IdentityGate.barrierMode = false
        resetStores()
        ProfileSettingsSync.remoteForTest = null
        ProfileSettingsSync.sessionRpcForTest = null
        ProviderCredentialSync.remoteForTest = null
        TrackingSourceSettingsSyncService.remoteForTest = null
        HomeCatalogSettingsSyncService.remoteForTest = null
        SyncPlatformProvider.legacySettingsPlatforms = savedLegacyPlatforms
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    /** Open for [account] on the test slot: a new epoch, the auth state, and that session in the lane. */
    private fun openAs(account: AccountKey.Account, serial: Long) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = epoch),
        )
        IdentityRuntime.authSerial = { serial }
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = account.userId, email = null, isAnonymous = false) }
        lane.session = LaneSession(bearer(account, serial), null)
    }

    private fun bearer(account: AccountKey.Account, serial: Long) = "${account.userId}#$serial"

    private fun resetStores() {
        TraktCommentsStorage.replaceFromSyncPayload(JsonObject(emptyMap()))
        TraktCommentsSettings.onProfileChanged()
        MdbListSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.setApiKey("")
    }

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(90_000) { block() } } }

    private suspend fun afterDebounce() = delay(2_200)

    private fun comments() = TraktCommentsSettings.enabled.value

    /** Pauses the next bound write after its export section, before its capture; returns (paused, release). */
    private fun pauseBeforeCapture(): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProfileSettingsSync.gatePauseForTest = { at ->
            if (at == "beforeCapture" && !paused.isCompleted) {
                paused.complete(Unit)
                release.await()
            }
        }
        return paused to release
    }

    private fun blob(comments: Boolean? = null, mdbListKey: String? = null) = buildJsonObject {
        put("version", 4)
        put("features", buildJsonObject {
            if (comments != null) put("trakt_comments_settings", buildJsonObject { put("comments_enabled", encodeSyncBoolean(comments)) })
            if (mdbListKey != null) put("mdblist_settings", buildJsonObject { put("mdblist_api_key", encodeSyncString(mdbListKey)) })
        })
    }

    /** A's gate settled with nothing applied: the server's namespace is provably empty. */
    private suspend fun settledByAnEmptyPull() {
        remote.blobs[SyncPlatformProvider.platform] = null
        assertFalse(ProfileSettingsSync.pull(slot))
        remote.calls.clear()
    }

    private suspend fun observing() {
        ProfileSettingsSync.startObserving()
        delay(300)
    }

    private val a1 get() = bearer(userA, 1)
    private val b2 get() = bearer(userB, 2)

    // ---- path (i)

    /** T1 `SettingsPullHeldResponseAccountChangeTest`. Break: apply without the section. */
    @Test
    fun t1_aPullResponseHeldAcrossASameSlotAccountChangeAppliesNothing() = real {
        remote.blobs[SyncPlatformProvider.platform] = blob(comments = false, mdbListKey = "K-a")
        remote.responseReady = CompletableDeferred()
        remote.responseGate = CompletableDeferred()
        val pull = async { ProfileSettingsSync.pull(slot) }
        remote.responseReady!!.await()
        openAs(userB, serial = 2)
        remote.responseGate!!.complete(Unit)
        assertFalse(pull.await(), "refused: nothing applied")
        assertTrue(comments(), "no setter ran")
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("pull $slot"), credentials.calls, "nothing was staged, so nothing is seeded for B")
        assertEquals("", MdbListSettingsRepository.snapshot().apiKey)
        assertEquals(emptyList(), transport.sent)
    }

    /** `PullHeldSessionSwapTest` (settings). Break: apply under a stamp taken after the response. */
    @Test
    fun pullHeldSessionSwap_theRequestGoesOutWithTheNewSessionAndNothingApplies() = real {
        remote.blobs[SyncPlatformProvider.platform] = blob(comments = false)
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        val pull = async { ProfileSettingsSync.pull(slot) }
        remote.pullEntered!!.await()
        openAs(userB, serial = 2) // the held request now goes out on B's session
        remote.pullGate!!.complete(Unit)
        assertFalse(pull.await())
        assertEquals(listOf("pull own"), remote.calls)
        assertTrue(comments(), "nothing applied")
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "B's gate was not settled by A's pull: B's edit stays deferred")
    }

    // ---- path (ii)

    /** T2 `SettingsExportHeldBeforeSendTest`. Break: capture the live session at send. */
    @Test
    fun t2_anExportHeldBeforeItsCaptureIsNeverSentWithTheNewSession() = real {
        settledByAnEmptyPull()
        TraktCommentsSettings.setEnabled(false)
        val (paused, release) = pauseBeforeCapture()
        val push = async { ProfileSettingsSync.pushCurrentProfileToRemote() }
        paused.await() // A's export section has run; the capture has not
        openAs(userB, serial = 2)
        release.complete(Unit)
        assertFalse(push.await(), "the capture is refused")
        assertEquals(emptyList(), transport.sent)
        assertEquals(emptyList(), remote.calls)
    }

    /**
     * T4 `TriggerAfterSwitchPushesNewIdentityTest`: A's edit triggers the debounced push, which
     * waits for the sync mutex (held by a sanitise rewrite whose capture is held); the account
     * changes and B's stored value is loaded; the push then carries B's stored settings, slot and
     * session, nothing of A's. Break: export the payload at the trigger.
     */
    @Test
    fun t4_aTriggerFiredBeforeASwitchPushesTheNewIdentitysStoredSettings() = real {
        settledByAnEmptyPull()
        observing()
        lane.entered = CompletableDeferred()
        lane.hold = CompletableDeferred()
        val holder = async { ProfileSettingsSync.rewriteLegacyBlobSanitized(slot, IdentityGate.stamp()) }
        lane.entered!!.await()
        TraktCommentsSettings.setEnabled(false) // A's edit
        afterDebounce() // the trigger fired under A and waits for the mutex
        openAs(userB, serial = 2)
        TraktCommentsStorage.replaceFromSyncPayload(JsonObject(emptyMap())) // B's stored value, as the reload loads it
        TraktCommentsSettings.onProfileChanged()
        lane.entered = null
        lane.hold!!.complete(Unit)
        holder.await()
        afterDebounce()
        // B's stored payload is the empty (default) one; A's edit would read comments=false.
        assertEquals(listOf("push own p$slot $b2 comments=- mdblistKey=-"), transport.sent)
    }

    // ---- same-identity suppression (T5–T7)

    private fun gatedSettleRace(point: String) = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProfileSettingsSync.gatePauseForTest = { at ->
            if (at == point && !paused.isCompleted) {
                paused.complete(Unit)
                release.await()
            }
        }
        observing()
        TraktCommentsSettings.setEnabled(false)
        paused.await()
        assertFalse(ProfileSettingsSync.pull(slot), "provably empty: settles")
        release.complete(Unit)
        afterDebounce()
        assertEquals(listOf("push own p$slot $a1 comments=false mdblistKey=-"), transport.sent, "the base's push, once ($point)")
    }

    /** T5 `GatedPushSettleRaceTest`, paused before the pending record. Break: drop the recheck. */
    @Test
    fun t5_gatedPushSettleRace_beforeThePendingRecord() = gatedSettleRace("beforePending")

    /** T5, paused after the pending record (before the recheck). */
    @Test
    fun t5_gatedPushSettleRace_afterThePendingRecord() = gatedSettleRace("afterPending")

    /** T5, paused after a recheck that found the gate closed. */
    @Test
    fun t5_gatedPushSettleRace_afterTheRecheck() = gatedSettleRace("afterRecheck")

    /**
     * T6 `GatedDebtCancelledBeforeSendTest` (a): the deferred push consumes the debt and is
     * cancelled before its send; nothing is sent, and the next trigger pushes the owed edit.
     */
    @Test
    fun t6_aDeferredPushCancelledBeforeItsSendIsMadeAtTheNextTrigger() = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred
        lane.cancelNext = true
        assertFalse(ProfileSettingsSync.pull(slot))
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "cancelled before the send")
        MdbListSettingsRepository.setApiKey("K-next") // the next trigger (a credential, stripped from the blob)
        afterDebounce()
        assertEquals(listOf("push own p$slot $a1 comments=false mdblistKey=-"), transport.sent, "the owed edit goes with it")
    }

    /**
     * T6 (b): the deferred push for A cannot run for A (B is active when it runs); it stays owed to
     * A and is made, as A, when A's identity settles again. Break: drop the re-owe.
     */
    @Test
    fun t6_aDeferredPushThatCannotRunForItsIdentityStaysOwedToIt() = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred for A
        val firstGate = CompletableDeferred<Unit>()
        val firstEntered = CompletableDeferred<Unit>()
        remote.pullGate = firstGate
        remote.pullEntered = firstEntered
        val first = async { ProfileSettingsSync.pull(slot) }
        firstEntered.await()
        val secondGate = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        remote.pullGate = secondGate
        remote.pullEntered = secondEntered
        val second = async { ProfileSettingsSync.pull(slot) } // queued on the mutex ahead of the owed push
        delay(300)
        firstGate.complete(Unit) // settles A; the owed push is launched and queues behind the second pull
        assertFalse(first.await())
        secondEntered.await()
        openAs(userB, serial = 2) // the owed push will run under B
        secondGate.complete(Unit)
        assertFalse(second.await(), "stamped under A: its settle is refused")
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "never sent for B")
        remote.pullGate = null
        remote.pullEntered = null
        openAs(userA, serial = 3)
        assertFalse(ProfileSettingsSync.pull(slot), "A settles again")
        afterDebounce()
        assertEquals(listOf("push own p$slot ${bearer(userA, 3)} comments=false mdblistKey=-"), transport.sent)
    }

    private fun tokenOf(account: AccountKey.Account) = SettingsPullToken(account.userId, slot)

    private fun owedTo(account: AccountKey.Account) = ProfileSettingsSync.pushDebtForTest().owedTo(tokenOf(account))

    private suspend fun eventually(what: String, condition: () -> Boolean) {
        val mark = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (mark.elapsedNow().inWholeMilliseconds > 5_000) error("timed out waiting for $what: ${transport.sent}")
            delay(20)
        }
    }

    /**
     * A's gated edit is owed; A's settle launches the deferred push, which is held after its export
     * section and before its capture; B opens on the slot; release → the capture is refused and the
     * debt is owed to A again (the push has spent it and reported it not sent).
     */
    private suspend fun aDeferredPushRefusedAtItsCapture() {
        remote.blobs[SyncPlatformProvider.platform] = null
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred for A
        assertTrue(owedTo(userA) != null, "A's gated edit is owed")
        val (paused, release) = pauseBeforeCapture()
        assertFalse(ProfileSettingsSync.pull(slot), "A settles; its owed push is launched")
        paused.await() // the deferred push's export ran under A; its capture has not
        assertEquals(null, owedTo(userA), "spent: in flight")
        openAs(userB, serial = 2)
        release.complete(Unit)
        eventually("A's debt owed again") { owedTo(userA) != null }
        assertEquals(emptyList(), transport.sent, "refused at the capture: nothing sent")
    }

    /**
     * Review C2 r1 finding 2: the deferred push refused between its export and its capture (the
     * identity changes there) leaves the debt owed; it is sent, as A, after returning to A and
     * settling. Break: report the deferred push delivered on every exit.
     */
    @Test
    fun deferredDebt_aPushRefusedBetweenItsExportAndItsCaptureStaysOwed() = real {
        aDeferredPushRefusedAtItsCapture()
        openAs(userA, serial = 3)
        assertFalse(ProfileSettingsSync.pull(slot), "A settles again")
        afterDebounce()
        assertEquals(listOf("push own p$slot ${bearer(userA, 3)} comments=false mdblistKey=-"), transport.sent)
        assertTrue(ProfileSettingsSync.pushDebtForTest().tokens.isEmpty(), "nothing owed after the delivery")
    }

    /**
     * Review C2 r1 finding 3: both identities owe a push at once (A's deferred push re-owed after
     * the switch, then B's gated edit before B's first pull settles); B's never replaces A's, and
     * each is sent on its own identity's settle. Break: one slot for all identities.
     */
    @Test
    fun deferredDebt_twoIdentitiesOweAtOnceAndEachIsSentOnItsOwnSettle() = real {
        aDeferredPushRefusedAtItsCapture()
        TraktCommentsSettings.setEnabled(true) // B's edit; B's gate has not settled
        afterDebounce()
        assertTrue(owedTo(userB) != null, "B's gated edit is owed to B")
        assertTrue(owedTo(userA) != null, "A's debt is not replaced")
        assertFalse(ProfileSettingsSync.pull(slot), "B settles")
        afterDebounce()
        assertEquals(listOf("push own p$slot $b2 comments=true mdblistKey=-"), transport.sent, "B's settle sends B's only")
        assertTrue(owedTo(userA) != null, "A's debt is still owed to A")
        openAs(userA, serial = 3)
        assertFalse(ProfileSettingsSync.pull(slot), "A settles again")
        afterDebounce()
        assertEquals(
            listOf("push own p$slot $b2 comments=true mdblistKey=-", "push own p$slot ${bearer(userA, 3)} comments=true mdblistKey=-"),
            transport.sent,
        )
        assertTrue(ProfileSettingsSync.pushDebtForTest().tokens.isEmpty())
    }

    /**
     * Review C2 r2 finding 1 (P1): an ordinary timeout with no identity change spends the debt, as
     * the base spent its single slot on the attempt; the next settle (the namespace still empty)
     * sends nothing. Break: classify a same-identity non-delivery as identity unavailable.
     */
    @Test
    fun deferredDebt_anOrdinaryTimeoutIsSpentAndNotResentAtTheNextSettle() = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred for A
        transport.hangNext = 1
        assertFalse(ProfileSettingsSync.pull(slot), "A settles; the owed push times out")
        eventually("the timed-out push reported") { ProfileSettingsSync.pushDebtForTest().tokens.isEmpty() }
        assertFalse(ProfileSettingsSync.pull(slot), "the next settle, still empty")
        afterDebounce()
        assertEquals(listOf("timed out"), transport.sent, "spent: never resent")
    }

    /**
     * Review C2 r2 finding 4: a confirmed 2xx whose (empty) result section is then refused by a
     * switch is delivered: B pulls, A returns and its pull matches the delivered blob → nothing is
     * resent (the base made one write). Break: tie Delivered to the result section.
     */
    @Test
    fun deferredDebt_aConfirmedDeliveryWithARefusedResultSectionIsNotResent() = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred for A
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProfileSettingsSync.gatePauseForTest = { at ->
            if (at == "beforePushResult" && !paused.isCompleted) {
                paused.complete(Unit)
                release.await()
            }
        }
        assertFalse(ProfileSettingsSync.pull(slot), "A settles; its owed push is launched")
        paused.await() // the send was delivered; the result section has not run
        openAs(userB, serial = 2)
        release.complete(Unit)
        eventually("the push reported") { ProfileSettingsSync.pushDebtForTest().tokens.isEmpty() }
        assertFalse(ProfileSettingsSync.pull(slot), "B pulls (another identity)")
        openAs(userA, serial = 3)
        remote.blobs[SyncPlatformProvider.platform] = transport.lastSettings
        ProfileSettingsSync.pull(slot) // A's pull matches the delivered blob
        afterDebounce()
        assertEquals(listOf("push own p$slot $a1 comments=false mdblistKey=-"), transport.sent, "one write")
    }

    /**
     * Review C2 r2 finding 3: A's deferred capture is refused after a switch, A is current again,
     * and A's pull is waiting on the sync mutex; the outcome is recorded before the mutex is
     * released, so that pull's settle (held to run before the push coroutine continues past the
     * unlock) spends the debt and sends it. Break: report the outcome after the unlock.
     */
    @Test
    fun deferredDebt_theOutcomeIsRecordedBeforeAWaitingPullTakesTheMutex() = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred for A
        val atCapture = CompletableDeferred<Unit>()
        val releaseCapture = CompletableDeferred<Unit>()
        val afterUnlock = CompletableDeferred<Unit>()
        val releaseUnlock = CompletableDeferred<Unit>()
        ProfileSettingsSync.gatePauseForTest = { at ->
            if (at == "beforeCapture" && !atCapture.isCompleted) {
                atCapture.complete(Unit)
                releaseCapture.await()
            }
            if (at == "afterDeferredPushUnlocked" && !afterUnlock.isCompleted) {
                afterUnlock.complete(Unit)
                releaseUnlock.await()
            }
        }
        assertFalse(ProfileSettingsSync.pull(slot), "A settles; its owed push is launched")
        atCapture.await() // the export ran under A's first stamp
        openAs(userB, serial = 2)
        openAs(userA, serial = 3) // A is current again, on a new epoch: the old stamp no longer commits
        val waiting = async { ProfileSettingsSync.pull(slot) } // queued on the mutex
        delay(300)
        releaseCapture.complete(Unit) // the capture is refused; the push reports and unlocks
        assertFalse(waiting.await(), "A's waiting pull settles while the push coroutine is held after the unlock")
        afterDebounce()
        releaseUnlock.complete(Unit)
        afterDebounce()
        assertEquals(listOf("push own p$slot ${bearer(userA, 3)} comments=false mdblistKey=-"), transport.sent)
        assertTrue(ProfileSettingsSync.pushDebtForTest().tokens.isEmpty())
    }

    /**
     * Review C2 r1 finding 4: a notifications setting applied THROUGH the settings pull's apply runs
     * the nested stamped apply: its write is made inside the pull's section (nested, depth > 1) on
     * the pull's stamp, and its refresh is started only after the outermost unlock (depth 0), with
     * the write already visible. Break: the settings apply calls the unstamped overload.
     */
    @Test
    fun notificationsApplyThroughThePull_writesInThePullsSectionAndRefreshesAfterItsUnlock() = real {
        EpisodeReleaseNotificationsRepository.ensureLoaded()
        val before = EpisodeReleaseNotificationsRepository.uiState.value.isEnabled
        val savedScheduler = EpisodeReleaseNotificationSchedulerProvider.scheduler
        val lock = SynchronizedObject()
        val events = mutableListOf<String>()
        fun event(line: String) = synchronized(lock) { events += line }
        val pullStamp = IdentityGate.stamp()
        try {
            EpisodeReleaseNotificationsRepository.syncApplyWrittenForTest = { stamp ->
                event("write nested=${IdentityLocks.commitDepth > 1} pullStamp=${stamp == pullStamp}")
            }
            IdentityGate.afterFollowUpAdmitted = {
                event("start depth=${IdentityLocks.commitDepth} enabled=${EpisodeReleaseNotificationsRepository.uiState.value.isEnabled}")
            }
            EpisodeReleaseNotificationSchedulerProvider.scheduler = object : EpisodeReleaseNotificationScheduler {
                override suspend fun notificationsAuthorized(): Boolean = false.also { event("refresh") }
                override suspend fun requestAuthorization(): Boolean = false
                override suspend fun scheduleEpisodeReleaseNotifications(requests: List<EpisodeReleaseNotificationRequest>) = Unit
                override suspend fun clearScheduledEpisodeReleaseNotifications() = Unit
                override suspend fun showTestNotification(request: EpisodeReleaseNotificationRequest) = Unit
            }
            delay(300) // the load's own authorization check, if any, has run
            synchronized(lock) { events.clear() }
            remote.blobs[SyncPlatformProvider.platform] = buildJsonObject {
                put("version", 4)
                put("features", buildJsonObject {
                    put("notifications_settings", buildJsonObject { put("episode_release_alerts_enabled", !before) })
                })
            }
            assertTrue(ProfileSettingsSync.pull(slot), "applied")
            eventually("the refresh") { synchronized(lock) { "refresh" in events } }
            assertEquals(
                listOf("write nested=true pullStamp=true", "start depth=0 enabled=${!before}", "refresh"),
                synchronized(lock) { events.toList() },
            )
        } finally {
            EpisodeReleaseNotificationsRepository.syncApplyWrittenForTest = null
            IdentityGate.afterFollowUpAdmitted = {}
            EpisodeReleaseNotificationsRepository.applyFromSyncEnabled(before)
            delay(300)
            EpisodeReleaseNotificationSchedulerProvider.scheduler = savedScheduler
        }
    }

    /**
     * T7 `SkipMarkerMismatchReturnTest`: a marker that no echo consumes (a re-selection of the
     * active profile with unchanged settings S arms it); an edit to S' is pushed, and the edit back
     * to S is pushed too (the marker suppresses only an echo). Break: keep the marker on a mismatch.
     */
    @Test
    fun t7_anEditBackToTheMarkedStateIsPushed() = real {
        settledByAnEmptyPull()
        observing()
        ProfileSettingsSync.onProfileChanged() // arms the marker for A with S
        TraktCommentsSettings.setEnabled(false)
        afterDebounce()
        TraktCommentsSettings.setEnabled(true)
        afterDebounce()
        assertEquals(
            listOf("push own p$slot $a1 comments=false mdblistKey=-", "push own p$slot $a1 comments=true mdblistKey=-"),
            transport.sent,
        )
    }

    // ---- the legacy seed (10.4 exception)

    /** `LegacySeedHandOffTest` (settings side). Break: a fresh stamp for the seed's capture. */
    @Test
    fun legacySeedHandOff_anAccountChangeBeforeTheSeedRefusesTheWholeSeed() = real {
        SyncPlatformProvider.legacySettingsPlatforms = listOf("legacy-a")
        remote.blobs[SyncPlatformProvider.platform] = null
        remote.blobs["legacy-a"] = blob(comments = false, mdbListKey = "K-legacy")
        val (paused, release) = pauseBeforeCapture()
        val pull = async { ProfileSettingsSync.pull(slot) }
        paused.await() // the legacy blob is applied and the seed exported; its capture has not run
        assertFalse(comments(), "the legacy apply ran under A")
        openAs(userB, serial = 2)
        release.complete(Unit)
        assertFalse(pull.await(), "the seed is refused")
        assertEquals(emptyList(), transport.sent, "nothing sent, and A's legacy credentials never reach B's session")
    }

    // ---- a refused capture (expired session)

    /**
     * The lane's session has expired: the observer's push is refused (treated as a failed send:
     * not owed); with a valid session the next trigger pushes. (The refresh kick of the brief's
     * item 4 is not built: see the stage report.)
     */
    @Test
    fun aRefusedCaptureIsAFailedSendAndTheNextTriggerPushes() = real {
        settledByAnEmptyPull()
        observing()
        lane.session = LaneSession(a1, expiresAtEpochMs = 1)
        TraktCommentsSettings.setEnabled(false)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "refused: expired")
        lane.session = LaneSession(a1, null)
        MdbListSettingsRepository.setApiKey("K-next")
        afterDebounce()
        assertEquals(listOf("push own p$slot $a1 comments=false mdblistKey=-"), transport.sent)
    }

    /**
     * Review C2 r4, part B, finding 1: A's observer records A's gated edit, finds A settled on its
     * recheck, and is held before its retry; B becomes active and B's pull applies its remote blob,
     * installing B's echo marker; A's retry then runs. It must not clear B's marker: B's apply echo
     * is suppressed once (nothing sent), and B's next edit pushes. Break: assign the retry's
     * remaining marker unconditionally.
     */
    @Test
    fun anOlderIdentitysDeferredRetryNeverClearsTheCurrentIdentitysEchoMarker() = real {
        remote.blobs[SyncPlatformProvider.platform] = null
        val atGate = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val atRetry = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        ProfileSettingsSync.gatePauseForTest = { at ->
            when {
                at == "beforePending" && !atGate.isCompleted -> { atGate.complete(Unit); releaseGate.await() }
                at == "beforeRecheckRetry" && !atRetry.isCompleted -> { atRetry.complete(Unit); releaseRetry.await() }
            }
        }
        observing()
        TraktCommentsSettings.setEnabled(false) // A's edit
        atGate.await() // A's observer read the gate closed; nothing is recorded yet
        assertFalse(ProfileSettingsSync.pull(slot), "A settles (provably empty) with nothing owed yet")
        releaseGate.complete(Unit)
        atRetry.await() // A's debt is recorded and A's recheck found A settled; its retry has not run
        assertTrue(owedTo(userA) != null, "A's gated edit is owed")
        openAs(userB, serial = 2)
        remote.blobs[SyncPlatformProvider.platform] = blob(comments = true)
        assertTrue(ProfileSettingsSync.pull(slot), "B's remote blob applies and installs B's echo marker")
        assertTrue(comments())
        releaseRetry.complete(Unit) // A's retry: spends A's debt, cannot run for A
        afterDebounce() // B's apply echo
        assertEquals(emptyList(), transport.sent, "B's echo is suppressed once")
        eventually("A's debt owed again") { owedTo(userA) != null }
        TraktCommentsSettings.setEnabled(false) // B's edit
        afterDebounce()
        assertEquals(listOf("push own p$slot $b2 comments=false mdblistKey=-"), transport.sent, "the marker was spent on the echo")
    }
}
