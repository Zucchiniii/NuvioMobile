package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 the snapshot loader, 10.16.5 `SimklLoaderClosedGateTest`, r5 finding 1, r6
 * finding 2). A's snapshot file holds a cached library; nothing is loaded.
 * (a) An auth window open on A: `ensureLoaded()` takes no claim, reads no file, publishes nothing;
 * a capture for A in the window is refused.
 * (b) A's loader claims and is held at `beforeLoaderPublication`; a window opens; released: the
 * publication is refused and the claim released.
 * (c) After (a) and after (b): the window closes on the same profile; the next `ensureLoaded()`
 * reads and publishes the cached library; a mutation for A then captures with it as its input.
 * (d) A claimed, unpublished snapshot (a loader held at `insideSnapshotLoad`) and a mutation for A:
 * the capture is `SnapshotNotLoaded`, nothing sent, nothing saved.
 * (e) An entire same-account, same-slot window between the loader's read and its publication: the
 * publication applies with the file's bytes, and a capture for A then succeeds.
 * (f) The same hold, the window an account wipe (the registry clear, then the sweep): refused, no
 * claim survives, and after the gate opens `ensureLoaded()` reads the swept, empty file.
 * Break: no release of a refused publication's own claim ((b)+(c): the claim stays and nothing ever
 * publishes).
 */
class SimklLoaderClosedGateTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val cached = seeded(showId = 101)
    private val movie = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film Gate", ids = TrackingExternalIds(imdb = MOVIE_IMDB))

    private fun prepare() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, cached)
        fx.engine.respond = { ok("{}") }
        assertFalse(fx.syncState().hasLoaded, "nothing loaded")
    }

    private fun openWindow() = fx.setGate { it.copy(window = TransitionKind.AccountPublished) }

    /** A loader on its own thread held at [point]; [during] runs while it is held. */
    private fun heldLoad(point: String, during: () -> Unit) {
        val hold = fx.holdAt(point)
        val loader = thread(name = "simkl-loader", isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        try {
            hold.awaitReached()
            during()
        } finally {
            hold.release()
        }
        loader.join(15_000)
        assertFalse(loader.isAlive)
    }

    private fun assertLoadsTheCachedLibraryAndCaptures() {
        SimklSyncRepository.ensureLoaded()
        assertTrue(fx.syncState().hasLoaded, "the next load published")
        assertEquals(cached, fx.syncState().snapshot)
        val op = assertNotNull(SimklSyncRepository.beginSnapshotOperation(fx.stamp(), A, null, "test"), "a capture for A")
        assertEquals(cached, op.inputSnapshot)
    }

    @Test
    fun aLoadInAClosedGateTakesNoClaim() {
        prepare()
        val reached = CopyOnWriteArrayList<String>()
        SimklTestHooks.pauseForTest = { reached += it }
        val stampBefore = fx.stamp()
        openWindow()
        SimklSyncRepository.ensureLoaded()
        assertFalse(SimklTestHooks.INSIDE_SNAPSHOT_LOAD in reached, "no file read")
        assertFalse(fx.syncState().hasLoaded, "nothing published")
        assertNull(SimklSyncRepository.beginSnapshotOperation(stampBefore, A, null, "test"), "no capture in the window")
        SimklTestHooks.pauseForTest = null
        fx.openSlot(A)
        assertLoadsTheCachedLibraryAndCaptures()
    }

    @Test
    fun aPublicationRefusedByAWindowReleasesItsClaim() {
        prepare()
        heldLoad(SimklTestHooks.BEFORE_LOADER_PUBLICATION) { openWindow() }
        assertFalse(fx.syncState().hasLoaded, "the publication was refused")
        fx.openSlot(A) // the window closes on the same profile; no snapshot reset
        assertLoadsTheCachedLibraryAndCaptures()
    }

    @Test
    fun aClaimedUnpublishedSnapshotIsNeverAnInput() {
        prepare()
        heldLoad(SimklTestHooks.INSIDE_SNAPSHOT_LOAD) {
            val result = runBlocking { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) }
            assertEquals(0, result.attemptedCount, "SnapshotNotLoaded")
            assertEquals(emptyList(), fx.engine.calls.map { it.path }, "nothing sent")
        }
        assertEquals(cached, fx.storedSnapshot(A), "nothing saved")
    }

    @Test
    fun aWholeSameSlotWindowBetweenReadAndPublicationStillPublishes() {
        prepare()
        heldLoad(SimklTestHooks.BEFORE_LOADER_PUBLICATION) {
            openWindow()
            fx.openSlot(A) // closes: epoch +1, auth serial unchanged here, no snapshot-generation bump
        }
        assertTrue(fx.syncState().hasLoaded, "the publication applied")
        assertEquals(fx.storedSnapshot(A), fx.syncState().snapshot, "the file's bytes")
        assertNotNull(SimklSyncRepository.beginSnapshotOperation(fx.stamp(), A, null, "test"))
    }

    @Test
    fun anAccountWipeBetweenReadAndPublicationIsRefused() {
        prepare()
        heldLoad(SimklTestHooks.BEFORE_LOADER_PUBLICATION) {
            fx.setGate { it.copy(window = TransitionKind.AccountWipe) }
            SimklSyncRepository.clearLocalState() // the registry clear
            SimklAuthRepository.clearLocalState()
            SimklSyncStorage.removeProfile(A) // the sweep
            SimklAuthStorage.removeProfile(A)
        }
        assertFalse(fx.syncState().hasLoaded, "refused: the clear bumped the generation")
        fx.openSlot(A)
        SimklSyncRepository.ensureLoaded()
        assertTrue(fx.syncState().hasLoaded, "no claim survived: the next load ran")
        assertEquals(SimklSyncSnapshot(), fx.syncState().snapshot, "the swept, empty file")
    }
}
