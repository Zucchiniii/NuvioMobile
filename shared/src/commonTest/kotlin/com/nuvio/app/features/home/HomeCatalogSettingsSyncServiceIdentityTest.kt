package com.nuvio.app.features.home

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
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.core.sync.SettingsSyncTestHooks
import com.nuvio.app.core.sync.settingsSyncActiveSlot
import com.nuvio.app.features.addons.RawHttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4 paths (i) and (ii), 10.9): `HomeCatalogSettingsSyncService`
 * on tvOS (`IdentityGate.barrierMode` on). The pull runs on the library client through the seam;
 * every write is sent through a session-bound sender whose lane and transport are fakes, so each
 * request shows which session (bearer) it carried. Identity changes are driven with
 * `IdentityRuntime.setForTest`, the auth state and the lane's session moved with them. Real time.
 */
class HomeCatalogSettingsSyncServiceIdentityTest {

    private class FakeRemote : HomeCatalogSettingsSyncService.Remote {
        val calls = mutableListOf<String>()
        var blob: JsonObject? = null
        var pullGate: CompletableDeferred<Unit>? = null
        var pullEntered: CompletableDeferred<Unit>? = null
        var responseGate: CompletableDeferred<Unit>? = null
        var responseReady: CompletableDeferred<Unit>? = null

        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? {
            pullEntered?.complete(Unit)
            pullGate?.await()
            calls += "pull $profileId"
            val response = blob?.let { SupabaseHomeCatalogSettingsBlob(profileId = profileId, settingsJson = it) }
            responseReady?.complete(Unit)
            responseGate?.await()
            return response
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "library push" // never in barrier mode
        }
    }

    private class Lane : SessionLane {
        @Volatile var session: LaneSession? = null

        override suspend fun <T> run(block: (LaneSession?) -> T): T = block(session)
    }

