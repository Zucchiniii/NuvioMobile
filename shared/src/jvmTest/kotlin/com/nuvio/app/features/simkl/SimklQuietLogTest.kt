package com.nuvio.app.features.simkl

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 1 (the builder's audit) and fix round 2, G4 (review B2): the `[Simkl]` console lines.
 * (a) A profile with Simkl simply not connected: captures (a snapshot operation, an auth operation,
 * a mutation) are refused as `NoCredential` and print no `[Simkl]` line at all (10.16.8 S1).
 * (b) The loader's "snapshot load deferred" line is printed once per generation, not on every call
 * (a connected profile).
 * (c) A profile that never connected Simkl, with an identity window overlapping its loads (a Library
 * open, a profile-change fan-out): the deferred snapshot load and the dropped auth loads print no
 * `[Simkl]` line.
 * (d) The same loads for a connected profile still print their lines.
 * (e) Fix round 3 (review r3 finding 2): the same never-connected profile, a load claimed and read
 * while the gate was open and refused at publication by a window, and captures refused before the
 * token row (no stamp; a stamp the window made stale): no `[Simkl]` line.
 * Breaks: (a) the NoCredential refusal logged as before; (b) the deferral logged on every call;
 * (c) the routine load lines logged whatever the profile's credential; (e) the refusal lines logged
 * whatever the profile's credential.
 */
class SimklQuietLogTest {
    private val fx = SimklBarrierFixture()
    private val lines = CopyOnWriteArrayList<String>()
    private val writer = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.startsWith("[Simkl]")) lines += message
        }
    }
    private var savedWriters = Logger.config.logWriterList

    @BeforeTest fun setUp() {
        fx.setUp()
        savedWriters = Logger.config.logWriterList
        Logger.addLogWriter(writer)
    }

    @AfterTest fun tearDown() {
        Logger.setLogWriters(savedWriters)
        fx.tearDown()
    }

    @Test
    fun aDisconnectedProfilePrintsNoSimklLine() {
        SimklAuthRepository.ensureLoaded(A)
        SimklSyncRepository.ensureLoaded()
        lines.clear()
        assertNull(SimklSyncRepository.beginSnapshotOperation(fx.stamp(), A, null, "quietSnapshot"))
        assertNull(SimklAuthRepository.beginAuthOperation(fx.stamp(), A, "quietAuth"))
        val movie = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film Quiet", ids = TrackingExternalIds(imdb = MOVIE_IMDB))
        val result = runBlocking { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) }
        assertEquals(0, result.attemptedCount)
        assertEquals(emptyList(), lines.toList(), "no [Simkl] line for a profile that is not connected")
    }

    @Test
    fun theDeferredLoadIsLoggedOncePerGeneration() {
        fx.connect(A, TOKEN_X)
        fx.setGate { it.copy(window = TransitionKind.AccountPublished) }
        lines.clear()
        repeat(3) { SimklSyncRepository.ensureLoaded() }
        assertEquals(1, lines.count { it == "[Simkl] snapshot load deferred" }, "logged once: $lines")
    }

    private fun loadsDuringAWindow() {
        fx.setGate { it.copy(window = TransitionKind.AccountPublished) }
        lines.clear()
        SimklSyncRepository.ensureLoaded() // the Library open's snapshot load
        SimklAuthRepository.ensureLoaded(A) // the providers' auth load
        SimklAuthRepository.onProfileChanged(A) // a profile-change fan-out
        SimklSyncRepository.onProfileChanged()
        SimklAuthRepository.snapshot(A)
    }

    @Test
    fun aNeverConnectedProfilesLoadsDuringAWindowPrintNoSimklLine() {
        loadsDuringAWindow()
        assertEquals(emptyList(), lines.toList(), "no [Simkl] line for a profile that never connected Simkl")
    }

    @Test
    fun aConnectedProfilesLoadsDuringAWindowStillPrintTheirLines() {
        fx.connect(A, TOKEN_X)
        loadsDuringAWindow()
        assertTrue("[Simkl] snapshot load deferred" in lines, "the deferral is logged: $lines")
        assertTrue(lines.any { it.startsWith("[Simkl] simklLoad dropped profile=$A") }, "the dropped load is logged: $lines")
    }

    @Test
    fun aNeverConnectedProfilesRefusedSnapshotPublicationPrintsNoSimklLine() {
        val stale = fx.stamp() // taken while the gate is open
        val hold = fx.holdAt(SimklTestHooks.BEFORE_LOADER_PUBLICATION)
        val loader = kotlin.concurrent.thread(name = "simkl-quiet-loader", isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        try {
            hold.awaitReached() // claimed and read while the gate was open
            fx.setGate { it.copy(window = TransitionKind.AccountPublished) } // the publication is refused
            lines.clear()
        } finally {
            hold.release()
        }
        loader.join(10_000)
        kotlin.test.assertFalse(loader.isAlive)
        kotlin.test.assertFalse(fx.syncState().hasLoaded, "the publication was refused")
        assertNull(SimklAuthRepository.beginAuthOperation(null, A, "quietNoStamp"), "a stampless capture, refused")
        assertNull(SimklAuthRepository.beginAuthOperation(stale, A, "quietStaleStamp"), "a capture on a stamp the window made stale, refused")
        assertEquals(emptyList(), lines.toList(), "no [Simkl] line for a profile that never connected Simkl")
    }
}
