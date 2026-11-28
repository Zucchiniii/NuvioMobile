package com.nuvio.app.features.addons

import com.nuvio.app.core.auth.PushCapture
import com.nuvio.app.core.auth.PushFailure
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierProfileIdentityRouter
import com.nuvio.app.core.identity.BarrierRouterPorts
import com.nuvio.app.core.identity.BarrierState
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
    @Volatile var rowId: String? = "row-r"
    @Volatile var onRead: () -> Unit = {}
    override val activeProfileId: Int get() = slotOf().also { onRead() }
    override val activeProfileIndex: Int? get() = indexOf()
    override val usesPrimaryAddons: Boolean get() = sharing
    override val activeProfileRowId: String? get() = rowId
}

internal class FakeOwnerPorts(private val log: EventLog) : AddonOwnerPorts {
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ctx = FakeAddonContext()
    private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val storage = mutableMapOf<Int, List<AddonEntry>>()
    /** Review r1 #1: the row stamp per slot, as `AddonStorage.loadListOwnerRow` keeps it. */
    private val stamps = mutableMapOf<Int, String>()
    @Volatile var storageReads = 0
    @Volatile var persists = 0
    @Volatile var fetches = 0
    @Volatile var fetchImpl: suspend (Int) -> PullData = { PullData.Empty }
    @Volatile var captureImpl: suspend (IdentityToken) -> PushCapture? = { t -> gatedCapture(t) }
    @Volatile var postImpl: suspend (Int, List<AddonPushItem>) -> PushOutcome = { _, _ -> PushOutcome.Delivered(200) }
    @Volatile var tokenImpl: () -> IdentityToken? = { IdentityGate.currentToken() }

    /** A list written before the stamp existed (legacy storage): no stamp. */
    fun store(slot: Int, vararg entries: AddonEntry) = kotlinx.atomicfu.locks.synchronized(lock) {
        storage[slot] = entries.toList()
        stamps.remove(slot)
    }
    fun stored(slot: Int): List<AddonEntry> = kotlinx.atomicfu.locks.synchronized(lock) { storage[slot].orEmpty() }
    fun stamp(slot: Int): String? = kotlinx.atomicfu.locks.synchronized(lock) { stamps[slot] }

