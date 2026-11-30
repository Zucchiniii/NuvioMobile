package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.addons.RawHttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W4 C3 F1 (10.16.5 `SimklTokenScopeTest`, the client half): a request sends the token of the
 * credential its operation captured, never the live one. (a) An operation for A queued behind a held
 * request; a switch to B; released: the queued request is aborted at its pre-send check and never
 * sent with B's token. (b) Same profile: held at `afterPreSend`, the profile reconnected to Y
 * (a credential change), released: the header is X. The entry half (a scrobble stamped at its entry)
 * is part B's.
 * Break: read the live token in the barrier `execute` (b sends Y).
 */
class SimklTokenScopeTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val request = SimklApiRequest(method = SimklHttpMethod.GET, path = "/sync/activities")

    @Test
    fun aQueuedRequestIsNeverSentWithTheNextProfilesToken() = runBlocking {
        fx.connect(B, TOKEN_Y)
        fx.load(A, TOKEN_X)
        val op = fx.captureAuth(A)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<RawHttpResponse>()
        fx.engine.respond = { entered.complete(Unit); release.await() }
        val first = async(Dispatchers.Default) { runCatching { SimklApi.client.execute(request, op.credential) } }
        withTimeout(10_000) { entered.await() }
        val queued = async(Dispatchers.Default) { runCatching { SimklApi.client.execute(request, op.credential) } }
        delay(100)
        fx.switchTo(B)
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B is loaded")
        release.complete(ok("{}"))
        assertTrue(withTimeout(10_000) { first.await() }.isSuccess)
        val outcome = withTimeout(10_000) { queued.await() }
        assertEquals(SIMKL_CREDENTIAL_REPLACED, (outcome.exceptionOrNull() as? SimklApiException)?.errorCode)
        assertEquals(listOf("Bearer $TOKEN_X"), fx.engine.calls.map { it.authorization }, "one call, with X; none with Y")
    }

    @Test
    fun aRequestPastItsCheckCarriesItsOwnToken() = runBlocking {
        fx.load(A, TOKEN_X)
        val op = fx.captureAuth(A)
        fx.engine.respond = { ok("{}") }
        val hold = fx.holdAt(SimklTestHooks.AFTER_PRE_SEND)
        val sent = async(Dispatchers.Default) { SimklApi.client.execute(request, op.credential) }
        try {
            hold.awaitReached()
            fx.load(A, TOKEN_Y) // same profile, a new credential
            assertTrue(SimklAuthRepository.isAuthenticated.value)
        } finally {
            hold.release()
        }
        assertEquals(200, withTimeout(10_000) { sent.await() }.status)
        assertEquals(listOf("Bearer $TOKEN_X"), fx.engine.calls.map { it.authorization })
    }
}
