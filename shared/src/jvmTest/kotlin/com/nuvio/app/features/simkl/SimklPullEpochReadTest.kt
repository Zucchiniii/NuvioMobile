package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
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
 * W4 C3 fix round 1, F6 (review B5): `snapshotIfLive` checks the pull's ORIGINAL stamp, not only
 * the slot. `pull(A)` is held at `beforePullRead` after its refresh; the gate closes (an auth window)
 * and reopens on the same slot at a later epoch, A's snapshot still loaded; released: the pull
 * returns the empty result it returns on refusal, not the live snapshot. And with no transition the
 * same pull returns A's projection.
 * Break: `snapshotIfLive` without `view.commits(stamp)` (the slot-only check returns the live
 * snapshot to the pull started before the transition).
 */
class SimklPullEpochReadTest {
    private val kit = SimklFlowFixture()
    private val fx get() = kit.fx
    private val points get() = kit.points

    @BeforeTest fun setUp() = kit.setUp()
    @AfterTest fun tearDown() = kit.tearDown()

    private fun prepare() {
        val items = json.decodeFromString<SimklAllItemsResponse>(
            """{"movies":[{"status":"completed","last_watched_at":"2026-01-01T00:00:00Z","movie":{"title":"Fake Film Epoch","ids":{"imdb":"tt9000701"}}}]}""",
        )
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 1).copy(entries = items.entriesFor(SimklMediaType.MOVIES)))
        fx.loadSync()
        fx.engine.respond = { ok(activitiesJson(all = W1)) }
    }

    private fun pullOnThread(result: MutableList<WatchedItem>): Thread = thread(name = "simkl-pull", isDaemon = true) {
        runBlocking { runCatching { result += SimklWatchedSyncAdapter.pull(A, 100) } }
    }

    @Test
    fun aPullOvertakenByASameSlotEpochChangeReturnsNothing() {
        prepare()
        val read = points.hold(SimklTestHooks.BEFORE_PULL_READ)
        val result = mutableListOf<WatchedItem>()
        val pull = pullOnThread(result)
        try {
            read.awaitReached()
            kit.openWindow()
            kit.closeWindow(A) // same slot, later epoch; no snapshot reset
            assertTrue(fx.syncState().hasLoaded, "A's snapshot still loaded and live")
        } finally {
            read.release()
        }
        pull.join(15_000)
        assertFalse(pull.isAlive)
        assertEquals(emptyList(), result.map { it.id }, "the refusal's empty result, not the live snapshot")
    }

    @Test
    fun aPullWithNoTransitionReturnsItsProjection() {
        prepare()
        val result = mutableListOf<WatchedItem>()
        val pull = pullOnThread(result)
        pull.join(15_000)
        assertFalse(pull.isAlive)
        assertTrue(result.isNotEmpty(), "A's projection")
    }
}