    override fun currentToken(): IdentityToken? = tokenImpl()
    override fun context(): AddonProfileContext = ctx
    /** As the real port (AddonRepository.Ports): the stamp decides, an unstamped list is adopted. */
    override fun loadStored(slot: Int, rowId: String?): List<AddonEntry> {
        storageReads++
        log.add("read $slot")
        return kotlinx.atomicfu.locks.synchronized(lock) {
            when (AddonSlotStamp.read(stamps[slot], rowId)) {
                AddonSlotStamp.Read.Foreign -> emptyList()
                AddonSlotStamp.Read.Adopt -> { stamps[slot] = rowId!!; storage[slot].orEmpty() }
                AddonSlotStamp.Read.Own -> storage[slot].orEmpty()
            }
        }
    }
    override fun persist(slot: Int, list: List<AddonEntry>, rowId: String?) {
        persists++
        log.add("persist $slot ${list.map { it.manifestUrl }}")
        kotlinx.atomicfu.locks.synchronized(lock) {
            storage[slot] = list
            rowId?.let { stamps[slot] = it }
        }
    }
    override fun eraseStored(slot: Int) {
        log.add("erase $slot")
        kotlinx.atomicfu.locks.synchronized(lock) {
            storage.remove(slot)
            stamps.remove(slot)
        }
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

/** Router ports whose add-on hooks reach the test's owner. */
internal class OwnerRouterPorts(private val owner: AddonListOwner, private val log: EventLog, var active: () -> Int) : BarrierRouterPorts {
    var hook = true
    override fun launchSelect(slot: Int) = Unit
    override fun requestSlotRemoved(slot: Int, token: AccountToken) = Unit
    override suspend fun deleteActiveProfile(slot: Int, token: AccountToken): TransitionResult = error("not used")
    override fun activeSlot(): Int = active()
    override fun removeTrackers(slot: Int) = Unit
    override fun onProfilesPublished() {
        if (hook) owner.serve()
    }
    override suspend fun fencePushes(slot: Int): AddonPushFence? = owner.fencePushes(slot).also { log.add("fenced $slot ${it != null}") }
    override fun releaseFence(fence: AddonPushFence, afterDelete: Boolean) {
        log.add("release ${fence.slot} afterDelete=$afterDelete")
        owner.release(fence, afterDelete)
    }
    override fun eraseAddonSlot(slot: Int) = owner.eraseStored(slot)
}

class AddonListOwnerWiringTest {
    private var log = EventLog()
    private lateinit var ports: FakeOwnerPorts
    /** Tests that deliberately spin inside a section (to hold a race open) are exempt from the slow-section check. */
    private var allowSlow = false
    private lateinit var owner: AddonListOwner
    private val ui = MutableStateFlow(AddonsUiState())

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

    /** Router post-commit hook after a row change: the published list resets the owner at once (P20f). */
    @Test
    fun routerHookResetsAfterARowChange() = real {
        val guest = AccountKey.Guest("g")
        openAs(guest, 3, 1)
        ports.store(3, AddonEntry(A))
        owner.serve()
        assertEquals("row-r", st().key?.id?.rowId)
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        ports.ctx.rowId = "row-r2"
        ports.store(3, AddonEntry(B))
        router.publishPulledProfiles(emptyList(), AccountToken(guest, 1)) { null }
        assertEquals("row-r2", st().key?.id?.rowId)
        assertEquals(listOf(AddonEntry(B)), st().list)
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

    // ---- 9.2.10: the delete fence (9.2.7) -------------------------------------------------------------

    /** Delete fence: a push held in the transport is cancelled and joined before the delete request. */
    @Test
    fun deleteFenceCancelsAndJoinsBeforeTheRequest() = real {
        toServerApplied(AddonEntry(A))
        ports.postImpl = { _, _ -> delay(1_500); PushOutcome.Delivered(200) }
        owner.edit(toggle(A, false))
        eventually { log.all().contains("post start 3") }
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        assertTrue(router.aroundProfileDelete(3) { log.add("delete request"); true })
        val all = log.all()
        assertTrue(all.indexOf("post cancelled 3") in 0 until all.indexOf("delete request"), "$all")
        assertNotNull(st().fence, "the active slot's closure stays until the transition's Reset")
        owner.reset()
        assertNull(st().fence)
        ports.ctx.rowId = "row-new"
        ports.store(3)
        owner.serve()
        delay(1_800)
        assertTrue(log.all().none { it.startsWith("sent 3") }, "nothing from the old push: ${log.all()}")
    }

    /** A push that ignores cancellation for 2 s: logged, and the delete proceeds. */
    @Test
    fun deleteFenceJoinIsBoundedAtTwoSeconds() = real {
        toServerApplied(AddonEntry(A))
        ports.postImpl = { _, _ -> withContext(NonCancellable) { delay(2_600) }; PushOutcome.Delivered(200) }
        owner.edit(toggle(A, false))
        eventually { log.all().contains("post start 3") }
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        val start = TimeSource.Monotonic.markNow()
        assertTrue(router.aroundProfileDelete(3) { log.add("delete request"); true })
        val ms = start.elapsedNow().inWholeMilliseconds
        assertTrue(ms in 1_900..2_500, "bounded join: $ms ms")
        assertTrue(log.all().contains("delete request"))
    }

    /**
     * Fence-to-request interval (revision 22): after fencePushes and before the request, an edit
     * (E3) and a migration completion (M2) apply locally and admit nothing; the delete then fails →
     * admission reopens and exactly one push of the current list is sent.
     */
    @Test
    fun fenceToRequestIntervalAdmitsNothingThenOneOwedPush() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        val hold = CompletableDeferred<Unit>()
        ports.captureImpl = { t -> withContext(NonCancellable) { hold.await() }; ports.gatedCapture(t) }
        owner.serve()
        eventually { st().hydration is Hydration.Migrating }
        val migrating = st()
        val migrationTicket = OwnerTicket(IdentityGate.currentToken(), ListTicket(migrating.key!!, (migrating.hydration as Hydration.Migrating).id))
        assertEquals(ListResult.Applied, owner.edit(append(B))) // E4 during the migration
        delay(600) // the migration job is in its capture
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        val ok = router.aroundProfileDelete(3) {
            // Between fencePushes and the request.
            owner.migrationDone(migrationTicket, MigrationOutcome.Ok(migrating.revision)) // M2 (revision moved)
            assertEquals(Hydration.ServerApplied, st().hydration)
            assertEquals(ListResult.Applied, owner.edit(append(C))) // E3
            assertEquals(true, st().fence?.pushOwed)
            hold.complete(Unit)
            delay(800)
            assertTrue(log.all().none { it.startsWith("post start") }, "nothing admitted or sent while closed: ${log.all()}")
            log.add("delete request failed")
            false
        }
        assertFalse(ok)
        eventually { log.all().any { it.startsWith("sent 3") } }
        delay(700)
        val sends = log.all().filter { it.startsWith("sent 3") }
        assertEquals(listOf("sent 3 [$A=true, $B=true, $C=true]"), sends)
        assertTrue(log.all().indexOf(sends.single()) > log.all().indexOf("delete request failed"))
    }

    // ---- review r1 #1: a reused slot never inherits a deleted profile's add-ons ----------------------

    /** The stamp decision: null reader = no check (composeApp, read-only); unstamped = adopt; another row = empty. */
    @Test
    fun slotStampDecision() {
        assertEquals(AddonSlotStamp.Read.Own, AddonSlotStamp.read("row-a", null))
        assertEquals(AddonSlotStamp.Read.Own, AddonSlotStamp.read(null, null))
        assertEquals(AddonSlotStamp.Read.Adopt, AddonSlotStamp.read(null, "row-a"))
        assertEquals(AddonSlotStamp.Read.Own, AddonSlotStamp.read("row-a", "row-a"))
        assertEquals(AddonSlotStamp.Read.Foreign, AddonSlotStamp.read("row-a", "row-b"))
        val id = ListId(accountA, 1, "row-secondary")
        assertNull(AddonSlotStamp.rowFor(id, readOnly = true), "a sharing secondary never stamps or checks the primary's slot")
        assertEquals("row-secondary", AddonSlotStamp.rowFor(id, readOnly = false))
    }

    /** A legacy (unstamped) list is adopted by the current row once and stamped. */
    @Test
    fun legacyListIsAdoptedAndStamped() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Rows(listOf(AddonEntry(A))) }
        owner.serve()
        eventually { st().hydration == Hydration.ServerApplied }
        assertEquals(listOf(AddonEntry(A)), st().list)
        assertEquals("row-r", ports.stamp(3))
    }

