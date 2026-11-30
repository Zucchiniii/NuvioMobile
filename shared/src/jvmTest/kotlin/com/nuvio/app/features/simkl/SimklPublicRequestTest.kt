package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 Send, 10.16.5, r4 finding 4): an unauthenticated request takes today's body in
 * barrier mode too, with no credential loaded: answered 503 then 200 it makes two engine calls with
 * no Authorization header, one retry sleep and the rate wait, never runs the pre-send check (the
 * `afterPreSend` hold is never reached) and never fails `credential_missing`; a 401 to it calls no
 * unauthorized handler. Break: run the credential path for every request (it aborts `credential_missing`).
 */
class SimklPublicRequestTest {
    private val engine = SimklBarrierFixture.FakeEngine()
    private val sleeps = mutableListOf<Long>()
    private var captures = 0
    private var checks = 0
    private var unauthorized = 0
    private var holdsReached = 0

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = 1, serial = 1)
        IdentityGate.barrierMode = true
        SimklTestHooks.pauseForTest = { point -> if (point == SimklTestHooks.AFTER_PRE_SEND) holdsReached++ }
    }

    @AfterTest
    fun tearDown() {
        SimklTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun client() = SimklApiClient(
        engine = engine,
        accessToken = { error("no credential is read") },
        onUnauthorized = { unauthorized++ },
        nowEpochMs = { 1_000_000L },
        sleep = { ms -> sleeps += ms },
        retryJitterMs = { 0L },
        captureCredential = { captures++; null },
        preSendCheck = { checks++; SimklPreSend.Send },
        onCredentialUnauthorized = { unauthorized++ },
    )

    private val related = SimklApiRequest(
        method = SimklHttpMethod.GET,
        path = "/movies/9001",
        requiresAuthentication = false,
        retryPolicy = SimklRetryPolicy.TRANSIENT_FAILURES,
    )

    @Test
    fun aPublicRequestRetriesOnTodaysBody() = runBlocking {
        val responses = ArrayDeque(listOf(ok("", status = 503), ok("""{"similar":[]}""")))
        engine.respond = { responses.removeFirst() }

        val response = client().execute(related)

        assertEquals(200, response.status)
        assertEquals(listOf("/movies/9001", "/movies/9001"), engine.calls.map { it.path })
        assertTrue(engine.calls.all { it.authorization == null }, "no Authorization header")
        assertEquals(listOf(1_000L, 100L), sleeps, "one retry sleep, then the GET rate wait")
        assertEquals(0, captures, "no capture")
        assertEquals(0, checks, "no pre-send check")
        assertEquals(0, holdsReached, "the afterPreSend hold is never reached")
        assertEquals(0, unauthorized)
    }

    @Test
    fun aPublicRequestsUnauthorizedClearsNothing() = runBlocking {
        engine.respond = { ok("""{"error":"fake_unauthorized"}""", status = 401) }
        val error = assertFailsWith<SimklApiException> { client().execute(related) }
        assertEquals(401, error.status)
        assertEquals(1, engine.calls.size)
        assertEquals(0, unauthorized, "no unauthorized handler")
        assertEquals(0, captures)
        assertEquals(0, checks)
    }
}
