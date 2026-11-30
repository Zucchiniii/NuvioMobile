package com.nuvio.app.features.simkl

import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingHistoryItem
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.watched.WatchedItem
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 entry rule, 10.16.5 `SimklEntrySwitchTest`, r4 finding 1): every sending entry
 * that takes a `profileId` takes its stamp first. A and B both connected (X, Y), A loaded; the entry
 * for A is held at `afterEntryCheck` (just after today's profile check passed); a switch to B
 * completes (auth and sync loads); released: no engine call at all for the operation (none with Y),
 * and B's sync state, snapshot file and auth payload are untouched; for disconnect, A's payload too.
 * Break: revision 41's capture position (the stamp taken when the operation begins, after the
 * check, with no requested-profile row): the stamp then names B and the mutations go out with Y.
 */
class SimklEntrySwitchTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val movie = TrackingMediaReference(
        kind = TrackingMediaKind.MOVIE,
        title = "Fake Film Switch",
        ids = TrackingExternalIds(imdb = MOVIE_IMDB),
    )
    private val watched = WatchedItem(id = MOVIE_IMDB, type = "movie", name = "Fake Film Switch", markedAtEpochMs = 1L)
    private val libraryItem = LibraryItem(id = MOVIE_IMDB, type = "movie", name = "Fake Film Switch", savedAtEpochMs = 1L)
    private val planKey = simklLibraryStatusDefinitions.first { it.status == SimklListStatus.PLAN_TO_WATCH }.key

    private val entries: List<Pair<String, suspend () -> Unit>> = listOf(
        "moveToList" to { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) },
        "removeFromList" to { SimklMutationRepository.removeFromList(A, listOf(movie)) },
        "addToHistory" to { SimklMutationRepository.addToHistory(A, listOf(TrackingHistoryItem(media = movie))) },
        "removeFromHistory" to { SimklMutationRepository.removeFromHistory(A, listOf(movie)) },
        "scrobble" to { SimklMutationRepository.scrobble(A, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(movie, 90.0)) },
        "push" to { SimklWatchedSyncAdapter.push(A, listOf(watched)) },
        "delete" to { SimklWatchedSyncAdapter.delete(A, listOf(watched)) },
        "applyStatusMembership" to { SimklLibraryRepository.applyStatusMembership(A, libraryItem, mapOf(planKey to true)) },
        "pull" to { SimklWatchedSyncAdapter.pull(A, 100) },
        "refreshUserSettings" to { SimklAuthRepository.refreshUserSettings(A) },
        "onDisconnectRequested" to { SimklAuthRepository.onDisconnectRequested(A) },
    )

    @Test
    fun anEntryOvertakenByASwitchSendsAndCommitsNothing() {
        for ((name, entry) in entries) {
            fx.tearDown()
            fx.setUp()
            runCase(name, entry)
        }
    }

    private fun runCase(name: String, entry: suspend () -> Unit) {
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        fx.storeSnapshot(B, seeded(showId = 202))
        fx.load(A, TOKEN_X, username = "fake-user-a")
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.loadSync()
        assertTrue(fx.syncState().hasLoaded, "$name: A's snapshot published")
        fx.engine.respond = { ok("{}") }

        val hold = fx.holdAt(SimklTestHooks.AFTER_ENTRY_CHECK)
        val worker = thread(name = "simkl-entry-$name", isDaemon = true) {
            runBlocking { runCatching { entry() } }
        }
        var bState = SimklSyncUiState()
        var bFile: String? = null
        var bAuth: SimklAuthState? = null
        try {
            hold.awaitReached()
            fx.switchWithSync(B)
            bState = fx.syncState()
            bFile = fx.snapshotFile(B)
            bAuth = fx.storedAuth(B)
        } finally {
            hold.release()
        }
        worker.join(15_000)
        assertTrue(!worker.isAlive, "$name: the entry returned")

        assertTrue(fx.engine.calls.none { it.authorization == "Bearer $TOKEN_Y" }, "$name: no request with Y")
        assertEquals(emptyList(), fx.engine.calls.map { "${it.method} ${it.path}" }, "$name: nothing sent for the operation")
        assertEquals(bState.snapshot, fx.syncState().snapshot, "$name: B's snapshot state untouched")
        assertEquals(bState.isLoading, fx.syncState().isLoading, "$name: B's loading state untouched")
        assertEquals(bState.errorMessage, fx.syncState().errorMessage, "$name: B's error untouched")
        assertEquals(bFile, fx.snapshotFile(B), "$name: B's file untouched")
        assertEquals(bAuth, fx.storedAuth(B), "$name: B's auth payload untouched")
        assertEquals(TOKEN_X, fx.storedAuth(A)?.accessToken, "$name: A's credential untouched")
        assertEquals(TOKEN_Y, SimklAuthRepository.beginAuthOperation(fx.stamp(), B, "test")?.credential?.accessToken, "$name: B still connected")
    }
}
