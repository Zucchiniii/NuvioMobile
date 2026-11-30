package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * W4 C3 F8 (10.16.3 playback removal, 10.16.5 `SimklPlaybackRemovalLoopTest`): one operation for
 * every DELETE. The first DELETE held at `afterPreSend` (its check passed), a switch to B, released:
 * that DELETE carries A's token; the next is not sent (its pre-send check aborts); nothing is
 * committed to B (state or file), nor to A (the commit's identity is stale).
 * Break: read the live token per DELETE (the second DELETE goes out with Y).
 */
class SimklPlaybackRemovalLoopTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val sessions = listOf(SimklPlaybackSession(id = 11L, progress = 10.0), SimklPlaybackSession(id = 12L, progress = 20.0))

    private fun progressEntry(sessionId: Long) = WatchProgressEntry(
        contentType = "movie",
        parentMetaId = "tt80000$sessionId",
        parentMetaType = "movie",
        videoId = "tt80000$sessionId",
        title = "Fake Progress $sessionId",
        lastPositionMs = 1_000L,
        durationMs = 10_000L,
        lastUpdatedEpochMs = 1L,
        progressKey = "simkl-playback:$sessionId",
    )

    @Test
    fun aSwitchMidLoopSendsNoFurtherDeleteAndCommitsNothing() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, seeded(showId = 202, playback = sessions))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101, playback = sessions))
        fx.loadSync()
        val aFile = fx.snapshotFile(A)
        fx.engine.respond = { ok("", status = 204) }

        val hold = fx.holdAt(SimklTestHooks.AFTER_PRE_SEND)
        val worker = thread(name = "simkl-removal", isDaemon = true) {
            runBlocking { SimklProgressRepository.removeProgress(listOf(progressEntry(11L), progressEntry(12L))) }
        }
        var bFile: String? = null
        try {
            hold.awaitReached()
            fx.switchWithSync(B)
            bFile = fx.snapshotFile(B)
        } finally {
            hold.release()
        }
        worker.join(15_000)
        assertFalse(worker.isAlive)

        assertEquals(listOf("DELETE /sync/playback/11 Bearer $TOKEN_X"), fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" })
        assertEquals(listOf(11L, 12L), fx.syncState().snapshot.playback.map { it.id }, "nothing committed to B's state")
        assertEquals(bFile, fx.snapshotFile(B), "nothing committed to B's file")
        assertEquals(aFile, fx.snapshotFile(A), "the stale commit does not write A's file either")
    }
}
