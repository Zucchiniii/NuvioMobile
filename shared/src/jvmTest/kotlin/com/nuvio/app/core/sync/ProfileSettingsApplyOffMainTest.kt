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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * W4 review C2 r4, part B, finding 3 (spec 10.6): on tvOS (`barrierMode`) a settings pull's apply
 * section never runs on the main thread, whatever dispatcher the pull was called on: the apply
 * holds the commit lock and reaches code whose `Main.immediate` launch would otherwise run inline
 * inside it. The main dispatcher here is a single thread named [MAIN]; the section's thread is read
 * at its entry (`ProfileSettingsSync.applyEnteredForTest`). Base mode is unchanged: the section runs
 * on the caller.
 *
 * Deliberate break: `commitSettingsApplyOffMain` without its dispatch → the barrier-mode section
 * runs on [MAIN].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileSettingsApplyOffMainTest {

    private class Remote : ProfileSettingsSync.Remote {
        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? =
            if (platform == SyncPlatformProvider.platform) blob(comments = false) else null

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
    private val applies: MutableList<String> = Collections.synchronizedList(mutableListOf())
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
        ProfileSettingsSync.applyEnteredForTest = { site -> applies += "$site on ${threadName()}" }
        main = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, MAIN) }.asCoroutineDispatcher()
        Dispatchers.setMain(main)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        main.close()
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

    /** A pull called on the main dispatcher; the apply sections it entered, with their threads. */
    private fun pullOnMain(): List<String> = runBlocking {
        withTimeout(30_000) {
            withContext(Dispatchers.Main) {
                assertEquals(MAIN, threadName(), "the pull is called on the main dispatcher")
                assertTrue(ProfileSettingsSync.pull(slot), "the remote blob applies")
            }
        }
        assertFalse(TraktCommentsSettings.enabled.value, "applied")
        applies.toList()
    }

    @Test
    fun barrierMode_aPullCalledOnMainAppliesOffTheMainThread() {
        val entered = pullOnMain()
        assertEquals(1, entered.size, "one apply section: $entered")
        assertTrue(entered.single().startsWith("settingsPullApply on "), entered.toString())
        assertFalse(entered.single().endsWith(" on $MAIN"), "the apply section ran off the main thread: $entered")
    }

    @Test
    fun baseMode_theApplyRunsOnTheCallerAsBefore() {
        IdentityGate.barrierMode = false
        assertEquals(listOf("settingsPullApply on $MAIN"), pullOnMain())
    }
}
