package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 Send, 10.16.5): in barrier mode a failed pre-send check surfaces as a
 * [SimklApiException] with `credential_replaced`, after exactly one check, with no engine call and
 * no retry sleep; an authenticated request without a credential is `credential_missing`, the same.
 * Break: let the transport catch handle the abort (the attempt is then retried and slept on).
 */
class SimklPreSendAbortTest {
    private val engine = SimklBarrierFixture.FakeEngine()
    private val sleeps = mutableListOf<Long>()
    private var checks = 0
    private var unauthorized = 0

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = 1, serial = 1)
        IdentityGate.barrierMode = true
        engine.respond = { ok("{}") }
    }

    @AfterTest
    fun tearDown() {
        SimklTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun client(check: (SimklCredential) -> SimklPreSend, capture: () -> SimklCredential? = { null }) = SimklApiClient(
        engine = engine,
        accessToken = { error("barrier mode never reads the live token") },
        onUnauthorized = { unauthorized++ },
        nowEpochMs = { 1_000_000L },
        sleep = { ms -> sleeps += ms },
        retryJitterMs = { 0L },
        captureCredential = capture,
        preSendCheck = { credential -> checks++; check(credential) },
        onCredentialUnauthorized = { unauthorized++ },
    )

    private val credential: SimklCredential
        get() = SimklCredential(
            stamp = WorkStamp(IdentityGate.currentToken()!!),
            profileId = IdentityRuntime.snapshot().scope.slot,
            generation = 1L,
            accessToken = "fake-token-x",
        )

    private val request = SimklApiRequest(method = SimklHttpMethod.GET, path = "/sync/activities")

    @Test
    fun aStaleCheckAbortsWithoutSendingRetryingOrSleeping() = runBlocking {
        for (abort in listOf(
            SimklPreSend.Abort(SIMKL_CREDENTIAL_REPLACED, SimklStaleReason.Identity),
            SimklPreSend.Abort(SIMKL_CREDENTIAL_REPLACED, SimklStaleReason.Credential),
        )) {
            checks = 0
            sleeps.clear()
            val error = assertFailsWith<SimklApiException> { client(check = { abort }).execute(request, credential) }
            assertEquals(SIMKL_CREDENTIAL_REPLACED, error.errorCode)
            assertNull(error.status)
            assertTrue(error.cause is SimklPreSendAbort)
            assertEquals(1, checks, "one check")
            assertTrue(engine.calls.isEmpty(), "no engine call")
            assertEquals(emptyList(), sleeps, "no retry sleep")
            assertEquals(0, unauthorized)
        }
    }

    @Test
    fun anAuthenticatedRequestWithoutACredentialIsNotSent() = runBlocking {
        val error = assertFailsWith<SimklApiException> { client(check = { SimklPreSend.Send }).execute(request) }
        assertEquals(SIMKL_CREDENTIAL_MISSING, error.errorCode)
        assertEquals(0, checks, "no check")
        assertTrue(engine.calls.isEmpty())
        assertEquals(emptyList(), sleeps)
    }

    @Test
    fun aPassingCheckSendsTheGivenCredential() = runBlocking {
        val response = client(check = { SimklPreSend.Send }).execute(request, credential)
        assertEquals(200, response.status)
        assertEquals(1, checks)
        assertEquals(listOf("Bearer fake-token-x"), engine.calls.map { it.authorization })
    }
}
