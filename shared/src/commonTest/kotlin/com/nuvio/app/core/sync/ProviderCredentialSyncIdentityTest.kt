package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.AuthTicket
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
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4 paths (iii) and (iv), 10.9): `ProviderCredentialSync`
 * on tvOS (`IdentityGate.barrierMode` on). The pull runs on the library client through the seam (a
 * fake); every write (seed, replay, observer push, and the settings sanitise rewrite) goes through
 * a session-bound sender whose lane and transport are fakes, so each request shows which session
 * (bearer) it carried. Identity changes are driven as the settings identity tests drive them
 * (`IdentityRuntime.setForTest`, with the auth state and the lane's session moved with them).
 * Real time (the observer debounces 500 ms). The MDBList key is the credential every case edits;
 * every value is a fake.
 *
 * Method names carry the spec's test names (T3a, T3b, T3c, CredentialPullHeldAccountChangeTest,
 * PullHeldSessionSwapTest, CredentialReplayTwoSectionTest, CredentialSeedHandOffTest,
 * CredentialSettledDebtTest, CredentialUndoAheadOfObserverTest, CredentialObserverOneIdentityTest).
 */
class ProviderCredentialSyncIdentityTest {

    private class PullRemote : ProviderCredentialSync.Remote {
        val calls = mutableListOf<String>()
        @Volatile var rows: List<SupabaseProviderCredential> = emptyList()
        @Volatile var pullEntered: CompletableDeferred<Unit>? = null
        @Volatile var pullGate: CompletableDeferred<Unit>? = null
        @Volatile var responseReady: CompletableDeferred<Unit>? = null
        @Volatile var responseGate: CompletableDeferred<Unit>? = null
        @Volatile var failNextPull = false

        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            pullEntered?.complete(Unit)
            pullGate?.await()
            calls += "pull $profileId"
            if (failNextPull) {
                failNextPull = false
                error("scripted pull failure")
            }
            val response = rows
            responseReady?.complete(Unit)
            responseGate?.await()
            return response
        }

