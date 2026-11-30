package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W1
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.json
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.watched.WatchedItem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 check/effect row 24, 10.16.5 `SimklPullReadTest`): `pull(A)` reads its projection
 * through `snapshotIfLive(A)`. (a) Its refresh done, it is held at `beforePullRead`; a switch to B
 * completes (B's snapshot published); released: the projection is empty, not B's. (b) Held the same
 * way while A's snapshot is claimed but not yet published (a loader held mid-read): empty.
 * Break: read `state.value.snapshot` live in `pull` (B's projection is returned to A's caller).
 */
class SimklPullReadTest {
    private val kit = SimklFlowFixture()
    private val fx get() = kit.fx
    private val points get() = kit.points

    @BeforeTest fun setUp() = kit.setUp()
    @AfterTest fun tearDown() = kit.tearDown()

    private fun watchedFilm(imdb: String, title: String): SimklSyncSnapshot {
        val items = json.decodeFromString<SimklAllItemsResponse>(
            """{"movies":[{"status":"completed","last_watched_at":"2026-01-01T00:00:00Z","movie":{"title":"$title","ids":{"imdb":"$imdb"}}}]}""",
        )
        return seeded(showId = 1).copy(entries = items.entriesFor(SimklMediaType.MOVIES))
    }

    private fun prepare() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, watchedFilm("tt9000202", "Fake Film Of B"))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, watchedFilm("tt9000101", "Fake Film Of A"))
        fx.loadSync()
        fx.engine.respond = { ok(activitiesJson(all = W1)) }
    }

    private fun pullOnThread(result: MutableList<WatchedItem>): Thread = thread(name = "simkl-pull", isDaemon = true) {
        runBlocking { runCatching { result += SimklWatchedSyncAdapter.pull(A, 100) } }
    }

    @Test
    fun aPullOvertakenAfterItsRefreshReturnsNothingOfB() {
        prepare()
        val read = points.hold(SimklTestHooks.BEFORE_PULL_READ)
        val result = mutableListOf<WatchedItem>()
        val pull = pullOnThread(result)
        try {
            read.awaitReached()
            fx.switchWithSync(B)
            assertTrue(fx.syncState().snapshot.entries.isNotEmpty(), "B's snapshot published")
        } finally {
            read.release()
        }
        pull.join(15_000)
        assertFalse(pull.isAlive)
        assertEquals(emptyList(), result.map { it.id }, "not B's projection")
    }

    @Test
    fun aPullOfAClaimedButUnpublishedSnapshotReturnsNothing() {
        prepare()
        val read = points.hold(SimklTestHooks.BEFORE_PULL_READ)
        val loading = points.hold(SimklTestHooks.INSIDE_SNAPSHOT_LOAD)
        val result = mutableListOf<WatchedItem>()
        val pull = pullOnThread(result)
        val loader: Thread
        try {
            read.awaitReached()
            loader = thread(name = "simkl-loader", isDaemon = true) { SimklSyncRepository.onProfileChanged() }
            loading.awaitReached()
            assertFalse(fx.syncState().hasLoaded, "A claimed, not published")
            read.release()
            pull.join(15_000)
        } finally {
            read.release()
            loading.release()
        }
        loader.join(10_000)
        assertFalse(pull.isAlive)
        assertEquals(emptyList(), result.map { it.id }, "an unpublished claim reads empty")
        assertTrue(fx.syncState().hasLoaded, "the loader then published")
    }
}
