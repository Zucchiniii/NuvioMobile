package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W1
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 1, F7 (review C1): a mutation's reconciliation runs only when its bound commit
 * applied, and is bound to the operation's profile and stamp. A list move on A whose receipt needs
 * reconciliation (the fake response accepts nothing) is held at its response; a switch to B (B's
 * snapshot loaded) completes; released: the commit is refused, no reconciliation request goes out
 * with B's token, nothing commits. And with no switch the reconciliation runs with A's token.
 * Break: today's callback (the reconciliation launched unconditionally through `refreshAsync`, which
 * stamps when it runs: it runs for B with B's token).
 */
class SimklMutationReconciliationBindingTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val movie = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film Reconcile", ids = TrackingExternalIds(imdb = MOVIE_IMDB))
    private val ofA = seeded(showId = 801)
    private val ofB = seeded(showId = 802)

    private fun prepare() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, ofB)
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, ofA)
        fx.loadSync()
    }

    private fun joinFollowUps() = runBlocking { withTimeout(15_000) { SimklSyncRepository.joinLaunchedForTest() } }

    @Test
    fun aRefusedCommitLaunchesNoReconciliationForTheNextProfile() {
        prepare()
        val held = fx.holdResponse("/sync/add-to-list", response = { ok("{}") }, others = { ok(activitiesJson(all = W1)) })
        val mutation = thread(name = "simkl-mutation", isDaemon = true) {
            runBlocking { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) }
        }
        try {
            held.awaitEntered()
            fx.switchWithSync(B)
            assertEquals(ofB, fx.syncState().snapshot, "B's snapshot loaded")
        } finally {
            held.release()
        }
        mutation.join(15_000)
        assertFalse(mutation.isAlive)
        joinFollowUps()

        assertEquals(listOf("Bearer $TOKEN_X"), fx.engine.calls.map { it.authorization }, "only A's own request; no reconciliation under B's token")
        assertEquals(ofB, fx.syncState().snapshot, "nothing committed over B's")
        assertEquals(ofA, fx.storedSnapshot(A), "nothing saved to A's file")
    }

    @Test
    fun anAppliedCommitReconcilesWithItsOwnCredential() {
        prepare()
        fx.engine.respond = { call -> if (call.path == "/sync/add-to-list") ok("{}") else ok(activitiesJson(all = W1)) }
        runBlocking { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) }
        joinFollowUps()

        val calls = fx.engine.calls
        assertTrue(calls.size > 1, "the reconciliation ran: ${calls.map { it.path }}")
        assertTrue(calls.all { it.authorization == "Bearer $TOKEN_X" }, "all with A's credential")
    }
}
