package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * W4 review C2 r4, part A, follow-ons 1 and 2 (spec 10.6, 10.4 path (iv)): the credential pull on
 * tvOS (`barrierMode`).
 *  - Its apply section never runs on the main thread, whatever dispatcher the pull was called on
 *    (`commitSettingsApplyOffMain`); base mode runs it on the caller as before. The main
 *    dispatcher is a single thread named [MAIN]; the section's thread is read at its entry.
 *    Break: the apply opened with plain `commitBound`.
 *  - Its repository first load (`ensureLoaded`, which can read a slot's storage and install it in
 *    the repository's shared state) runs inside the pull's local-read section (the commit lock is
 *    held), never before the pull's stamp; a pull whose stamp no longer commits when that read is
 *    due loads nothing and fetches nothing. Base mode loads at the pull's entry, as before.
 *    Break: the load left at the pull's entry in barrier mode.
 * No credential value is non-blank here: nothing is seeded or pushed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderCredentialPullSectionsTest {

    private class Remote : ProviderCredentialSync.Remote {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            calls += "pull $profileId"
            return emptyList()
        }
        override suspend fun seed(parameters: JsonObject) {
            calls += "library seed"
        }
        override suspend fun push(parameters: JsonObject) {
            calls += "library push"
        }
    }

    private companion object {
        const val MAIN = "fake-main"

        /** The current thread's name without the coroutine debug suffix (" @coroutine#n"). */
        fun threadName(): String = Thread.currentThread().name.substringBefore(" @")
    }

    private val user = AccountKey.Account("user-a")
    private var slot = 1
    private var epoch = IdentityEpoch(5)
    private val remote = Remote()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private lateinit var main: ExecutorCoroutineDispatcher

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.activeSlotForTest = null
        slot = settingsSyncActiveSlot()
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        open()
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = user.userId, email = null, isAnonymous = false) }
        ProviderCredentialSync.clearAccountState()
        ProviderCredentialSync.remoteForTest = remote
        MdbListSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.setApiKey("")
        ProviderCredentialSync.applyEnteredForTest = { site -> events += "$site on ${threadName()}" }
        ProviderCredentialSync.repositoriesLoadForTest = {
            events += "load commitLock=${Thread.holdsLock(IdentityLocks.commit)}"
        }
        main = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, MAIN) }.asCoroutineDispatcher()
        Dispatchers.setMain(main)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        main.close()
        ProviderCredentialSync.applyEnteredForTest = null
        ProviderCredentialSync.repositoriesLoadForTest = null
        ProviderCredentialSync.gatePauseForTest = null
        ProviderCredentialSync.clearAccountState()
        IdentityGate.barrierMode = false
        ProviderCredentialSync.remoteForTest = null
        MdbListSettingsRepository.setApiKey("")
        SettingsSyncTestHooks.resetForTest()
        resetIdentityForTest()
    }

    /** Open for [user] on the test slot with a new epoch. */
    private fun open() {
        epoch = epoch.next()
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(user, slot), latestAccount = user, epoch = epoch),
        )
        IdentityRuntime.authSerial = { 1 }
    }

    /** A pull called on the main dispatcher; the events it recorded. */
    private fun pullOnMain(): List<String> = runBlocking {
        withTimeout(30_000) {
            withContext(Dispatchers.Main) {
                assertEquals(MAIN, threadName(), "the pull is called on the main dispatcher")
                ProviderCredentialSync.syncFromRemote(slot)
            }
        }
        events.toList()
    }

    @Test
    fun barrierMode_aPullCalledOnMainAppliesOffTheMainThread() {
        val applies = pullOnMain().filter { it.startsWith("credentialPullApply") }
        assertEquals(1, applies.size, "one apply section: $events")
        assertFalse(applies.single().endsWith(" on $MAIN"), "the apply section ran off the main thread: $applies")
    }

    @Test
    fun baseMode_theApplyRunsOnTheCallerAsBefore() {
        IdentityGate.barrierMode = false
        assertEquals(listOf("credentialPullApply on $MAIN"), pullOnMain().filter { it.startsWith("credentialPullApply") })
    }

    @Test
    fun barrierMode_theRepositoryLoadRunsInsideTheLocalReadSection() {
        val loads = pullOnMain().filter { it.startsWith("load") }
        assertEquals(listOf("load commitLock=true"), loads, "the pull's only load is inside a section")
    }

    @Test
    fun baseMode_theRepositoryLoadRunsAtThePullsEntryAsBefore() {
        IdentityGate.barrierMode = false
        assertEquals(listOf("load commitLock=false"), pullOnMain().filter { it.startsWith("load") })
    }

    @Test
    fun barrierMode_aPullWhoseStampIsStaleAtItsLocalReadLoadsAndFetchesNothing() = runBlocking {
        withTimeout(30_000) {
            val paused = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            ProviderCredentialSync.gatePauseForTest = { at ->
                if (at == "beforeLocalRead" && !paused.isCompleted) {
                    paused.complete(Unit)
                    release.await()
                }
            }
            val pull = async(Dispatchers.Default) { ProviderCredentialSync.syncFromRemote(slot) }
            paused.await()
            open() // a new epoch on the same (account, slot): the pull's stamp no longer commits
            release.complete(Unit)
            assertFalse(pull.await(), "refused")
            assertEquals(emptyList(), events.filter { it.startsWith("load") }, "nothing loaded")
            assertEquals(emptyList(), remote.calls, "refused before the request")
        }
    }
}
