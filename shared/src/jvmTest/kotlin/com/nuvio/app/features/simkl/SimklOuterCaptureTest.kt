package com.nuvio.app.features.simkl

import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.watched.WatchedItem
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 Capture, 10.16.5 `SimklOuterCaptureTest`, r3 finding 1): the watched push, the
 * watched delete and the list-status change capture their operation at the outermost entry and read
 * their input snapshot inside that capture, then pass the same operation inward. (a, b) Each held at
 * `afterOuterCapture` (input read), a switch to B, released: no request under B's credential (none
 * at all: the pre-send check aborts) and nothing committed to B. (c) The same profile, held after the
 * outer read, the profile reconnected to Y, released: no request under Y.
 * Break: capture at the inner bound overload instead (the inner capture names Y in (c) and sends).
 */
class SimklOuterCaptureTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val watched = WatchedItem(id = MOVIE_IMDB, type = "movie", name = "Fake Film Outer", markedAtEpochMs = 1L)
    private val libraryItem = LibraryItem(id = MOVIE_IMDB, type = "movie", name = "Fake Film Outer", savedAtEpochMs = 1L)
    private val planKey = simklLibraryStatusDefinitions.first { it.status == SimklListStatus.PLAN_TO_WATCH }.key

    private val entries: List<Pair<String, suspend () -> Unit>> = listOf(
        "push" to { SimklWatchedSyncAdapter.push(A, listOf(watched)) },
        "delete" to { SimklWatchedSyncAdapter.delete(A, listOf(watched)) },
        "applyStatusMembership" to { SimklLibraryRepository.applyStatusMembership(A, libraryItem, mapOf(planKey to true)) },
    )

    private fun prepare() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, seeded(showId = 202))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.loadSync()
        fx.engine.respond = { ok("{}") }
    }

    /** Runs [entry] on a thread held at `afterOuterCapture`; [during] runs while it is held. */
    private fun heldRun(name: String, entry: suspend () -> Unit, during: () -> Unit) {
        val hold = fx.holdAt(SimklTestHooks.AFTER_OUTER_CAPTURE)
        val worker = thread(name = "simkl-outer-$name", isDaemon = true) { runBlocking { runCatching { entry() } } }
        try {
            hold.awaitReached()
            during()
        } finally {
            hold.release()
        }
        worker.join(15_000)
        assertTrue(!worker.isAlive, "$name returned")
    }

    @Test
    fun aSwitchAfterTheOuterReadSendsNothingUnderTheNextProfile() {
        for ((name, entry) in entries) {
            fx.tearDown()
            fx.setUp()
            prepare()
            var bFile: String? = null
            var bSnapshot = SimklSyncSnapshot()
            heldRun(name, entry) {
                fx.switchWithSync(B)
                bFile = fx.snapshotFile(B)
                bSnapshot = fx.syncState().snapshot
            }
            assertTrue(fx.engine.calls.none { it.authorization == "Bearer $TOKEN_Y" }, "$name: no request under Y")
            assertEquals(emptyList(), fx.engine.calls.map { it.path }, "$name: the pre-send check aborts")
            assertEquals(bFile, fx.snapshotFile(B), "$name: nothing saved to B")
            assertEquals(bSnapshot, fx.syncState().snapshot, "$name: nothing published to B")
        }
    }

    @Test
    fun aReconnectAfterTheOuterReadSendsNothingUnderTheNewCredential() {
        for ((name, entry) in entries) {
            fx.tearDown()
            fx.setUp()
            prepare()
            val aFile = fx.snapshotFile(A)
            heldRun(name, entry) { fx.load(A, TOKEN_Y) }
            assertTrue(fx.engine.calls.none { it.authorization == "Bearer $TOKEN_Y" }, "$name: no request under Y")
            assertEquals(emptyList(), fx.engine.calls.map { it.path }, "$name: nothing sent")
            assertEquals(aFile, fx.snapshotFile(A), "$name: nothing saved")
        }
    }
}
