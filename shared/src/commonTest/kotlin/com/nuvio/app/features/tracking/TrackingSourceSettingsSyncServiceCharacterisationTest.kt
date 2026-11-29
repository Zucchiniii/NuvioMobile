package com.nuvio.app.features.tracking

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.sync.SettingsSyncTestHooks
import com.nuvio.app.core.sync.settingsSyncActiveSlot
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4a): `TrackingSourceSettingsSyncService` as it behaves
 * for one identity, recorded at the seam (what was pulled and pushed, in order, with which payload)
 * and on the tracking settings store. Recorded on the seam commit and run unchanged after every
 * later W4 commit; a difference is a P1 against the later tip. No account or profile change here.
 *
 * Every case edits the continue-watching days cap (a counted user edit through
 * `setContinueWatchingDaysCap`); `applyFromRemoteSync` stands in for the ProfileSettings step's
 * platform-blob apply, which moves the selection without counting as an edit. The local selection
 * starts at cap 60, Trakt progress, local library.
 */
class TrackingSourceSettingsSyncServiceCharacterisationTest {

    private class FakeRemote : TrackingSourceSettingsSyncService.Remote {
        val calls = mutableListOf<String>()
        var json: JsonObject? = null
        var pullFailures = 0
        var pushFailures = 0
        var pullGate: CompletableDeferred<Unit>? = null
        var pullEntered: CompletableDeferred<Unit>? = null

        override suspend fun pullSettingsJson(profileId: Int): JsonObject? {
            pullEntered?.complete(Unit)
            pullGate?.await()
            if (pullFailures > 0) {
                pullFailures--
                calls += "pull $profileId failed"
                error("scripted pull failure")
            }
            calls += "pull $profileId"
            return json
        }

        override suspend fun push(parameters: JsonObject) {
            val json = parameters["p_settings_json"]!!.jsonObject
            fun value(key: String) = json[key]?.jsonPrimitive?.content ?: "-"
            val line = "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} cap=${value("continue_watching_days_cap")} " +
                "source=${value("watch_progress_source")} library=${value("library_source_mode")} foreign=${value("foreign")}"
            if (pushFailures > 0) {
                pushFailures--
                calls += "$line failed"
                error("scripted push failure")
            }
            calls += line
        }
    }

