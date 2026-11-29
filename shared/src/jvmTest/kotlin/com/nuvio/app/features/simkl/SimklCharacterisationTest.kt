package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 characterisation (docs/batch-scope-identity-spec.md, 10.16.5, build-order commit 2): today's
 * Simkl behaviour in base mode ([IdentityGate.barrierMode] false), recorded on the seam commit. It
 * observes only what the seam exposes: the requests the fake engine ([SimklApi.engineForTest]) sees,
 * the stored auth payloads and snapshot files, and the published auth and sync state. It is never
 * edited after it is recorded; the path commit must leave every case passing unchanged.
 *
 * Profiles: A = 1 with credential X, B = 2 with credential Y. Every token, id and name is fake.
 */
class SimklCharacterisationTest {
    private var originalProfileProvider = ActiveProfileProvider.provider
    private val engine = FakeSimklEngine()

    @BeforeTest
    fun install() {
        IdentityGate.resetForTest()
        assertFalse(IdentityGate.barrierMode, "the characterisation runs in base mode")
        SimklTestHooks.resetForTest()
        originalProfileProvider = ActiveProfileProvider.provider
        ActiveProfileProvider.provider = ActiveProfileIdProvider { ProfileRepository.activeProfileId }
        wipeAll()
        SimklApi.engineForTest = engine
    }

    @AfterTest
    fun restore() {
        SimklTestHooks.resetForTest()
        wipeAll()
        ProfileRepository.clearInMemory()
        ActiveProfileProvider.provider = originalProfileProvider
        IdentityGate.resetForTest()
    }

    /**
     * (a) Pins the request order of a first refresh (three bootstraps in `SimklMediaType` order,
     * then playback, then activities) and of a second refresh whose activities changed only in an
     * all-items domain (activities, then one delta from the stored watermark); and the stored file
     * and the published state after each: the bootstrap entries, then those plus the delta's entry,
     * with the new watermark.
     */
    @Test
    fun aRefreshSucceedsThenADelta() = runBlocking {
        connect(A, TOKEN_X)
        activate(A)
        engine.respond = { call ->
            when (call.path) {
                "/sync/all-items/shows" -> ok("""{"shows":[${showJson(101, "Fake Show One")}]}""")
                "/sync/all-items/movies" -> ok("""{"movies":[${movieJson(202, "Fake Film One")}]}""")
                "/sync/all-items/anime" -> ok("[]")
                "/sync/playback" -> ok("[]")
                "/sync/activities" -> ok(activitiesJson(all = W1, showsCompleted = W1))
                else -> error("unexpected request ${call.method} ${call.path}")
            }
        }

        assertTrue(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED), "first refresh reports success")
        assertEquals(
            listOf(
                "GET /sync/all-items/shows",
                "GET /sync/all-items/movies",
                "GET /sync/all-items/anime",
                "GET /sync/playback",
                "GET /sync/activities",
            ),
            engine.lines(),
        )
        assertTrue(engine.calls.all { it.authorization == "Bearer $TOKEN_X" }, "every request carries X")
        val first = SimklSyncRepository.state.value
        assertTrue(first.hasLoaded)
        assertFalse(first.isLoading)
        assertNull(first.errorMessage)
        assertTrue(first.snapshot.isInitialized)
        assertEquals(W1, first.snapshot.watermark)
        assertEquals(setOf("shows:simkl:101", "movies:simkl:202"), first.snapshot.keys())
        assertEquals(first.snapshot, storedSnapshot(A), "the file holds the published snapshot")

