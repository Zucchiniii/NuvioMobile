package com.nuvio.app.features.home

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.CustomPosterUrlStorage
import com.nuvio.app.core.sync.ProfileSettingsSync
import com.nuvio.app.core.sync.SettingsSyncTestHooks
import com.nuvio.app.core.sync.SyncPlatformProvider
import com.nuvio.app.core.sync.settingsSyncActiveSlot
import java.lang.management.ManagementFactory
import java.lang.management.ThreadInfo
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.6, r5-10): the nested pair on a first load. A settings
 * apply on tvOS (`barrierMode`) that changes the custom posters reapplies Home inside its section;
 * `HomeRepository.applyCurrentSettings` takes `heroSelectionLock` and, on a never-loaded home
 * catalog, reaches `HomeCatalogSettingsRepository.ensureLoaded` and `preferencesMutationLock`. So
 * the order is commit → `heroSelectionLock` → `preferencesMutationLock`, and the home catalog's own
 * apply takes commit → `preferencesMutationLock` and releases it before Home is reapplied.
 *
 * The lock-order recorder is the JVM's own: the test holds one of the two locks (both are JVM
 * monitors, read by reflection) and reads, with `ThreadMXBean`, which monitors the worker holds at
 * the moment it blocks on it. No production hook.
 */
class HomeFirstLoadLockOrderTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val rpdbPattern = "https://api.ratingposterdb.com/KEY/imdb/poster-default/{imdb_id}.jpg"
    private var slot = 1
    private var savedLegacyPlatforms: List<String> = emptyList()

    private val heroSelectionLock: Any = HomeRepository::class.java.getDeclaredField("heroSelectionLock")
        .apply { isAccessible = true }.get(null)
    private val preferencesMutationLock: Any = HomeCatalogSettingsRepository::class.java.getDeclaredField("preferencesMutationLock")
        .apply { isAccessible = true }.get(null)

    private class SettingsRemote(private val blob: JsonObject) : ProfileSettingsSync.Remote {
        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? =
            if (platform == SyncPlatformProvider.platform) blob else null
        override suspend fun push(parameters: JsonObject) = Unit
    }

    private class HomeRemote(private val blob: JsonObject) : HomeCatalogSettingsSyncService.Remote {
        override suspend fun pullBlob(profileId: Int) = SupabaseHomeCatalogSettingsBlob(profileId = profileId, settingsJson = blob)
        override suspend fun push(parameters: JsonObject) = Unit
    }

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.activeSlotForTest = null
        slot = settingsSyncActiveSlot()
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        val account = AccountKey.Account("user-a")
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = IdentityEpoch(5)),
        )
        IdentityRuntime.authSerial = { 1 }
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = account.userId, email = null, isAnonymous = false) }
        savedLegacyPlatforms = SyncPlatformProvider.legacySettingsPlatforms
        SyncPlatformProvider.legacySettingsPlatforms = emptyList()
        ProfileSettingsSync.clearAccountState()
        HomeCatalogSettingsSyncService.clearAccountState()
        resetPosters()
        neverLoadedHomeCatalogWithAStoredPayload()
    }

    @AfterTest
    fun tearDown() {
        ProfileSettingsSync.clearAccountState()
        HomeCatalogSettingsSyncService.clearAccountState()
        ProfileSettingsSync.remoteForTest = null
        HomeCatalogSettingsSyncService.remoteForTest = null
        IdentityGate.barrierMode = false
        resetPosters()
        HomeCatalogSettingsStorage.savePayload("")
        HomeCatalogSettingsRepository.onProfileChanged()
        SyncPlatformProvider.legacySettingsPlatforms = savedLegacyPlatforms
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun resetPosters() {
        CustomPosterUrlStorage.savePattern(null)
        CustomPosterUrlStorage.saveEnabledScreens(null)
        CustomPosterUrlRepository.clearLocalState()
    }

    /** A persisted home-catalog payload, and the repository reset so its next read is a first load. */
    private fun neverLoadedHomeCatalogWithAStoredPayload() {
        HomeCatalogSettingsStorage.savePayload("")
        HomeCatalogSettingsRepository.onProfileChanged()
        HomeCatalogSettingsRepository.setHideCatalogUnderline(true) // loads, then persists a payload
        HomeCatalogSettingsSyncService.clearAccountState() // the gated edit's debt is not under test
        HomeCatalogSettingsRepository.onProfileChanged() // never loaded again; the payload stays stored
        assertTrue(HomeCatalogSettingsStorage.loadPayload().orEmpty().isNotBlank(), "a stored payload")
    }

    private fun identity(lock: Any) = System.identityHashCode(lock)

    /**
     * The thread info, at the moment it blocks on [lock], of the thread running the worker's pull,
     * or null if none does while the worker runs. Every live thread but this one is read (only the
     * worker's pull can block on the lock this test holds). Added in review C2 r4 when the apply ran
     * on `Dispatchers.Default`; since r5 (part B, finding 1) it runs in place on the worker's own
     * thread, so the scan is broader than needed but still exact.
     */
    private fun blockedOn(worker: Thread, lock: Any, timeoutMs: Long = 30_000): ThreadInfo? {
        val bean = ManagementFactory.getThreadMXBean()
        val self = Thread.currentThread().threadId()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && worker.isAlive) {
            val info = bean.dumpAllThreads(true, false).firstOrNull {
                it.threadId != self && it.threadState == Thread.State.BLOCKED && it.lockInfo?.identityHashCode == identity(lock)
            }
            if (info != null) return info
            Thread.sleep(2)
        }
        return null
    }

    private fun ThreadInfo.holds(lock: Any) = lockedMonitors.any { it.identityHashCode == identity(lock) }

    /** On a first load the settings apply's Home reapply takes `heroSelectionLock`, then `preferencesMutationLock`, inside the commit section. */
    @Test
    fun aSettingsApplyOnAFirstLoadTakesHeroSelectionThenPreferences() {
        val blob = json.parseToJsonElement(
            """{"version":4,"features":{"custom_poster_url_pattern":"$rpdbPattern","custom_poster_enabled_screens":"home,search"}}""",
        ).jsonObject
        ProfileSettingsSync.remoteForTest = SettingsRemote(blob)
        var info: ThreadInfo? = null
        var failure: Throwable? = null
        lateinit var worker: Thread
        synchronized(preferencesMutationLock) {
            worker = thread(name = "settings-apply") {
                runCatching { runBlocking { ProfileSettingsSync.pull(slot) } }.onFailure { failure = it }
            }
            info = blockedOn(worker, preferencesMutationLock)
        }
        worker.join(30_000)
        failure?.let { throw it }
        val blocked = assertNotNull(info, "the apply reached preferencesMutationLock on the first load")
        assertTrue(blocked.holds(IdentityLocks.commit), "inside the commit section")
        assertTrue(blocked.holds(heroSelectionLock), "under heroSelectionLock: commit → hero → preferences")
    }

    /**
     * The other way round never happens: with `heroSelectionLock` held by the test, the home
     * catalog's apply (commit → `preferencesMutationLock`, released, then the Home reapply) blocks
     * on `heroSelectionLock` holding commit but NOT `preferencesMutationLock`.
     * Break: take `heroSelectionLock` inside a `preferencesMutationLock` body.
     */
    @Test
    fun noPathTakesHeroSelectionWhileHoldingPreferences() {
        val blob = json.parseToJsonElement(
            """{"hide_discover":true,"items":[{"addon_id":"a","type":"movie","catalog_id":"one","enabled":true,"order":0,"key":"a:movie:one"}]}""",
        ).jsonObject
        HomeCatalogSettingsSyncService.remoteForTest = HomeRemote(blob)
        var info: ThreadInfo? = null
        var failure: Throwable? = null
        lateinit var worker: Thread
        synchronized(heroSelectionLock) {
            worker = thread(name = "home-catalog-apply") {
                runCatching { runBlocking { HomeCatalogSettingsSyncService.pullFromServer(slot) } }.onFailure { failure = it }
            }
            info = blockedOn(worker, heroSelectionLock)
        }
        worker.join(30_000)
        failure?.let { throw it }
        val blocked = assertNotNull(info, "the home catalog apply reapplied Home")
        assertTrue(blocked.holds(IdentityLocks.commit), "inside the commit section")
        assertFalse(blocked.holds(preferencesMutationLock), "preferencesMutationLock is released before heroSelectionLock")
    }
}