    /**
     * Delete and recreate in the same slot: the successful delete erases the slot's stored list
     * inside its fence (before any release); the profile created next in the slot starts empty, its
     * empty server list settles (P3) and nothing is migrated or sent. Break: no erase in
     * `aroundProfileDelete` → the slot keeps the deleted profile's list.
     */
    @Test
    fun deleteThenRecreateInTheSameSlotStartsEmpty() = real {
        toServerApplied(AddonEntry(A))
        assertEquals("row-r", ports.stamp(3))
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        assertTrue(router.aroundProfileDelete(3) { log.add("delete request"); true })
        val all = log.all()
        assertTrue(all.indexOf("erase 3") > all.indexOf("delete request"), "erased after the successful request: $all")
        assertEquals(emptyList(), ports.stored(3))
        assertNull(ports.stamp(3))
        assertNotNull(st().fence, "erased inside the fence: the closure stays until the transition's Reset")
        ports.ctx.rowId = "row-new" // the next profile created in slot 3
        ports.fetchImpl = { PullData.Empty }
        owner.reset() // the delete's transition; its posted Serve bootstraps the new row
        owner.serve()
        eventually { owner.serverPullSettled.value }
        assertEquals(emptyList(), st().list)
        assertEquals(Hydration.ServerApplied, st().hydration, "P3")
        delay(700)
        assertTrue(log.all().none { it.startsWith("post start") }, "${log.all()}")
    }

