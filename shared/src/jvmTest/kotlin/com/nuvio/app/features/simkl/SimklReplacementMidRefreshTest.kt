package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W2
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.showJson
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * W4 C3 F6, the credential half (10.16.3, 10.16.5 `SimklReplacementMidRefreshTest`): one refresh runs
 * on one credential. The profile is reconnected to Y between the activities request and the delta
 * request of one `synchronize`: the delta is not sent (with Y or at all), and nothing is committed.
 * Break: capture per request (a remote without the operation's credential: the delta captures Y).
 */
class SimklReplacementMidRefreshTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aReconnectBetweenTwoRequestsOfOneRefreshStopsIt() = runBlocking {
        fx.load(A, TOKEN_X)
        val seededSnapshot = seeded(showId = 101)
        fx.storeSnapshot(A, seededSnapshot)
        fx.loadSync()
        val aFile = fx.snapshotFile(A)
        fx.engine.respond = { call ->
            when (call.path) {
                "/sync/activities" -> {
                    fx.load(A, TOKEN_Y) // same profile, a new credential, between two requests
                    ok(activitiesJson(all = W2, showsCompleted = W2))
                }
                "/sync/all-items" -> ok("""{"shows":[${showJson(103, "Fake Show Delta")}]}""")
                else -> error("unexpected ${call.path}")
            }
        }

        SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED)

        assertEquals(listOf("GET /sync/activities Bearer $TOKEN_X"), fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" })
        assertEquals(aFile, fx.snapshotFile(A), "nothing saved")
        assertEquals(seededSnapshot.entries, fx.syncState().snapshot.entries, "nothing published")
    }
}
