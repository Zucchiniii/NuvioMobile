package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W1
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.keys
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 F2 (10.16.3 snapshot sinks, 10.16.5 `SimklResultGenerationTest`): a mutation's receipt is
 * committed only for its operation's profile and snapshot generation. (a) A's response held, a
 * switch to B, released: nothing written to B's file or state (nor A's). (b) The same identity and
 * credential, the response held, `SimklSyncRepository.onProfileChanged()` (a snapshot generation
 * bump with no credential change), released: no save, no publish.
 * Break: take the snapshot generation after the response ((b): the bump is then invisible).
 */
class SimklResultGenerationTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val movie = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film Receipt", ids = TrackingExternalIds(imdb = MOVIE_IMDB))
    private val acceptedBody = """{"added":{"movies":[{"to":"plantowatch","title":"Fake Film Receipt","ids":{"imdb":"$MOVIE_IMDB"}}]}}"""
    private val movieKey = "movies:imdb:$MOVIE_IMDB"

    private fun prepare() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, seeded(showId = 202))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.loadSync()
    }

    private fun mutateHeld(during: () -> Unit) {
        val held = fx.holdResponse("/sync/add-to-list", { ok(acceptedBody) }) { ok(activitiesJson(all = W1)) }
        val worker = thread(name = "simkl-result", isDaemon = true) {
            runBlocking { runCatching { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) } }
        }
        try {
            held.awaitEntered()
            during()
        } finally {
            held.release()
        }
        worker.join(15_000)
        assertFalse(worker.isAlive)
    }

    @Test
    fun aReceiptAfterASwitchIsNotCommittedToTheNextProfile() {
        prepare()
        val aFile = fx.snapshotFile(A)
        var bFile: String? = null
        mutateHeld {
            fx.switchWithSync(B)
            bFile = fx.snapshotFile(B)
        }
        assertEquals(bFile, fx.snapshotFile(B), "nothing saved to B")
        assertFalse(movieKey in fx.syncState().snapshot.keys(), "nothing published to B")
        assertEquals(aFile, fx.snapshotFile(A), "nor to A")
    }

    @Test
    fun aReceiptAfterASnapshotGenerationBumpIsNotCommitted() {
        prepare()
        val aFile = fx.snapshotFile(A)
        mutateHeld { fx.loadSync() } // same identity and credential; the snapshot generation moves
        assertTrue(fx.engine.calls.all { it.authorization == "Bearer $TOKEN_X" })
        assertEquals(aFile, fx.snapshotFile(A), "no save")
        assertFalse(movieKey in fx.syncState().snapshot.keys(), "no publish")
        assertTrue(fx.syncState().hasLoaded, "the reload itself published")
    }
}
