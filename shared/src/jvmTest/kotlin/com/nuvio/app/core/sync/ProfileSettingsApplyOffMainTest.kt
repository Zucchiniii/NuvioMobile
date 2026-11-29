package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktCommentsStorage
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * W4 spec 10.6, review C2 r5, part B, finding 1: on tvOS (`barrierMode`) a settings pull's apply
 * section runs IN PLACE on the caller, with no dispatch and no suspension between the response and
 * the apply, as the base did; calling a pull on the main dispatcher is a programming error that the
 * debug check reports (`SettingsApplyThreadCheck`, enabled here as in a debug build). The main
 * dispatcher is a single thread named [MAIN]; the section's thread is read at its entry
 * (`ProfileSettingsSync.applyEnteredForTest`).
 *  (a) a pull on main trips the check and still applies in place, on main;
 *  (b) the reviewer's ordering: a user edit queued on main after the response does not run before
 *      the apply, so the apply never overwrites it (the hook drains main before the apply proceeds
 *      whenever the apply is NOT on main, so a dispatched apply lets the edit run first);
 *  (c) a pull on `Dispatchers.Default` applies in place and trips nothing.
 * Base mode is unchanged: on the caller, no check.
 *
 * Deliberate break: restore the `withContext(NonCancellable + Dispatchers.Default)` dispatch in
 * `commitSettingsApplyInPlace` → (b) fails (the edit runs first and is overwritten).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileSettingsApplyOffMainTest {

    private inner class Remote : ProfileSettingsSync.Remote {
        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            if (platform != SyncPlatformProvider.platform) return null
            queueEditOnMain?.let { edit ->
                queueEditOnMain = null
                CoroutineScope(Dispatchers.Main).launch { edit() }
            }
            return blob(comments = false)
        }

        override suspend fun push(parameters: JsonObject) = Unit

        private fun blob(comments: Boolean) = buildJsonObject {
            put("version", 4)
            put("features", buildJsonObject {
                put("trakt_comments_settings", buildJsonObject { put("comments_enabled", encodeSyncBoolean(comments)) })
            })
        }
    }

    private companion object {
        const val MAIN = "fake-main"

        /** The current thread's name without the coroutine debug suffix (" @coroutine#n"). */
        fun threadName(): String = Thread.currentThread().name.substringBefore(" @")
    }

    private val user = AccountKey.Account("user-a")
    private var slot = 1
    private var savedLegacyPlatforms: List<String> = emptyList()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val reported: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Queued on the main dispatcher when the response arrives (the reviewer's user edit). */
    @Volatile
    private var queueEditOnMain: (() -> Unit)? = null
    private lateinit var main: ExecutorCoroutineDispatcher

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.activeSlotForTest = null
        slot = settingsSyncActiveSlot()
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(user, slot), latestAccount = user, epoch = IdentityEpoch(5).next()),
        )
        IdentityRuntime.authSerial = { 1 }
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = user.userId, email = null, isAnonymous = false) }
        ProfileSettingsSync.clearAccountState()
        ProfileSettingsSync.remoteForTest = Remote()
        savedLegacyPlatforms = SyncPlatformProvider.legacySettingsPlatforms
        SyncPlatformProvider.legacySettingsPlatforms = emptyList()
        resetStores()
        main = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, MAIN) }.asCoroutineDispatcher()
        ProfileSettingsSync.applyEnteredForTest = { site ->
            // Off main, let main run what is queued on it before the apply proceeds (a dispatched
            // apply gives a queued edit exactly this chance). On main nothing queued can run here.
            if (threadName() != MAIN) runBlocking { withContext(main) {} }
            events += "$site on ${threadName()}"
        }
        SettingsApplyThreadCheck.enabled = true
        SettingsApplyThreadCheck.reportedForTest = { site -> reported += site }
        Dispatchers.setMain(main)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        main.close()
        SettingsApplyThreadCheck.enabled = false
        SettingsApplyThreadCheck.reportedForTest = null
        ProfileSettingsSync.applyEnteredForTest = null
        ProfileSettingsSync.clearAccountState()
        IdentityGate.barrierMode = false
        resetStores()
        ProfileSettingsSync.remoteForTest = null
        SyncPlatformProvider.legacySettingsPlatforms = savedLegacyPlatforms
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun resetStores() {
        TraktCommentsStorage.replaceFromSyncPayload(JsonObject(emptyMap()))
        TraktCommentsSettings.onProfileChanged()
    }

    /** A pull called on [dispatcher]; then main is drained, so a queued edit has run. */
    private fun pullOn(dispatcher: CoroutineDispatcher, expectedThread: (String) -> Boolean): List<String> = runBlocking {
        withTimeout(30_000) {
            withContext(dispatcher) {
                assertTrue(expectedThread(threadName()), "the pull's caller thread: ${threadName()}")
                assertTrue(ProfileSettingsSync.pull(slot), "the remote blob applies")
            }
            withContext(main) {}
        }
        events.toList()
    }

    private fun pullOnMain() = pullOn(Dispatchers.Main) { it == MAIN }

    @Test
    fun barrierMode_aPullCalledOnMainTripsTheDebugCheckAndStillAppliesInPlace() {
        val entered = pullOnMain()
        assertFalse(TraktCommentsSettings.enabled.value, "applied")
        assertEquals(listOf("settingsPullApply on $MAIN"), entered, "one apply section, in place on the caller")
        assertEquals(listOf("settingsPullApply"), reported.toList(), "the debug check reported the site")
    }

    @Test
    fun barrierMode_aUserEditQueuedOnMainAfterTheResponseRunsAfterTheApplyAndSurvives() {
        queueEditOnMain = {
            events += "edit on ${threadName()}"
            TraktCommentsSettings.setEnabled(true)
        }
        val order = pullOnMain()
        assertEquals(listOf("settingsPullApply on $MAIN", "edit on $MAIN"), order, "the apply ran before the queued edit")
        assertTrue(TraktCommentsSettings.enabled.value, "the user's edit is kept, not overwritten by the remote value")
    }

    @Test
    fun barrierMode_aPullOnDefaultAppliesInPlaceAndTripsNothing() {
        val entered = pullOn(Dispatchers.Default) { it != MAIN }
        assertFalse(TraktCommentsSettings.enabled.value, "applied")
        assertEquals(1, entered.size, "one apply section: $entered")
        assertFalse(entered.single().endsWith(" on $MAIN"), entered.toString())
        assertEquals(emptyList(), reported.toList(), "nothing reported")
    }

    @Test
    fun baseMode_theApplyRunsOnTheCallerAsBefore() {
        IdentityGate.barrierMode = false
        assertEquals(listOf("settingsPullApply on $MAIN"), pullOnMain())
        assertEquals(emptyList(), reported.toList(), "base mode has no check")
    }
}
