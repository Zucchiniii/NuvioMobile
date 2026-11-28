package com.nuvio.app.features.addons

import com.nuvio.app.core.auth.PushCapture
import com.nuvio.app.core.auth.PushFailure
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierProfileIdentityRouter
import com.nuvio.app.core.identity.BarrierRouterPorts
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.DefaultProfileIdentityRouter
import com.nuvio.app.core.identity.ProfileIdentityRouterProvider
import com.nuvio.app.core.identity.resetProfilesForTest
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.EventLog
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.IdentitySettle
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.identity.AddonSettle
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.core.identity.TransitionResult
import com.nuvio.app.core.identity.accountA
import com.nuvio.app.core.identity.accountB
import com.nuvio.app.core.identity.eventually
import com.nuvio.app.core.identity.installDriverFakes
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.identity.spinUntil
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileAddonContext
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.streams.StreamSearchEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/*
 * Scope identity W3a, spec 9.2.10 / 9.2.11: the owner's wiring on the real identity gate, the real
 * work registry and (where the row asks for it) the real barrier driver, with fake storage, fetch,
 * capture and transport. Real threads (Dispatchers.Default). Each test names the protection it
 * guards; the deliberate breaks and their results are recorded in the batch doc.
 */

private const val A = "https://a.test/manifest.json"
private const val B = "https://b.test/manifest.json"
private const val C = "https://c.test/manifest.json"

private fun real(block: suspend CoroutineScope.() -> Unit) = runTest(timeout = kotlin.time.Duration.parse("60s")) {
    withContext(Dispatchers.Default) { block() }
}

internal class FakeAddonContext : AddonProfileContext {
    @Volatile var slotOf: () -> Int = { 3 }
    @Volatile var indexOf: () -> Int? = { slotOf() }
    @Volatile var sharing = false
    @Volatile var onRead: () -> Unit = {}
    override val activeProfileId: Int get() = slotOf().also { onRead() }
    override val activeProfileIndex: Int? get() = indexOf()
    override val usesPrimaryAddons: Boolean get() = sharing
}

internal class FakeOwnerPorts(private val log: EventLog) : AddonOwnerPorts {
    /** Replaceable (review r3 #2's pre-start races run the owner's jobs on a [PausedDispatcher]). */
    @Volatile override var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ctx = FakeAddonContext()
    /** The publication tests' profile-list fixture (9.2.10): replaces [ctx] when set. */
    @Volatile var contextImpl: (() -> AddonProfileContext)? = null
    private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val storage = mutableMapOf<Int, List<AddonEntry>>()
    @Volatile var storageReads = 0
    @Volatile var persists = 0
    @Volatile var fetches = 0
    @Volatile var fetchImpl: suspend (Int) -> PullData = { PullData.Empty }
    @Volatile var captureImpl: suspend (IdentityToken) -> PushCapture? = { t -> gatedCapture(t) }
    @Volatile var postImpl: suspend (Int, List<AddonPushItem>) -> PushOutcome = { _, _ -> PushOutcome.Delivered(200) }
    @Volatile var tokenImpl: () -> IdentityToken? = { IdentityGate.currentToken() }

    /** A slot's stored list (per slot, as `AddonStorage`). */
    fun store(slot: Int, vararg entries: AddonEntry) = kotlinx.atomicfu.locks.synchronized(lock) {
        storage[slot] = entries.toList()
    }
    fun stored(slot: Int): List<AddonEntry> = kotlinx.atomicfu.locks.synchronized(lock) { storage[slot].orEmpty() }

    override fun currentToken(): IdentityToken? = tokenImpl()
    override fun context(): AddonProfileContext = contextImpl?.invoke() ?: ctx
    override fun loadStored(slot: Int): List<AddonEntry> {
        storageReads++
        log.add("read $slot")
        return kotlinx.atomicfu.locks.synchronized(lock) { storage[slot].orEmpty() }
    }
    override fun persist(slot: Int, list: List<AddonEntry>) {
        persists++
        log.add("persist $slot ${list.map { it.manifestUrl }}")
        kotlinx.atomicfu.locks.synchronized(lock) { storage[slot] = list }
    }
    override suspend fun fetch(slot: Int): PullData {
        fetches++
        log.add("fetch $slot")
        return fetchImpl(slot)
    }
    override suspend fun capture(token: IdentityToken): PushCapture? = captureImpl(token)
    override suspend fun post(capture: PushCapture, slot: Int, items: List<AddonPushItem>): PushOutcome {
        log.add("post start $slot")
        val outcome = try {
            postImpl(slot, items)
        } catch (error: CancellationException) {
            log.add("post cancelled $slot")
            throw error
        }
        log.add("sent $slot ${items.map { "${it.url}=${it.enabled}" }}")
        return outcome
    }
    override fun startRefresh(url: String) {
        log.add("refresh $url")
    }

    /** As SessionBoundRpc.capture: the gate's RemoteSend admission for the token. */
    fun gatedCapture(token: IdentityToken): PushCapture? =
        (IdentityGate.commit(token, CommitKind.RemoteSend, "testCapture") { PushCapture("access", "https://x.invalid/rest/v1/", "key") }
            as? CommitResult.Committed)?.value
}

/** Holds every dispatched task until [release]; after it, dispatches straight to Dispatchers.Default. */
internal class PausedDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
    private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val queue = ArrayDeque<Pair<kotlin.coroutines.CoroutineContext, kotlinx.coroutines.Runnable>>()
    private var released = false
    val queued: Int get() = kotlinx.atomicfu.locks.synchronized(lock) { queue.size }

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: kotlinx.coroutines.Runnable) {
        val now = kotlinx.atomicfu.locks.synchronized(lock) { if (released) true else { queue.addLast(context to block); false } }
        if (now) Dispatchers.Default.dispatch(context, block)
    }

    fun release() {
        val held = kotlinx.atomicfu.locks.synchronized(lock) { released = true; queue.toList().also { queue.clear() } }
        held.forEach { (context, block) -> Dispatchers.Default.dispatch(context, block) }
    }
}

