package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * W4 C3 (10.16.3 load table, 10.16.5 `SimklEnsureLoadedTest`): (a) `ensureLoaded(A)` while B is
 * live is refused and B stays loaded. (b) During an account-wipe window, after the in-memory clear
 * and before the key sweep, a lazy `ensureLoaded()` and `snapshot(1)` load nothing and emit
 * nothing; after the window and the sweep, `snapshot(1)` loads an empty credential and a capture
 * for slot 1 finds no token.
 * Break: the load step decided for the live slot instead of the requested profile (a loads A).
 */
class SimklEnsureLoadedTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aLoadForAProfileThatIsNotLiveIsRefused() {
        fx.connect(A, TOKEN_X, username = "fake-user-a")
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        fx.switchTo(B)
        assertEquals("fake-user-b", SimklAuthRepository.uiState.value.username)
        val before = SimklAuthRepository.uiState.value
        SimklAuthRepository.ensureLoaded(A)
        assertSame(before, SimklAuthRepository.uiState.value, "no emission")
        assertEquals("fake-user-b", SimklAuthRepository.snapshot(B).username, "B stays loaded")
        assertEquals(TOKEN_Y, fx.captureAuth(B).credential.accessToken)
    }

    @Test
    fun nothingLoadsDuringAnAccountWipeWindow() {
        fx.load(A, TOKEN_X, username = "fake-user-a")
        fx.setGate { it.copy(window = TransitionKind.AccountWipe) }
        SimklAuthRepository.clearLocalState() // the registry's in-memory clear; the key sweep is later
        val cleared = SimklAuthRepository.uiState.value
        assertFalse(SimklAuthRepository.isAuthenticated.value)

        SimklAuthRepository.ensureLoaded()
        assertEquals(SimklAuthUiState(), SimklAuthRepository.snapshot(1), "refused: the neutral default")
        assertSame(cleared, SimklAuthRepository.uiState.value, "no emission")
        assertFalse(SimklAuthRepository.isAuthenticated.value, "the old account's token is not read back")

        SimklAuthStorage.removeProfile(A) // the sweep
        fx.openSlot(A) // the window closes
        val loaded = SimklAuthRepository.snapshot(1)
        assertEquals(SimklConnectionMode.DISCONNECTED, loaded.mode)
        assertNull(loaded.username)
        assertNull(SimklAuthRepository.beginAuthOperation(fx.stamp(), requested = 1, site = "test"), "no token")
    }
}