    /** A failed delete erases nothing. */
    @Test
    fun failedDeleteKeepsTheStoredList() = real {
        toServerApplied(AddonEntry(A))
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        assertFalse(router.aroundProfileDelete(3) { false })
        assertEquals(listOf(AddonEntry(A)), ports.stored(3))
        assertTrue(log.all().none { it.startsWith("erase") })
    }

    /**
     * A changed row id seen on a profile pull (the profile was deleted and recreated in slot 3 on
     * another device, so this one never erased it): the drift resets, the new row reads the old
     * row's stamped list as empty, and the new profile's empty server list is not filled with the
     * old profile's add-ons. Break: ignore the stamp in `loadStored` → the old list is shown and
     * migrated to the new profile.
     */
    @Test
    fun rowChangeOnAProfilePullNeverShowsOrMigratesTheOldRowsList() = real {
        toServerApplied(AddonEntry(A))
        assertEquals("row-r", ports.stamp(3))
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        ports.fetchImpl = { PullData.Empty }
        ports.ctx.rowId = "row-r2"
        router.publishPulledProfiles(emptyList(), AccountToken(accountA, 1)) { null }
        assertEquals("row-r2", st().key?.id?.rowId)
        assertEquals(emptyList(), st().list)
        eventually { owner.serverPullSettled.value }
        assertEquals(Hydration.ServerApplied, st().hydration, "P3, not a migration")
        delay(700)
        assertTrue(log.all().none { it.startsWith("post start") }, "${log.all()}")
        owner.edit(append(B))
        assertEquals("row-r2", ports.stamp(3), "the new row's first persist stamps the slot")
    }

    /** A delete of another slot leaves the active slot's pending push alone. */
    @Test
    fun deleteOfADifferentSlotKeepsTheActivePush() = real {
        toServerApplied(AddonEntry(A))
        owner.edit(toggle(A, false))
        val router = BarrierProfileIdentityRouter(OwnerRouterPorts(owner, log) { 3 })
        assertTrue(router.aroundProfileDelete(5) { log.add("delete request"); true })
        eventually { log.all().contains("sent 3 [$A=false]") }
        assertNull(st().fence)
    }

    /** 9.2.11: a migration the fence cancels completes (M3): Local, lastPull Failed, within the join. */
    @Test
    fun fenceCancelledMigrationSettles() = real {
        ports.store(3, AddonEntry(A))
        ports.fetchImpl = { PullData.Empty }
        ports.captureImpl = { delay(10_000); null }
        owner.serve()
        eventually { st().hydration is Hydration.Migrating }
        delay(600) // in the capture
        val start = TimeSource.Monotonic.markNow()
        assertNotNull(owner.fencePushes(3))
        assertTrue(start.elapsedNow().inWholeMilliseconds < 1_500)
        assertEquals(Hydration.Local, st().hydration)
        assertEquals(PullOutcome.Failed, st().lastPull)
        assertTrue(owner.serverPullSettled.value)
    }

    // ---- 9.2.10: sharing, streams, composition ---------------------------------------------------------

    /** Sharing secondary (composeApp's context shape): every edit path is ReadOnly; nothing persisted or sent (P20j). */
    @Test
    fun sharingSecondaryNeverEditsPersistsOrSends() = real {
        ports.ctx.slotOf = { 3 }
        ports.ctx.indexOf = { 3 }
        ports.ctx.sharing = true
        ports.ctx.rowId = null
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
        }
        case("capture refused", { ports.captureImpl = { null } })
        case("dispatch dropped", { ports.captureImpl = { t -> ports.gatedCapture(t).also { staleAfterCapture() } } })
        case("send failed", { ports.postImpl = { _, _ -> PushOutcome.Failed(PushFailure.Status(503, 0)) } })
        case("cancelled", { ports.captureImpl = { delay(10_000); null } }) {
            delay(600)
            owner.fencePushes(3)
        }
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
