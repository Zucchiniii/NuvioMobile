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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4 paths (i) and (ii), 10.9): `TrackingSourceSettingsSyncService`
 * on tvOS (`IdentityGate.barrierMode` on). The pull runs on the library client through the seam;
 * every write is sent through a session-bound sender whose lane and transport are fakes, so each
 * request shows which session (bearer) it carried. Identity changes are driven with
 * `IdentityRuntime.setForTest`, the auth state and the lane's session moved with them. Real time
 * (the observer debounces 1.5 s). The local selection starts at cap 60.
 *
 * The pull already abandons when the (user, profile) token changes mid-fetch (the base's own check),
 * so the held-pull schedules here use a sign-out and sign-in of the SAME account on the slot: the
 * token is identical, the epoch and the session are new, and only the stamp tells them apart.
 */
class TrackingSourceSettingsSyncServiceIdentityTest {

    private class FakeRemote : TrackingSourceSettingsSyncService.Remote {
        val calls = mutableListOf<String>()
        var json: JsonObject? = null
        var pullFailures = 0
        var pullGate: CompletableDeferred<Unit>? = null
        var pullEntered: CompletableDeferred<Unit>? = null
        var responseGate: CompletableDeferred<Unit>? = null
        var responseReady: CompletableDeferred<Unit>? = null

        override suspend fun pullSettingsJson(profileId: Int): JsonObject? {
            pullEntered?.complete(Unit)
            pullGate?.await()
            if (pullFailures > 0) {
                pullFailures--
                calls += "pull $profileId failed"
                error("scripted pull failure")
            }
            calls += "pull $profileId"
            val response = json
            responseReady?.complete(Unit)
            responseGate?.await()
            return response
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "library push" // never in barrier mode
        }
    }

    private class Lane : SessionLane {
        @Volatile var session: LaneSession? = null

        override suspend fun <T> run(block: (LaneSession?) -> T): T = block(session)
    }

    /** Records each raw push: profile, the bearer it carried, and the cap; [failures] answer 500. */
    private class Transport : PushTransport {
        val sent = mutableListOf<String>()
        @Volatile var failures = 0
        /** Holds the next request in flight until completed; [holdEntered] completes when it is held. */
        @Volatile var holdNext: CompletableDeferred<Unit>? = null
        @Volatile var holdEntered: CompletableDeferred<Unit>? = null
        /** Holds the next request for profile [holdProfile] until [holdProfileGate]; [holdProfileEntered] completes when it is held. */
        @Volatile var holdProfile: String? = null
        @Volatile var holdProfileGate: CompletableDeferred<Unit>? = null
        @Volatile var holdProfileEntered: CompletableDeferred<Unit>? = null
        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            holdNext?.let { hold ->
                holdNext = null
                holdEntered?.complete(Unit)
                hold.await()
            }
            val parameters = Json.parseToJsonElement(body).jsonObject
            if (holdProfile != null && holdProfile == parameters["p_profile_id"]!!.jsonPrimitive.content) {
                holdProfile = null
                holdProfileEntered?.complete(Unit)
                holdProfileGate!!.await()
            }
            val json = parameters["p_settings_json"]!!.jsonObject
            val line = "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} " +
                "${headers["Authorization"]!!.removePrefix("Bearer ")} cap=${json["continue_watching_days_cap"]?.jsonPrimitive?.content ?: "-"}"
            if (failures > 0) {
                failures--
                sent += "$line failed"
                return RawHttpResponse(500, "", url, "", emptyMap())
            }
            sent += line
            return RawHttpResponse(204, "", url, "", emptyMap())
        }
    }

    private val remote = FakeRemote()
    private val lane = Lane()
    private val transport = Transport()
    private var slot = 1
    private var epoch = IdentityEpoch(4)
    private val userA = AccountKey.Account("user-a")
    private val userB = AccountKey.Account("user-b")

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.activeSlotForTest = null
        slot = settingsSyncActiveSlot()
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        openAs(userA, serial = 1)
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
        TrackingSourceSettingsSyncService.clearAccountState()
        TrackingSourceSettingsSyncService.gatePauseForTest = null
        TrackingSourceSettingsSyncService.guardedSettleHoldForTest = null
        IdentityGate.barrierMode = false
        resetSelection()
        TrackingSourceSettingsSyncService.remoteForTest = null
        TrackingSourceSettingsSyncService.sessionRpcForTest = null
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun openAs(account: AccountKey.Account, serial: Long) {
        openRuntimeOnly(account, serial)
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = account.userId, email = null, isAnonymous = false) }
        lane.session = LaneSession(bearer(account, serial), null)
    }

    /** The identity runtime alone moves to [account] (the auth state and the lane stay). */
    private fun openRuntimeOnly(account: AccountKey.Account, serial: Long) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = epoch),
        )
        IdentityRuntime.authSerial = { serial }
    }

    private fun bearer(account: AccountKey.Account, serial: Long) = "${account.userId}#$serial"

    private fun resetSelection() {
        TraktSettingsRepository.ensureLoaded()
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.TRAKT, LibrarySourceMode.LOCAL, 60)
        TraktSettingsRepository.clearLocalState()
        TraktSettingsRepository.ensureLoaded()
    }

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(60_000) { block() } } }

    private suspend fun afterDebounce() = delay(2_200)

    private suspend fun observing() {
        TrackingSourceSettingsSyncService.startObserving()
        delay(300)
    }

    private fun cap() = TrackingSettingsRepository.uiState.value.continueWatchingDaysCap

    private fun platformApply(cap: Int) = TraktSettingsRepository.applyFromRemoteSync(null, null, cap)

    private fun remoteJson(cap: Int) = buildJsonObject {
        put("watch_progress_source", WatchProgressSource.TRAKT.name)
        put("library_source_mode", LibrarySourceMode.LOCAL.name)
        put("continue_watching_days_cap", cap)
    }

    private fun pauseAt(point: String): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        TrackingSourceSettingsSyncService.gatePauseForTest = { at ->
            if (at == point && !paused.isCompleted) {
                paused.complete(Unit)
                release.await()
            }
        }
        return paused to release
    }

    private suspend fun settled() {
        remote.json = remoteJson(60)
        TrackingSourceSettingsSyncService.pullFromServer(slot)
        remote.calls.clear()
    }

    private val a1 get() = bearer(userA, 1)

    // ---- path (i)

    /** T1 (tracking source): A's response is held; A signs out and in again on the slot; nothing is applied. Break: apply without the section. */
    @Test
    fun t1_aPullResponseHeldAcrossASameSlotReSignInAppliesNothing() = real {
        remote.json = remoteJson(90)
        remote.responseReady = CompletableDeferred()
        remote.responseGate = CompletableDeferred()
        val pull = async { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        remote.responseReady!!.await()
        openAs(userA, serial = 2)
        remote.responseGate!!.complete(Unit)
        pull.await()
        assertEquals(60, cap(), "no setter ran")
        observing()
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "the new session's gate was not settled by the old pull")
    }

    /** `PullHeldSessionSwapTest` (tracking source). Break: apply under a stamp taken after the response. */
    @Test
    fun pullHeldSessionSwap_theRequestGoesOutWithTheNewSessionAndNothingApplies() = real {
        remote.json = remoteJson(90)
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        val pull = async { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        remote.pullEntered!!.await()
        openAs(userA, serial = 2) // the held request now goes out on the new session
        remote.pullGate!!.complete(Unit)
        pull.await()
        assertEquals(listOf("pull $slot"), remote.calls)
        assertEquals(60, cap(), "nothing applied")
        assertEquals(emptyList(), transport.sent)
    }

    /**
     * Review C2 r4, part C, finding 1: the pull's initial read (`ensureLoaded` and the local
     * selection) runs in a section on the pull's stamp; a stamp that no longer commits when the
     * read is due stops the pull before it reads or fetches. Break: the read outside the section.
     */
    @Test
    fun aPullWhoseStampIsStaleAtItsInitialReadReadsAndFetchesNothing() = real {
        remote.json = remoteJson(90)
        val (paused, release) = pauseAt("beforeInitialRead")
        val pull = async { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        paused.await()
        openAs(userA, serial = 2) // a new epoch on the same (account, slot)
        release.complete(Unit)
        pull.await()
        assertEquals(emptyList(), remote.calls, "refused before the request")
        assertEquals(60, cap(), "nothing applied")
    }

    /**
     * `TrackingRestoreHeldFailureTest`: the snapshot is taken under A; the pull is held; B signs in
     * on the same slot (and B's platform value is live); the pull fails, and the restore is refused:
     * B's selection is unchanged. Break: restore under a fresh stamp.
     */
    @Test
    fun trackingRestoreHeldFailure_aRestoreForAIsNeverAppliedToB() = real {
        val snapshot = TrackingSourceSettingsSyncService.snapshotSelectionBeforePlatformApply(slot)
        platformApply(45)
        remote.pullEntered = CompletableDeferred()
        remote.pullGate = CompletableDeferred()
        remote.pullFailures = 1
        val pull = async { runCatching { TrackingSourceSettingsSyncService.pullFromServer(slot) } }
        remote.pullEntered!!.await()
        openAs(userB, serial = 2)
        remote.pullGate!!.complete(Unit)
        assertFails { pull.await().getOrThrow() }
        TrackingSourceSettingsSyncService.restoreSelectionAfterFailedPull(snapshot)
        assertEquals(45, cap(), "refused: B's selection is unchanged")
    }

    /** Moves the runtime and the active slot to [target] for the same account (a profile switch). */
    private fun switchSlot(target: Int) {
        SettingsSyncTestHooks.activeSlotForTest = { target }
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(target).copy(scope = IdentityScope(userA, target), latestAccount = userA, epoch = epoch),
        )
    }

    /**
     * Review C2 r4, part C, finding 2: A's sync is descheduled before its snapshot; B becomes
     * active, snapshots, and its platform value goes live; A resumes and snapshots under B's stamp
     * (refused: its slot is not the stamp's, so it replaces nothing and restores nothing); B's
     * shared pull fails and B's restore restores B's own pre-sync selection.
     * Break: drop the slot check → A's snapshot restores its value over B's.
     */
    @Test
    fun aResumedSnapshotForAnotherSlotNeverReplacesOrRestoresOverTheActiveSlots() = real {
        val slotB = slot + 1
        switchSlot(slotB)
        val snapshotB = TrackingSourceSettingsSyncService.snapshotSelectionBeforePlatformApply(slotB)
        platformApply(45) // B's platform value is live
        val snapshotA = TrackingSourceSettingsSyncService.snapshotSelectionBeforePlatformApply(slot) // A resumes
        remote.pullFailures = 1
        assertFails { TrackingSourceSettingsSyncService.pullFromServer(slotB) }
        TrackingSourceSettingsSyncService.restoreSelectionAfterFailedPull(snapshotB)
        assertEquals(60, cap(), "B's own pre-sync selection is restored")
        platformApply(50)
        TrackingSourceSettingsSyncService.restoreSelectionAfterFailedPull(snapshotA)
        assertEquals(50, cap(), "A's refused snapshot restores nothing")
    }

    /**
     * Review C2 r4, part C, finding 2: the snapshot retains the selection it represents. Two
     * snapshots for the same identity (the second taken after the platform apply): restoring the
     * first restores the first's value, not what the second left in the singleton.
     * Break: restore from the singleton.
     */
    @Test
    fun aRestoreRestoresTheSelectionItsOwnSnapshotRetained() = real {
        val first = TrackingSourceSettingsSyncService.snapshotSelectionBeforePlatformApply(slot)
        platformApply(45)
        TrackingSourceSettingsSyncService.snapshotSelectionBeforePlatformApply(slot) // a later sync's snapshot (45)
        TrackingSourceSettingsSyncService.restoreSelectionAfterFailedPull(first)
        assertEquals(60, cap(), "the first snapshot's own selection")
        platformApply(50)
        TrackingSourceSettingsSyncService.restoreSelectionAfterFailedPull(first)
        assertEquals(50, cap(), "restored at most once")
    }

    // ---- path (ii)

    /** T2 (tracking source): the observer's export is held before its capture; a new session arrives; nothing is sent with it. Break: capture the live session at send. */
    @Test
    fun t2_anExportHeldBeforeItsCaptureIsNeverSentWithTheNewSession() = real {
        settled()
        observing()
        val (paused, release) = pauseAt("beforeCapture")
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        paused.await()
        openAs(userA, serial = 2)
        release.complete(Unit)
        delay(500)
        assertEquals(emptyList(), transport.sent)
    }

    /**
     * The owed `failedPush` for A cannot run while the stamp names another identity (the runtime
     * moved on while the auth state still reads A): nothing is sent and it stays owed; once A is
     * back, the next emission sends it with A's session. Break: send without matching the stamp.
     */
    @Test
    fun anOwedPushThatCannotRunForItsIdentityStaysOwedAndIsSentWhenItIsBack() = real {
        settled()
        observing()
        transport.failures = 1
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce() // fails: owed to A
        openRuntimeOnly(userB, serial = 2)
        platformApply(45) // an emission while the stamp names B
        afterDebounce()
        assertEquals(listOf("push p$slot $a1 cap=30 failed"), transport.sent, "never sent while the stamp names B")
        openAs(userA, serial = 3)
        platformApply(50) // the next emission under A
        afterDebounce()
        assertEquals(listOf("push p$slot $a1 cap=30 failed", "push p$slot ${bearer(userA, 3)} cap=30"), transport.sent)
        assertEquals(30, cap(), "the owed selection is restored locally")
    }

    /**
     * A's edit fails (owed as `failedPush`); A's next pull retries it and the retry is held in the
     * transport; the profile is switched away; the retry is delivered (its result section refused).
     */
    private suspend fun CoroutineScope.anOwedRetryDeliveredWhileSwitchedAway(duringHold: suspend () -> Unit = {}) {
        settled()
        observing()
        transport.failures = 1
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce() // fails: owed to A
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        transport.holdEntered = entered
        transport.holdNext = hold
        remote.json = remoteJson(60)
        val pull = async { TrackingSourceSettingsSyncService.pullFromServer(slot) } // the owed edit wins and is retried
        entered.await() // the retry is in flight
        duringHold()
        switchSlot(slot + 1) // switched away
        hold.complete(Unit) // delivered; its result section is refused
        pull.await()
    }

    /**
     * Review C2 r4, part C, finding 3: the delivered retry settles its debt outside the refused
     * result section, as the base did after a success: on the return, the pull resends nothing and
     * the edit count is reconciled. Break: tie the delivered bookkeeping to the result section.
     */
    @Test
    fun aRetryDeliveredWhileSwitchedAwayIsNotResentOnTheReturn() = real {
        anOwedRetryDeliveredWhileSwitchedAway()
        switchSlot(slot) // back to A
        remote.json = remoteJson(30) // the server holds the delivered value
        TrackingSourceSettingsSyncService.pullFromServer(slot)
        afterDebounce()
        assertEquals(listOf("push p$slot $a1 cap=30 failed", "push p$slot $a1 cap=30"), transport.sent, "nothing resent")
        assertEquals(30, cap())
    }

    /**
     * Review C2 r4, part C, finding 3: an edit made after the held send started is a newer debt the
     * delivered send never settles: on the return, the pull pushes it. Break: let the completion
     * reconcile the live edit count (erasing the newer debt).
     */
    @Test
    fun anEditMadeAfterTheHeldSendStartedStaysOwed() = real {
        anOwedRetryDeliveredWhileSwitchedAway(duringHold = { TrackingSettingsRepository.setContinueWatchingDaysCap(40) })
        switchSlot(slot) // back to A
        remote.json = remoteJson(30)
        TrackingSourceSettingsSyncService.pullFromServer(slot)
        assertEquals(
            listOf("push p$slot $a1 cap=30 failed", "push p$slot $a1 cap=30", "push p$slot $a1 cap=40"),
            transport.sent,
            "the newer edit is pushed on the return",
        )
        assertEquals(40, cap())
    }

    /**
     * Review C2 r5, part C, finding 2 (the reviewer's schedule): A's owed retry is held in flight;
     * switch to profile B and start B's seed push, held too; A's retry is delivered and its result
     * section refused, and its guarded delivered path is held at the test hook (just before its
     * compare-and-clear); B's seed then fails and its committed failure section records B's debt;
     * A's guarded path resumes → B's debt survives, and B's next pull retries it.
     *
     * How it bites: the hook sits between the guarded path's compare and its clear in the broken
     * shape (compare `failedPush === settled` while A's debt is still there, hold, then clear),
     * so B's debt recorded during the hold is erased. In the fixed shape the compare and the clear
     * are one step under the state lock and the hook runs before that step, so the compare sees
     * B's debt and leaves it. Break: compare, hook, clear as two unlocked steps → B's next pull
     * sends nothing and the assertion fails.
     */
    @Test
    fun aGuardedSettleNeverErasesADebtAnotherProfileRecordsDuringIt() = real {
        settled()
        observing()
        transport.failures = 1
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce() // fails: owed to A
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        transport.holdEntered = entered
        transport.holdNext = hold
        remote.json = remoteJson(60)
        val home = slot
        val profileB = home + 1
        val aPull = async { TrackingSourceSettingsSyncService.pullFromServer(home) } // the owed edit is retried
        entered.await() // A's retry is in flight
        switchSlot(profileB)
        // B's seed push, held in flight.
        val bEntered = CompletableDeferred<Unit>()
        val bGate = CompletableDeferred<Unit>()
        transport.holdProfileEntered = bEntered
        transport.holdProfileGate = bGate
        transport.holdProfile = "$profileB"
        remote.json = null
        val bSeed = async { runCatching { TrackingSourceSettingsSyncService.pullFromServer(profileB) } }
        bEntered.await()
        // A's guarded delivered path, held before its compare-and-clear.
        val atHook = CompletableDeferred<Unit>()
        val releaseHook = CompletableDeferred<Unit>()
        TrackingSourceSettingsSyncService.guardedSettleHoldForTest = {
            if (!atHook.isCompleted) {
                atHook.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseHook.await() }
            }
        }
        hold.complete(Unit) // A delivered; its result section is refused
        atHook.await()
        transport.failures = 1
        bGate.complete(Unit) // B's seed fails: its failure section records B's debt
        assertTrue(bSeed.await().isFailure, "B's seed failed")
        releaseHook.complete(Unit)
        aPull.await()
        TrackingSourceSettingsSyncService.guardedSettleHoldForTest = null
        remote.json = remoteJson(60)
        TrackingSourceSettingsSyncService.pullFromServer(profileB) // B's owed seed is retried
        assertEquals(
            listOf("push p$home $a1 cap=30 failed", "push p$home $a1 cap=30", "push p$profileB $a1 cap=30 failed", "push p$profileB $a1 cap=30"),
            transport.sent,
            "B's debt survived A's guarded settle and B's next pull retried it",
        )
    }

    /** A refused capture (expired session) is a failed send: owed, and the next pull sends it (today's handling). */
    @Test
    fun aRefusedCaptureIsAFailedSendAndTheNextPullSendsIt() = real {
        settled()
        observing()
        lane.session = LaneSession(a1, expiresAtEpochMs = 1)
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce()
        assertEquals(emptyList(), transport.sent, "refused: expired")
        lane.session = LaneSession(a1, null)
        platformApply(45)
        remote.json = remoteJson(90)
        TrackingSourceSettingsSyncService.pullFromServer(slot) // the owed selection wins and is sent
        assertEquals(30, cap())
        assertEquals(listOf("push p$slot $a1 cap=30"), transport.sent)
    }
}
