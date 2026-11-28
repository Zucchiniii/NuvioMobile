package com.nuvio.app.core.auth

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.features.addons.AddonPushItem
import com.nuvio.app.features.addons.RawHttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/*
 * Scope identity W3a, spec 9.2.10 rows "check-to-dispatch transition" and "slow push": the push's
 * token is the one captured inside the auth lane, and the send holds no lane, so a sign-out (or a
 * new session) during a slow push neither waits for it nor reaches it.
 */
class SessionBoundRpcLaneTest {

    /** A lane that serialises its blocks like the auth driver's `exclusive`. */
    private class SerialLane(@Volatile var session: LaneSession?) : SessionLane {
        private val mutex = Mutex()
        override suspend fun <T> run(block: (LaneSession?) -> T): T = mutex.withLock { block(session) }
    }

    @AfterTest
    fun tearDown() {
        IdentityRuntime.resetForTest()
        IdentityGate.resetForTest()
    }

    @Test
    fun aSessionChangeAfterCaptureNeitherWaitsForNorReachesTheSend() = runTest {
        withContext(Dispatchers.Default) {
            IdentityRuntime.resetForTest(slot = 3, serial = 4)
            val account = AccountKey.Account("user-lane")
            IdentityRuntime.setForTest(
                BarrierState.initial(3).copy(scope = IdentityScope(account, 3), latestAccount = account, epoch = IdentityEpoch(2)),
            )
            val token = assertNotNull(IdentityGate.currentToken())
            val lane = SerialLane(LaneSession("old-session", null))
            val sending = CompletableDeferred<Map<String, String>>()
            val release = CompletableDeferred<Unit>()
            val rpc = SessionBoundRpc(
                lane = lane,
                transport = { url, headers, _ ->
                    sending.complete(headers)
                    release.await()
                    RawHttpResponse(204, "", url, "", emptyMap())
                },
                rateLimit = BackendRateLimitCoordinator({ 0L }, {}),
                endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "key") },
                userAgent = { "NuvioMobile/test" },
            )
            val capture = assertNotNull(rpc.capture(token))
            // Signed out and in again after the capture (and after the owner's Dispatch).
            lane.run { lane.session = LaneSession("new-session", null) }
            val push = async { rpc.post(capture, 3, listOf(AddonPushItem(url = "https://a.test/manifest.json"))) }
            val headers = sending.await()
            // The send is in flight: the lane is free at once (a sign-out does not wait for it).
            withTimeout(200) { lane.run { lane.session = null } }
            release.complete(Unit)
            assertIs<PushOutcome.Delivered>(push.await())
            assertEquals("Bearer old-session", headers["Authorization"])
        }
    }
}
