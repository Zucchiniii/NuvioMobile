package com.nuvio.app.features.simkl

import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.awaitBlocked
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 load table and auth sinks, r5 finding 4; 10.16.5 `SimklAuthReturnTest`): the
 * values `snapshot` and `refreshUserSettings` return are read inside the step that checked them.
 * (a) B live; `snapshot(A)` is refused and returns the neutral default, not B's state. (b)
 * `snapshot(A)` held at `beforeSnapshotReturn` inside its step; a switch waits; released: A's state
 * returned, then the switch completes. (c) `refreshUserSettings(A)`'s store step held at
 * `beforeSettingsReturn`; a same-profile reconnect to Y waits; released: X's username (the one
 * written) returned, then Y loads. (d) The store refused (Y loaded before it): null, not Y's name.
 * Break: return `_uiState.value` read after the snapshot step ((a) returns B's state).
 */
class SimklAuthReturnTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val settingsX = ok("""{"user":{"name":"fake-name-x"},"account":{"id":4242}}""")

    @Test
    fun aRefusedSnapshotReturnsTheNeutralDefault() {
        fx.connect(A, TOKEN_X, username = "fake-user-a")
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        fx.switchTo(B)
        assertEquals(SimklAuthUiState(), SimklAuthRepository.snapshot(A))
        assertEquals("fake-user-b", SimklAuthRepository.uiState.value.username, "B's state untouched")
    }

    @Test
    fun aSnapshotReturnsWhatItsStepRead() {
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        fx.load(A, TOKEN_X, username = "fake-user-a")
        val hold = fx.holdAt(SimklTestHooks.BEFORE_SNAPSHOT_RETURN)
        var returned: SimklAuthUiState? = null
        val reader = thread(name = "simkl-test-snapshot", isDaemon = true) { returned = SimklAuthRepository.snapshot(A) }
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the commit lock")
        } finally {
            hold.release()
        }
        reader.join(10_000)
        switch.join(10_000)
        assertEquals("fake-user-a", returned?.username)
        assertEquals("fake-user-b", SimklAuthRepository.uiState.value.username, "then the switch completes")
    }

    @Test
    fun refreshUserSettingsReturnsTheUsernameItsStoreWrote() = runBlocking {
        fx.load(A, TOKEN_X)
        fx.engine.respond = { settingsX }
        val hold = fx.holdAt(SimklTestHooks.BEFORE_SETTINGS_RETURN)
        val refresh = async(Dispatchers.Default) { SimklAuthRepository.refreshUserSettings(A) }
        val reconnect: Thread
        try {
            hold.awaitReached()
            fx.connect(A, TOKEN_Y)
            reconnect = thread(name = "simkl-test-reconnect", isDaemon = true) { SimklAuthRepository.onProfileChanged(A) }
            assertTrue(awaitBlocked(reconnect), "the reconnect waits for the commit lock")
        } finally {
            hold.release()
        }
        assertEquals("fake-name-x", withTimeout(10_000) { refresh.await() })
        reconnect.join(10_000)
        assertNull(SimklAuthRepository.uiState.value.username, "Y loaded after, without X's name")
        assertTrue(SimklAuthRepository.isAuthenticated.value)
    }

    @Test
    fun aRefusedStoreReturnsNull() = runBlocking {
        fx.load(A, TOKEN_X)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<RawHttpResponse>()
        fx.engine.respond = { entered.complete(Unit); release.await() }
        val refresh = async(Dispatchers.Default) { SimklAuthRepository.refreshUserSettings(A) }
        withTimeout(10_000) { entered.await() }
        fx.load(A, TOKEN_Y, username = "fake-user-y")
        release.complete(settingsX)
        assertNull(withTimeout(10_000) { refresh.await() }, "not Y's username")
        assertEquals("fake-user-y", fx.storedAuth(A)?.username)
        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken)
    }
}
