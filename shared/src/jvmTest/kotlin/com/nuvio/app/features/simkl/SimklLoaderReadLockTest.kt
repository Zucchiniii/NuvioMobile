package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.awaitBlocked
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 1, F3 + F5 (review B2, B4): the snapshot loader's one body, claim → gated,
 * locked read → guarded publish → `finally` release.
 * (a) F3: A's loader is held inside its storage read (`insideSnapshotRead`, under `saveLock`); the
 * account wipe's registry clear (`clearLocalState`) is started on another thread and is observed
 * waiting for the read; released: the read returns, then the clear runs (the publication is refused,
 * nothing loaded, A's file written empty by the clear). And a load attempted while the gate is
 * closed reaches neither storage hold point (no storage call).
 * (b) F3: the clear lands between the claim (`insideSnapshotLoad`) and the read: the loader makes no
 * storage call.
 * (c) F5: the storage read throws: the exception propagates, the claim is released, and the next
 * `ensureLoaded()` reads and publishes.
 * Breaks: (a) the read outside `saveLock` (the clear does not wait); (c) no `finally` release (the
 * claim strands: the second load returns at once and nothing is published).
 */
class SimklLoaderReadLockTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val cached = seeded(showId = 501)

    private fun prepare() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, cached)
        assertFalse(fx.syncState().hasLoaded, "nothing loaded")
    }

    @Test
    fun theWipesClearWaitsForTheLoadersReadAndAClosedGateReadsNothing() {
        prepare()
        val hold = fx.holdAt(SimklTestHooks.INSIDE_SNAPSHOT_READ)
        val loader = thread(name = "simkl-loader", isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        val clear: Thread
        try {
            hold.awaitReached()
            fx.setGate { it.copy(window = TransitionKind.AccountWipe) }
            clear = thread(name = "simkl-wipe-clear", isDaemon = true) { SimklSyncRepository.clearLocalState() }
            assertTrue(awaitBlocked(clear), "the wipe's clear waits for the loader's read")
            assertTrue(loader.isAlive, "the read has not returned")
        } finally {
            hold.release()
        }
        loader.join(10_000)
        clear.join(10_000)
        assertFalse(loader.isAlive)
        assertFalse(clear.isAlive)
        assertFalse(fx.syncState().hasLoaded, "the publication was refused by the clear's bump")
        assertEquals("", fx.snapshotFile(A), "the clear ran after the read")

        // A load while the gate is closed (still in the wipe's window): no storage call at all.
        val reached = CopyOnWriteArrayList<String>()
        SimklTestHooks.pauseForTest = { reached += it }
        SimklSyncRepository.ensureLoaded()
        assertFalse(SimklTestHooks.INSIDE_SNAPSHOT_LOAD in reached, "no claim")
        assertFalse(SimklTestHooks.INSIDE_SNAPSHOT_READ in reached, "no storage call")
        assertFalse(fx.syncState().hasLoaded)
    }

    @Test
    fun aClearBetweenTheClaimAndTheReadMeansNoRead() {
        prepare()
        val reached = CopyOnWriteArrayList<String>()
        val hold = fx.holdAt(SimklTestHooks.INSIDE_SNAPSHOT_LOAD)
        val held = SimklTestHooks.pauseForTest!!
        SimklTestHooks.pauseForTest = { point -> reached += point; held(point) }
        val loader = thread(name = "simkl-loader", isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        try {
            hold.awaitReached()
            fx.setGate { it.copy(window = TransitionKind.AccountWipe) }
            SimklSyncRepository.clearLocalState()
        } finally {
            hold.release()
        }
        loader.join(10_000)
        assertFalse(loader.isAlive)
        assertFalse(SimklTestHooks.INSIDE_SNAPSHOT_READ in reached, "overtaken before the read: no storage call")
        assertFalse(fx.syncState().hasLoaded)
    }

    @Test
    fun aThrowingReadReleasesTheClaimAndTheNextLoadPublishes() {
        prepare()
        var thrown = false
        SimklTestHooks.pauseForTest = { point ->
            if (point == SimklTestHooks.INSIDE_SNAPSHOT_READ && !thrown) {
                thrown = true
                throw IllegalStateException("fake storage failure")
            }
        }
        assertFailsWith<IllegalStateException> { SimklSyncRepository.ensureLoaded() }
        assertFalse(fx.syncState().hasLoaded, "nothing published")
        SimklTestHooks.pauseForTest = null

        SimklSyncRepository.ensureLoaded()
        assertTrue(fx.syncState().hasLoaded, "the claim was released: the next load read and published")
        assertEquals(cached, fx.syncState().snapshot)
        assertNotNull(SimklSyncRepository.beginSnapshotOperation(fx.stamp(), A, null, "test"), "and a capture for A succeeds")
    }
}
