package com.nuvio.app.features.simkl

import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * W4 C3 F5 (10.16.3 auth sinks, 10.16.5): a `/users/settings` response for credential X is stored
 * only while X is current. Held response, then (a) a disconnect of the same profile (a credential
 * change with no profile-generation bump), released: nothing stored, nothing persisted; (b) a
 * same-profile reconnect to Y, released: Y keeps no X name. (The PIN-install reconnect is part C's.)
 * Break: the store step without the credential check (a stores X's name on the disconnected profile).
 */
class SimklUserSettingsGenerationTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val settingsX = ok("""{"user":{"name":"fake-name-x"},"account":{"id":4242}}""")

    private fun heldSettings(meanwhile: () -> Unit): String? = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<RawHttpResponse>()
        fx.engine.respond = { entered.complete(Unit); release.await() }
        val op = fx.captureAuth(A)
        val fetch = async(Dispatchers.Default) { SimklAuthRepository.fetchAndStoreUserSettings(op) }
        withTimeout(10_000) { entered.await() }
        meanwhile()
        release.complete(settingsX)
        withTimeout(10_000) { fetch.await() }?.username
    }

    @Test
    fun aResponseAfterADisconnectIsNotStored() {
        fx.load(A, TOKEN_X)
        assertNull(heldSettings { SimklAuthRepository.onDisconnectRequested(A) })
        assertNull(fx.storedAuth(A)?.username, "nothing persisted")
        assertNull(fx.storedAuth(A)?.accessToken)
        assertFalse(fx.storedAuth(A)?.hasFetchedUserSettings ?: false)
        assertNull(SimklAuthRepository.uiState.value.username)
        assertEquals("Disconnected from Simkl", SimklAuthRepository.uiState.value.statusMessage)
    }

    @Test
    fun aResponseAfterAReconnectIsNotStored() {
        fx.load(A, TOKEN_X)
        assertNull(heldSettings { fx.load(A, TOKEN_Y) })
        assertNull(fx.storedAuth(A)?.username)
        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken)
        assertNull(SimklAuthRepository.uiState.value.username)
    }

    @Test
    fun aCurrentResponseIsStored() {
        fx.load(A, TOKEN_X)
        assertEquals("fake-name-x", heldSettings {})
        assertEquals("fake-name-x", fx.storedAuth(A)?.username)
        assertEquals(4242L, fx.storedAuth(A)?.accountId)
        assertEquals("fake-name-x", SimklAuthRepository.uiState.value.username)
    }
}
