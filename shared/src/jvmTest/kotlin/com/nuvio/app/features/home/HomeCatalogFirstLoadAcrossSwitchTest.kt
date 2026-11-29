package com.nuvio.app.features.home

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
import com.nuvio.app.core.sync.SettingsSyncTestHooks
import com.nuvio.app.features.addons.RawHttpResponse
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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * W4 review C2 r4, part C, finding 1 (docs/batch-scope-identity-spec.md, 10.4 path (i)): the home
 * catalog pull's initial read is a first load on a never-loaded repository: it reads the slot's
 * stored payload AND installs it in the repository's shared cache. On tvOS (`barrierMode`) that
 * read runs in a section on the pull's stamp, so a profile switch can never land between the read
 * and the install, and a pull whose stamp no longer commits reads nothing.
 *
 * The "read started, not installed" point is held with the JVM's own monitor: the test holds the
 * storage's lock, so the pull blocks inside `loadPayload` with slot A's key already chosen; the
 * worker's held monitors are read with `ThreadMXBean` (no production hook).
 *
 * Deliberate break: run the initial read outside the section → the first test sees the read hold
 * no commit lock (and the switch reset the repository mid-read), and the second sees the refused
 * pull fetch.
 */
class HomeCatalogFirstLoadAcrossSwitchTest {

    private class Remote : HomeCatalogSettingsSyncService.Remote {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? {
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

    /** Records each raw push: profile and the discover flag it carried. */
    private class Transport : PushTransport {
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val parameters = Json.parseToJsonElement(body).jsonObject
            val json = parameters["p_settings_json"]!!.jsonObject
            sent += "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} discover=${json["hide_discover"]?.jsonPrimitive?.booleanOrNull}"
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
    private lateinit var savedProvider: ActiveProfileIdProvider

    private val storageLock: Any = run {
        val field = HomeCatalogSettingsStorage::class.java.getDeclaredField("preferences").apply { isAccessible = true }
        val preferences = assertNotNull(field.get(HomeCatalogSettingsStorage) as JvmSharedPreferences?, "the JVM storage")
        JvmSharedPreferences::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(preferences)
    }
    private val commitLock: Any = IdentityLocks.commit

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
        HomeCatalogSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.isSyncingFromRemote = false
        HomeCatalogSettingsSyncService.remoteForTest = remote
        HomeCatalogSettingsSyncService.sessionRpcForTest = SessionBoundRpc(
            lane = Lane(LaneSession("${user.userId}#1", null)),
            transport = transport,
            rateLimit = BackendRateLimitCoordinator(),
            endpoint = { PushEndpoint("https://backend.invalid/rest/v1/", "publishable") },
            userAgent = { "test" },
        )
        storedPayload(slotA, hideDiscover = true)
        storedPayload(slotB, hideDiscover = false)
        active = slotA
        HomeCatalogSettingsRepository.onProfileChanged() // A's catalog is never loaded; its payload is stored
    }

    @AfterTest
    fun tearDown() {
        HomeCatalogSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.gatePauseForTest = null
        IdentityGate.barrierMode = false
        listOf(slotA, slotB).forEach { slot ->
            active = slot
            HomeCatalogSettingsStorage.savePayload("")
        }
        active = slotA
        HomeCatalogSettingsRepository.onProfileChanged()
        HomeCatalogSettingsSyncService.remoteForTest = null
        HomeCatalogSettingsSyncService.sessionRpcForTest = null
        ActiveProfileProvider.provider = savedProvider
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    private fun openSlot(slot: Int) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(BarrierState.initial(slot).copy(scope = IdentityScope(user, slot), latestAccount = user, epoch = epoch))
    }

    /** A payload stored for [slot] (written through the repository), and the repository left never-loaded. */
    private fun storedPayload(slot: Int, hideDiscover: Boolean) {
        active = slot
        HomeCatalogSettingsStorage.savePayload("")
        HomeCatalogSettingsRepository.onProfileChanged()
        HomeCatalogSettingsRepository.setHideDiscover(hideDiscover)
        HomeCatalogSettingsRepository.setHideCatalogUnderline(!hideDiscover) // a non-empty stored payload either way
        HomeCatalogSettingsSyncService.clearAccountState() // the gated edits' debts are not under test
        HomeCatalogSettingsRepository.onProfileChanged()
        assertTrue(HomeCatalogSettingsStorage.loadPayload().orEmpty().isNotBlank(), "a stored payload for slot $slot")
    }

    /** The profile switch to B as the fan-out does it: the identity moves, then the repository is reset and loads B. */
    private fun switchToB() {
        openSlot(slotB)
        active = slotB
        HomeCatalogSettingsRepository.onProfileChanged()
        HomeCatalogSettingsRepository.exportToSyncPayload() // B's first load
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

    private fun discover() = HomeCatalogSettingsRepository.exportToSyncPayload().hideDiscover

    /** B settles (an empty pull), edits, and its debounced push goes out. */
    private fun bEditsAndPushes(): List<String> = runBlocking {
        withTimeout(30_000) {
            HomeCatalogSettingsSyncService.pullFromServer(slotB)
            HomeCatalogSettingsRepository.setShowCatalogType(false) // B's edit
            delay(1_200)
        }
        transport.sent.toList()
    }

    /**
     * The review's schedule: A's pull starts A's first load and is held after choosing A's stored
     * payload and before installing it; B is selected (its fan-out resets the repository and loads
     * B). The read is inside A's section, so the switch waits for it; afterwards B's cache holds B's
     * values and B's next push carries them.
     */
    @Test
    fun aFirstLoadHeldAcrossAProfileSwitchNeverLeavesAsValuesLiveForB() {
        var pull: Thread? = null
        var switch: Thread? = null
        try {
            synchronized(storageLock) {
                pull = thread(name = "pull-A") { runCatching { runBlocking { HomeCatalogSettingsSyncService.pullFromServer(slotA) } } }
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
        assertFalse(discover(), "B's cache holds B's values")
        assertEquals(listOf("push p$slotB discover=false"), bEditsAndPushes(), "B's export sends B's values")
    }

    /** A pull whose stamp no longer commits when its initial read is due reads nothing and fetches nothing. */
    @Test
    fun aPullWhoseStampIsStaleAtItsInitialReadReadsAndFetchesNothing() = runBlocking {
        withTimeout(30_000) {
            val paused = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            HomeCatalogSettingsSyncService.gatePauseForTest = { at ->
                if (at == "beforeInitialRead" && !paused.isCompleted) {
                    paused.complete(Unit)
                    release.await()
                }
            }
            val pull = async(kotlinx.coroutines.Dispatchers.Default) { HomeCatalogSettingsSyncService.pullFromServer(slotA) }
            paused.await()
            switchToB()
            release.complete(Unit)
            pull.await()
        }
        assertEquals(emptyList(), remote.calls, "refused before the request")
        assertFalse(discover(), "B's values")
    }
}