/** Router ports whose add-on hook reaches the test's owner. */
internal class OwnerRouterPorts(private val owner: AddonListOwner, private val log: EventLog, var active: () -> Int) : BarrierRouterPorts {
    override fun launchSelect(slot: Int) = Unit
    override fun requestSlotRemoved(slot: Int, token: AccountToken) { log.add("slot removed $slot") }
    override suspend fun deleteActiveProfile(slot: Int, token: AccountToken): TransitionResult {
        log.add("delete transition $slot")
        return TransitionResult.Done(com.nuvio.app.core.identity.IdentityRuntime.state.value)
    }
    override fun activeSlot(): Int = active()
    override fun removeTrackers(slot: Int) { log.add("trackers $slot") }
    override fun onProfilesPublished() {
        log.add("hook")
        owner.serve()
    }
}

class AddonListOwnerWiringTest {
    private var log = EventLog()
    private lateinit var ports: FakeOwnerPorts
    /** Tests that deliberately spin inside a section (to hold a race open) are exempt from the slow-section check. */
    private var allowSlow = false
    private lateinit var owner: AddonListOwner
    private val ui = MutableStateFlow(AddonsUiState())
    private val extraScopes = mutableListOf<CoroutineScope>()

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = 3, serial = 1)
        openAs(accountA, slot = 3, epoch = 1)
        ports = FakeOwnerPorts(log)
        owner = AddonListOwner(ports, AddonRefreshBook(), ui)
        warmUp()
    }

    @AfterTest
    fun tearDown() {
        ports.scope.cancel()
        extraScopes.forEach { it.cancel() }
        ProfileRepository.isGuestForTest = null
        ProfileRepository.localUserIdForTest = null
        ProfileRepository.deleteRpcForTest = null
        resetProfilesForTest()
        IdentityGate.afterFollowUpAdmitted = {}
        if (!allowSlow) assertEquals(0, owner.slowSections, "[AddonOwner] slow section logged")
        resetIdentityForTest()
    }

    /** JIT and class loading off the measured sections (9.2.3's slow-section log must stay silent). */
    private fun warmUp() {
        val p = FakeOwnerPorts(EventLog())
        val o = AddonListOwner(p, AddonRefreshBook(), MutableStateFlow(AddonsUiState()))
        repeat(20) {
            o.serve(); o.read(); o.edit(ListOp { it }); o.checkSettled(IdentityGate.currentToken(), 0, 0); o.reset()
        }
        p.scope.cancel()
    }

    private fun openAs(account: AccountKey, slot: Int, epoch: Long) {
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = IdentityEpoch(epoch)),
        )
    }

    /** A token captured now, after which the gate moves to the next epoch (still Open): stale. */
    private fun staleAfterCapture(): IdentityToken? {
        val token = IdentityGate.currentToken()
        val now = IdentityGate.state.value
        openAs(now.scope.account, now.scope.slot, now.epoch.value + 1)
        return token
    }

    private fun st() = owner.stateForTest()

    private suspend fun toServerApplied(vararg list: AddonEntry) {
        ports.store(ports.ctx.slotOf(), *list)
        ports.fetchImpl = { PullData.Rows(list.toList()) }
        owner.serve()
        eventually { st().hydration == Hydration.ServerApplied }
    }

    private fun toggle(url: String, enabled: Boolean) = ListOp { l -> l.map { if (it.manifestUrl == url) it.copy(enabled = enabled) else it } }
    private fun append(url: String) = ListOp { l -> if (l.any { it.manifestUrl == url }) l else l + AddonEntry(url) }

    // ---- 9.2.10: locks and admission ---------------------------------------------------------------

    /**
     * Opposing locks: 1,000 seeded interleavings of every entry with gate transitions and live
     * pushes (signed in, ServerApplied), each under a 2 s watchdog, with the DEBUG lock checks off so
     * a lock-order inversion shows as a deadlock, not as an assertion.
     */
    @Test
    fun opposingLocksNeverDeadlock() = real {
        allowSlow = true // contention, not section length, is what this test exercises
        toServerApplied(AddonEntry(A))
        IdentityLocks.strictLockOrder = false
        ports.postImpl = { _, _ -> delay(1); PushOutcome.Delivered(200) }
        val random = Random(20261128)
        repeat(1_000) { i ->
            val ops = List(5) { random.nextInt(7) }
            withTimeout(2_000) {
                ops.map { op ->
                    async {
                        when (op) {
                            0 -> owner.serve()
                            1 -> owner.edit(append(if (i % 2 == 0) B else C))
                            2 -> owner.read()
                            3 -> owner.edit(toggle(A, i % 3 == 0))
                            4 -> owner.checkSettled(IdentityGate.currentToken(), st().generation, st().revision)
                            5 -> owner.dispatch(owner.ticket(), DispatchKind.Ordinary(st().list))
                            else -> owner.edit(ListOp { l -> l.filterNot { it.manifestUrl == B } })
                        }
                    }
                }.awaitAll()
            }
            // Every 100th interleaving lets the debounced push dispatch while the next ones run.
            if (i % 100 == 99) delay(520)
        }
        withTimeout(2_000) { owner.read() }
        eventually { log.all().any { it.startsWith("sent 3") } }
    }

    /**
     * Atomic admission: a transition requested between the token capture and the decision cannot
     * land inside the section; if one ever did, nothing may have been written for the old token.
     */
    @Test
    fun atomicAdmissionKeepsATransitionOutOfTheSection() = real {
        allowSlow = true
        ports.store(3, AddonEntry(A))
        ports.ctx.onRead = {
            ports.ctx.onRead = {}
            val landed = MutableStateFlow(false)
            ports.scope.launch { openAs(accountA, 3, 2); landed.value = true }
            val start = TimeSource.Monotonic.markNow()
            while (!landed.value && start.elapsedNow().inWholeMilliseconds < 150) Unit
            log.add("transition landed in section=${landed.value}")
        }
        owner.serve()
        eventually { IdentityGate.state.value.epoch.value == 2L }
        assertEquals("transition landed in section=false", log.all().first { it.startsWith("transition landed") })
        assertEquals(Hydration.Local, st().hydration, "admitted before the transition: the bootstrap stands")
    }

    /** Old-account ticket after an account change: refused at step 3; no drift, no storage read, no persist, no send. */
    @Test
    fun oldAccountTicketAfterAnAccountChange() = real {
        toServerApplied(AddonEntry(A))
        val ticket = owner.ticket()
        val pullTicket = OwnerTicket(ticket.token, ListTicket(st().key!!, 99))
        openAs(accountB, 3, 2)
        val reads = ports.storageReads
        val persists = ports.persists
        assertEquals(ListResult.NotReady, owner.edit(ticket, append(B)))
        assertEquals(ListResult.Drop, owner.dispatch(ticket, DispatchKind.Ordinary(listOf(AddonEntry(A)))))
        owner.pullResult(pullTicket, PullData.Rows(listOf(AddonEntry(C))))
        assertEquals(accountA, st().key?.id?.account, "no drift for a refused ticket")
        assertEquals(reads, ports.storageReads)
        assertEquals(persists, ports.persists)
        assertEquals(listOf(AddonEntry(A)), st().list)
        delay(700)
        assertTrue(log.all().none { it.startsWith("post start") })
    }

    // ---- 9.2.10: the debt-service rule ------------------------------------------------------------

    /** Missed Open: the Open emission was consumed, then a Serve captured before it is refused → one retry bootstraps (H4). */
    @Test
    fun missedOpenIsServedByOneRetry() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Rows(listOf(AddonEntry(A))) }
        var first = true
        ports.tokenImpl = { if (first) { first = false; staleAfterCapture() } else IdentityGate.currentToken() }
        owner.serve()
        eventually { st().hydration != Hydration.None }
        assertEquals(1, owner.retriesPosted)
        assertEquals(1, ports.storageReads, "V2 once")
    }

    /** Retry bound: every Serve refused while Open with no epoch change → at most one post. */
    @Test
    fun retryBoundIsOnePerEpoch() = real {
        var serial = 100L
        IdentityRuntime.authSerial = { serial++ } // every token is stale by the time it is checked
        owner.serve()
        delay(300)
        assertEquals(1, owner.retriesPosted)
        assertEquals(Hydration.None, st().hydration)
        assertTrue(st().owedInit)
    }

    /** 9.2.11: two consecutive stale-token refusals after their Open emissions were consumed: one retry per epoch, the second bootstraps. */
    @Test
    fun serveRetryHandoffTwoRefusals() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Rows(listOf(AddonEntry(A))) }
        var stale = 2
        ports.tokenImpl = { if (stale > 0) { stale--; staleAfterCapture() } else IdentityGate.currentToken() }
        owner.serve()
        eventually { st().hydration != Hydration.None }
        assertEquals(2, owner.retriesPosted, "the first retry's refusal (new epoch) posts the replacement")
        assertEquals(1, ports.storageReads, "V2 once")
        assertEquals(3L, IdentityGate.state.value.epoch.value)
    }

    // ---- 9.2.10 (revision 27): publications through a real BarrierProfileIdentityRouter ---------------

    private lateinit var router: BarrierProfileIdentityRouter

    private fun row(slot: Int, id: String, sharing: Boolean = false) =
        NuvioProfile(id = id, profileIndex = slot, name = "P$slot", usesPrimaryAddons = sharing)

    /**
     * The profile-list fixture: [profiles] in the real ProfileRepository with [slot] selected, the
     * real barrier router installed (its add-on hook reaches this test's owner), and the owner's
     * context computed from the repository exactly as tvOS computes it (`ProfileAddonContext`,
     * which `TvOsAddonProfileContext` reads).
     */
    private fun profileFixture(token: AccountToken, slot: Int, profiles: List<NuvioProfile>) {
        ProfileIdentityRouterProvider.router = DefaultProfileIdentityRouter
        ProfileRepository.clearInMemory()
        ProfileRepository.setStateForTest(ProfileState(profiles = profiles.sortedBy { it.profileIndex }, isLoaded = true, listToken = token))
        ProfileRepository.writeSelection(slot)
        router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { ProfileRepository.activeProfileId })
        ProfileIdentityRouterProvider.router = router
        ports.contextImpl = { ProfileAddonContext(ProfileRepository.activeProfileId, ProfileRepository.state.value.activeProfile) }
    }

    /** A pulled list published through the router, with ProfileRepository.pullProfiles' own block. */
    private fun publish(token: AccountToken, vararg profiles: NuvioProfile) {
        val list = profiles.toList()
        router.publishPulledProfiles(list, token) {
            val active = ProfileRepository.activeProfileId
            val missing = active.takeIf { slot -> list.none { it.profileIndex == slot } }
            ProfileRepository.setStateForTest(ProfileRepository.state.value.copy(
                profiles = list.sortedBy { it.profileIndex },
                isLoaded = true,
                activeProfile = list.find { it.profileIndex == active } ?: router.onActiveSlotMissing(active, list, token),
                listToken = token,
            ))
            missing
        }
    }

    private fun hooks() = log.all().count { it == "hook" }

    /** Router post-commit hook after a sharing change: the published list resets the owner at once (P20f, AQ's sharing half). */
    @Test
    fun routerHookResetsAfterASharingChange() = real {
        val guest = AccountKey.Guest("g")
        openAs(guest, 3, 1)
        val token = AccountToken(guest, 1)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3")))
        ports.store(3, AddonEntry(A))
        ports.store(1, AddonEntry(B))
        owner.serve()
        assertEquals(3, st().key?.id?.slot)
        publish(token, row(1, "p"), row(3, "r3", sharing = true))
        assertEquals(1, hooks())
        assertEquals(1, st().key?.id?.slot, "the hook's Serve reset onto the primary's slot")
        assertEquals(listOf(AddonEntry(B)), st().list)
    }

    /** Decision AU: a replaced row in the same slot (same sharing flag) is not a drift; the edit's push goes to slot 3. */
    @Test
    fun rowChangeIsNotADrift() = real {
        val token = AccountToken(accountA, 1)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "row-3")))
        toServerApplied(AddonEntry(A))
        val generation = st().generation
        val reads = ports.storageReads
        val fetches = ports.fetches
        publish(token, row(1, "p"), row(3, "row-3-replaced"))
        assertEquals(1, hooks(), "the publication served the owner")
        assertEquals("row-3-replaced", ProfileRepository.state.value.activeProfile?.id)
        assertEquals(generation, st().generation, "no reset")
        assertEquals(listOf(AddonEntry(A)), st().list)
        assertEquals(reads, ports.storageReads, "no re-bootstrap")
        assertEquals(0, owner.driftsLogged)
        assertEquals(ListResult.Applied, owner.edit(toggle(A, false)))
        eventually { log.all().contains("sent 3 [$A=false]") }
        assertEquals(fetches, ports.fetches, "no new pull")
    }

    /**
     * A missing active row: (a) not sharing → nothing changes; (b) a sharing secondary moves to its
     * own slot (drift reset, V2 reads slot 3's stored list), and the migration carry keeps its empty
     * pull from migrating (P5b, H7).
     */
    @Test
    fun nullRowIsNotADriftUnlessSharing() = real {
        val token = AccountToken(accountA, 1)
        // (a)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3")))
        toServerApplied(AddonEntry(A))
        assertEquals(PullOutcome.Applied, st().lastPull)
        val generation = st().generation
        val reads = ports.storageReads
        val fetches = ports.fetches
        publish(token, row(1, "p"))
        assertEquals(1, hooks())
        assertNull(ProfileRepository.state.value.activeProfile, "the row is gone")
        assertEquals(generation, st().generation, "(a) no reset")
        assertEquals(reads, ports.storageReads, "(a) no storage read")
        delay(300)
        assertEquals(fetches, ports.fetches, "(a) no new pull")

        // (b)
        ports.scope.cancel()
        log = EventLog()
        ports = FakeOwnerPorts(log)
        owner = AddonListOwner(ports, AddonRefreshBook(), ui)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3", sharing = true)))
        ports.store(1, AddonEntry(B))
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { slot -> if (slot == 1) PullData.Rows(listOf(AddonEntry(B))) else PullData.Empty }
        owner.serve()
        eventually { st().hydration == Hydration.ServerApplied }
        assertEquals(1, st().key?.id?.slot)
        assertEquals(PullOutcome.Applied, st().lastPull, "slot 1's pull applied")
        publish(token, row(1, "p"))
        assertEquals(3, st().key?.id?.slot, "(b) the effective slot is the profile's own")
        assertEquals(1, owner.driftsLogged)
        eventually { st().lastPull != null }
        assertEquals(listOf(AddonEntry(A)), st().list, "(b) slot 3's stored list")
        assertEquals(Hydration.ServerApplied, st().hydration, "(b) P5b")
        assertEquals(PullOutcome.Empty, st().lastPull)
        assertTrue(log.all().contains("fetch 3"), "(b) the bootstrap pulled slot 3: ${log.all()}")
        delay(800)
        assertTrue(log.all().none { it.startsWith("post start") }, "(b) no migration send: ${log.all()}")
    }

    /** P20t: an older response with another sharing flag between two newer ones: each followed, never a migration. */
    @Test
    fun olderPullWithAnotherSharingFlag() = real {
        val token = AccountToken(accountA, 1)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3", sharing = true)))
        ports.store(1, AddonEntry(B))
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        owner.serve()
        eventually { st().lastPull != null }
        assertEquals(1, st().key?.id?.slot)
        val newer = arrayOf(row(1, "p"), row(3, "r3", sharing = true))
        val older = arrayOf(row(1, "p"), row(3, "r3", sharing = false))
        publish(token, *newer) // the newer response: nothing changes
        assertEquals(0, owner.driftsLogged)
        publish(token, *older)
        assertEquals(3, st().key?.id?.slot)
        assertEquals(listOf(AddonEntry(A)), st().list)
        eventually { st().lastPull != null }
        publish(token, *newer)
        assertEquals(1, st().key?.id?.slot, "the final state follows the last publication")
        assertEquals(listOf(AddonEntry(B)), st().list)
        eventually { st().lastPull != null }
        assertEquals(2, owner.driftsLogged, "two drift resets, each logged")
        assertEquals(listOf("read 1", "read 3", "read 1"), log.all().filter { it.startsWith("read ") })
        delay(800)
        assertTrue(log.all().none { it.startsWith("post start") }, "never a migration send: ${log.all()}")
    }

    /** A sharing change is a drift in both directions; edits are ReadOnly while sharing and allowed after. */
    @Test
    fun sharingChangeIsADrift() = real {
        val token = AccountToken(accountA, 1)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3")))
        ports.store(1, AddonEntry(B))
        toServerApplied(AddonEntry(A))
        ports.fetchImpl = { slot -> if (slot == 1) PullData.Rows(listOf(AddonEntry(B))) else PullData.Empty }
        publish(token, row(1, "p"), row(3, "r3", sharing = true)) // 3 → 1
        assertEquals(1, st().key?.id?.slot)
        assertEquals(listOf(AddonEntry(B)), st().list)
        eventually { st().hydration == Hydration.ServerApplied }
        assertEquals(ListResult.ReadOnly, owner.edit(append(C)))
        publish(token, row(1, "p"), row(3, "r3")) // 1 → 3
        assertEquals(3, st().key?.id?.slot)
        assertEquals(listOf(AddonEntry(A)), st().list)
        eventually { st().lastPull != null }
        assertEquals(Hydration.ServerApplied, st().hydration, "P5b: no migration after the first applied pull")
        assertEquals(2, owner.driftsLogged)
        assertEquals(ListResult.Applied, owner.edit(append(C)))
        eventually { log.all().contains("sent 3 [$A=true, $C=true]") }
        assertEquals(1, log.all().count { it.startsWith("sent ") }, "only the edit's push: ${log.all()}")
    }

    /** Revision 27: the guest path's local publication (pushProfilesBuilt) serves after its commit; a sharing toggle resets. */
    @Test
    fun guestLocalPublicationServes() = real {
        val guest = AccountKey.Guest("g")
        openAs(guest, 3, 1)
        val token = AccountToken(guest, 1)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3")))
        ProfileRepository.isGuestForTest = true
        ProfileRepository.localUserIdForTest = "g"
        ports.store(3, AddonEntry(A))
        ports.store(1, AddonEntry(B))
        owner.serve()
        assertEquals(3, st().key?.id?.slot)
        ProfileRepository.updateProfile(3, "P3", "#1E88E5", usesPrimaryAddons = true)
        assertEquals(true, ProfileRepository.state.value.activeProfile?.usesPrimaryAddons, "the local publication committed")
        assertEquals(1, hooks(), "afterLocalProfilesPublished served the owner")
        assertEquals(1, st().key?.id?.slot, "drift reset onto the primary's slot")
        assertEquals(listOf(AddonEntry(B)), st().list)
    }

    /**
     * Decision AU: a profile delete is base. ProfileRepository sends it with no add-on wrapper; a
     * pending push finishes (the transition's drain would let it, or cut it); a failed delete leaves
     * it to send as usual; the delete writes no add-on storage.
     */
    @Test
    fun deleteIsBase() = real {
        val token = AccountToken(accountA, 1)
        profileFixture(token, 3, listOf(row(1, "p"), row(3, "r3")))
        ProfileRepository.isGuestForTest = false
        toServerApplied(AddonEntry(A))
        for (fails in listOf(false, true)) {
            val sentBefore = log.all().count { it.startsWith("sent 3") }
            ProfileRepository.deleteRpcForTest = { slot ->
                log.add("delete request $slot")
                if (fails) error("delete failed")
            }
            assertEquals(ListResult.Applied, owner.edit(toggle(A, fails)))
            val persists = ports.persists
            ProfileRepository.deleteProfile(3)
            assertTrue(log.all().contains("delete request 3"), "the request was sent: ${log.all()}")
            assertEquals(persists, ports.persists, "the delete writes no add-on storage")
            assertEquals(listOf(AddonEntry(A, enabled = fails)), ports.stored(3))
            eventually { log.all().count { it.startsWith("sent 3") } == sentBefore + 1 }
            assertTrue(log.all().contains("sent 3 [$A=$fails]"), "the pending push was sent (failed=$fails): ${log.all()}")
            assertTrue(log.all().none { it.startsWith("push cancelled") || it.startsWith("post cancelled") })
        }
        assertEquals(1, log.all().count { it == "delete transition 3" }, "only the successful delete moved the active profile")
    }

    /** composeApp: a selection's Reset posts one Serve, which bootstraps the new slot with the default router. */
    @Test
    fun composeAppSelectionResetServes() = real {
        val guest = AccountKey.Guest("g")
        openAs(guest, 3, 1)
        ports.store(3, AddonEntry(A))
        ports.store(5, AddonEntry(B))
        owner.serve()
        assertEquals(3, st().key?.id?.slot)
        ports.ctx.slotOf = { 5 }
        owner.reset()
        eventually { st().key?.id?.slot == 5 }
        assertEquals(listOf(AddonEntry(B)), st().list)
    }

    // ---- 9.2.10 / 9.2.11: the drain and the registered debounce -------------------------------------

    private suspend fun drainScenario(selectAfterMs: Long, postMs: Long): List<String> {
        val ops = installDriverFakes(log, deadlineMs = 2_000)
        ports.ctx.slotOf = { ops.active }
        ops.onApply = { owner.reset() } // the fan-out's addons step
        toServerApplied(AddonEntry(A))
        ports.postImpl = { _, _ -> delay(postMs); PushOutcome.Delivered(200) }
        assertEquals(ListResult.Applied, owner.edit(toggle(A, false)))
        delay(selectAfterMs)
        // The picker's own entry (ProfilesViewModel.swift:288).
        val request = SelectRequest(2, AccountToken(accountA, 1), SelectOrigin.PickerTap, ops.row(2))
        assertIs<TransitionResult.Done>(IdentityBarrier.selectProfile(request))
        return log.all()
    }

    /** 9.2.11: edit, then select 100 ms later and at the debounce edge; the drain waits and the push is sent once, first. */
    @Test
    fun drainWaitsForDebouncedPushThroughPickerEntry() = real {
        for (after in listOf(100L, 450L)) {
            log = EventLog()
            ports.scope.cancel()
            ports = FakeOwnerPorts(log)
            owner = AddonListOwner(ports, AddonRefreshBook(), ui)
            val all = drainScenario(selectAfterMs = after, postMs = 300)
            val sent = all.indexOf("sent 1 [$A=false]")
            assertTrue(sent >= 0, "select after $after ms: the push was sent: $all")
            assertTrue(sent < all.indexOf("apply 2"), "select after $after ms: sent before the selection applied: $all")
            assertEquals(1, all.count { it.startsWith("sent ") }, "sent once: $all")
        }
    }

    /** A push held past the 2 s drain is cancelled and dropped; the selection applies (P20g, P21c). */
    @Test
    fun drainCutsAHeldPushAtTwoSeconds() = real {
        val start = TimeSource.Monotonic.markNow()
        val all = drainScenario(selectAfterMs = 100, postMs = 10_000)
        assertTrue(start.elapsedNow().inWholeMilliseconds < 4_000, "the switch is bounded by its drain")
        assertTrue(all.none { it.startsWith("sent ") }, "$all")
        eventually { log.all().contains("post cancelled 1") }
    }

    /** Migration follow-up admission: a transition begins between P4's row and its job start; the drain counts the job. */
    @Test
    fun migrationFollowUpIsCountedByADrainThatBeginsBeforeItStarts() = real {
        allowSlow = true
        val ops = installDriverFakes(log, deadlineMs = 2_000)
        ports.ctx.slotOf = { ops.active }
        ops.onApply = { owner.reset() }
        ports.store(1, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        var once = true
        IdentityGate.afterFollowUpAdmitted = {
            if (once) {
                once = false
                ports.scope.launch { IdentityBarrier.selectProfile(SelectRequest(2, AccountToken(accountA, 1), SelectOrigin.PickerTap, ops.row(2))) }
                spinUntil { IdentityGate.state.value.phase is IdentityPhase.Draining }
            }
        }
        owner.serve()
        eventually(5_000) { log.all().contains("apply 2") }
        val all = log.all()
        assertTrue(all.indexOf("sent 1 [$A=true]") in 0 until all.indexOf("apply 2"), "migration sent inside the drain: $all")
    }

    // ---- 9.2.10: sharing, streams, composition ---------------------------------------------------------

    /** Sharing secondary (composeApp's context shape): every edit path is ReadOnly; nothing persisted or sent (P20j). */
    @Test
    fun sharingSecondaryNeverEditsPersistsOrSends() = real {
        ports.ctx.slotOf = { 3 }
        ports.ctx.indexOf = { 3 }
        ports.ctx.sharing = true
        toServerApplied(AddonEntry(A))
        assertEquals(1, st().key?.id?.slot, "the effective slot")
        val persists = ports.persists
        val edits = listOf(
            append(B), ListOp { emptyList() }, toggle(A, false), ListOp { it.reversed() },
        )
        edits.forEach { assertEquals(ListResult.ReadOnly, owner.edit(it)) }
        assertEquals(ListResult.ReadOnly, owner.edit(ListOp { it }, supersede = true))
        assertEquals(ListResult.ReadOnly, owner.edit(owner.ticket(), append(C)))
        assertEquals(ListResult.Drop, owner.dispatch(owner.ticket(), DispatchKind.Ordinary(listOf(AddonEntry(B)))))
        delay(700)
        assertEquals(persists, ports.persists)
        assertTrue(log.all().none { it.startsWith("post start") })
    }

    /**
     * Review r1 #2: a sharing secondary whose stored slot-1 list is non-empty and whose pull finds
     * the primary's server list empty settles without a migration: no capture, no send (P20j).
     */
    @Test
    fun sharingSecondaryEmptyPullNeverMigrates() = real {
        ports.ctx.slotOf = { 3 }
        ports.ctx.indexOf = { 3 }
        ports.ctx.sharing = true
        ports.store(1, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        var captures = 0
        ports.captureImpl = { t -> captures++; ports.gatedCapture(t) }
        owner.serve()
        eventually { owner.serverPullSettled.value }
        assertEquals(1, st().key?.id?.slot, "the effective slot")
        assertEquals(PullOutcome.Empty, st().lastPull)
        assertFalse(st().hydration is Hydration.Migrating)
        delay(700)
        assertEquals(0, captures, "no migration follow-up")
        assertTrue(log.all().none { it.startsWith("post start") }, "${log.all()}")
        assertEquals(listOf(AddonEntry(A)), st().list)
    }

    /**
     * Review r1 #4: the bootstrap's fetch is held when SyncManager's ordered pull arrives. BeginPull
     * meets the reservation and returns its completion; the ordered sync's join ends only after the
     * held fetch's PullResult has applied.
     */
    @Test
    fun orderedPullJoinsAHeldBootstrapFetch() = real {
        ports.store(3, AddonEntry(A))
        val hold = CompletableDeferred<Unit>()
        ports.fetchImpl = { hold.await(); PullData.Rows(listOf(AddonEntry(B))) }
        owner.serve()
        eventually { ports.fetches == 1 }
        val join = assertNotNull(owner.beginPull(), "the held bootstrap pull's completion")
        assertFalse(join.isCompleted)
        val ordered = ports.scope.async { join.join(); st().hydration to st().list }
        delay(200)
        assertFalse(ordered.isCompleted, "the ordered sync waits for the held fetch")
        hold.complete(Unit)
        assertEquals(Hydration.ServerApplied to listOf(AddonEntry(B)), withTimeout(2_000) { ordered.await() })
        assertEquals(1, ports.fetches, "no second fetch")
    }

    /** Disabled streaming add-on: Ready with [A enabled, B disabled] → the stream accessor returns [A] (P21h). */
    @Test
    fun streamAccessorKeepsEnabledAddonsOnly() = real {
        openAs(AccountKey.Guest("g"), 3, 1)
        ports.store(3, AddonEntry(A), AddonEntry(B, enabled = false))
        owner.serve()
        val read = assertIs<AddonRead.Ready>(owner.read())
        assertEquals(listOf(A, B), read.addons.map { it.manifestUrl })
        assertEquals(listOf(A), StreamSearchEnvironment.enabledAddonsOf(read).map { it.manifestUrl })
        assertEquals(emptyList(), StreamSearchEnvironment.enabledAddonsOf(AddonRead.NotReady))
    }

    /** Composition of a book-less enabled URL → pending (`toPendingAddon`); `refreshGenerations` from the book (P21f). */
    @Test
    fun compositionShowsABooklessUrlAsPending() {
        val snapshot = OwnerSnapshot(5, null, listOf(AddonEntry(A), AddonEntry(B, enabled = false), AddonEntry(C)), true)
        val manifest = AddonManifest("c", "C", "", "1", resources = emptyList(), types = emptyList(), transportUrl = C)
        val book = mapOf(C to BookEntry(5, 42, isRefreshing = false, manifest = manifest, errorMessage = null))
        val ui = AddonComposition.compose(snapshot, book)
        val a = ui.addons[0]
        assertTrue(a.isRefreshing)
        assertNull(a.manifest)
        assertFalse(ui.addons[1].isRefreshing, "a disabled book-less URL is not pending")
        assertEquals(manifest, ui.addons[2].manifest)
        assertTrue(ui.addons.hasPendingEnabledManifests(), "MetaDetailsRepository's gate keeps waiting")
        assertEquals(mapOf(C to 42L), ui.refreshGenerations)
        assertTrue(ui.isInitialized)
    }

    /** Composition in the snapshot-to-detach interval: an old-generation entry is never shown. */
    @Test
    fun compositionNeverShowsAnOldGenerationEntry() {
        val manifest = AddonManifest("a", "Old", "", "1", resources = emptyList(), types = emptyList(), transportUrl = A)
        val snapshot = OwnerSnapshot(6, null, listOf(AddonEntry(A)), true)
        val ui = AddonComposition.compose(snapshot, mapOf(A to BookEntry(5, 7, isRefreshing = false, manifest = manifest, errorMessage = "old")))
        assertNull(ui.addons.single().manifest)
        assertNull(ui.addons.single().errorMessage)
        assertTrue(ui.addons.single().isRefreshing)
        assertEquals(emptyMap(), ui.refreshGenerations)
    }

    /** Refresh start racing removal and reinstall: the old refresh cannot publish onto the new entry. */
    @Test
    fun refreshRacingRemovalAndReinstallCannotPublishOntoTheNewEntry() = real {
        openAs(AccountKey.Guest("g"), 3, 1)
        ports.store(3, AddonEntry(A))
        owner.serve()
        val book = owner.book
        val generation = st().generation
        val old = kotlinx.atomicfu.locks.synchronized(book.lock) { assertNotNull(book.beginLocked(A, generation, false)).refreshId }
        owner.edit(ListOp { emptyList() }) // removal detaches A
        owner.edit(append(A)) // reinstall
        val new = kotlinx.atomicfu.locks.synchronized(book.lock) { assertNotNull(book.beginLocked(A, generation, false)).refreshId }
        val stale = AddonManifest("a", "Stale", "", "1", resources = emptyList(), types = emptyList(), transportUrl = A)
        val written = kotlinx.atomicfu.locks.synchronized(book.lock) { book.publishLocked(A, generation, old, stale, null) }
        assertFalse(written)
        val entry = kotlinx.atomicfu.locks.synchronized(book.lock) { book.entryLocked(A) }
        assertEquals(new, entry?.refreshId)
        assertNull(entry?.manifest)
    }

    // ---- 9.2.10 / 9.2.11: migration completions -----------------------------------------------------------

    /** Bootstrap vs an Empty pull with a stored list: the stored list is migrated, never lost. */
    @Test
    fun bootstrapThenEmptyPullMigratesTheStoredList() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        owner.serve()
        eventually { st().hydration == Hydration.ServerApplied }
        assertEquals(listOf(AddonEntry(A)), st().list)
        assertTrue(log.all().contains("sent 3 [$A=true]"))
    }

    /** Missing migration completion: capture refused, Drop, a failed send and cancellation each end in MigrationDone. */
    @Test
    fun everyMigrationExitEndsInMigrationDone() = real {
        suspend fun case(name: String, setup: () -> Unit, during: suspend () -> Unit = {}) {
            ports.scope.cancel()
            ports = FakeOwnerPorts(log)
            owner = AddonListOwner(ports, AddonRefreshBook(), ui)
            openAs(accountA, 3, IdentityGate.state.value.epoch.value + 1)
            ports.store(3, AddonEntry(A))
            ports.fetchImpl = { PullData.Empty }
            setup()
            owner.serve()
            eventually { st().hydration is Hydration.Migrating }
            during()
            eventually(3_000) { st().hydration !is Hydration.Migrating }
            assertEquals(Hydration.Local, st().hydration, name)
            assertEquals(PullOutcome.Failed, st().lastPull, name)
            assertEquals(listOf(AddonEntry(A)), st().list, name)
            delay(150) // the completion handler has run by now
            assertEquals(1, owner.migrationDonesDelivered, "$name: exactly one MigrationDone")
        }
        case("capture refused", { ports.captureImpl = { null } })
        case("dispatch dropped", { ports.captureImpl = { t -> ports.gatedCapture(t).also { staleAfterCapture() } } })
        case("send failed", { ports.postImpl = { _, _ -> PushOutcome.Failed(PushFailure.Status(503, 0)) } })
        // Revision 27: the cancellation arm; the job is cancelled as a reset or a drain cut would
        // cancel it (the test seam cancels it without touching owner state).
        case("cancelled", { ports.captureImpl = { delay(10_000); null } }) {
            delay(600) // in the capture
            owner.cancelPushJobsForTest(slot = 3)
        }
    }

    /**
     * Review r3 #2, the fetch's pre-start race: the reserved bootstrap fetch is started but cancelled
     * before its body ever runs (as a window's cancel can, between its start and its first dispatch).
     * Its completion handler delivers PullResult(Cancelled) exactly once (P7: the reservation is
     * cleared), the completion handle ends after it, and the next BeginPull fetches again instead of
     * joining a finished handle.
     */
    @Test
    fun fetchCancelledBeforeItsBodyRanStillDeliversOnePullResult() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Rows(listOf(AddonEntry(B))) }
        val paused = PausedDispatcher()
        val held = CoroutineScope(SupervisorJob() + paused).also(extraScopes::add)
        val original = ports.scope
        ports.scope = held
        owner.serve()
        assertNotNull(st().server, "V2 reserved the bootstrap pull")
        val handle = assertNotNull(owner.beginPull(), "the reserved pull's completion handle")
        eventually { paused.queued > 0 }
        held.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
        ports.scope = original
        paused.release()
        withTimeout(2_000) { handle.join() }
        assertNull(st().server, "the handle ends only after the PullResult cleared the reservation")
        assertEquals(0, ports.fetches, "the body never ran")
        assertEquals(1, owner.pullResultsDelivered)
        val retry = assertNotNull(owner.beginPull(), "B1: a new reservation and fetch")
        withTimeout(2_000) { retry.join() }
        assertEquals(1, ports.fetches)
        assertEquals(Hydration.ServerApplied to listOf(AddonEntry(B)), st().hydration to st().list)
        delay(150)
        assertEquals(2, owner.pullResultsDelivered, "exactly one PullResult per fetch")
    }

    /** Review r3 #2, exactly once: a fetch cancelled inside its body delivers from its `finally` only. */
    @Test
    fun fetchCancelledInsideItsBodyDeliversOnePullResult() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { delay(10_000); PullData.Empty }
        owner.serve()
        eventually { ports.fetches == 1 }
        val handle = assertNotNull(owner.beginPull())
        ports.scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
        withTimeout(2_000) { handle.join() }
        assertNull(st().server)
        delay(150)
        assertEquals(1, owner.pullResultsDelivered)
    }

    /**
     * Review r3 #2, the migration's pre-start race: the LAZY migration follow-up is cancelled between
     * its admission and its start, so `runMigration` never runs. Its completion handler (installed at
     * admission) posts MigrationDone(Cancelled) exactly once: M3 → Local, never stuck in Migrating;
     * the next empty pull keeps the local list (P5b, review r3 #1) and nothing is ever sent.
     */
    @Test
    fun migrationCancelledBeforeItStartedStillDeliversOneMigrationDone() = real {
        allowSlow = true // the hook runs inside the PullResult's section
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        var once = true
        IdentityGate.afterFollowUpAdmitted = {
            if (once) {
                once = false
                // Only the admitted, not yet started job (LAZY: neither active nor completed).
                ports.scope.coroutineContext[kotlinx.coroutines.Job]!!.children
                    .filter { !it.isActive && !it.isCompleted }
                    .forEach { it.cancel() }
            }
        }
        owner.serve()
        eventually(3_000) { st().lastPull != null && st().hydration !is Hydration.Migrating }
        assertEquals(Hydration.Local, st().hydration)
        assertEquals(PullOutcome.Failed, st().lastPull)
        delay(150)
        assertEquals(1, owner.migrationDonesDelivered)
        val pull = assertNotNull(owner.beginPull())
        withTimeout(2_000) { pull.join() }
        assertEquals(Hydration.ServerApplied to listOf(AddonEntry(A)), st().hydration to st().list)
        delay(700)
        assertTrue(log.all().none { it.startsWith("post start") }, "no migration was ever sent")
        assertEquals(1, owner.migrationDonesDelivered)
    }

    /**
     * 9.2.11: a migration completion refused at the gate (its token went stale) still leaves
     * Migrating (step 8's exception): hydration and lastPull only; nothing persisted, published or
     * launched; the settled state shows at the next admitted publication.
     */
    @Test
    fun refusedMigrationCompletionLeavesMigrating() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        ports.captureImpl = { null } // the job ends Failed right after its debounce
        IdentityGate.afterFollowUpAdmitted = {}
        owner.serve()
        eventually { st().hydration is Hydration.Migrating }
        // The gate moves on (same account and slot) before the job completes: its completion is refused.
        openAs(accountA, 3, 2)
        val persists = ports.persists
        val fetches = ports.fetches
        val published = owner.publications.value
        val shown = ui.value
        eventually(2_000) { st().hydration !is Hydration.Migrating }
        assertEquals(Hydration.Local, st().hydration)
        assertEquals(PullOutcome.Failed, st().lastPull)
        assertEquals(persists, ports.persists)
        assertEquals(fetches, ports.fetches)
        assertEquals(published, owner.publications.value, "nothing published by the refused completion")
        assertEquals(shown, ui.value)
        assertFalse(owner.serverPullSettled.value, "observable only at the next admitted publication")
        assertEquals(ListResult.Applied, owner.edit(append(B))) // E4 under the fresh token
        assertTrue(owner.serverPullSettled.value)
    }

    /** Effects after the locks: a full signed-in bootstrap with migration and an edit runs every executor under assertNoOwnerLocks. */
    @Test
    fun effectsRunAfterBothLocks() = real {
        assertTrue(IdentityLocks.strictLockOrder)
        ports.store(3, AddonEntry(A, enabled = true))
        ports.fetchImpl = { PullData.Empty }
        owner.serve()
        eventually { st().hydration == Hydration.ServerApplied }
        owner.edit(append(B))
        eventually { log.all().contains("sent 3 [$A=true, $B=true]") }
        assertTrue(log.all().contains("refresh $A"))
    }

    /** Paused install across a switch: the ticket from before the switch lands in neither slot (P20e). */
    @Test
    fun pausedInstallAcrossASwitchLandsNowhere() = real {
        openAs(AccountKey.Guest("g"), 3, 1)
        ports.store(3, AddonEntry(A))
        ports.store(5)
        owner.serve()
        val ticket = owner.ticket()
        ports.ctx.slotOf = { 5 }
        owner.reset()
        eventually { st().key?.id?.slot == 5 }
        assertEquals(ListResult.NotReady, owner.edit(ticket, append(B)))
        assertEquals(listOf(AddonEntry(A)), ports.stored(3))
        assertEquals(emptyList(), ports.stored(5))
    }

    // ---- 9.2.6: reads and the settle wait -----------------------------------------------------------------

    /** The settle wait: Settled for the new key; a stale token → IdentityChanged; nothing → TimedOut. */
    @Test
    fun settleWaitAnswersFromTheCallersToken() = real {
        openAs(AccountKey.Guest("g"), 3, 1)
        ports.store(3, AddonEntry(A))
        val token = IdentityGate.currentToken()
        val settled = assertIs<AddonSettle.Settled>(IdentitySettle.awaitAddonsSettled(owner, token, 2_000) { owner.serve() })
        assertEquals(st().generation, settled.generation)
        assertEquals(st().revision, settled.revision)
        val stale = staleAfterCapture()
        assertEquals(AddonSettle.IdentityChanged, IdentitySettle.awaitAddonsSettled(owner, stale, 2_000) {})
        ports.tokenImpl = { null } // no Serve is admitted: the list stays not ready
        owner.reset()
        openAs(AccountKey.Guest("g"), 3, 9)
        val never = IdentityGate.currentToken()
        assertEquals(AddonSettle.TimedOut, IdentitySettle.awaitAddonsSettled(owner, never, 300) {})
    }

    /**
     * Completion reason and revision (revision 22): a stale token at the check → IdentityChanged (not
     * a reload); an edit after the settle → Changed; the same generation and revision → Ready.
     */
    @Test
    fun checkSettledReturnsItsReason() = real {
        openAs(AccountKey.Guest("g"), 3, 1)
        ports.store(3, AddonEntry(A))
        owner.serve()
        val token = IdentityGate.currentToken()
        val s = st()
        assertEquals(SettledCheck.Ready, owner.checkSettled(token, s.generation, s.revision))
        owner.edit(append(B))
        assertEquals(SettledCheck.Changed, owner.checkSettled(token, s.generation, s.revision))
        val after = st()
        assertEquals(SettledCheck.Ready, owner.checkSettled(token, after.generation, after.revision))
        owner.reset()
        owner.serve()
        assertEquals(SettledCheck.Changed, owner.checkSettled(IdentityGate.currentToken(), after.generation, after.revision), "a reset moves the generation")
        val stale = staleAfterCapture()
        assertEquals(SettledCheck.IdentityChanged, owner.checkSettled(stale, st().generation, st().revision))
    }
}
