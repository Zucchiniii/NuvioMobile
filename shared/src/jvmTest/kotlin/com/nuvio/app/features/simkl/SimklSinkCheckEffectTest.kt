package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.awaitBlocked
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 auth sinks, check/effect row 21; 10.16.5 `SimklSinkCheckEffectTest`): an auth
 * sink's check and its effect are one step. Per auth sink (the settings store, the watermark):
 * (a) X's sink held at `insideVerdict` after its check passed; a same-profile reconnect to Y (its
 * payload write and load in one commit section, as the install's step) is observed blocked on the
 * commit lock; released, X's effect lands while X is current, then the reconnect completes and Y's
 * state carries none of X's effect. (b) Y installed before X's store check: refused, nothing stored.
 * Break: release the locks between the store's check and its effect (two steps: the reconnect lands
 * between them and X's username is written onto Y).
 */
class SimklSinkCheckEffectTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private fun reconnectOnThread(): Thread = thread(name = "simkl-reconnect", isDaemon = true) {
        IdentityLocks.withCommit {
            fx.connect(A, TOKEN_Y, hasFetchedUserSettings = true)
            SimklAuthRepository.onProfileChanged(A)
        }
    }

    private fun heldSink(sink: suspend () -> Unit) {
        val hold = fx.holdAt(SimklTestHooks.INSIDE_VERDICT)
        val worker = thread(name = "simkl-sink", isDaemon = true) { runBlocking { sink() } }
        var reconnect: Thread? = null
        try {
            hold.awaitReached()
            val started = reconnectOnThread()
            reconnect = started
            assertTrue(awaitBlocked(started), "the reconnect waits for the commit lock")
        } finally {
            hold.release()
        }
        worker.join(15_000)
        reconnect?.join(15_000)
        assertFalse(worker.isAlive)
        assertFalse(reconnect?.isAlive == true)
    }

    private fun assertYCarriesNoneOfX() {
        val stored = fx.storedAuth(A)
        assertEquals(TOKEN_Y, stored?.accessToken)
        assertNull(stored?.username, "no X username on Y")
        assertNull(stored?.settingsActivityWatermark, "no X watermark on Y")
        assertNull(SimklAuthRepository.uiState.value.username)
    }

    @Test
    fun theSettingsStoresCheckAndEffectAreOneStep() {
        fx.load(A, TOKEN_X)
        val opX = fx.captureAuth(A)
        fx.engine.respond = { ok("""{"user":{"name":"fake-name-x"}}""") }
        var stored: SimklSettingsStored? = null
        heldSink { stored = SimklAuthRepository.fetchAndStoreUserSettings(opX, "S1") }
        assertEquals("fake-name-x", stored?.username, "X's store landed while X was current")
        assertYCarriesNoneOfX()
    }

    @Test
    fun theWatermarksCheckAndEffectAreOneStep() {
        fx.connect(A, TOKEN_X, hasFetchedUserSettings = true)
        SimklAuthRepository.onProfileChanged(A)
        val opX = fx.captureAuth(A)
        heldSink { SimklAuthRepository.synchronizeUserSettings("S1", opX) }
        assertTrue(fx.engine.calls.isEmpty())
        assertYCarriesNoneOfX()
    }

    @Test
    fun aStoreAfterAReconnectIsRefused() {
        fx.load(A, TOKEN_X)
        val opX = fx.captureAuth(A)
        fx.engine.respond = { ok("""{"user":{"name":"fake-name-x"}}""") }
        val hold = fx.holdAt(SimklTestHooks.AFTER_PRE_SEND)
        var stored: SimklSettingsStored? = SimklSettingsStored("unset")
        val worker = thread(name = "simkl-store", isDaemon = true) {
            runBlocking { stored = SimklAuthRepository.fetchAndStoreUserSettings(opX) }
        }
        try {
            hold.awaitReached()
            fx.load(A, TOKEN_Y)
        } finally {
            hold.release()
        }
        worker.join(15_000)
        assertFalse(worker.isAlive)
        assertNull(stored, "refused")
        assertEquals(listOf("Bearer $TOKEN_X"), fx.engine.calls.map { it.authorization })
        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken)
        assertNull(fx.storedAuth(A)?.username)
    }
}