    private val remote = FakeRemote()
    private val slot get() = settingsSyncActiveSlot()

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false) }
        SettingsSyncTestHooks.activeSlotForTest = null
        TrackingSourceSettingsSyncService.clearAccountState()
        TrackingSourceSettingsSyncService.remoteForTest = remote
        resetSelection()
    }

    @AfterTest
    fun tearDown() {
        TrackingSourceSettingsSyncService.clearAccountState()
        resetSelection()
        TrackingSourceSettingsSyncService.remoteForTest = null
        SettingsSyncTestHooks.resetForTest()
    }

    /** Cap 60, Trakt, local library, persisted; no user edit recorded. */
    private fun resetSelection() {
        TraktSettingsRepository.ensureLoaded()
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.TRAKT, LibrarySourceMode.LOCAL, 60)
        TraktSettingsRepository.clearLocalState() // drops the edit counts; reloads the persisted values
        TraktSettingsRepository.ensureLoaded()
    }

    // The two ordered-sync callbacks as `runOrderedProfileSync` calls them today.
    private var held: StampedSelectionSnapshot? = null
    private fun snapshotBeforePlatformApply() { held = TrackingSourceSettingsSyncService.snapshotSelectionBeforePlatformApply(slot) }
    private fun restoreAfterFailedPull() = TrackingSourceSettingsSyncService.restoreSelectionAfterFailedPull(held)

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(30_000) { block() } } }

    /** Longer than the observer's 1.5 s debounce plus the push. */
    private suspend fun afterDebounce() = delay(2_200)

    private suspend fun observing() {
        TrackingSourceSettingsSyncService.startObserving()
        delay(300) // the first emission is dropped; edits come after it
    }

    private fun cap() = TrackingSettingsRepository.uiState.value.continueWatchingDaysCap

    /** A platform-blob apply: moves the selection, not counted as a user edit. */
    private fun platformApply(cap: Int) = TraktSettingsRepository.applyFromRemoteSync(null, null, cap)

    private fun remoteJson(cap: Int? = null, full: Boolean = true, foreign: String? = null) = buildJsonObject {
        if (full) {
            put("watch_progress_source", WatchProgressSource.TRAKT.name)
            put("library_source_mode", LibrarySourceMode.LOCAL.name)
        }
        cap?.let { put("continue_watching_days_cap", it) }
        foreign?.let { put("foreign", it) }
    }

    private fun pushLine(cap: Int, foreign: String = "-") = "push p$slot cap=$cap source=TRAKT library=LOCAL foreign=$foreign"

    @Test
    fun anEmptyRemoteIsSeededAndTheObserverPushesOnlyAfterTheInitialPull() = real {
        observing()
        TrackingSettingsRepository.setContinueWatchingDaysCap(90)
        afterDebounce() // before the initial pull: skipped
        TrackingSourceSettingsSyncService.pullFromServer(slot) // nothing remote: seeded from local
        afterDebounce()
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce()
        assertEquals(listOf("pull $slot", pushLine(90), pushLine(30)), remote.calls)
    }

    @Test
    fun theObserverPushesTheEditAsMadeOverALaterPlatformApply() = real {
        TrackingSourceSettingsSyncService.pullFromServer(slot) // seeds cap 60
        observing()
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        delay(300)
        platformApply(45) // the latest emission is 45, but the edit is what is owed
        afterDebounce()
        assertEquals(listOf("pull $slot", pushLine(60), pushLine(30)), remote.calls)
        assertEquals(30, cap(), "the edit is restored locally")
    }

    @Test
    fun aRemoteSelectionAppliesSilentlyAndAnEditBackToTheCachedValueIsNotPushed() = real {
        observing()
        remote.json = remoteJson(cap = 90, foreign = "x")
        TrackingSourceSettingsSyncService.pullFromServer(slot)
        assertEquals(90, cap())
        afterDebounce() // the apply's echo carries no user edit: no push
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        delay(300)
        TrackingSettingsRepository.setContinueWatchingDaysCap(90)
        afterDebounce() // the edit equals what the server holds: reconciled, not pushed
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        afterDebounce()
        assertEquals(listOf("pull $slot", pushLine(30, foreign = "x")), remote.calls, "merged over the cached remote blob")
    }

    @Test
    fun anUnreconciledEditWinsOverTheRemoteAndIsPushedAsMade() = real {
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        platformApply(45)
        remote.json = remoteJson(cap = 90)
        TrackingSourceSettingsSyncService.pullFromServer(slot)
        assertEquals(30, cap(), "the edit is reapplied over the platform value")
        TrackingSourceSettingsSyncService.pullFromServer(slot) // reconciled: the remote applies now
        assertEquals(90, cap())
        assertEquals(listOf("pull $slot", pushLine(30), "pull $slot"), remote.calls)
    }

    @Test
    fun anEditLandingDuringTheFetchAlsoWins() = real {
        remote.json = remoteJson(cap = 90)
        remote.pullGate = CompletableDeferred()
        remote.pullEntered = CompletableDeferred()
        val pull = async { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        remote.pullEntered!!.await()
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        remote.pullGate!!.complete(Unit)
        pull.await()
        assertEquals(30, cap())
        assertEquals(listOf("pull $slot", pushLine(30)), remote.calls)
    }

    @Test
    fun aFailedPushIsOwedAndTheNextPullSendsIt() = real {
        remote.pushFailures = 1
        assertFails { TrackingSourceSettingsSyncService.pullFromServer(slot) } // the seed push fails
        platformApply(45)
        remote.json = remoteJson(cap = 90)
        TrackingSourceSettingsSyncService.pullFromServer(slot) // the owed selection wins and is sent
        assertEquals(60, cap())
        assertEquals(listOf("pull $slot", "${pushLine(60)} failed", "pull $slot", pushLine(60)), remote.calls)
    }

    @Test
    fun aFailedPullRestoresThePreSyncSelectionUnlessAnEditCameSince() = real {
        snapshotBeforePlatformApply()
        platformApply(45)
        remote.pullFailures = 1
        assertFails { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        restoreAfterFailedPull()
        assertEquals(60, cap(), "restored")

        snapshotBeforePlatformApply()
        platformApply(45)
        TrackingSettingsRepository.setContinueWatchingDaysCap(30)
        remote.pullFailures = 1
        assertFails { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        restoreAfterFailedPull()
        assertEquals(30, cap(), "a user edit since the snapshot is never restored over")
        assertEquals(listOf("pull $slot failed", "pull $slot failed"), remote.calls)
    }

    @Test
    fun theDecodeKeepsAbsentLocalValuesAndAMalformedBlobFailsTheStep() = real {
        remote.json = buildJsonObject { put("library_source_mode", LibrarySourceMode.LOCAL.name) }
        TrackingSourceSettingsSyncService.pullFromServer(slot)
        assertEquals(60, cap(), "absent cap: local kept")
        remote.json = buildJsonObject { put("continue_watching_days_cap", "not-a-number") }
        assertFails { TrackingSourceSettingsSyncService.pullFromServer(slot) }
        assertEquals(listOf("pull $slot", "pull $slot"), remote.calls)
    }
}