    /** Records each raw push: profile, the bearer it carried, and the discover flag. */
    private class Transport : PushTransport {
        val sent = mutableListOf<String>()
        /** Holds the next request in flight until completed; [holdEntered] completes when it is held. */
        @Volatile var holdNext: CompletableDeferred<Unit>? = null
        @Volatile var holdEntered: CompletableDeferred<Unit>? = null
        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            holdNext?.let { hold ->
                holdNext = null
                holdEntered?.complete(Unit)
                hold.await()
            }
            val parameters = Json.parseToJsonElement(body).jsonObject
            val json = parameters["p_settings_json"]!!.jsonObject
            val discover = json["hide_discover"]?.jsonPrimitive?.booleanOrNull?.toString() ?: "-"
            sent += "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} " +
                "${headers["Authorization"]!!.removePrefix("Bearer ")} discover=$discover"
            return RawHttpResponse(204, "", url, "", emptyMap())
        }
    }

    private val remote = FakeRemote()
    private val lane = Lane()
    private val transport = Transport()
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
        HomeCatalogSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.isSyncingFromRemote = false
        HomeCatalogSettingsSyncService.remoteForTest = remote
        HomeCatalogSettingsSyncService.sessionRpcForTest = SessionBoundRpc(
            lane = lane,
            transport = transport,
            rateLimit = BackendRateLimitCoordinator(),
            endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "publishable") },
            userAgent = { "test" },
        )
        resetRepository()
    }

    @AfterTest
    fun tearDown() {
        HomeCatalogSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.gatePauseForTest = null
        IdentityGate.barrierMode = false
        resetRepository()
        HomeCatalogSettingsSyncService.remoteForTest = null
        HomeCatalogSettingsSyncService.sessionRpcForTest = null
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    /** Open for [account] on the test slot: a new epoch, the auth state, and that session in the lane. */
    private fun openAs(account: AccountKey.Account, serial: Long) {
        openRuntimeOnly(account, serial)
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = account.userId, email = null, isAnonymous = false) }
        lane.session = LaneSession(bearer(account, serial), null)
    }

    /** The identity runtime alone moves to [account] (the auth state and the lane stay). */
    private fun openRuntimeOnly(account: AccountKey.Account, serial: Long) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = epoch),
        )
        IdentityRuntime.authSerial = { serial }
    }

    private fun bearer(account: AccountKey.Account, serial: Long) = "${account.userId}#$serial"

    private fun resetRepository() {
        HomeCatalogSettingsStorage.savePayload("")
        HomeCatalogSettingsRepository.onProfileChanged()
    }

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(60_000) { block() } } }

    private suspend fun afterDebounce() = delay(900)

    private fun discover() = HomeCatalogSettingsRepository.exportToSyncPayload().hideDiscover

    /** Pauses once at [point]; returns (paused, release). */
    private fun pauseAt(point: String): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        HomeCatalogSettingsSyncService.gatePauseForTest = { at ->
            if (at == point && !paused.isCompleted) {
                paused.complete(Unit)
                release.await()
            }
        }
        return paused to release
    }

    private fun payload(hideDiscover: Boolean) = buildJsonObject {
        put("hide_discover", hideDiscover)
        putJsonArray("items") { }
    }

    private suspend fun settledByAnEmptyPull() {
        remote.blob = null
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        remote.calls.clear()
    }

    private val a1 get() = bearer(userA, 1)

    // ---- path (i)

    /** T1 (home catalog): A's response is held; B signs in on the same slot; nothing is applied. Break: apply without the section. */
    @Test
    fun t1_aPullResponseHeldAcrossASameSlotAccountChangeAppliesNothing() = real {
        remote.blob = payload(hideDiscover = true)
        remote.responseReady = CompletableDeferred()
        remote.responseGate = CompletableDeferred()
        val pull = async { HomeCatalogSettingsSyncService.pullFromServer(slot) }
        remote.responseReady!!.await()
        openAs(userB, serial = 2)
        remote.responseGate!!.complete(Unit)
        pull.await()
        assertFalse(discover(), "no setter ran")
        HomeCatalogSettingsRepository.setHideCatalogUnderline(true) // B's edit
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "B's gate was not settled by A's pull: no bookkeeping changed")
    }

    /** `PullHeldSessionSwapTest` (home catalog). Break: apply under a stamp taken after the response. */
    @Test
    fun pullHeldSessionSwap_theRequestGoesOutWithTheNewSessionAndNothingApplies() = real {
        remote.blob = payload(hideDiscover = true)
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        val pull = async { HomeCatalogSettingsSyncService.pullFromServer(slot) }
        remote.pullEntered!!.await()
        openAs(userB, serial = 2) // the held request now goes out on B's session
        remote.pullGate!!.complete(Unit)
        pull.await()
        assertEquals(listOf("pull $slot"), remote.calls)
        assertFalse(discover(), "nothing applied")
        HomeCatalogSettingsRepository.setHideCatalogUnderline(true)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "B's gate was not settled")
    }

    // ---- path (ii)

    /** T2 (home catalog): the export is held just before its capture; B signs in; nothing goes with B's session. Break: capture the live session at send. */
    @Test
    fun t2_anExportHeldBeforeItsCaptureIsNeverSentWithTheNewSession() = real {
        settledByAnEmptyPull()
        val (paused, release) = pauseAt("beforeCapture")
        HomeCatalogSettingsRepository.setHideDiscover(true)
        paused.await() // the debounced push's export section has run; the capture has not
        openAs(userB, serial = 2)
        release.complete(Unit)
        afterDebounce()
        assertEquals(emptyList(), transport.sent)
        assertEquals(emptyList(), remote.calls)
    }

    /**
     * An owed gated push whose fresh stamp does not name its identity (the runtime moved on while
     * the auth state still reads A) stays owed, and is made as A once A's identity is back and
     * settles again. Break: drop the re-record when the stamp does not match.
     */
    @Test
    fun anOwedPushThatCannotRunForItsIdentityStaysOwedAndIsSentWhenItIsBack() = real {
        HomeCatalogSettingsRepository.setHideDiscover(true) // gated: owed to A
        val (paused, release) = pauseAt("deferredPush")
        remote.blob = null
        HomeCatalogSettingsSyncService.pullFromServer(slot) // settles A; the owed push is launched
        paused.await() // before its stamp
        openRuntimeOnly(userB, serial = 2)
        release.complete(Unit)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "never sent while the stamp names another identity")
        openAs(userA, serial = 3)
        HomeCatalogSettingsSyncService.pullFromServer(slot) // A settles again
        afterDebounce()
        assertEquals(listOf("push p$slot ${bearer(userA, 3)} discover=true"), transport.sent)
    }

    /**
     * Review C2 r2 (Home): an owed push whose send is confirmed while B signs in (its result
     * section is then refused) is a delivered push, as in the base: B settles, A returns and
     * settles, and nothing is resent. Break: treat the refused result section as a failed send.
     */
    @Test
    fun anOwedPushDeliveredBeforeASwitchIsNotResentWhenItsIdentityIsBack() = real {
        HomeCatalogSettingsRepository.setHideDiscover(true) // gated: owed to A
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        transport.holdEntered = entered
        transport.holdNext = hold
        remote.blob = null
        HomeCatalogSettingsSyncService.pullFromServer(slot) // settles A; the owed push is launched
        entered.await() // A's request is in flight
        openAs(userB, serial = 2)
        hold.complete(Unit) // delivered; the result section is refused
        afterDebounce()
        HomeCatalogSettingsSyncService.pullFromServer(slot) // B settles
        openAs(userA, serial = 3)
        HomeCatalogSettingsSyncService.pullFromServer(slot) // A settles again
        afterDebounce()
        assertEquals(listOf("push p$slot $a1 discover=true"), transport.sent, "one write")
    }

    /** A refused capture (expired session) is a failed send: the owed push stays owed, as for a failed library send. */
    @Test
    fun aRefusedCaptureIsAFailedSendAndTheOwedPushStaysOwed() = real {
        lane.session = LaneSession(a1, expiresAtEpochMs = 1)
        HomeCatalogSettingsRepository.setHideDiscover(true) // gated: owed to A
        remote.blob = null
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "refused: expired")
        lane.session = LaneSession(a1, null)
        HomeCatalogSettingsSyncService.pullFromServer(slot) // the next settle retries the debt
        afterDebounce()
        assertEquals(listOf("push p$slot $a1 discover=true"), transport.sent)
    }

    /**
     * The malformed-blob repair carries the pull's stamp: B signs in after A's apply section and
     * before the repair; the whole repair is refused (nothing exported for or sent as B), and the
     * step fails. Break: take a fresh stamp for the repair.
     */
    @Test
    fun theMalformedBlobRepairKeepsThePullsStampAndIsRefusedWhole() = real {
        HomeCatalogSettingsRepository.setHideDiscover(true) // the raced edit (gated) for A
        remote.blob = buildJsonObject { put("items", "not-a-list") }
        val (paused, release) = pauseAt("beforeRepair")
        val pull = async { runCatching { HomeCatalogSettingsSyncService.pullFromServer(slot) } }
        paused.await() // A's apply section consumed the debt and settled; the repair has not started
        openAs(userB, serial = 2)
        release.complete(Unit)
        assertFails { pull.await().getOrThrow() }
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "refused whole: nothing sent with B's session")
    }
}
