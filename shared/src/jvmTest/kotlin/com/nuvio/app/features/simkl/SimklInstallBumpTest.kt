package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W1
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.keys
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.authorized
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.code
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.tokenFor
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 generation table, install row; 10.16.5 `SimklInstallBumpTest`): the PIN install
 * moves the snapshot generation in its own step. An X mutation's response has passed its verdict
 * section and its save is held (before `saveIfCurrent`'s check); Y is installed on the same profile
 * through the device flow; released: today's save refuses it and nothing is published; Y's
 * follow-up refresh then runs with Y's token (not coalesced away).
 * Break: skip `SimklSyncRepository.bumpGenerationForInstall()` in the install (X's save lands).
 */
class SimklInstallBumpTest {
    private val kit = SimklFlowFixture()
    private val fx get() = kit.fx

    @BeforeTest fun setUp() = kit.setUp()
    @AfterTest fun tearDown() = kit.tearDown()

    private val movie = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film Install", ids = TrackingExternalIds(imdb = MOVIE_IMDB))
    private val acceptedBody = """{"added":{"movies":[{"to":"plantowatch","title":"Fake Film Install","ids":{"imdb":"$MOVIE_IMDB"}}]}}"""
    private val movieKey = "movies:imdb:$MOVIE_IMDB"

    @Test
    fun anXSaveAfterYsInstallIsRefusedAndYsRefreshRuns() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.loadSync()
        val aFile = fx.snapshotFile(A)
        fx.engine.respond = { call -> if (call.path == "/sync/add-to-list") ok(acceptedBody) else ok(activitiesJson(all = W1)) }
        kit.pin.poll = { c -> authorized(c) }

        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        SimklSyncRepository.beforeSaveHook = {
            if (saving.count > 0L) {
                saving.countDown()
                check(release.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "save hold timed out" }
            }
        }
        val worker = thread(name = "simkl-install-bump", isDaemon = true) {
            runBlocking { runCatching { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) } }
        }
        val yToken = tokenFor(code(1))
        try {
            assertTrue(saving.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS), "X's verdict passed, its save is held")
            SimklAuthRepository.onStartDeviceFlow(A)
            kit.awaitUntil("Y installed") { fx.storedAuth(A)?.accessToken == yToken }
        } finally {
            release.countDown()
        }
        worker.join(15_000)
        assertFalse(worker.isAlive)

        assertEquals(aFile, fx.snapshotFile(A), "X's save refused")
        assertFalse(movieKey in fx.syncState().snapshot.keys(), "nothing published")
        kit.awaitUntil("Y's refresh ran") {
            fx.engine.calls.any { it.authorization == "Bearer $yToken" && it.path != "/users/settings" }
        }
    }
}