        override suspend fun seed(parameters: JsonObject) {
            calls += "library seed" // never in barrier mode
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "library push" // never in barrier mode
        }
    }

    /** The lane the sender captures in: the live session (with its ticket) and an optional hold. */
    private class Lane : SessionLane {
        @Volatile var session: LaneSession? = null

        override suspend fun <T> run(block: (LaneSession?) -> T): T = block(session)
    }

    /**
     * Records each raw write: "seed"/"push" with its shape ("all" for a whole snapshot, "only" for
     * non-blank providers alone), profile, non-blank providers and the bearer; or "sanitise" for the
     * settings blob rewrite. [failNext] scripted 401 "JWT expired" responses; [hangNext] scripted
     * requests that outlive the sender's timeout (unknown outcome).
     */
    private class Transport : PushTransport {
        val sent = mutableListOf<String>()
        @Volatile var failNext = 0
        /** The status and body a scripted failure answers with; null: 401 "JWT expired". */
        @Volatile var failResponse: Pair<Int, String>? = null
        @Volatile var hangNext = 0
        /** Holds the next request in flight until completed; [holdEntered] completes when it is held. */
        @Volatile var holdNext: CompletableDeferred<Unit>? = null
        @Volatile var holdEntered: CompletableDeferred<Unit>? = null

        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            holdNext?.let { hold ->
                holdNext = null
                holdEntered?.complete(Unit)
                hold.await()
            }
            val bearer = headers["Authorization"]!!.removePrefix("Bearer ")
            val parameters = Json.parseToJsonElement(body).jsonObject
            val profile = parameters["p_profile_id"]!!.jsonPrimitive.content
            val line = when {
                url.endsWith("rpc/sync_push_profile_settings_blob") -> "sanitise p$profile $bearer"
                else -> {
                    val kind = if (url.endsWith("rpc/sync_seed_provider_credentials")) "seed" else "push"
                    val values = (parameters["p_credentials"] as JsonArray).map { element ->
                        val credential = element.jsonObject
                        credential["provider"]!!.jsonPrimitive.content to
                            credential["credential_json"]!!.jsonObject.values.single().jsonPrimitive.content
                    }
                    val shape = if (values.any { it.second.isBlank() }) "all" else "only"
                    val nonBlank = values.filter { it.second.isNotBlank() }.map { "${it.first}=${it.second}" }.sorted()
                    "$kind $shape p$profile ${nonBlank.joinToString(",")} $bearer"
                }
            }
            if (hangNext > 0) {
                hangNext--
                sent += "$line hung"
                delay(5_000)
            }
            if (failNext > 0) {
                failNext--
                sent += "$line failed"
                val (status, failBody) = failResponse ?: (401 to """{"code":"PGRST301","details":null,"hint":null,"message":"JWT expired"}""")
                return RawHttpResponse(status, "", url, failBody, emptyMap())
            }
            sent += line
            return RawHttpResponse(204, "", url, "", emptyMap())
        }
    }

    private val remote = PullRemote()
    private val lane = Lane()
    private val transport = Transport()
    private val reports = mutableListOf<String>()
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
        ProviderCredentialSync.clearAccountState()
        ProviderCredentialSync.remoteForTest = remote
        val sender = SessionBoundRpc(
            lane = lane,
            transport = transport,
            rateLimit = BackendRateLimitCoordinator(),
            endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "publishable") },
            userAgent = { "test" },
            timeoutMs = 1_000,
        )
        ProviderCredentialSync.sessionRpcForTest = sender
        ProfileSettingsSync.sessionRpcForTest = sender
        ProviderCredentialSync.reportSessionErrorForTest = { ticket, kind, source -> reports += "report ${ticket.serial} $kind $source" }
        MdbListSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.setApiKey("")
        TmdbSettingsRepository.setApiKey("")
    }

    @AfterTest
    fun tearDown() {
        ProviderCredentialSync.clearAccountState()
        ProviderCredentialSync.gatePauseForTest = null
        IdentityGate.barrierMode = false
        ProviderCredentialSync.remoteForTest = null
        ProviderCredentialSync.sessionRpcForTest = null
        ProviderCredentialSync.reportSessionErrorForTest = null
        ProviderCredentialSync.observerBeforeHandleForTest = null
        ProviderCredentialSync.observerHandledForTest = null
        ProfileSettingsSync.sessionRpcForTest = null
        MdbListSettingsRepository.setApiKey("")
        TmdbSettingsRepository.setApiKey("")
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    /** Open for [account] on the test slot: a new epoch, the auth state, and that session (ticket = serial + 40) in the lane. */
    private fun openAs(account: AccountKey.Account, serial: Long) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = epoch),
        )
        IdentityRuntime.authSerial = { serial }
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = account.userId, email = null, isAnonymous = false) }
        lane.session = LaneSession(bearer(account, serial), null, AuthTicket(serial + 40))
    }

    private fun bearer(account: AccountKey.Account, serial: Long) = "${account.userId}#$serial"
    private val a1 get() = bearer(userA, 1)
    private val b2 get() = bearer(userB, 2)

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(60_000) { block() } } }

    private suspend fun eventually(what: String, condition: () -> Boolean) {
        val mark = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (mark.elapsedNow().inWholeMilliseconds > 5_000) error("timed out waiting for $what: ${transport.sent}")
            delay(20)
        }
    }

    private fun row(value: String) = SupabaseProviderCredential(
        provider = ProviderCredentialIds.MDBLIST,
        credentialJson = buildJsonObject { put(PROVIDER_API_KEY_FIELD, value) },
    )

    private fun localKey() = MdbListSettingsRepository.snapshot().apiKey
    private fun bookkeeping() = ProviderCredentialSync.bookkeepingForTest()
    private fun stage(value: String) =
        ProviderCredentialSync.stageLegacyBlobCredentials(IdentityGate.stamp()!!, slot, mapOf("mdblist_api_key" to value))

    /** Pauses the sync at [point] the first time it is reached; returns (paused, release). */
    private fun pauseAt(point: String): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProviderCredentialSync.gatePauseForTest = { at ->
            if (at == point && !paused.isCompleted) {
                paused.complete(Unit)
                release.await()
            }
        }
        return paused to release
    }

    private suspend fun syncCatching(): Result<Boolean> = runCatching { ProviderCredentialSync.syncFromRemote(slot) }

    /** The server and this device hold [value] for A; a first pull baselines it. */
    private suspend fun baselinedAt(value: String, observe: Boolean = false) {
        MdbListSettingsRepository.setApiKey(value)
        remote.rows = listOf(row(value))
        ProviderCredentialSync.syncFromRemote(slot)
        if (observe) {
            ProviderCredentialSync.startObserving()
            delay(800) // the observer's first emission (debounced) only meets the baseline
        }
        remote.calls.clear()
        transport.sent.clear()
    }

    /**
     * A pull during which the user edits to [edit] (the server keeps returning [server]); paused
     * before the replay's capture. Returns the running pull and its release.
     */
    private suspend fun CoroutineScope.pullWithEditHeldBeforeReplay(server: String, edit: String): Pair<kotlinx.coroutines.Deferred<Result<Boolean>>, CompletableDeferred<Unit>> {
        remote.rows = listOf(row(server))
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        val (paused, release) = pauseAt("beforeCapture:replay")
        val pull = async { syncCatching() }
        remote.pullEntered!!.await()
        MdbListSettingsRepository.setApiKey(edit)
        remote.pullGate!!.complete(Unit)
        paused.await()
        remote.pullEntered = null
        remote.pullGate = null
        return pull to release
    }

    // ---- path (iii): the staged legacy credential

    /**
     * T3a `StagedSeedHeldAccountChangeTest`: A's consumer is held after the peek; B signs in on the
     * same slot (the account wipe clears the map) and stages its own value; release. No seed goes
     * out for A or with B's session, B's entry is neither removed nor changed, and B's own pull
     * seeds B's value once. Break: key by slot.
     */
    @Test
    fun t3a_aStagedSeedHeldAcrossASameSlotAccountChangeSeedsNothingIntoTheNewAccount() = real {
        stage("K-a")
        val (paused, release) = pauseAt("afterSeedExport")
        val pull = async { syncCatching() }
        paused.await()
        openAs(userB, serial = 2)
        ProviderCredentialSync.clearAccountState() // the account wipe
        stage("K-b")
        release.complete(Unit)
        assertTrue(pull.await().isFailure, "A's seed is refused: a failed seed, as at the base")
        assertEquals(emptyList(), transport.sent)
        assertEquals("", localKey(), "nothing applied")
        assertEquals(listOf("staged user-b/$slot=mdblist_api_key:K-b"), bookkeeping(), "B's entry untouched")
        ProviderCredentialSync.gatePauseForTest = null
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("seed only p$slot mdblist=K-b $b2", "sanitise p$slot $b2"), transport.sent)
        assertEquals("K-b", localKey())
        assertEquals(emptyList(), reports)
    }

    /** T3a without a wipe: A's staged entry is never peeked by B's pull on the same slot. Break: key by slot. */
    @Test
    fun t3a_aStagedEntryIsNeverSeededIntoAnotherAccountOnTheSameSlot() = real {
        stage("K-a")
        openAs(userB, serial = 2)
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(emptyList(), transport.sent, "B has nothing staged and nothing local")
        assertEquals("", localKey())
        assertEquals(listOf("staged user-a/$slot=mdblist_api_key:K-a"), bookkeeping().filter { it.startsWith("staged") })
        openAs(userA, serial = 3)
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(
            listOf("seed only p$slot mdblist=K-a ${bearer(userA, 3)}", "sanitise p$slot ${bearer(userA, 3)}"),
            transport.sent,
            "A's entry kept for A",
        )
    }

    /** T3b `StagedSeedFailureRetryTest` (a): the seed fails; the entry is kept and a retry seeds it once. Break: remove at peek. */
    @Test
    fun t3b_aFailedSeedKeepsTheEntryAndARetrySeedsItOnce() = real {
        stage("K-a")
        transport.failNext = 1
        assertTrue(syncCatching().isFailure)
        assertEquals(listOf("staged user-a/$slot=mdblist_api_key:K-a"), bookkeeping().filter { it.startsWith("staged") })
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("seed only p$slot mdblist=K-a $a1 failed", "seed only p$slot mdblist=K-a $a1"), transport.sent.filter { it.startsWith("seed") })
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("staged") })
    }

    /** T3b (b): the seed is cancelled before its send; the entry is kept and a retry seeds it once. */
    @Test
    fun t3b_aCancelledSeedKeepsTheEntryAndARetrySeedsItOnce() = real {
        stage("K-a")
        val (paused, _) = pauseAt("beforeCapture:seed")
        val pull = async { syncCatching() }
        paused.await()
        pull.cancel()
        runCatching { pull.await() }
        ProviderCredentialSync.gatePauseForTest = null
        assertEquals(listOf("staged user-a/$slot=mdblist_api_key:K-a"), bookkeeping().filter { it.startsWith("staged") })
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("seed only p$slot mdblist=K-a $a1"), transport.sent.filter { it.startsWith("seed") })
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("staged") })
    }

    /** T3b (c): the seed times out (unknown outcome); the entry is kept and a retry seeds it once. */
    @Test
    fun t3b_anUnknownSeedOutcomeKeepsTheEntryAndARetrySeedsItOnce() = real {
        stage("K-a")
        transport.hangNext = 1
        assertTrue(syncCatching().isFailure)
        assertEquals(listOf("staged user-a/$slot=mdblist_api_key:K-a"), bookkeeping().filter { it.startsWith("staged") })
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("seed only p$slot mdblist=K-a $a1 hung", "seed only p$slot mdblist=K-a $a1"), transport.sent.filter { it.startsWith("seed") })
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("staged") })
    }

    /** T3b (d): a re-stage during the seed survives the seed's success (removed only by the peeked revision). */
    @Test
    fun t3b_aReStageDuringTheSeedSurvivesItsSuccess() = real {
        stage("K-a")
        val (paused, release) = pauseAt("beforeCapture:seed")
        val pull = async { syncCatching() }
        paused.await()
        stage("K-a2")
        release.complete(Unit)
        assertTrue(pull.await().isSuccess)
        assertEquals(listOf("seed only p$slot mdblist=K-a $a1"), transport.sent, "no sanitise: the entry was re-staged")
        assertEquals(listOf("staged user-a/$slot=mdblist_api_key:K-a2"), bookkeeping().filter { it.startsWith("staged") })
    }

    /** T3c `StagedWipeAndRetentionTest` (a): an unrelated failed pull keeps the entry; the next pull seeds it once. */
    @Test
    fun t3c_aFailedPullKeepsTheEntryWithoutAWipe() = real {
        stage("K-a")
        remote.failNextPull = true
        assertTrue(syncCatching().isFailure)
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("seed only p$slot mdblist=K-a $a1"), transport.sent.filter { it.startsWith("seed") })
    }

    /** T3c (b): the account wipe clears the map; nothing is seeded after it. */
    @Test
    fun t3c_theAccountWipeClearsTheStagedEntries() = real {
        stage("K-a")
        ProviderCredentialSync.clearAccountState()
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(emptyList(), transport.sent)
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("staged") })
    }

    /** T3c (c): every row already present → migrated without a seed: the entry is removed and the sanitise is authorised. */
    @Test
    fun t3c_allRowsPresentMigratesWithoutASeed() = real {
        stage("K-a")
        remote.rows = listOf(row("K-server"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("sanitise p$slot $a1"), transport.sent, "no seed; the sanitise runs under A's stamp")
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("staged") })
        assertEquals("K-server", localKey())
    }

    /** The sanitise hand-off: B signs in on the same slot before A's rewrite → refused, nothing sent for B. Break: a fresh stamp. */
    @Test
    fun sanitiseHandOff_anAccountChangeBeforeTheRewriteRefusesIt() = real {
        stage("K-a")
        remote.rows = listOf(row("K-server"))
        val (paused, release) = pauseAt("beforeSanitise")
        val pull = async { syncCatching() }
        paused.await()
        openAs(userB, serial = 2)
        release.complete(Unit)
        pull.await()
        assertEquals(emptyList(), transport.sent)
    }

    /** `CredentialSeedHandOffTest`: A's seed is assembled; B signs in on the same slot before the send → nothing is sent at all. Break: a fresh stamp for the seed. */
    @Test
    fun credentialSeedHandOff_anAccountChangeBeforeTheSeedSendSendsNothing() = real {
        MdbListSettingsRepository.setApiKey("K-local")
        val (paused, release) = pauseAt("beforeCapture:seed")
        val pull = async { syncCatching() }
        paused.await()
        openAs(userB, serial = 2)
        release.complete(Unit)
        assertTrue(pull.await().isFailure, "a refused seed is a failed seed")
        assertEquals(emptyList(), transport.sent)
        assertEquals(emptyList(), reports, "a refused capture reports nothing")
        assertEquals(emptyList(), bookkeeping().filter { it.contains("user-b") })
    }

    // ---- path (iv): the credential pull

    /** `CredentialPullHeldAccountChangeTest`: A's response is held; B signs in on the same slot; release → nothing applied, no bookkeeping changed. Break: apply without the section. */
    @Test
    fun credentialPullHeldAccountChange_nothingAppliedNoBookkeepingChanged() = real {
        baselinedAt("A")
        val before = bookkeeping()
        remote.rows = listOf(row("S"))
        remote.responseReady = CompletableDeferred()
        remote.responseGate = CompletableDeferred()
        val pull = async { syncCatching() }
        remote.responseReady!!.await()
        openAs(userB, serial = 2)
        remote.responseGate!!.complete(Unit)
        assertFalse(pull.await().getOrThrow(), "refused: nothing applied")
        assertEquals("A", localKey())
        assertEquals(before, bookkeeping())
        assertEquals(emptyList(), transport.sent)
    }

    /** `PullHeldSessionSwapTest` (credentials): the request is held, B signs in so it goes out with B's session, the response is released → nothing applied or staged. Break: a stamp taken after the response. */
    @Test
    fun pullHeldSessionSwap_theRequestGoesOutWithTheNewSessionAndNothingApplies() = real {
        baselinedAt("A")
        val before = bookkeeping()
        remote.rows = listOf(row("S"))
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        val pull = async { syncCatching() }
        remote.pullEntered!!.await()
        openAs(userB, serial = 2)
        remote.pullGate!!.complete(Unit)
        assertFalse(pull.await().getOrThrow())
        assertEquals(listOf("pull $slot"), remote.calls)
        assertEquals("A", localKey())
        assertEquals(before, bookkeeping())
        assertEquals(emptyList(), transport.sent)
    }

    /** `CredentialReplayTwoSectionTest` (a): the replay fails → conservative baseline, the debt held at the attempted value; the retry replays it. */
    @Test
    fun credentialReplayTwoSection_a_aFailedReplayThenARetry() = real {
        baselinedAt("A")
        transport.failNext = 1
        val (pull, release) = pullWithEditHeldBeforeReplay(server = "A", edit = "B")
        release.complete(Unit)
        assertTrue(pull.await().isSuccess)
        ProviderCredentialSync.gatePauseForTest = null
        assertEquals(listOf("baseline user-a/$slot=A", "observed user-a/$slot=B", "pending user-a/$slot=mdblist:B"), bookkeeping())
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push only p$slot mdblist=B $a1 failed", "push only p$slot mdblist=B $a1"), transport.sent)
        assertEquals(listOf("baseline user-a/$slot=B", "observed user-a/$slot=B"), bookkeeping())
        assertEquals(emptyList(), reports, "a replay failure is never reported")
    }

    /** (b): cancelled between the sections → the debt is kept and the next pull replays it. Break: record the success baseline in the apply section. */
    @Test
    fun credentialReplayTwoSection_b_cancelledBetweenTheSectionsKeepsTheDebt() = real {
        baselinedAt("A")
        val (pull, _) = pullWithEditHeldBeforeReplay(server = "A", edit = "B")
        pull.cancel()
        runCatching { pull.await() }
        ProviderCredentialSync.gatePauseForTest = null
        assertEquals(listOf("baseline user-a/$slot=A", "observed user-a/$slot=B", "pending user-a/$slot=mdblist:B"), bookkeeping())
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push only p$slot mdblist=B $a1"), transport.sent)
        assertEquals("B", localKey())
    }

    /** (c): a same-slot account change between the sections → the replay and the result section are refused; no B bookkeeping. */
    @Test
    fun credentialReplayTwoSection_c_anAccountChangeBetweenTheSectionsRefusesTheResult() = real {
        baselinedAt("A")
        val (pull, release) = pullWithEditHeldBeforeReplay(server = "A", edit = "B")
        val afterApply = bookkeeping()
        openAs(userB, serial = 2)
        release.complete(Unit)
        assertTrue(pull.await().isFailure, "the replay is refused and the pull stops on the target change")
        assertEquals(emptyList(), transport.sent)
        assertEquals(afterApply, bookkeeping(), "section 1's state stands; nothing booked for B")
        assertEquals(emptyList(), bookkeeping().filter { it.contains("user-b") })
    }

    /**
     * (d): no prior debt; the user edits during the fetch; the job is cancelled before the replay
     * completes; then the observer emission and a later pull run → the edit is still held and is
     * replayed, never replaced by the server's value. Break: hold only previously held entries.
     */
    @Test
    fun credentialReplayTwoSection_d_anEditFoundDuringThePullSurvivesACancelledReplay() = real {
        baselinedAt("A", observe = true)
        val (pull, _) = pullWithEditHeldBeforeReplay(server = "A", edit = "B")
        pull.cancel()
        runCatching { pull.await() }
        ProviderCredentialSync.gatePauseForTest = null
        delay(1_000) // the observer's emission for B runs (equal to the observed snapshot: no push)
        assertEquals(emptyList(), transport.sent)
        remote.rows = listOf(row("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push only p$slot mdblist=B $a1"), transport.sent)
        assertEquals("B", localKey())
    }

    /** `CredentialSettledDebtTest`: a failed edit B is held; the server then has B (retired); another device moves it to C; the next pull applies C. Break: keep settled entries. */
    @Test
    fun credentialSettledDebt_aRetiredEditNeverHoldsBackTheServersLaterValue() = real {
        baselinedAt("A")
        transport.failNext = 1
        val (pull, release) = pullWithEditHeldBeforeReplay(server = "A", edit = "B")
        release.complete(Unit)
        pull.await()
        ProviderCredentialSync.gatePauseForTest = null
        remote.rows = listOf(row("B"))
        ProviderCredentialSync.syncFromRemote(slot) // settled: retired
        remote.rows = listOf(row("C"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals("C", localKey())
        assertEquals(listOf("push only p$slot mdblist=B $a1 failed"), transport.sent)
    }

    /**
     * `CredentialUndoAheadOfObserverTest`: B is edited during a pull; cancel before the replay;
     * change back to A; the next pull runs before the observer, with the server at C → C is
     * applied and A is not replayed. Break: overlay held providers without the undo reconcile.
     */
    @Test
    fun credentialUndoAheadOfObserver_theServersValueWinsOverAnUndoneEdit() = real {
        baselinedAt("A", observe = true)
        val (pull, _) = pullWithEditHeldBeforeReplay(server = "A", edit = "B")
        pull.cancel()
        runCatching { pull.await() }
        ProviderCredentialSync.gatePauseForTest = null
        delay(1_000) // the observer's emission for B (no push)
        MdbListSettingsRepository.setApiKey("A") // the undo
        remote.rows = listOf(row("C"))
        ProviderCredentialSync.syncFromRemote(slot) // ahead of the observer's debounce
        delay(1_000)
        assertEquals("C", localKey())
        assertEquals(emptyList(), transport.sent, "the undone edit is never replayed")
    }

    /**
     * Review C2 r4, part A, finding 2: the server and baseline hold A; a failed observer push holds
     * B; a pull starts with local B; while its rows are in flight the user undoes to A; the pull
     * returns C → C is applied locally and nothing is pushed for MDBList (the undo is retired, not
     * overlaid as a concurrent edit). Break: do not exclude the undone providers from the overlay.
     */
    @Test
    fun credentialUndoDuringAPull_theServersValueWinsAndNothingIsReplayed() = real {
        baselinedAt("A", observe = true)
        transport.failNext = 1
        MdbListSettingsRepository.setApiKey("B")
        eventually("the edit held") { bookkeeping().contains("pending user-a/$slot=mdblist:B") }
        remote.rows = listOf(row("C"))
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        val pull = async { syncCatching() }
        remote.pullEntered!!.await() // the pull read local B
        MdbListSettingsRepository.setApiKey("A") // the undo, while the rows are in flight
        remote.pullGate!!.complete(Unit)
        assertTrue(pull.await().isSuccess)
        remote.pullEntered = null
        remote.pullGate = null
        delay(1_000) // the observer's queued emission for A
        assertEquals("C", localKey())
        assertEquals(listOf("push all p$slot mdblist=B $a1 failed"), transport.sent, "the undone edit is never replayed")
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("pending") })
    }

    // ---- path (iv): the observer

    /**
     * `CredentialObserverOneIdentityTest`: A's emission is held before its stamp; B signs in on the
     * same slot and B's value loads; release → nothing compared, booked or sent under B. Break:
     * skip the rebuilt-snapshot comparison.
     */
    @Test
    fun credentialObserverOneIdentity_anEmissionFromAnotherIdentityIsNeverBookedOrSent() = real {
        baselinedAt("A", observe = true)
        val (paused, release) = pauseAt("observerBeforeStamp")
        MdbListSettingsRepository.setApiKey("A2") // A's edit
        paused.await()
        openAs(userB, serial = 2)
        MdbListSettingsRepository.setApiKey("B-stored") // B's stored value, as the reload loads it
        release.complete(Unit)
        delay(1_200) // B's own load emission is then B's first observation (baseline only, no push)
        ProviderCredentialSync.gatePauseForTest = null
        assertEquals(emptyList(), transport.sent, "nothing is sent for either identity")
        assertEquals(emptyList(), bookkeeping().filter { it.endsWith("=A2") }, "A's emission is booked nowhere")
        assertEquals(
            listOf("baseline user-b/$slot=B-stored", "observed user-b/$slot=B-stored"),
            bookkeeping().filter { it.contains("user-b") },
        )
    }

    /** A refused capture on the observer push is a failed send: the edit is held (today's bookkeeping) and nothing is reported; the next pull replays it. */
    @Test
    fun observerRefusedCaptureIsAFailedSendWithNoReport() = real {
        baselinedAt("A", observe = true)
        lane.session = LaneSession(a1, expiresAtEpochMs = 1, ticket = AuthTicket(41))
        MdbListSettingsRepository.setApiKey("B")
        eventually("the edit held") { bookkeeping().contains("pending user-a/$slot=mdblist:B") }
        assertEquals(emptyList(), transport.sent)
        assertEquals(emptyList(), reports)
        lane.session = LaneSession(a1, null, AuthTicket(41))
        remote.rows = listOf(row("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push only p$slot mdblist=B $a1"), transport.sent)
    }

    /**
     * Review C2 r1 finding 1: an observer push changing A to B fails (B is held); the profile round
     * trip's return re-baselines this (account, slot); the next pull (server still A) replays B, as
     * the base did, instead of taking the held B for an undo and applying A. The return's fan-out
     * is [ProviderCredentialSync.onProfileChanged] on this scope (the outgoing leg's re-baseline is
     * of the other slot's scope and never touches this one). Break: re-baseline at the local value.
     */
    @Test
    fun credentialProfileRoundTrip_aHeldEditSurvivesTheReturnsRebaseline() = real {
        baselinedAt("A", observe = true)
        transport.failNext = 1
        MdbListSettingsRepository.setApiKey("B")
        eventually("the edit held") { bookkeeping().contains("pending user-a/$slot=mdblist:B") }
        ProviderCredentialSync.onProfileChanged() // the return's fan-out
        assertEquals(
            listOf("baseline user-a/$slot=A", "observed user-a/$slot=B", "pending user-a/$slot=mdblist:B"),
            bookkeeping(),
            "the believed-server baseline is kept for the held provider",
        )
        remote.rows = listOf(row("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push all p$slot mdblist=B $a1 failed", "push only p$slot mdblist=B $a1"), transport.sent)
        assertEquals("B", localKey())
        assertEquals(listOf("baseline user-a/$slot=B", "observed user-a/$slot=B"), bookkeeping())
    }

    /** Moves the test's active slot (the profile switch's runtime and sync side) to [to], as A. */
    private fun switchToSlot(to: Int, serial: Long) {
        SettingsSyncTestHooks.activeSlotForTest = { to }
        slot = to
        openAs(userA, serial)
    }

    /**
     * An observer push holding B in flight (the server holds A); the profile switches while the
     * request is held; returns (the home slot, the release).
     */
    private suspend fun observerPushHeldAcrossASwitch(fail: Boolean): Pair<Int, CompletableDeferred<Unit>> {
        baselinedAt("A", observe = true)
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        transport.holdEntered = entered
        transport.holdNext = hold
        if (fail) transport.failNext = 1
        MdbListSettingsRepository.setApiKey("B")
        entered.await() // B's request is in flight
        val home = slot
        switchToSlot(home + 1, serial = 1)
        return home to hold
    }

    /**
     * Review C2 r2 finding 2: server A, edit to B, the profile switches while B's request is in
     * flight, the request fails after the switch (its failure section is refused), return → the
     * next credential pull replays B, never replacing it with A. Break: record the debt only in the
     * failure section.
     */
    @Test
    fun credentialObserverFailureAfterASwitch_theEditIsReplayedOnReturn() = real {
        val (home, release) = observerPushHeldAcrossASwitch(fail = true)
        release.complete(Unit)
        eventually("the failed push") { transport.sent.any { it.endsWith("failed") } }
        delay(200)
        switchToSlot(home, serial = 1)
        ProviderCredentialSync.onProfileChanged() // the return's fan-out
        remote.rows = listOf(row("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push all p$home mdblist=B $a1 failed", "push only p$home mdblist=B $a1"), transport.sent)
        assertEquals("B", localKey())
    }

    /**
     * Review C2 r2 finding 2 (the other half): a confirmed delivery whose result section is refused
     * by the switch settles the debt recorded before the send; nothing is held. Break: leave the
     * recorded debt when the result section is refused.
     */
    @Test
    fun credentialObserverDeliveredAfterASwitch_theRecordedDebtIsSettled() = real {
        val (_, release) = observerPushHeldAcrossASwitch(fail = false)
        release.complete(Unit)
        eventually("the delivered push") { transport.sent.isNotEmpty() }
        delay(200)
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("pending") })
    }

    /** Switch away (another profile) and back: the return's re-baseline runs ([ProviderCredentialSync.onProfileChanged]). */
    private fun switchAwayAndBack(home: Int) {
        switchToSlot(home, serial = 1) // a new epoch: the held send's stamp no longer commits
        ProviderCredentialSync.onProfileChanged()
    }

    /**
     * Review C2 r3 (1): local and server A; B's observer request is held; switch away and back
     * (the return keeps baseline A, B held); B is delivered and its result section refused → the
     * server's B is baselined and the debt settled; changing back to A is an edit against B, so the
     * observer pushes A, and a later pull (server A) keeps A. Break: leave the baseline at A.
     */
    @Test
    fun credentialDeliveredAfterAReturn_aChangeBackIsPushedNotTakenForAnUndo() = real {
        val (home, release) = observerPushHeldAcrossASwitch(fail = false)
        switchAwayAndBack(home)
        release.complete(Unit)
        eventually("B delivered") { transport.sent.isNotEmpty() }
        delay(200)
        assertEquals(listOf("baseline user-a/$home=B", "observed user-a/$home=B"), bookkeeping().filter { it.contains("/$home=") })
        MdbListSettingsRepository.setApiKey("A")
        eventually("A pushed") { transport.sent.size == 2 }
        remote.rows = listOf(row("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push all p$home mdblist=B $a1", "push all p$home mdblist=A $a1"), transport.sent)
        assertEquals("A", localKey())
    }

    /**
     * Review C2 r3 (2): B's request is held; switch away and back with a second edit to C made
     * before the return's re-baseline; B is delivered, its result section refused → baseline B and
     * C held; the next pull (server B) replays C. Break: settle the debt whatever the local value.
     */
    @Test
    fun credentialDeliveredAfterAReturn_aSecondEditStaysHeldAndIsReplayed() = real {
        val (home, release) = observerPushHeldAcrossASwitch(fail = false)
        switchToSlot(home, serial = 1)
        MdbListSettingsRepository.setApiKey("C") // the second edit, ahead of the fan-out
        ProviderCredentialSync.onProfileChanged()
        release.complete(Unit)
        eventually("B delivered") { transport.sent.isNotEmpty() }
        delay(1_200) // C's queued emission meets the observed C: no push of its own
        assertEquals(
            listOf("baseline user-a/$home=B", "observed user-a/$home=C", "pending user-a/$home=mdblist:C"),
            bookkeeping().filter { it.contains("/$home=") },
        )
        remote.rows = listOf(row("B"))
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals(listOf("push all p$home mdblist=B $a1", "push only p$home mdblist=C $a1"), transport.sent)
        assertEquals("C", localKey())
    }

    /**
     * Review C2 r4, part A, finding 3: MDBList and TMDB both hold A (server and local); MDBList is
     * edited to B and the whole-snapshot send (B, A) is held; meanwhile TMDB is edited to C and the
     * profile switches away and back (the return records (B, C) and re-baselines TMDB at C); the old
     * send is delivered and its result section refused → the server's (B, A) is baselined and the
     * local TMDB C is held as debt; restoring TMDB to A is then an undo against what the server
     * holds, so nothing more is sent. Break: reconcile only the send's edit set.
     */
    @Test
    fun credentialDeliveredAfterAReturn_anotherProvidersBaselineFollowsWhatTheSendCarried() = real {
        fun tmdb(value: String) = SupabaseProviderCredential(
            provider = ProviderCredentialIds.TMDB,
            credentialJson = buildJsonObject { put(PROVIDER_API_KEY_FIELD, value) },
        )
        TmdbSettingsRepository.setApiKey("A")
        MdbListSettingsRepository.setApiKey("A")
        remote.rows = listOf(row("A"), tmdb("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        ProviderCredentialSync.startObserving()
        delay(800) // the observer's first emission only meets the baseline
        transport.sent.clear()
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        transport.holdEntered = entered
        transport.holdNext = hold
        MdbListSettingsRepository.setApiKey("B")
        entered.await() // (B, A) is in flight
        val home = slot
        switchToSlot(home + 1, serial = 1)
        switchToSlot(home, serial = 1) // a new epoch: the held send's stamp no longer commits
        TmdbSettingsRepository.setApiKey("C") // ahead of the return's fan-out
        ProviderCredentialSync.onProfileChanged()
        hold.complete(Unit)
        eventually("(B, A) delivered") { transport.sent.isNotEmpty() }
        delay(1_200) // the queued emission for (B, C) meets the observed (B, C): no push of its own
        assertEquals(
            listOf("baseline user-a/$home=B", "observed user-a/$home=B", "pending user-a/$home=${ProviderCredentialIds.TMDB}:C"),
            bookkeeping().filter { it.contains("/$home=") },
            "TMDB is owed at C against the server's A",
        )
        TmdbSettingsRepository.setApiKey("A") // back at what the server holds
        delay(1_200)
        assertEquals(listOf("push all p$home mdblist=B,tmdb=A $a1"), transport.sent, "the restore sends nothing")
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("pending") })
    }

    /**
     * Review C2 r5, part A, finding 1 (the reviewer's schedule): MDBList (X) and TMDB (Y) hold A,
     * locally and on the server. An edit of Y to B fails: Y=B is held. Before the observer handles
     * another emission, Y is undone to A and X edited to B; the observer sends the whole snapshot
     * (X=B, Y=A) with X alone as its edit, and the response is held; switch away and back (the
     * return observes (B, A)); the send is delivered and its result section refused → Y is
     * baselined at A AND the older Y=B debt is retired, since local Y still equals what was sent
     * (at the base the successful whole-snapshot send cleared it). Then another device moves the
     * server's Y to D, the user edits Y to C and a pull runs before the observer's debounce: the
     * pull applies the server's D, and nothing replays C over it. Break: retire only this send's
     * entries → the old Y=B debt stays and the pull overlays and replays C.
     */
    @Test
    fun credentialDeliveredAfterAReturn_anOlderUndoneDebtOnAnotherProviderIsRetired() = real {
        fun tmdb(value: String) = SupabaseProviderCredential(
            provider = ProviderCredentialIds.TMDB,
            credentialJson = buildJsonObject { put(PROVIDER_API_KEY_FIELD, value) },
        )
        // C2 final delta, part Y: no fixed sleeps. Every wait is on an observed signal (the
        // observer's handled emissions, the transport's hold) with a generous timeout; the debounce
        // stays real-time, and the final pull is ordered against the observer by a gate.
        fun ProviderCredentialSnapshot.v(provider: String) = values.firstOrNull { it.provider == provider }?.value
        val mdb = ProviderCredentialIds.MDBLIST
        val tm = ProviderCredentialIds.TMDB
        val handled = kotlinx.coroutines.flow.MutableStateFlow<List<ProviderCredentialSnapshot>>(emptyList())
        ProviderCredentialSync.observerHandledForTest = { snapshot -> handled.update { it + snapshot } }
        suspend fun handledWhere(what: String, condition: (ProviderCredentialSnapshot) -> Boolean) {
            val found = withTimeoutOrNull(30_000) { handled.first { list -> list.any(condition) } }
            assertTrue(found != null, "the observer handled $what: ${handled.value.map { it.v(mdb) to it.v(tm) }}")
        }
        TmdbSettingsRepository.setApiKey("A")
        MdbListSettingsRepository.setApiKey("A")
        remote.rows = listOf(row("A"), tmdb("A"))
        ProviderCredentialSync.syncFromRemote(slot)
        ProviderCredentialSync.startObserving()
        handledWhere("the observer's first emission (A, A)") { it.v(mdb) == "A" && it.v(tm) == "A" } // initialised: it only meets the baseline
        transport.sent.clear()
        val home = slot
        transport.failNext = 1
        TmdbSettingsRepository.setApiKey("B")
        // The failed emission handled: its failure bookkeeping and its session-error report are done.
        handledWhere("the failed (A, B) emission") { it.v(mdb) == "A" && it.v(tm) == "B" }
        assertTrue(bookkeeping().contains("pending user-a/$home=$tm:B"), "Y=B held")
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        transport.holdEntered = entered
        transport.holdNext = hold
        TmdbSettingsRepository.setApiKey("A") // the undo of Y
        MdbListSettingsRepository.setApiKey("B") // the edit of X, in the same debounced emission
        entered.await() // (B, A) is in flight
        switchToSlot(home + 1, serial = 1)
        switchToSlot(home, serial = 1) // a new epoch: the held send's stamp no longer commits
        ProviderCredentialSync.onProfileChanged() // the return observes (B, A)
        hold.complete(Unit)
        // The delivered emission handled: its refused result section and the delivered bookkeeping are done.
        handledWhere("the delivered (B, A) emission") { it.v(mdb) == "B" && it.v(tm) == "A" }
        assertEquals(
            1,
            handled.value.count { it.v(mdb) == "A" && it.v(tm) == "A" },
            "the undo and the edit were one emission (no second (A, A)): ${handled.value.map { it.v(mdb) to it.v(tm) }}",
        )
        assertEquals(
            listOf("push all p$home mdblist=A,tmdb=B $a1 failed", "push all p$home mdblist=B,tmdb=A $a1"),
            transport.sent,
        )
        assertEquals(emptyList(), bookkeeping().filter { it.startsWith("pending") }, "the older Y=B debt is retired")
        // Another device moved Y to D; the user edits Y to C; the pull runs BEFORE the observer
        // handles that edit: the observer's next emission is held at its entry until the pull is done.
        remote.rows = listOf(row("B"), tmdb("D"))
        val handledBefore = handled.value.size
        val pullDone = CompletableDeferred<Unit>()
        ProviderCredentialSync.observerBeforeHandleForTest = { pullDone.await() }
        TmdbSettingsRepository.setApiKey("C")
        ProviderCredentialSync.syncFromRemote(slot)
        val localAfterPull = TmdbSettingsRepository.snapshot().apiKey
        val sentAfterPull = transport.sent.toList()
        pullDone.complete(Unit)
        // The observer's next emission handled (C, or the D the pull applied, whichever the debounce carried).
        assertTrue(withTimeoutOrNull(30_000) { handled.first { it.size > handledBefore } } != null, "the observer handled its next emission")
        assertEquals("D", localAfterPull, "the server's later value is applied")
        assertEquals(2, sentAfterPull.size, "the pull replays nothing over D: $sentAfterPull")
        assertEquals(2, transport.sent.size, "nothing replays C over D: ${transport.sent}")
        assertEquals("D", TmdbSettingsRepository.snapshot().apiKey)
    }

    /**
     * Review C2 r3 (3): the account is wiped while B's confirmed send is between its delivery and
     * its result section (B signs in on the slot) → the completion writes nothing for A. Break:
     * drop the wipe-generation guard.
     */
    @Test
    fun credentialDeliveredAcrossAnAccountWipe_theCompletionWritesNothing() = real {
        baselinedAt("A", observe = true)
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProviderCredentialSync.gatePauseForTest = { at ->
            if (at == "observerBeforeResult" && !paused.isCompleted) {
                paused.complete(Unit)
                withContext(NonCancellable) { release.await() } // the wipe cancels the observer; the completion still runs
            }
        }
        MdbListSettingsRepository.setApiKey("B")
        paused.await() // B delivered; its result section has not run
        openAs(userB, serial = 2)
        ProviderCredentialSync.clearAccountState()
        release.complete(Unit)
        delay(300)
        assertEquals(listOf("push all p$slot mdblist=B $a1"), transport.sent)
        assertEquals(emptyList(), bookkeeping(), "nothing recreated for A after the wipe")
    }

    /** A failed classified observer push reports once, with the captured ticket and the right kind. */
    @Test
    fun aFailedObserverPushReportsOnceWithTheCapturedTicket() = real {
        baselinedAt("A", observe = true)
        transport.failNext = 1
        MdbListSettingsRepository.setApiKey("B")
        eventually("the failed observer push") { transport.sent.any { it.endsWith("failed") } }
        eventually("the report") { reports.isNotEmpty() }
        delay(200)
        assertEquals(listOf("report 41 JwtExpired Provider credential push"), reports)
        assertTrue("pending user-a/$slot=mdblist:B" in bookkeeping())
    }

    /** A failed seed reports once, with the captured ticket and the right kind. */
    @Test
    fun aFailedSeedReportsOnceWithTheCapturedTicket() = real {
        stage("K-a")
        transport.failNext = 1
        assertTrue(syncCatching().isFailure)
        assertEquals(listOf("report 41 JwtExpired Provider credential sync"), reports)
    }

    /**
     * Decision BP (2026-11-29): the raw send path never classifies a deleted account. A classified
     * observer push that fails with a deleted-account body (409, the foreign key on user_id) reports
     * Other with the captured ticket (the driver does nothing for Other), never DeletedAccount; the
     * edit stays held. Waits on the observer's handled signal, not on time.
     */
    @Test
    fun aFailedObserverPushWithADeletedAccountBodyReportsOtherNeverDeletedAccount() = real {
        baselinedAt("A", observe = true)
        val handled = CompletableDeferred<Unit>()
        ProviderCredentialSync.observerHandledForTest = { snapshot ->
            if (snapshot.values.any { it.provider == ProviderCredentialIds.MDBLIST && it.value == "B" }) handled.complete(Unit)
        }
        transport.failResponse = 409 to DELETED_ACCOUNT_BODY
        transport.failNext = 1
        MdbListSettingsRepository.setApiKey("B")
        handled.await()
        assertEquals(listOf("push all p$slot mdblist=B $a1 failed"), transport.sent)
        assertEquals(listOf("report 41 Other Provider credential push"), reports)
        assertTrue("pending user-a/$slot=mdblist:B" in bookkeeping())
    }

    /** Decision BP: the seed likewise: a deleted-account body (400 "User does not exist") reports Other, never DeletedAccount. */
    @Test
    fun aFailedSeedWithADeletedAccountBodyReportsOtherNeverDeletedAccount() = real {
        stage("K-a")
        transport.failResponse = 400 to """{"code":"P0001","details":null,"hint":null,"message":"User does not exist"}"""
        transport.failNext = 1
        assertTrue(syncCatching().isFailure)
        assertEquals(listOf("report 41 Other Provider credential sync"), reports)
    }

    private companion object {
        const val DELETED_ACCOUNT_BODY =
            """{"code":"23503","details":"Key (user_id)=(fixture) is not present in table \"users\".","hint":null,""" +
                """"message":"insert or update on table \"profiles\" violates foreign key constraint \"profiles_user_id_fkey\""}"""
    }
}
