package com.nuvio.app.features.simkl

import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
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
import kotlin.test.assertTrue

/**
 * W4 C3 F3, F4 (10.16.3 "The 401 rule", 10.16.5): a 401 invalidates only the credential that sent
 * the request, on its own profile. (a) A's 401 after a switch to B (decision BQ (a): dropped): B's
 * token, state and file, and A's stored token, untouched. (b) X's 401 after a same-profile
 * reconnect to Y: Y kept. (c) A 401 for the current credential clears as the base does: token,
 * payload, state and that profile's file, with the base's message.
 * Break: invalidate whatever is loaded while the identity commits (b clears Y).
 */
class SimklUnauthorizedDecisionTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val request = SimklApiRequest(method = SimklHttpMethod.GET, path = "/sync/activities")
    private val unauthorized = ok("""{"error":"fake_unauthorized"}""", status = 401)

    /** Sends [op]'s request, held in the engine; runs [meanwhile]; answers 401. */
    private fun heldUnauthorized(op: SimklAuthOperation, meanwhile: () -> Unit) = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<RawHttpResponse>()
        fx.engine.respond = { entered.complete(Unit); release.await() }
        val sent = async(Dispatchers.Default) { runCatching { SimklApi.client.execute(request, op.credential) } }
        withTimeout(10_000) { entered.await() }
        meanwhile()
        release.complete(unauthorized)
        val error = withTimeout(10_000) { sent.await() }.exceptionOrNull() as? SimklApiException
        assertEquals(401, error?.status)
    }

    @Test
    fun aStaleIdentity401IsDropped() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshotFile(B, """{"lastSyncedAtEpochMs":7}""")
        fx.load(A, TOKEN_X)
        val op = fx.captureAuth(A)
        heldUnauthorized(op) { fx.switchTo(B) }
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B's token kept in memory")
        assertEquals(TOKEN_Y, fx.storedAuth(B)?.accessToken, "B's payload kept")
        assertEquals("""{"lastSyncedAtEpochMs":7}""", fx.snapshotFile(B), "B's file kept")
        assertNull(SimklAuthRepository.uiState.value.errorMessage)
        assertEquals(TOKEN_X, fx.storedAuth(A)?.accessToken, "A's stored token kept (BQ (a))")
    }

    @Test
    fun aStaleCredential401IsDropped() {
        fx.storeSnapshotFile(A, """{"lastSyncedAtEpochMs":7}""")
        fx.load(A, TOKEN_X)
        val op = fx.captureAuth(A)
        heldUnauthorized(op) { fx.load(A, TOKEN_Y) }
        assertTrue(SimklAuthRepository.isAuthenticated.value, "Y kept")
        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken)
        assertEquals("""{"lastSyncedAtEpochMs":7}""", fx.snapshotFile(A))
        assertNull(SimklAuthRepository.uiState.value.errorMessage)
    }

    @Test
    fun aCurrent401ClearsItsProfile() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshotFile(A, """{"lastSyncedAtEpochMs":7}""")
        fx.storeSnapshotFile(B, """{"lastSyncedAtEpochMs":8}""")
        fx.load(A, TOKEN_X)
        val op = fx.captureAuth(A)
        heldUnauthorized(op) {}
        assertFalse(SimklAuthRepository.isAuthenticated.value)
        assertNull(fx.storedAuth(A)?.accessToken, "A's stored token cleared")
        assertEquals("", fx.snapshotFile(A), "A's file written empty")
        assertEquals("""{"lastSyncedAtEpochMs":8}""", fx.snapshotFile(B), "B's file untouched")
        assertEquals(TOKEN_Y, fx.storedAuth(B)?.accessToken)
        assertEquals(SimklSyncUiState(), SimklSyncRepository.state.value)
        assertEquals(
            "Simkl rejected the saved authorization. Connect Simkl again.",
            SimklAuthRepository.uiState.value.errorMessage,
        )
        assertEquals(SimklConnectionMode.DISCONNECTED, SimklAuthRepository.uiState.value.mode)
    }
}
