package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 auth sinks, 10.16.5 `SimklSettingsWatermarkHandOffTest`, the auth half): the
 * refresh hands its operation's credential to the settings step, which never captures a new one.
 * X's operation, then the profile reconnected to Y, then the settings step with X's operation: a
 * FETCH watermark sends nothing (no request with Y's token, none with X's), a RECORD_WATERMARK
 * writes nothing; with X still current the FETCH sends with X and stores. (The hold at
 * `afterRefreshCheck` inside the refresh is part B's.)
 * Break: capture a new credential in the settings step (the FETCH then goes out with Y).
 */
class SimklSettingsWatermarkHandOffTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aStaleOperationsFetchSendsNothing() = runBlocking {
        fx.load(A, TOKEN_X)
        val opX = fx.captureAuth(A)
        fx.load(A, TOKEN_Y)
        fx.engine.respond = { ok("""{"user":{"name":"fake-name-x"}}""") }
        SimklAuthRepository.synchronizeUserSettings("S1", opX)
        assertTrue(fx.engine.calls.none { it.authorization == "Bearer $TOKEN_Y" }, "no request with Y")
        assertTrue(fx.engine.calls.isEmpty(), "no request at all")
        assertNull(fx.storedAuth(A)?.settingsActivityWatermark)
        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken)
    }

    @Test
    fun aStaleOperationsWatermarkIsNotRecorded() = runBlocking {
        fx.connect(A, TOKEN_X, hasFetchedUserSettings = true)
        SimklAuthRepository.onProfileChanged(A)
        val opX = fx.captureAuth(A)
        fx.connect(A, TOKEN_Y, hasFetchedUserSettings = true)
        SimklAuthRepository.onProfileChanged(A)
        SimklAuthRepository.synchronizeUserSettings("S1", opX)
        assertNull(fx.storedAuth(A)?.settingsActivityWatermark, "no watermark write")
        assertTrue(fx.engine.calls.isEmpty())
    }

    @Test
    fun aCurrentOperationsFetchUsesItsOwnCredential() = runBlocking {
        fx.load(A, TOKEN_X)
        val opX = fx.captureAuth(A)
        fx.engine.respond = { ok("""{"user":{"name":"fake-name-x"}}""") }
        SimklAuthRepository.synchronizeUserSettings("S1", opX)
        assertEquals(listOf("Bearer $TOKEN_X"), fx.engine.calls.map { it.authorization })
        assertEquals("S1", fx.storedAuth(A)?.settingsActivityWatermark)
        assertEquals("fake-name-x", fx.storedAuth(A)?.username)
    }
}
