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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * W4 review C2 r4, part A, follow-ons 1 and 2 (spec 10.6, 10.4 path (iv)): the credential pull on
 * tvOS (`barrierMode`).
 *  - Review C2 r5, part B, finding 1: its apply section runs IN PLACE on the caller
 *    (`commitSettingsApplyInPlace`), with no dispatch between the response and the apply; a pull
 *    on the main dispatcher trips the debug check (`SettingsApplyThreadCheck`, enabled here) and
 *    still applies in place; an event queued on main after the response runs after the apply (the
 *    hook drains main before the apply proceeds whenever the apply is NOT on main); a pull on
 *    `Dispatchers.Default` trips nothing. Base mode runs it on the caller as before, no check. The
 *    main dispatcher is a single thread named [MAIN]; the section's thread is read at its entry.
 *    Break: restore the `Dispatchers.Default` dispatch → the ordering case fails.
 *  - Its repository first load (`ensureLoaded`, which can read a slot's storage and install it in
 *    the repository's shared state) runs inside the pull's local-read section (the commit lock is
 *    held), never before the pull's stamp; a pull whose stamp no longer commits when that read is
 *    due loads nothing and fetches nothing. Base mode loads at the pull's entry, as before.
 *    Break: the load left at the pull's entry in barrier mode.
 * No credential value is non-blank here: nothing is seeded or pushed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderCredentialPullSectionsTest {

    private inner class Remote : ProviderCredentialSync.Remote {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            calls += "pull $profileId"
            if (queueEditOnMain) {
                queueEditOnMain = false
                CoroutineScope(Dispatchers.Main).launch { events += "edit on ${threadName()}" }
            }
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
    private val reported: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Queue an event on the main dispatcher when the response arrives (the reviewer's user edit). */
    @Volatile
    private var queueEditOnMain = false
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
        main = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, MAIN) }.asCoroutineDispatcher()
        ProviderCredentialSync.applyEnteredForTest = { site ->
            // Off main, let main run what is queued on it before the apply proceeds (a dispatched
            // apply gives a queued edit exactly this chance). On main nothing queued can run here.
            if (threadName() != MAIN) runBlocking { withContext(main) {} }
            events += "$site on ${threadName()}"
        }
        SettingsApplyThreadCheck.enabled = true
        SettingsApplyThreadCheck.reportedForTest = { site -> reported += site }
        ProviderCredentialSync.repositoriesLoadForTest = {
            events += "load commitLock=${Thread.holdsLock(IdentityLocks.commit)}"
        }
        Dispatchers.setMain(main)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        main.close()
        SettingsApplyThreadCheck.enabled = false
        SettingsApplyThreadCheck.reportedForTest = null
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

    /** A pull called on [dispatcher]; then main is drained, so a queued event has run; the events recorded. */
    private fun pullOn(dispatcher: CoroutineDispatcher, expectedThread: (String) -> Boolean): List<String> = runBlocking {
        withTimeout(30_000) {
            withContext(dispatcher) {
                assertTrue(expectedThread(threadName()), "the pull's caller thread: ${threadName()}")
                ProviderCredentialSync.syncFromRemote(slot)
            }
            withContext(main) {}
        }
        events.toList()
    }

    private fun pullOnMain() = pullOn(Dispatchers.Main) { it == MAIN }

    @Test
    fun barrierMode_aPullCalledOnMainTripsTheDebugCheckAndStillAppliesInPlace() {
        val applies = pullOnMain().filter { it.startsWith("credentialPullApply") }
        assertEquals(listOf("credentialPullApply on $MAIN"), applies, "one apply section, in place on the caller: $events")
        assertEquals(listOf("credentialPullApply"), reported.toList(), "the debug check reported the site")
    }

    @Test
    fun barrierMode_anEditQueuedOnMainAfterTheResponseRunsAfterTheApply() {
        queueEditOnMain = true
        val order = pullOnMain().filter { it.startsWith("credentialPullApply") || it.startsWith("edit") }
        assertEquals(listOf("credentialPullApply on $MAIN", "edit on $MAIN"), order, "the apply ran before the queued edit")
    }

    @Test
    fun barrierMode_aPullOnDefaultAppliesInPlaceAndTripsNothing() {
        val applies = pullOn(Dispatchers.Default) { it != MAIN }.filter { it.startsWith("credentialPullApply") }
        assertEquals(1, applies.size, "one apply section: $events")
        assertFalse(applies.single().endsWith(" on $MAIN"), applies.toString())
        assertEquals(emptyList(), reported.toList(), "nothing reported")
    }

    @Test
    fun baseMode_theApplyRunsOnTheCallerAsBefore() {
        IdentityGate.barrierMode = false
        assertEquals(listOf("credentialPullApply on $MAIN"), pullOnMain().filter { it.startsWith("credentialPullApply") })
        assertEquals(emptyList(), reported.toList(), "base mode has no check")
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
