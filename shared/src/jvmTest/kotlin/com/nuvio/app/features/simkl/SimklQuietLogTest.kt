package com.nuvio.app.features.simkl

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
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

/**
 * W4 C3 fix round 1 (the builder's audit): the `[Simkl]` console lines.
 * (a) A profile with Simkl simply not connected: captures (a snapshot operation, an auth operation,
 * a mutation) are refused as `NoCredential` and print no `[Simkl]` line at all (10.16.8 S1).
 * (b) The loader's "snapshot load deferred" line is printed once per generation, not on every call.
 * Breaks: (a) the NoCredential refusal logged as before; (b) the deferral logged on every call.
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
        fx.setGate { it.copy(window = TransitionKind.AccountPublished) }
        lines.clear()
        repeat(3) { SimklSyncRepository.ensureLoaded() }
        assertEquals(1, lines.count { it == "[Simkl] snapshot load deferred" }, "logged once: $lines")
    }
}
