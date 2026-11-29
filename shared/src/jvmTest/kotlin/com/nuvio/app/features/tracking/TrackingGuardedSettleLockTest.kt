package com.nuvio.app.features.tracking

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.LaneSession
import com.nuvio.app.core.auth.PushEndpoint
import com.nuvio.app.core.auth.PushTransport
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionLane
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.core.sync.SettingsSyncTestHooks
import com.nuvio.app.core.sync.settingsSyncActiveSlot
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.features.trakt.TraktSettingsRepository
import java.lang.management.ManagementFactory
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * W4 review C2 r5, part C, finding 2, and the C2 final delta, part Y: the tracking service's guarded
 * delivered path (a confirmed push whose result section is refused) compares and clears the owed
 * `failedPush` as ONE step under `pushDebtLock`, so another profile's committed failure section
 * cannot record its debt between the compare and the clear and have it erased.
 *
 * The schedule (the reviewer's): A has an owed push (a failed seed) and its next pull retries it,
 * held in flight; the profile switches to B and B's seed push is held too; A's retry is delivered
 * and its result section refused; A's guarded path is held by `guardedSettleHoldForTest` INSIDE
 * the locked step, after its compare (which saw A's own debt) and before its clear; B's seed then
 * fails and B's failure section tries to record B's debt. The test OBSERVES B's thread blocked on
 * `pushDebtLock` (the JVM monitor, read by reflection, with `ThreadMXBean`, as
 * HomeFirstLoadLockOrderTest does) and that B's debt is not yet recorded, then releases A: A clears
 * its own debt, B records its debt after, and B's next pull resends B's seed. No fixed sleep: every
 * wait is on a signal or an observed state, with a generous timeout.
 *
 * Deliberate break: remove ONLY the `synchronized(pushDebtLock)` wrapper around the guarded
 * compare-and-clear (the hook stays between compare and clear) → B is never blocked: it records its
 * debt while A is held, A then clears it, and B's next pull resends nothing.
 */
class TrackingGuardedSettleLockTest {

    private class FakeRemote : TrackingSourceSettingsSyncService.Remote {
        @Volatile var json: JsonObject? = null
        override suspend fun pullSettingsJson(profileId: Int): JsonObject? = json
        override suspend fun push(parameters: JsonObject) = error("never in barrier mode")
    }

    private class Lane : SessionLane {
        @Volatile var session: LaneSession? = null
        override suspend fun <T> run(block: (LaneSession?) -> T): T = block(session)
    }

    /** Records each raw push (profile, bearer, cap); [failures] answer 500; one request per profile can be held. */
    private class Transport : PushTransport {
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var failures = 0
        val holds = java.util.concurrent.ConcurrentHashMap<String, Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>>()

        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val parameters = Json.parseToJsonElement(body).jsonObject
            val profile = parameters["p_profile_id"]!!.jsonPrimitive.content
            holds.remove(profile)?.let { (entered, gate) ->
                entered.complete(Unit)
                gate.await()
            }
            val json = parameters["p_settings_json"]!!.jsonObject
            val line = "push p$profile ${headers["Authorization"]!!.removePrefix("Bearer ")} " +
                "cap=${json["continue_watching_days_cap"]?.jsonPrimitive?.content ?: "-"}"
            synchronized(this) {
                if (failures > 0) {
                    failures--
                    sent += "$line failed"
                    return RawHttpResponse(500, "", url, "", emptyMap())
                }
            }
            sent += line
            return RawHttpResponse(204, "", url, "", emptyMap())
        }

        /** Holds the next request for [profile]; returns (entered, gate). */
        fun hold(profile: Int): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> =
            (CompletableDeferred<Unit>() to CompletableDeferred<Unit>()).also { holds["$profile"] = it }
    }

    private val remote = FakeRemote()
    private val lane = Lane()
    private val transport = Transport()
    private var slot = 1
    private var epoch = IdentityEpoch(4)
    private val userA = AccountKey.Account("user-a")
    private val a1 = "user-a#1"
    private val pushDebtLock: Any = TrackingSourceSettingsSyncService::class.java.getDeclaredField("pushDebtLock")
        .apply { isAccessible = true }.get(TrackingSourceSettingsSyncService)

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.activeSlotForTest = null
        slot = settingsSyncActiveSlot()
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        open(slot)
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = userA.userId, email = null, isAnonymous = false) }
        lane.session = LaneSession(a1, null)
        TrackingSourceSettingsSyncService.clearAccountState()
        TrackingSourceSettingsSyncService.remoteForTest = remote
        TrackingSourceSettingsSyncService.sessionRpcForTest = SessionBoundRpc(
            lane = lane,
            transport = transport,
            rateLimit = BackendRateLimitCoordinator(),
            endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "publishable") },
            userAgent = { "test" },
        )
        resetSelection()
    }

    @AfterTest
    fun tearDown() {
        TrackingSourceSettingsSyncService.guardedSettleHoldForTest = null
        TrackingSourceSettingsSyncService.clearAccountState()
        IdentityGate.barrierMode = false
        resetSelection()
        TrackingSourceSettingsSyncService.remoteForTest = null
        TrackingSourceSettingsSyncService.sessionRpcForTest = null
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    /** The runtime and the active slot move to [target] for account A, with a new epoch. */
    private fun open(target: Int) {
        SettingsSyncTestHooks.activeSlotForTest = { target }
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(target).copy(scope = IdentityScope(userA, target), latestAccount = userA, epoch = epoch),
        )
        IdentityRuntime.authSerial = { 1 }
    }

    private fun resetSelection() {
        TraktSettingsRepository.ensureLoaded()
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.TRAKT, LibrarySourceMode.LOCAL, 60)
        TraktSettingsRepository.clearLocalState()
        TraktSettingsRepository.ensureLoaded()
    }

    private fun remoteJson(cap: Int) = buildJsonObject {
        put("watch_progress_source", WatchProgressSource.TRAKT.name)
        put("library_source_mode", LibrarySourceMode.LOCAL.name)
        put("continue_watching_days_cap", cap)
    }

    /** Whether some live thread is BLOCKED entering [lock]'s monitor. */
    private fun someThreadBlockedOn(lock: Any): Boolean {
        val identity = System.identityHashCode(lock)
        return ManagementFactory.getThreadMXBean().dumpAllThreads(true, false).any {
            it.threadState == Thread.State.BLOCKED && it.lockInfo?.identityHashCode == identity
        }
    }

    /** Polls [condition] (a state, not a time) until it holds; fails after [timeoutMs]. */
    private suspend fun awaitState(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) { while (!condition()) delay(2) }
        assertTrue(condition(), what)
    }

    @Test
    fun anotherProfilesFailureWaitsOnTheLockAndItsDebtSurvivesTheGuardedSettle() = runBlocking {
        withContext(Dispatchers.Default) {
            withTimeout(60_000) {
                val home = slot
                val profileB = home + 1
                // A owes a push: its seed fails.
                remote.json = null
                transport.failures = 1
                runCatching { TrackingSourceSettingsSyncService.pullFromServer(home) }
                assertEquals(listOf("push p$home $a1 cap=60 failed"), transport.sent.toList(), "A's seed failed and is owed")
                // A's next pull retries it, held in flight.
                val (aEntered, aGate) = transport.hold(home)
                remote.json = remoteJson(90)
                val aPull = async { TrackingSourceSettingsSyncService.pullFromServer(home) }
                aEntered.await()
                open(profileB) // switched to B: A's stamp no longer commits
                // B's seed push, held in flight.
                val (bEntered, bGate) = transport.hold(profileB)
                remote.json = null
                val bSeed = async { runCatching { TrackingSourceSettingsSyncService.pullFromServer(profileB) } }
                bEntered.await()
                // A's guarded path, held inside its locked step, after its compare and before its clear.
                val atHook = CountDownLatch(1)
                val releaseHook = CountDownLatch(1)
                TrackingSourceSettingsSyncService.guardedSettleHoldForTest = {
                    atHook.countDown()
                    check(releaseHook.await(60, TimeUnit.SECONDS)) { "the hook was never released" }
                }
                aGate.complete(Unit) // A delivered; its result section is refused
                withContext(Dispatchers.IO) { check(atHook.await(30, TimeUnit.SECONDS)) { "A never reached the hook" } }
                // B's seed fails: its failure section must wait on the lock A holds.
                transport.failures = 1
                bGate.complete(Unit)
                awaitState("B's failure section is blocked on pushDebtLock, or B finished") {
                    someThreadBlockedOn(pushDebtLock) || bSeed.isCompleted
                }
                val bBlocked = someThreadBlockedOn(pushDebtLock)
                val bDoneWhileAHeld = bSeed.isCompleted
                releaseHook.countDown()
                aPull.await()
                assertTrue(bSeed.await().isFailure, "B's seed failed")
                TrackingSourceSettingsSyncService.guardedSettleHoldForTest = null
                // B's debt survived: B's next pull resends B's seed.
                remote.json = remoteJson(90)
                TrackingSourceSettingsSyncService.pullFromServer(profileB)
                assertEquals(
                    listOf(
                        "push p$home $a1 cap=60 failed",
                        "push p$home $a1 cap=60",
                        "push p$profileB $a1 cap=60 failed",
                        "push p$profileB $a1 cap=60",
                    ),
                    transport.sent.toList(),
                    "B's debt survived A's guarded settle and B's next pull resent it",
                )
                assertTrue(bBlocked, "B's failure section waited on the lock A held")
                assertTrue(!bDoneWhileAHeld, "B's debt was not recorded while A was inside its compare-and-clear")
            }
        }
    }
}
