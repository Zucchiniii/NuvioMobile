package com.nuvio.app.core.sync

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
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.core.storage.JvmSharedPreferences
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktCommentsStorage
import java.lang.management.ManagementFactory
import java.lang.management.ThreadInfo
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * W4 review C2 r4, part B, finding 4 (docs/batch-scope-identity-spec.md, 10.4 path (i)): the
 * settings pull's repository load and comparison export can be a first load: it reads the slot's
 * stored values AND installs them in the repositories' shared state. On tvOS (`barrierMode`) both
 * run in a section on the pull's stamp, so a profile switch can never land between the read and the
 * install, and a pull whose stamp no longer commits reads nothing. Same model as
 * `HomeCatalogFirstLoadAcrossSwitchTest`: the repository is the Trakt comments toggle; the "read
 * started, not installed" point is held with the storage's own monitor (the test holds it, so the
 * pull blocks inside `loadEnabled` with slot A's key chosen), and the worker's monitors are read
 * with `ThreadMXBean`.
 *
 * Deliberate break: the load before the mutex and the export outside a section → the first test
 * sees the read hold no commit lock, and the second sees the refused pull read.
 */
class ProfileSettingsFirstLoadAcrossSwitchTest {

    private class Remote : ProfileSettingsSync.Remote {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            calls += "pull $profileId"
            return null
        }
        override suspend fun push(parameters: JsonObject) {
            calls += "library push"
        }
    }

    private class Lane(@Volatile var session: LaneSession?) : SessionLane {
        override suspend fun <T> run(block: (LaneSession?) -> T): T = block(session)
    }

    /** Records each settings push: profile and the comments toggle it carried. */
    private class Transport : PushTransport {
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val parameters = Json.parseToJsonElement(body).jsonObject
            val features = parameters["p_settings_json"]!!.jsonObject["features"]!!.jsonObject
            val comments = features["trakt_comments_settings"]?.jsonObject?.decodeSyncBoolean("comments_enabled")
            sent += "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} comments=${comments ?: "-"}"
            return RawHttpResponse(204, "", url, "", emptyMap())
        }
    }

    private val slotA = 1
    private val slotB = 2
    @Volatile private var active = slotA
    private var epoch = IdentityEpoch(5)
    private val user = AccountKey.Account("user-a")
    private val remote = Remote()
    private val transport = Transport()
    private var savedLegacyPlatforms: List<String> = emptyList()
    private lateinit var savedProvider: ActiveProfileIdProvider

    private val storageLock: Any = run {
        val field = TraktCommentsStorage::class.java.getDeclaredField("preferences").apply { isAccessible = true }
        val preferences = assertNotNull(field.get(TraktCommentsStorage) as JvmSharedPreferences?, "the JVM storage")
        JvmSharedPreferences::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(preferences)
    }
    private val commitLock: Any = IdentityLocks.commit
    private val hasLoaded = TraktCommentsSettings::class.java.getDeclaredField("hasLoaded").apply { isAccessible = true }

    @BeforeTest
    fun setUp() {
        savedProvider = ActiveProfileProvider.provider
        ActiveProfileProvider.provider = ActiveProfileIdProvider { active }
        SettingsSyncTestHooks.activeSlotForTest = { active }
        resetIdentityForTest(slot = slotA, serial = 1)
        IdentityGate.barrierMode = true
        openSlot(slotA)
        IdentityRuntime.authSerial = { 1 }
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = user.userId, email = null, isAnonymous = false) }
        ProfileSettingsSync.clearAccountState()
        ProfileSettingsSync.remoteForTest = remote
        ProfileSettingsSync.sessionRpcForTest = SessionBoundRpc(
            lane = Lane(LaneSession("${user.userId}#1", null)),
            transport = transport,
            rateLimit = BackendRateLimitCoordinator(),
            endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "publishable") },
            userAgent = { "test" },
        )
        savedLegacyPlatforms = SyncPlatformProvider.legacySettingsPlatforms
        SyncPlatformProvider.legacySettingsPlatforms = emptyList()
        stored(slotA, comments = false)
        stored(slotB, comments = true)
        active = slotA
        TraktCommentsSettings.onProfileChanged()
        hasLoaded.setBoolean(TraktCommentsSettings, false) // A's toggle is never loaded; its value is stored
    }

    @AfterTest
    fun tearDown() {
        ProfileSettingsSync.clearAccountState()
        ProfileSettingsSync.gatePauseForTest = null
        IdentityGate.barrierMode = false
        listOf(slotA, slotB).forEach { slot ->
            active = slot
            TraktCommentsStorage.replaceFromSyncPayload(JsonObject(emptyMap()))
        }
        active = slotA
        TraktCommentsSettings.onProfileChanged()
        ProfileSettingsSync.remoteForTest = null
        ProfileSettingsSync.sessionRpcForTest = null
        SyncPlatformProvider.legacySettingsPlatforms = savedLegacyPlatforms
        ActiveProfileProvider.provider = savedProvider
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun openSlot(slot: Int) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(BarrierState.initial(slot).copy(scope = IdentityScope(user, slot), latestAccount = user, epoch = epoch))
    }

    private fun stored(slot: Int, comments: Boolean) {
        active = slot
        TraktCommentsStorage.saveEnabled(comments)
        assertEquals(comments, TraktCommentsStorage.loadEnabled(), "a stored value for slot $slot")
    }

    /** The profile switch to B as the fan-out does it: the identity moves, then the toggle is reloaded for B. */
    private fun switchToB() {
        openSlot(slotB)
        active = slotB
        TraktCommentsSettings.onProfileChanged()
    }

    @Suppress("DEPRECATION")
    private fun blockedOn(worker: Thread, lock: Any, timeoutMs: Long = 30_000): ThreadInfo? {
        val bean = ManagementFactory.getThreadMXBean()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && worker.isAlive) {
            val info = bean.getThreadInfo(longArrayOf(worker.id), true, true)[0]
            if (info != null && info.threadState == Thread.State.BLOCKED && info.lockInfo?.identityHashCode == System.identityHashCode(lock)) return info
            Thread.sleep(2)
        }
        return null
    }

    private fun ThreadInfo.holds(lock: Any) = lockedMonitors.any { it.identityHashCode == System.identityHashCode(lock) }

    /**
     * The review's schedule: A's pull starts A's first load and is held after choosing A's stored
     * value and before installing it; B is selected (its fan-out reloads B). The read is inside A's
     * section, so the switch waits for it; afterwards B's cache holds B's value and B's next push
     * carries it.
     */
    @Test
    fun aFirstLoadHeldAcrossAProfileSwitchNeverLeavesAsValuesLiveForB() {
        var pull: Thread? = null
        var switch: Thread? = null
        try {
            synchronized(storageLock) {
                pull = thread(name = "pull-A") { runCatching { runBlocking { ProfileSettingsSync.pull(slotA) } } }
                val reading = assertNotNull(blockedOn(pull!!, storageLock), "A's first load is held in its storage read")
                assertTrue(reading.holds(commitLock), "A's first load reads inside its section")
                switch = thread(name = "switch-B") { switchToB() }
                assertNotNull(blockedOn(switch!!, commitLock), "the switch waits for A's section")
            }
            pull!!.join(30_000)
            switch!!.join(30_000)
        } finally {
            pull?.join(30_000)
            switch?.join(30_000)
        }
        assertEquals(slotB, active)
        assertTrue(TraktCommentsSettings.enabled.value, "B's cache holds B's value")
        runBlocking {
            withTimeout(30_000) {
                assertFalse(ProfileSettingsSync.pull(slotB), "B settles (provably empty)")
                assertTrue(ProfileSettingsSync.pushCurrentProfileToRemote())
            }
        }
        assertEquals(listOf("push p$slotB comments=true"), transport.sent, "B's export sends B's value")
    }

    /** A pull whose stamp no longer commits when its initial read is due reads nothing and fetches nothing. */
    @Test
    fun aPullWhoseStampIsStaleAtItsInitialReadReadsAndFetchesNothing() = runBlocking {
        withTimeout(30_000) {
            val paused = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            ProfileSettingsSync.gatePauseForTest = { at ->
                if (at == "beforeInitialRead" && !paused.isCompleted) {
                    paused.complete(Unit)
                    release.await()
                }
            }
            val pull = async(Dispatchers.Default) { ProfileSettingsSync.pull(slotA) }
            paused.await()
            openSlot(slotB) // the identity moves; nothing reloads the toggle
            active = slotB
            release.complete(Unit)
            assertFalse(pull.await(), "refused")
        }
        assertEquals(emptyList(), remote.calls, "refused before the request")
        assertFalse(hasLoaded.getBoolean(TraktCommentsSettings), "nothing was read: the toggle is still never loaded")
    }
}