        engine.calls.clear()
        engine.respond = { call ->
            when (call.path) {
                "/sync/activities" -> ok(activitiesJson(all = W2, showsCompleted = W2))
                "/sync/all-items" -> ok("""{"shows":[${showJson(103, "Fake Show Two")}]}""")
                else -> error("unexpected request ${call.method} ${call.path}")
            }
        }
        assertTrue(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED), "second refresh reports success")
        assertEquals(listOf("GET /sync/activities", "GET /sync/all-items"), engine.lines())
        assertEquals(W1, engine.calls[1].query["date_from"], "the delta starts at the stored watermark")
        val second = SimklSyncRepository.state.value
        assertEquals(W2, second.snapshot.watermark)
        assertEquals(setOf("shows:simkl:101", "shows:simkl:103", "movies:simkl:202"), second.snapshot.keys())
        assertNull(second.errorMessage)
        assertEquals(second.snapshot, storedSnapshot(A))
    }

    /**
     * (b) Pins the failure publication: a refresh whose first request fails (HTTP 400, no retry)
     * publishes the previous snapshot with `hasLoaded` true, `isLoading` false and the server's
     * message, writes nothing, and reports false; the next refresh that succeeds clears the error.
     */
    @Test
    fun aRefreshFailsThenTheNextSucceeds() = runBlocking {
        connect(A, TOKEN_X)
        val seeded = seededSnapshot(showId = 111)
        storeSnapshot(A, seeded)
        activate(A)
        val fileBefore = SimklSyncStorage.loadPayload(A)

        engine.respond = { ok("""{"error":"fake_failure","message":"Fake failure"}""", status = 400) }
        assertFalse(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED), "a failed refresh reports false")
        assertEquals(listOf("GET /sync/activities"), engine.lines(), "the 400 is not retried")
        val failed = SimklSyncRepository.state.value
        assertEquals(seeded, failed.snapshot, "the previous snapshot is kept")
        assertTrue(failed.hasLoaded)
        assertFalse(failed.isLoading)
        assertEquals("Fake failure", failed.errorMessage)
        assertEquals(fileBefore, SimklSyncStorage.loadPayload(A), "nothing written")

        engine.calls.clear()
        engine.respond = { ok(activitiesJson(all = W1)) }
        assertTrue(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED))
        val recovered = SimklSyncRepository.state.value
        assertNull(recovered.errorMessage, "success clears the error")
        assertFalse(recovered.isLoading)
        assertEquals(seeded.entries, recovered.snapshot.entries)
        assertEquals(recovered.snapshot, storedSnapshot(A))
    }

    /**
     * (c) Pins the settings step of three refreshes. NONE (watermark equal to the stored one): no
     * auth write and no settings request. RECORD_WATERMARK (no stored watermark, settings already
     * fetched): the watermark is persisted without a request. FETCH (a new watermark): one
     * `POST /users/settings`, and its username and account id stored with the new watermark.
     */
    @Test
    fun theSettingsWatermarkIsRecordedOrFetched() = runBlocking {
        storeSnapshot(A, seededSnapshot(showId = 121))
        connect(A, TOKEN_X, settingsWatermark = "S0", hasFetchedUserSettings = true)
        activate(A)
        val settingsResponse = """{"user":{"name":"fake-user-x"},"account":{"id":4242}}"""
        var settingsWatermark = "S0"
        engine.respond = { call ->
            when (call.path) {
                "/sync/activities" -> ok(activitiesJson(all = W1, settings = settingsWatermark))
                "/users/settings" -> ok(settingsResponse)
                else -> error("unexpected request ${call.method} ${call.path}")
            }
        }

        // NONE
        val payloadBefore = SimklAuthStorage.loadPayload(A)
        assertTrue(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED))
        assertEquals(listOf("GET /sync/activities"), engine.lines())
        assertEquals(payloadBefore, SimklAuthStorage.loadPayload(A), "NONE writes nothing")

        // RECORD_WATERMARK
        connect(A, TOKEN_X, settingsWatermark = null, hasFetchedUserSettings = true)
        SimklAuthRepository.onProfileChanged(A)
        engine.calls.clear()
        settingsWatermark = "S1"
        assertTrue(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED))
        assertEquals(listOf("GET /sync/activities"), engine.lines(), "RECORD_WATERMARK sends no request")
        val recorded = storedAuth(A)
        assertEquals("S1", recorded.settingsActivityWatermark)
        assertEquals(TOKEN_X, recorded.accessToken)
        assertNull(recorded.username)

        // FETCH
        engine.calls.clear()
        settingsWatermark = "S2"
        assertTrue(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED))
        assertEquals(listOf("GET /sync/activities", "POST /users/settings"), engine.lines())
        assertEquals("Bearer $TOKEN_X", engine.calls[1].authorization)
        val fetched = storedAuth(A)
        assertEquals("fake-user-x", fetched.username)
        assertEquals(4242L, fetched.accountId)
        assertTrue(fetched.hasFetchedUserSettings)
        assertEquals("S2", fetched.settingsActivityWatermark)
        assertEquals(TOKEN_X, fetched.accessToken)
        assertEquals("fake-user-x", SimklAuthRepository.uiState.value.username)
    }

    /**
     * (d) Pins a list mutation whose receipt requires reconciliation (two candidates, one
     * accepted): the accepted entry is applied to the loaded snapshot, saved to the profile's file
     * and published before `moveToList` returns, and a refresh is started (its activities request
     * follows the POST, with the same credential).
     */
    @Test
    fun aMutationReceiptCommits() = runBlocking {
        connect(A, TOKEN_X)
        storeSnapshot(A, seededSnapshot(showId = 131, lastCheckedAtEpochMs = 1L))
        activate(A)
        engine.respond = { call ->
            when (call.path) {
                "/sync/add-to-list" -> ok(
                    """{"added":{"movies":[{"to":"plantowatch","title":"Fake Film Accepted","ids":{"imdb":"tt9000001"}}]}}""",
                )
                "/sync/activities" -> ok(activitiesJson(all = W1))
                else -> error("unexpected request ${call.method} ${call.path}")
            }
        }

        val result = SimklMutationRepository.moveToList(
            A,
            listOf(fakeMovie("tt9000001", "Fake Film Accepted"), fakeMovie("tt9000002", "Fake Film Refused")),
            TrackingListStatus.PLAN_TO_WATCH,
        )
        assertEquals(2, result.attemptedCount)
        assertEquals("POST /sync/add-to-list", engine.lines().first())
        assertEquals("Bearer $TOKEN_X", engine.calls.first().authorization)
        val committedFile = storedSnapshot(A)
        assertTrue("movies:imdb:tt9000001" in committedFile.keys(), "saved to A's file")
        assertFalse("movies:imdb:tt9000002" in committedFile.keys())
        assertTrue("movies:imdb:tt9000001" in SimklSyncRepository.state.value.snapshot.keys(), "published")

        waitUntil("the reconciliation refresh ran") {
            engine.lines().drop(1).contains("GET /sync/activities") &&
                !SimklSyncRepository.state.value.isLoading &&
                (SimklSyncRepository.state.value.snapshot.lastCheckedAtEpochMs ?: 0L) > 1L
        }
        assertTrue(engine.calls.all { it.authorization == "Bearer $TOKEN_X" })
        assertTrue("movies:imdb:tt9000001" in storedSnapshot(A).keys(), "the refresh keeps the entry")
    }

    /**
     * (e) Pins a playback removal of two sessions whose first DELETE fails: both DELETEs are sent
     * in order, and the commit removes only the confirmed second session from the state and file.
     */
    @Test
    fun aPlaybackRemovalPartlyFails() = runBlocking {
        connect(A, TOKEN_X)
        storeSnapshot(
            A,
            seededSnapshot(showId = 141).copy(
                playback = listOf(SimklPlaybackSession(id = 11L, progress = 10.0), SimklPlaybackSession(id = 12L, progress = 20.0)),
            ),
        )
        activate(A)
        engine.respond = { call ->
            when (call.path) {
                "/sync/playback/11" -> ok("""{"error":"fake_failure"}""", status = 400)
                "/sync/playback/12" -> ok("", status = 204)
                else -> error("unexpected request ${call.method} ${call.path}")
            }
        }

        SimklProgressRepository.removeProgress(listOf(progressEntry(11L), progressEntry(12L)))

        assertEquals(listOf("DELETE /sync/playback/11", "DELETE /sync/playback/12"), engine.lines())
        assertEquals(listOf(11L), SimklSyncRepository.state.value.snapshot.playback.map { it.id })
        assertEquals(listOf(11L), storedSnapshot(A).playback.map { it.id })
    }

    /**
     * (f) Pins a 401 on a refresh request for the loaded profile: the token is cleared in memory and
     * in A's stored payload, the sync state is reset and A's snapshot file is written empty, the
     * rejected-authorization message is published, and the refresh reports false.
     */
    @Test
    fun aCurrent401ClearsTheLoadedProfile() = runBlocking {
        connect(A, TOKEN_X)
        storeSnapshot(A, seededSnapshot(showId = 151))
        activate(A)
        assertTrue(SimklAuthRepository.isAuthenticated.value)
        engine.respond = { ok("""{"error":"fake_unauthorized"}""", status = 401) }

        assertFalse(SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED))
        assertEquals(listOf("GET /sync/activities"), engine.lines(), "a 401 is not retried")
        assertFalse(SimklAuthRepository.isAuthenticated.value)
        assertNull(storedAuth(A).accessToken, "A's stored token cleared")
        assertEquals("", SimklSyncStorage.loadPayload(A), "A's snapshot file written empty")
        assertEquals(SimklSyncUiState(), SimklSyncRepository.state.value, "sync state reset")
        val ui = SimklAuthRepository.uiState.value
        assertEquals(SimklConnectionMode.DISCONNECTED, ui.mode)
        assertEquals("Simkl rejected the saved authorization. Connect Simkl again.", ui.errorMessage)
        assertFalse(ui.isLoading)
    }

    /**
     * (g) Pins the base behaviour across a profile switch (F2 then F3; never asserted in barrier
     * mode). A mutation for A, sent with X, has its response held in the engine while the app
     * switches to B; once released, A's receipt is committed into B's snapshot, state and file.
     * Then, from A again, a request held while the app switches to B and answered 401 clears B: B's
     * token and stored payload, B's state and file, with the error published, while A's stored token
     * is left as it was.
     */
    @Test
    fun baseModeAfterASwitch() = runBlocking {
        connect(A, TOKEN_X)
        connect(B, TOKEN_Y)
        storeSnapshot(A, seededSnapshot(showId = 161))
        storeSnapshot(B, seededSnapshot(showId = 162))
        activate(A)
        val aFileBefore = SimklSyncStorage.loadPayload(A)

        // F2: A's receipt lands in B.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<RawHttpResponse>()
        engine.respond = { entered.complete(Unit); release.await() }
        val mutation = async(Dispatchers.Default) {
            SimklMutationRepository.moveToList(A, listOf(fakeMovie("tt9000011", "Fake Film Held")), TrackingListStatus.PLAN_TO_WATCH)
        }
        withTimeout(10_000) { entered.await() }
        assertEquals("Bearer $TOKEN_X", engine.calls.single().authorization, "sent with A's token")
        switchTo(B)
        release.complete(
            ok("""{"added":{"movies":[{"to":"plantowatch","title":"Fake Film Held","ids":{"imdb":"tt9000011"}}]}}"""),
        )
        withTimeout(10_000) { mutation.await() }
        assertEquals(setOf("shows:simkl:162", "movies:imdb:tt9000011"), SimklSyncRepository.state.value.snapshot.keys(), "B's state")
        assertEquals(setOf("shows:simkl:162", "movies:imdb:tt9000011"), storedSnapshot(B).keys(), "B's file")
        assertEquals(aFileBefore, SimklSyncStorage.loadPayload(A), "A's file untouched")

        // F3: A's 401 clears B.
        switchTo(A)
        engine.calls.clear()
        val entered401 = CompletableDeferred<Unit>()
        val release401 = CompletableDeferred<RawHttpResponse>()
        engine.respond = { entered401.complete(Unit); release401.await() }
        val stale = async(Dispatchers.Default) {
            runCatching {
                SimklMutationRepository.moveToList(A, listOf(fakeMovie("tt9000012", "Fake Film Rejected")), TrackingListStatus.PLAN_TO_WATCH)
            }
        }
        withTimeout(10_000) { entered401.await() }
        assertEquals("Bearer $TOKEN_X", engine.calls.single().authorization)
        switchTo(B)
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B connected before the 401")
        release401.complete(ok("""{"error":"fake_unauthorized"}""", status = 401))
        val outcome = withTimeout(10_000) { stale.await() }
        assertEquals(401, (outcome.exceptionOrNull() as? SimklApiException)?.status)
        assertFalse(SimklAuthRepository.isAuthenticated.value, "B's in-memory token cleared")
        assertNull(storedAuth(B).accessToken, "B's stored token cleared")
        assertEquals(TOKEN_X, storedAuth(A).accessToken, "A's stored token kept")
        assertEquals("", SimklSyncStorage.loadPayload(B), "B's snapshot file written empty")
        assertEquals(SimklSyncUiState(), SimklSyncRepository.state.value, "B's sync state reset")
        assertEquals(
            "Simkl rejected the saved authorization. Connect Simkl again.",
            SimklAuthRepository.uiState.value.errorMessage,
        )
    }

    /**
     * (h) Pins an unauthenticated request (the related-content shape: GET, `requiresAuthentication`
     * false, TRANSIENT_FAILURES) answered 503 then 200 with no credential: two engine calls, no
     * Authorization header, no unauthorized callback, and the sleeps in order: one retry sleep
     * (1 000 ms, jitter 0), then the GET rate wait (100 ms) before the second attempt.
     */
    @Test
    fun aPublicRequestRetries() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var unauthorizedCalls = 0
        var tokenReads = 0
        val responses = ArrayDeque(listOf(ok("", status = 503), ok("""{"similar":[]}""")))
        val client = SimklApiClient(
            engine = engine,
            accessToken = { tokenReads++; null },
            onUnauthorized = { unauthorizedCalls++ },
            nowEpochMs = { 1_000_000L },
            sleep = { ms -> sleeps += ms },
            retryJitterMs = { 0L },
        )
        engine.respond = { responses.removeFirst() }

        val response = client.execute(
            SimklApiRequest(
                method = SimklHttpMethod.GET,
                path = "/movies/9001",
                requiresAuthentication = false,
                retryPolicy = SimklRetryPolicy.TRANSIENT_FAILURES,
            ),
        )

        assertEquals(200, response.status)
        assertEquals(listOf("GET /movies/9001", "GET /movies/9001"), engine.lines())
        assertTrue(engine.calls.all { it.authorization == null }, "no Authorization header")
        assertEquals(listOf(1_000L, 100L), sleeps)
        assertEquals(0, unauthorizedCalls)
        assertEquals(0, tokenReads, "no credential is read")
    }

    /**
     * (i) Pins the missing-client-ID branch of `onStartDeviceFlow`: with a blank client id it
     * publishes "Missing Simkl client ID" with `isLoading` false and `credentialsConfigured` false,
     * starts no job (no later loading or flow publication) and sends nothing through the engine.
     */
    @Test
    fun aBlankClientIdRefusesTheFlow() = runBlocking {
        activate(A)
        SimklTestHooks.clientIdForTest = ""
        val seen = CopyOnWriteArrayList<SimklAuthUiState>()
        val collector = launch(Dispatchers.Default) { SimklAuthRepository.uiState.collect { seen += it } }
        delay(50)

        SimklAuthRepository.onStartDeviceFlow(A)
        delay(300)
        collector.cancel()

        val ui = SimklAuthRepository.uiState.value
        assertEquals("Missing Simkl client ID", ui.errorMessage)
        assertFalse(ui.isLoading)
        assertFalse(ui.credentialsConfigured)
        assertEquals(SimklConnectionMode.DISCONNECTED, ui.mode)
        assertNull(ui.deviceUserCode)
        assertTrue(seen.none { it.isLoading }, "no job published a loading state")
        assertTrue(engine.calls.isEmpty())
        assertFalse(SimklAuthRepository.hasRequiredCredentials())
    }

    // ---------------------------------------------------------------------
    // Fixture
    // ---------------------------------------------------------------------

    private fun wipeAll() {
        for (profile in listOf(B, A)) {
            ProfileRepository.selectProfile(profile)
            SimklSyncRepository.clearLocalState()
            SimklAuthStorage.removeProfile(profile)
            SimklSyncStorage.removeProfile(profile)
        }
        SimklAuthRepository.clearLocalState()
    }

    private fun connect(
        profile: Int,
        token: String,
        settingsWatermark: String? = null,
        hasFetchedUserSettings: Boolean = false,
    ) {
        SimklAuthStorage.savePayload(
            profile,
            json.encodeToString(
                SimklAuthState(
                    accessToken = token,
                    tokenType = "bearer",
                    hasFetchedUserSettings = hasFetchedUserSettings,
                    settingsActivityWatermark = settingsWatermark,
                    connectedAtEpochMs = 1L,
                ),
            ),
        )
    }

    /** The tvOS fan-out order: select, the auth load (library step), then the sync store. */
    private fun activate(profile: Int) = switchTo(profile)

    private fun switchTo(profile: Int) {
        ProfileRepository.selectProfile(profile)
        SimklAuthRepository.onProfileChanged(profile)
        SimklSyncRepository.onProfileChanged()
    }

    private fun storeSnapshot(profile: Int, snapshot: SimklSyncSnapshot) {
        SimklSyncStorage.savePayload(profile, json.encodeToString(snapshot))
    }

    private fun storedSnapshot(profile: Int): SimklSyncSnapshot =
        json.decodeFromString(checkNotNull(SimklSyncStorage.loadPayload(profile)) { "no snapshot file for $profile" })

    private fun storedAuth(profile: Int): SimklAuthState =
        json.decodeFromString(checkNotNull(SimklAuthStorage.loadPayload(profile)) { "no auth payload for $profile" })

    private fun seededSnapshot(showId: Long, lastCheckedAtEpochMs: Long? = 1L): SimklSyncSnapshot =
        json.decodeFromString<SimklAllItemsResponse>("""{"shows":[${showJson(showId, "Fake Seeded Show $showId")}]}""")
            .let { items ->
                SimklSyncSnapshot(
                    isInitialized = true,
                    watermark = W1,
                    activities = json.decodeFromString<SimklActivities>(activitiesJson(all = W1)),
                    entries = items.entriesFor(SimklMediaType.SHOWS),
                    lastSyncedAtEpochMs = 1L,
                    lastCheckedAtEpochMs = lastCheckedAtEpochMs,
                )
            }

    private fun SimklSyncSnapshot.keys(): Set<String> = entries.mapNotNull { it.stableKey() }.toSet()

    private fun fakeMovie(imdb: String, title: String) =
        TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = title, ids = TrackingExternalIds(imdb = imdb))

    private fun progressEntry(sessionId: Long) = WatchProgressEntry(
        contentType = "movie",
        parentMetaId = "tt80000$sessionId",
        parentMetaType = "movie",
        videoId = "tt80000$sessionId",
        title = "Fake Progress $sessionId",
        lastPositionMs = 1_000L,
        durationMs = 10_000L,
        lastUpdatedEpochMs = 1L,
        progressKey = "simkl-playback:$sessionId",
    )

    private suspend fun waitUntil(what: String, condition: () -> Boolean) {
        withTimeout(15_000) {
            while (!condition()) delay(20)
        }
        assertTrue(condition(), what)
    }

    private class FakeSimklEngine : SimklHttpEngine {
        data class Call(
            val method: String,
            val path: String,
            val query: Map<String, String>,
            val authorization: String?,
            val body: String,
        )

        val calls = CopyOnWriteArrayList<Call>()

        @Volatile
        var respond: suspend (Call) -> RawHttpResponse = { error("no response configured") }

        fun lines(): List<String> = calls.map { "${it.method} ${it.path}" }

        override suspend fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String,
        ): RawHttpResponse {
            val uri = URI(url)
            val query = uri.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate { pair ->
                val key = pair.substringBefore('=')
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            }
            val call = Call(
                method = method,
                path = uri.path,
                query = query,
                authorization = headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value,
                body = body,
            )
            calls += call
            return respond(call)
        }
    }

    private companion object {
        const val A = 1
        const val B = 2
        const val TOKEN_X = "fake-token-x"
        const val TOKEN_Y = "fake-token-y"
        const val W1 = "2026-01-01T00:00:00Z"
        const val W2 = "2026-01-02T00:00:00Z"

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        fun ok(body: String, status: Int = 200) = RawHttpResponse(
            status = status,
            statusText = "",
            url = "",
            body = body,
            headers = mapOf("content-type" to "application/json"),
        )

        fun showJson(id: Long, title: String) =
            """{"status":"watching","show":{"title":"$title","ids":{"simkl":$id}}}"""

        fun movieJson(id: Long, title: String) =
            """{"status":"completed","movie":{"title":"$title","ids":{"simkl":$id}}}"""

        fun activitiesJson(all: String, showsCompleted: String? = null, settings: String? = null): String {
            val completed = showsCompleted?.let { ""","completed":"$it"""" }.orEmpty()
            val settingsPart = settings?.let { ""","settings":{"all":"$it"}""" }.orEmpty()
            return """{"all":"$all"$settingsPart,"tv_shows":{"all":"$all"$completed}}"""
        }
    }
}
