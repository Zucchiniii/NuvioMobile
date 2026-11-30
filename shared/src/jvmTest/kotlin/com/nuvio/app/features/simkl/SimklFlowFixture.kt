package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W4 C3 part C test fixture: the barrier-mode device flow over [SimklBarrierFixture]. The PIN
 * endpoints are faked through [SimklTestHooks.pinEngineForTest] ([PinFake]); hold points are
 * selected by point name and a predicate ([Points]). Every code and token is fake.
 */
internal class SimklFlowFixture(val fx: SimklBarrierFixture = SimklBarrierFixture()) {
    val pin = PinFake()
    val points = Points()

    fun setUp() {
        fx.setUp()
        SimklTestHooks.pinEngineForTest = pin
        points.install()
        fx.engine.respond = { ok("{}") }
    }

    fun tearDown() {
        points.releaseAll()
        // Barrier-mode wipe: cancels any flow job and clears the stored flow identity, so no job
        // outlives the test (its next PIN call would otherwise leave the fake).
        SimklAuthRepository.deviceFlowJobForTest()?.cancel()
        SimklAuthRepository.clearLocalState()
        SimklSyncRepository.beforeSaveHook = {}
        fx.tearDown()
    }

    fun ui(): SimklAuthUiState = SimklAuthRepository.uiState.value

    /** Waits (bounded) until [condition] holds; fails with [what] otherwise. */
    fun awaitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        fail("timed out waiting for: $what")
    }

    fun awaitCode(code: String) = awaitUntil("code $code shown") { ui().deviceUserCode == code }

    /** The stored flow job finished (bounded). */
    fun joinFlowJob(timeoutMs: Long = 10_000) {
        val job = SimklAuthRepository.deviceFlowJobForTest() ?: return
        join(job, timeoutMs)
    }

    fun join(job: Job, timeoutMs: Long = 10_000) {
        runBlocking { withTimeout(timeoutMs) { job.join() } }
    }

    /** A same-account auth window opens on the live slot. */
    fun openWindow() = fx.setGate { it.copy(window = TransitionKind.AccountPublished) }

    /** The window closes on the same account and slot at a later epoch (a stamp taken before is stale). */
    fun closeWindow(slot: Int = A) = fx.openSlot(slot)

    /** The PIN endpoints. Request N issues `FAKE-CODE-N`; polls answer [poll]. */
    class PinFake : SimklHttpEngine {
        val calls = CopyOnWriteArrayList<String>()
        private val codes = AtomicInteger(0)
        val pinRequests = AtomicInteger(0)
        val polls = AtomicInteger(0)

        @Volatile var expiresInSeconds: Long = 30
        @Volatile var poll: (code: String) -> RawHttpResponse = { pending() }

        override suspend fun execute(method: String, url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val path = URI(url).path
            calls += path
            return if (path == "/oauth/pin") {
                pinRequests.incrementAndGet()
                ok(codeJson(code(codes.incrementAndGet()), expiresInSeconds))
            } else {
                val response = poll(path.substringAfterLast('/'))
                polls.incrementAndGet()
                response
            }
        }

        companion object {
            fun code(n: Int) = "FAKE-CODE-$n"
            fun tokenFor(code: String) = "fake-token-pin-$code"

            fun codeJson(code: String, expiresIn: Long) =
                """{"result":"OK","device_code":"fake-device","user_code":"$code","verification_url":"https://example.invalid/pin/","expires_in":$expiresIn,"interval":1}"""

            fun pending() = ok("""{"result":"KO","message":"Authorization pending"}""")
            fun authorized(code: String) = ok("""{"result":"OK","access_token":"${tokenFor(code)}","token_type":"bearer"}""")
            fun rejected() = ok("{}", status = 401)
        }
    }

    /**
     * Hold points selected by name and predicate. A blocking hold waits (bounded) until released; an
     * observation only records that it was reached. Each fires once.
     */
    class Points {
        inner class Hold(val point: String, val match: () -> Boolean, blocking: Boolean) {
            val reached = CountDownLatch(1)
            val released = CountDownLatch(if (blocking) 1 else 0)
            @Volatile var thread: Thread? = null

            fun awaitReached() = assertTrue(reached.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS), "reached $point")
            fun release() = released.countDown()
        }

        private val holds = CopyOnWriteArrayList<Hold>()

        fun hold(point: String, match: () -> Boolean = { true }): Hold = Hold(point, match, blocking = true).also { holds += it }
        fun observe(point: String, match: () -> Boolean = { true }): Hold = Hold(point, match, blocking = false).also { holds += it }

        /** A predicate true at the [n]th time it is asked once [after] holds (the asks before it are counted only then). */
        fun nth(n: Int, after: () -> Boolean = { true }): () -> Boolean {
            val seen = AtomicInteger(0)
            return { after() && seen.incrementAndGet() == n }
        }

        fun install() {
            SimklTestHooks.pauseForTest = { reached ->
                for (hold in holds) {
                    if (hold.point == reached && hold.reached.count > 0L && hold.match()) {
                        hold.thread = Thread.currentThread()
                        hold.reached.countDown()
                        check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold $reached timed out" }
                    }
                }
            }
        }

        fun releaseAll() = holds.forEach { it.release() }
    }
}
