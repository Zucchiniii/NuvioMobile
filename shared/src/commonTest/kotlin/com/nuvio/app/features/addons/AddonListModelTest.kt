package com.nuvio.app.features.addons

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileAddonContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/*
 * docs/batch-scope-identity-spec.md 9.2.4, "What the test asserts":
 *  (1) the full product of the abstract states and events: exactly one outcome per pair, and
 *      `reduce` returns the table-as-data's step;
 *  (2) the canonical reachable walk with H1–H6 after every step;
 *  (3) the scenario table, written from the protections against a small effect simulator, not
 *      against the table.
 * Also the semantics of `AddonSyncGuardsTest`'s `shouldBlockUnhydratedAddonPush` cases (H2 now).
 */
class AddonListModelTest {

    // -----------------------------------------------------------------------------------------
    // Representatives (9.2.4 "Abstraction for the exhaustive test")
    // -----------------------------------------------------------------------------------------

    private val entryA = AddonEntry("https://a.example/manifest.json")
    private val entryB = AddonEntry("https://b.example/manifest.json", enabled = false)
    private val listA = listOf(entryA)
    private val listB = listOf(entryB)
    private val empty = emptyList<AddonEntry>()

    private val identity = ListOp { it }
    private val toA = ListOp { listA }
    private val toB = ListOp { listB }

    private class World(val account: AccountKey, val readOnly: Boolean) {
        val i = ListId(account, 3)
        /** I′: the effective slot after a sharing change (9.2.4, revision 26). */
        val i2 = ListId(account, 1)
        val k = ListKey(i, 5)
        override fun toString() = "World(${account::class.simpleName}, readOnly=$readOnly)"
    }

    private val worlds = listOf(AccountKey.Account("a"), AccountKey.Guest("g")).flatMap { acct ->
        listOf(false, true).map { World(acct, it) }
    }

    private fun abstractStates(w: World): List<ListState> {
        val out = ArrayList<ListState>(1152)
        for (key in listOf(null, w.k))
            for (h in listOf(Hydration.None, Hydration.Local, Hydration.ServerApplied, Hydration.Migrating(7)))
                for (list in listOf(empty, listA, listB))
                    for (server in listOf(null, Reservation(7, 10), Reservation(7, 9)))
                        for (lastPull in listOf(null, PullOutcome.Applied, PullOutcome.Empty, PullOutcome.Failed))
                            for (owed in listOf(false, true))
                                for (carry in listOf(false, true))
                                    out += ListState(key, 5, h, list, 10, server, owed, lastPull, 8, carry)
        return out
    }

    /** The 198 (admission, event) pairs of 9.2.4. */
    private fun abstractEvents(w: World): List<Pair<ListAdmission?, ListEvent>> {
        val out = ArrayList<Pair<ListAdmission?, ListEvent>>(198)
        val refused = ListAdmission.Refused
        val atI = ListAdmission.Admitted(w.i, w.readOnly)
        val ticketKeys = listOf(w.k, ListKey(w.i, 4), ListKey(w.i2, 5))
        val ids = listOf(7L, 6L)
        out += null to ListEvent.Reset
        for (adm in listOf(true, false)) for (cur in listOf(w.i, w.i2)) for (stored in listOf(empty, listA)) {
            out += (if (adm) ListAdmission.Admitted(cur, w.readOnly) else refused) to ListEvent.Serve(stored)
        }
        out += ListAdmission.Admitted(w.i, w.readOnly) to ListEvent.BeginPull
        out += ListAdmission.Admitted(w.i2, w.readOnly) to ListEvent.BeginPull
        out += refused to ListEvent.BeginPull
        val pullData = listOf(PullData.Rows(listA), PullData.Rows(listB), PullData.Rows(empty), PullData.Empty, PullData.Failed, PullData.Cancelled)
        for (adm in listOf(atI, refused)) for (key in ticketKeys) for (id in ids) for (d in pullData) {
            out += adm to ListEvent.PullResult(ListTicket(key, id), d)
        }
        val mig = listOf(MigrationOutcome.Ok(10), MigrationOutcome.Ok(9), MigrationOutcome.Failed, MigrationOutcome.Cancelled)
        for (adm in listOf(atI, refused)) for (key in ticketKeys) for (id in ids) for (o in mig) {
            out += adm to ListEvent.MigrationDone(ListTicket(key, id), o)
        }
        for (adm in listOf(true, false)) for (key in ticketKeys) for (cur in listOf(w.i, w.i2)) {
            val a = if (adm) ListAdmission.Admitted(cur, w.readOnly) else refused
            out += a to ListEvent.Edit(ListTicket(key), identity)
            out += a to ListEvent.Edit(ListTicket(key), identity, supersede = true)
            out += a to ListEvent.Edit(ListTicket(key), toA)
            out += a to ListEvent.Edit(ListTicket(key), toB)
        }
        for (adm in listOf(atI, refused)) for (key in ticketKeys) {
            out += adm to ListEvent.Dispatch(ListTicket(key), DispatchKind.Ordinary(listA))
        }
        for (adm in listOf(atI, refused)) for (key in ticketKeys) for (id in ids) {
            out += adm to ListEvent.Dispatch(ListTicket(key, id), DispatchKind.Migration)
        }
        return out
    }

    /** Events this file adds beyond the 198: reads and the settle check (9 events). */
    private fun extraEvents(w: World): List<Pair<ListAdmission?, ListEvent>> {
        val refused = ListAdmission.Refused
        val admits = listOf(ListAdmission.Admitted(w.i, w.readOnly), ListAdmission.Admitted(w.i2, w.readOnly), refused)
        return buildList<Pair<ListAdmission?, ListEvent>> {
            admits.forEach { add(it to ListEvent.Read) }
            for (a in listOf(admits[0], refused)) for ((g, r) in listOf(5L to 10L, 5L to 9L, 4L to 10L)) add(a to ListEvent.CheckSettled(g, r))
        }
    }

    private enum class Category { Refusal, DriftThenRow, StaleDrop, Row }

    private fun category(d: ListDecision): Category = when {
        d.outcome is ListOutcome.Refused || (d.outcome as? ListOutcome.Row)?.row == ListRow.V1 -> Category.Refusal
        d.drifted -> Category.DriftThenRow
        d.outcome == ListOutcome.Stale -> Category.StaleDrop
        else -> Category.Row
    }

    // -----------------------------------------------------------------------------------------
    // (1) Full product
    // -----------------------------------------------------------------------------------------

    @Test
    fun fullProductHasExactlyOneOutcomeAndReduceMatchesTheTable() {
        var pairs = 0L
        val rowsHit = mutableSetOf<ListRow>()
        val categories = mutableMapOf<Category, Long>()
        var states = 0
        var events = 0
        for (w in worlds) {
            val ss = abstractStates(w)
            val es = abstractEvents(w)
            states += ss.size
            events = es.size
            for (s in ss) for ((adm, ev) in es) {
                pairs++
                val (_, found) = AddonListTable.matching(s, adm, ev)
                if (found.size != 1) fail("$w: ${found.size} table lines for $ev / $adm on $s: ${found.map { it.name }}")
                val expected = AddonListTable.step(s, adm, ev)
                val actual = AddonListModel.reduce(s, adm, ev)
                if (expected != actual) fail("$w: reduce differs from the table for $ev / $adm on $s\n table:  $expected\n reduce: $actual")
                categories[category(actual.decision)] = (categories[category(actual.decision)] ?: 0) + 1
                (actual.decision.outcome as? ListOutcome.Row)?.let { rowsHit += it.row }
            }
        }
        assertEquals(4_608, states)
        assertEquals(198, events)
        assertEquals(912_384L, pairs)
        assertEquals(26, ListRow.TableRows.size)
        assertEquals(Category.entries.toSet(), categories.keys, "every outcome category occurs")
        assertEquals(ListRow.TableRows.toSet(), rowsHit.intersect(ListRow.TableRows.toSet()), "all 26 rows are reached")
    }

    @Test
    fun extraEventsHaveExactlyOneOutcomeAndReduceMatchesTheTable() {
        val rowsHit = mutableSetOf<ListRow>()
        for (w in worlds) for (s in abstractStates(w)) for ((adm, ev) in extraEvents(w)) {
            val (_, found) = AddonListTable.matching(s, adm, ev)
            if (found.size != 1) fail("$w: ${found.size} table lines for $ev / $adm on $s: ${found.map { it.name }}")
            val expected = AddonListTable.step(s, adm, ev)
            val actual = AddonListModel.reduce(s, adm, ev)
            if (expected != actual) fail("$w: reduce differs from the table for $ev / $adm on $s\n table:  $expected\n reduce: $actual")
            (actual.decision.outcome as? ListOutcome.Row)?.let { rowsHit += it.row }
        }
        assertEquals(9, extraEvents(worlds.first()).size)
        assertEquals(setOf(ListRow.Q1, ListRow.Q2, ListRow.C1, ListRow.C2), rowsHit - ListRow.TableRows.toSet())
    }

    // -----------------------------------------------------------------------------------------
    // (2) Canonical reachable walk, H1–H6 after every step
    // -----------------------------------------------------------------------------------------

    private fun other(w: World, id: ListId) = if (id == w.i) w.i2 else w.i

    /** 9.2.4 "Canonical form": generation → 5, current reservation → 7 (older → 6), revision → 10, nextId → 8. */
    private fun canonical(s: ListState): ListState {
        fun id(x: Long) = if (x == s.nextId - 1) 7L else 6L
        return s.copy(
            key = s.key?.let { it.copy(generation = if (it.generation == s.generation) 5 else 4) },
            generation = 5,
            revision = 10,
            server = s.server?.let { Reservation(id(it.id), if (it.revisionAtStart == s.revision) 10 else 9) },
            hydration = (s.hydration as? Hydration.Migrating)?.let { Hydration.Migrating(id(it.id)) } ?: s.hydration,
            nextId = 8,
        )
    }

    private fun walkEvents(w: World, s: ListState): List<Pair<ListAdmission?, ListEvent>> {
        val g = s.generation
        val id0 = s.key?.id ?: w.i
        val keys = listOf(ListKey(id0, g), ListKey(id0, g - 1), ListKey(other(w, id0), g))
        val ids = listOf(s.nextId - 1, s.nextId - 2)
        val refused = ListAdmission.Refused
        val admits = listOf(ListAdmission.Admitted(id0, w.readOnly), ListAdmission.Admitted(other(w, id0), w.readOnly), refused)
        val same = listOf(admits[0], refused)
        return buildList<Pair<ListAdmission?, ListEvent>> {
            add(null to ListEvent.Reset)
            for (a in admits) for (stored in listOf(empty, listA)) add(a to ListEvent.Serve(stored))
            admits.forEach { add(it to ListEvent.BeginPull) }
            for (a in same) for (k in keys) for (i in ids) {
                for (d in listOf(PullData.Rows(listA), PullData.Rows(listB), PullData.Empty, PullData.Failed, PullData.Cancelled)) {
                    add(a to ListEvent.PullResult(ListTicket(k, i), d))
                }
                for (o in listOf(MigrationOutcome.Ok(s.revision), MigrationOutcome.Ok(s.revision - 1), MigrationOutcome.Failed, MigrationOutcome.Cancelled)) {
                    add(a to ListEvent.MigrationDone(ListTicket(k, i), o))
                }
                add(a to ListEvent.Dispatch(ListTicket(k, i), DispatchKind.Migration))
            }
            for (a in admits) for (k in keys) {
                add(a to ListEvent.Edit(ListTicket(k), identity))
                add(a to ListEvent.Edit(ListTicket(k), identity, supersede = true))
                add(a to ListEvent.Edit(ListTicket(k), toA))
                add(a to ListEvent.Edit(ListTicket(k), toB))
                add(a to ListEvent.Dispatch(ListTicket(k), DispatchKind.Ordinary(s.list)))
            }
            admits.forEach { add(it to ListEvent.Read) }
            for (a in same) {
                add(a to ListEvent.CheckSettled(g, s.revision))
                add(a to ListEvent.CheckSettled(g, s.revision - 1))
            }
        }
    }

    // P5b (revision 27) moves Local → ServerApplied and sets lastPull, so it joins H1's and H5's lists.
    private val h1Rows = setOf(ListRow.R1, ListRow.V2, ListRow.P1, ListRow.P3, ListRow.P4, ListRow.P5b, ListRow.M1, ListRow.M2, ListRow.M3, ListRow.E3, ListRow.E4)
    private val h5Rows = setOf(ListRow.R1, ListRow.P1, ListRow.P3, ListRow.P5, ListRow.P5b, ListRow.P6, ListRow.M1, ListRow.M2, ListRow.M3)
    private val carrySetRows = setOf(ListRow.P1, ListRow.P3, ListRow.P4, ListRow.P5, ListRow.P5b, ListRow.M1, ListRow.M2)

    /** Step 4's drift reset: R1 keeping the migration carry (H7). */
    private fun resetOf(s: ListState) =
        AddonListModel.reduce(s, null, ListEvent.Reset).state.copy(pullAppliedSinceSelection = s.pullAppliedSinceSelection)

    private fun ticketsOf(fx: List<ListEffect>): List<ListTicket> = fx.mapNotNull {
        when (it) {
            is ListEffect.FetchServer -> it.ticket
            is ListEffect.MigrationPush -> it.ticket
            is ListEffect.Push -> it.ticket
            else -> null
        }
    }

    private fun checkInvariants(w: World, pre: ListState, adm: ListAdmission?, ev: ListEvent, st: ListStep) {
        val post = st.state
        val d = st.decision
        val base = if (d.drifted) resetOf(pre) else pre
        val out = d.outcome
        val row = (out as? ListOutcome.Row)?.row
        val m3Exception = out is ListOutcome.Refused && out.m3
        val ctx = "$w $ev / $adm\n pre:  $pre\n post: $post\n step: $d ${st.effects} ${st.result}"

        // H1: list and hydration change only in the listed rows (a drift is R1).
        if (base.list != post.list || base.hydration != post.hydration) {
            assertTrue(row in h1Rows || m3Exception, "H1: list/hydration changed outside R1, V2, P1, P3, P4, M1–M3, E3, E4: $ctx")
        }
        // H1: nothing persisted or sent for a key other than state.key.
        st.effects.filterIsInstance<ListEffect.Persist>().forEach {
            assertEquals(post.key?.id?.slot, it.slot, "H1: persisted for a slot other than state.key's: $ctx")
        }
        st.effects.filterIsInstance<ListEffect.StartRefreshes>().forEach {
            assertEquals(post.key, it.key, "H1: refreshes started for a key other than state.key: $ctx")
        }
        ticketsOf(st.effects).forEach { assertEquals(post.key, it.key, "H1: work launched for a key other than state.key: $ctx") }
        // H1: a refused or stale event changes nothing but its own reservation and owedInit.
        if (out is ListOutcome.Refused || out == ListOutcome.Stale || row == ListRow.V1) {
            var cmp = post.copy(server = base.server, owedInit = base.owedInit)
            if (m3Exception) cmp = cmp.copy(hydration = base.hydration, lastPull = base.lastPull)
            assertEquals(base, cmp, "H1: a refused or stale event changed more than its reservation and owedInit: $ctx")
            assertTrue(post.server == base.server || post.server == null, "H1: a refused or stale event created a reservation: $ctx")
            val rowEffects = if (d.drifted) st.effects.drop(3) else st.effects // the drift's own R1 effects come first
            assertTrue(rowEffects.all { it is ListEffect.Log }, "H1: a refused or stale event launched work: $ctx")
        }
        // H2: sends.
        val send = st.result as? ListResult.Send
        if (send != null) {
            val dispatch = assertIs<ListEvent.Dispatch>(ev, "H2: a Send from a non-dispatch: $ctx")
            if (send.revision == null) {
                assertTrue(base.hydration == Hydration.ServerApplied && !w.readOnly, "H2: an ordinary Send without ServerApplied and write access: $ctx")
            } else {
                val h = base.hydration
                assertTrue(h is Hydration.Migrating && dispatch.ticket.reservation == h.id, "H2: a migration Send without a matching Migrating id: $ctx")
                assertTrue(!w.readOnly, "H2 (review r1 #2): a migration Send while read-only: $ctx")
            }
        }
        // H2 (review r1 #2): no migration is admitted while read-only (P20j).
        if (w.readOnly) {
            assertTrue(st.effects.none { it is ListEffect.MigrationPush }, "H2: a migration admitted while read-only: $ctx")
        }
        // H3: a pull reserved before an edit made while ServerApplied never replaces it.
        if (row == ListRow.P1 && base.hydration == Hydration.ServerApplied) {
            assertEquals(base.revision, base.server?.revisionAtStart, "H3: a pull replaced an edit made after its reservation: $ctx")
        }
        // H4: liveness.
        if (post.hydration == Hydration.None) assertTrue(post.owedInit, "H4: hydration None without the debt recorded: $ctx")
        if (row == ListRow.R1 || d.drifted) assertTrue(ListEffect.PostServe in st.effects, "H4: a reset posted no Serve: $ctx")
        // H5: lastPull changes only in the listed rows.
        if (base.lastPull != post.lastPull) {
            assertTrue(row in h5Rows || m3Exception, "H5: lastPull changed outside R1, P1, P3, P5, P6, M1–M3: $ctx")
        }
        // H6: reservations.
        post.server?.let {
            assertTrue(AddonListRules.isReservable(post.hydration), "H6: a reservation with hydration ${post.hydration}: $ctx")
            assertTrue(it.id < post.nextId, "H6: a live reservation id not below nextId: $ctx")
        }
        (post.hydration as? Hydration.Migrating)?.let { assertTrue(it.id < post.nextId, "H6: a Migrating id not below nextId: $ctx") }
        assertTrue(post.nextId >= pre.nextId, "H6: nextId went backwards: $ctx")
        // H7 (revision 27): a migration starts only when no pull has applied since the last Reset,
        // and only the Reset event clears the carry (a drift reset keeps it).
        if (row == ListRow.P4) assertFalse(base.pullAppliedSinceSelection, "H7: a migration after a pull applied: $ctx")
        if (pre.pullAppliedSinceSelection && !post.pullAppliedSinceSelection) {
            assertEquals(ListEvent.Reset, ev, "H7: the carry cleared by something other than the Reset event: $ctx")
        }
        if (!base.pullAppliedSinceSelection && post.pullAppliedSinceSelection) {
            assertTrue(row in carrySetRows, "H7: the carry set outside P1, P3, P4, P5, P5b, M1, M2: $ctx")
        }
    }

    @Test
    fun canonicalReachableWalkKeepsH1ToH6() {
        var total = 0
        var transitions = 0L
        val rowsHit = mutableSetOf<ListRow>()
        for (w in worlds) {
            val start = canonical(ListState.Initial)
            val seen = mutableSetOf(start)
            val queue = ArrayDeque(listOf(start))
            while (queue.isNotEmpty()) {
                val s = queue.removeFirst()
                for ((adm, ev) in walkEvents(w, s)) {
                    val st = AddonListModel.reduce(s, adm, ev)
                    transitions++
                    checkInvariants(w, s, adm, ev, st)
                    (st.decision.outcome as? ListOutcome.Row)?.let { rowsHit += it.row }
                    val c = canonical(st.state)
                    if (seen.add(c)) queue.addLast(c)
                }
            }
            assertTrue(seen.size <= 2_304, "$w: walk grew past the abstract bound: ${seen.size}")
            total += seen.size
        }
        assertTrue(total > 0 && transitions > 0)
        // Every row a real sequence can reach is reached. E1 needs a matching key with hydration
        // None, which no reachable state has (V2 is the only row that sets a key, and it sets Local).
        val unreachable = setOf(ListRow.E1)
        assertEquals(ListRow.entries.toSet() - unreachable, rowsHit - unreachable)
    }

    // -----------------------------------------------------------------------------------------
    // (3) Scenarios, from the protections (a small effect simulator, independent of the table)
    // -----------------------------------------------------------------------------------------

    private val acct = AccountKey.Account("a")
    private val idA = ListId(acct, 3)
    private val idNewRow = ListId(acct, 4)
    /** The effective slot of a sharing secondary (it reads the primary's slot 1). */
    private val idShared = ListId(acct, 1)

    /** Executes effects the way the owner would, with an in-memory storage and server per slot. */
    private class Sim(var cur: ListId, var readOnly: Boolean = false) {
        var state = ListState.Initial
        var admitted = true
        val storage = mutableMapOf<Int, List<AddonEntry>>()
        val server = mutableMapOf<Int, List<AddonEntry>>()
        val fetches = mutableListOf<ListTicket>()
        val migrations = mutableListOf<ListTicket>()
        val pending = mutableMapOf<Int, ListEffect.Push>()
        val pushesScheduled = mutableListOf<ListEffect.Push>()
        val sent = mutableListOf<Pair<Int, List<AddonEntry>>>()
        var retries = 0
        var postedServes = 0
        var bootstraps = 0
        val log = mutableListOf<ListStep>()

        fun admission(): ListAdmission = if (admitted) ListAdmission.Admitted(cur, readOnly) else ListAdmission.Refused

        fun apply(ev: ListEvent, adm: ListAdmission? = admission()): ListStep {
            val noAdm = ev == ListEvent.Reset
            val st = AddonListModel.reduce(state, if (noAdm) null else adm, ev)
            state = st.state
            log += st
            if ((st.decision.outcome as? ListOutcome.Row)?.row == ListRow.V2) bootstraps++
            for (fx in st.effects) when (fx) {
                is ListEffect.Persist -> storage[fx.slot] = fx.list
                is ListEffect.FetchServer -> fetches += fx.ticket
                is ListEffect.MigrationPush -> migrations += fx.ticket
                is ListEffect.Push -> { pending[fx.ticket.key.id.slot] = fx; pushesScheduled += fx }
                is ListEffect.DropPendingPushes -> pending.clear()
                ListEffect.RetryPull -> retries++
                ListEffect.PostServe -> postedServes++
                is ListEffect.StartRefreshes, is ListEffect.ClearBookAndHealth, is ListEffect.Log -> Unit
            }
            return st
        }

        fun serve() = apply(ListEvent.Serve(storage[cur.slot].orEmpty()))

        /** The fetch effect: the server's rows for the ticket's slot. */
        fun completePull(t: ListTicket = fetches.last(), data: PullData? = null): ListStep {
            val rows = server[t.key.id.slot].orEmpty()
            return apply(ListEvent.PullResult(t, data ?: if (rows.isEmpty()) PullData.Empty else PullData.Rows(rows)))
        }

        /** The migration job's dispatch: returns the revision sent, or null on Drop. */
        fun dispatchMigration(t: ListTicket = migrations.last()): Long? {
            val r = apply(ListEvent.Dispatch(t, DispatchKind.Migration)).result
            return if (r is ListResult.Send) {
                server[t.key.id.slot] = r.list
                sent += t.key.id.slot to r.list
                r.revision
            } else {
                null
            }
        }

        /** The ordinary push job after its debounce. */
        fun flushPush(push: ListEffect.Push): ListResult? {
            val r = apply(ListEvent.Dispatch(push.ticket, DispatchKind.Ordinary(push.snapshot))).result
            if (r is ListResult.Send) {
                server[push.ticket.key.id.slot] = r.list
                sent += push.ticket.key.id.slot to r.list
            }
            pending.remove(push.ticket.key.id.slot)
            return r
        }

        fun ticket() = ListTicket(state.key!!)

        /** Bootstrap to ServerApplied with [rows] on the server. */
        fun hydrated(rows: List<AddonEntry>): Sim {
            server[cur.slot] = rows
            serve()
            completePull()
            check(state.hydration == Hydration.ServerApplied)
            return this
        }
    }

    private fun outcome(st: ListStep) = st.decision.outcome

    @Test
    fun scenarioSignedInBootstrapMigratesLocalListToEmptyServer() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.serve()
        assertEquals(Hydration.Local, sim.state.hydration)
        assertEquals(listA, sim.state.list)
        sim.completePull()
        assertIs<Hydration.Migrating>(sim.state.hydration)
        val rev = assertNotNull(sim.dispatchMigration())
        assertEquals(listA, sim.server[3])
        sim.apply(ListEvent.MigrationDone(sim.migrations.last(), MigrationOutcome.Ok(rev)))
        assertEquals(Hydration.ServerApplied, sim.state.hydration)
        assertEquals(listA, sim.state.list)
        assertTrue(sim.pending.isEmpty())
    }

    @Test
    fun scenarioBootstrapTakesServerRowsAndSendsNothing() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.server[3] = listB
        sim.serve()
        sim.completePull()
        assertEquals(listB, sim.state.list)
        assertEquals(Hydration.ServerApplied, sim.state.hydration)
        assertEquals(listB, sim.storage[3])
        assertTrue(sim.sent.isEmpty() && sim.migrations.isEmpty() && sim.pushesScheduled.isEmpty())
    }

    /** Revision 26: a sharing change (effective slot 3 → 1) is a drift; the pending dispatch is dropped. */
    @Test
    fun scenarioSharingChangeResetsAndDropsThePendingDispatch() {
        val sim = Sim(idA).hydrated(listA)
        sim.storage[1] = listB
        sim.apply(ListEvent.Edit(sim.ticket(), ListOp { listA + entryB }))
        val push = sim.pending.getValue(3)
        sim.cur = idShared // slot 3 starts using the primary's add-ons (the router's hook runs Serve)
        sim.readOnly = true
        val st = sim.serve()
        assertTrue(st.decision.drifted)
        assertTrue(sim.pending.isEmpty())
        assertEquals(idShared, sim.state.key?.id)
        assertEquals(listB, sim.state.list, "Serve reads slot 1")
        assertEquals(ListResult.Drop, sim.flushPush(push))
        assertTrue(sim.sent.isEmpty(), "nothing sent for slot 3")
    }

    /** Revision 26 (decision AU): a replaced or dropped row in the same slot is no drift; the pending push is sent. */
    @Test
    fun scenarioRowChangeInTheSameSlotIsNotADrift() {
        val sim = Sim(idA).hydrated(listA)
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        val push = sim.pending.getValue(3)
        val generation = sim.state.generation
        val st = sim.serve() // the hook's Serve after a publication that replaced slot 3's row: cur is unchanged
        assertFalse(st.decision.drifted)
        assertEquals(ListOutcome.Row(ListRow.V3), outcome(st))
        assertEquals(generation, sim.state.generation)
        assertEquals(ListResult.Send(listB, null), sim.flushPush(push))
        assertEquals(listOf(3 to listB), sim.sent)
    }

    /**
     * Revision 27 (the migration carry, H7/P20r): a sharing secondary whose row is dropped moves to
     * its own slot after a pull had applied: the drift reset keeps the carry, so the empty pull of
     * slot 3 is P5b (its stored list kept, ServerApplied), never a migration.
     */
    @Test
    fun scenarioDriftAfterAnAppliedPullNeverMigrates() {
        val sim = Sim(idShared, readOnly = true).hydrated(listB)
        assertTrue(sim.state.pullAppliedSinceSelection)
        sim.storage[3] = listA
        sim.cur = idA // the row is gone: the effective slot is the profile's own
        sim.readOnly = false
        val st = sim.serve()
        assertTrue(st.decision.drifted)
        assertTrue(sim.state.pullAppliedSinceSelection, "the drift reset keeps the carry")
        assertEquals(listA, sim.state.list)
        assertEquals(ListOutcome.Row(ListRow.P5b), outcome(sim.completePull()))
        assertEquals(Hydration.ServerApplied, sim.state.hydration)
        assertEquals(PullOutcome.Empty, sim.state.lastPull)
        assertEquals(listA, sim.state.list)
        assertTrue(sim.migrations.isEmpty() && sim.sent.isEmpty(), "no migration")
        // Only a selection's Reset clears it: the next bootstrap migrates again.
        sim.apply(ListEvent.Reset)
        assertFalse(sim.state.pullAppliedSinceSelection)
        sim.serve()
        assertEquals(ListOutcome.Row(ListRow.P4), outcome(sim.completePull()))
    }

    /**
     * 9.2.10 `identityProjection` (pure): the profile contexts tvOS publishes, projected to the
     * list's identity. Row id, name and avatar never matter; account, slot and (for a secondary)
     * the sharing flag do.
     */
    @Test
    fun identityProjection() {
        val a = AccountKey.Account("a")
        fun project(account: AccountKey, slot: Int, row: NuvioProfile?) = AddonListOwner.identity(account, ProfileAddonContext(slot, row))
        val base = NuvioProfile(id = "row-1", profileIndex = 3, name = "Kid", avatarColorHex = "#111111")
        val sameIdentity = listOf(
            base.copy(id = "row-2"),
            base.copy(name = "Renamed"),
            base.copy(avatarColorHex = "#222222", avatarId = "fox", avatarUrl = "https://x.invalid/a.png"),
            base.copy(id = "row-3", name = "Other", avatarId = "owl"),
        )
        val baseId = project(a, 3, base)
        assertEquals(ListId(a, 3), baseId)
        sameIdentity.forEach { assertEquals(baseId, project(a, 3, it), "$it") }
        val shared = base.copy(usesPrimaryAddons = true)
        assertEquals(ListId(a, 1), project(a, 3, shared))
        sameIdentity.forEach { assertEquals(ListId(a, 1), project(a, 3, it.copy(usesPrimaryAddons = true)), "$it sharing") }
        // A missing row (deleted elsewhere) projects to the slot itself, like an unshared row.
        assertEquals(baseId, project(a, 3, null))
        val different = listOf(
            project(AccountKey.Account("b"), 3, base),
            project(AccountKey.Guest("g"), 3, base),
            project(a, 4, base.copy(profileIndex = 4)),
            project(a, 3, shared),
        )
        different.forEach { assertTrue(it != baseId, "$it differs from $baseId") }
        // The primary's own flag never moves it (only a secondary reads the primary's slot).
        val primary = NuvioProfile(id = "p", profileIndex = 1)
        assertEquals(project(a, 1, primary), project(a, 1, primary.copy(usesPrimaryAddons = true)))
    }

    @Test
    fun scenarioOldAccountTokenIsRefusedWithoutDriftReadOrSend() {
        val sim = Sim(idA).hydrated(listA)
        val oldTicket = sim.ticket()
        val before = sim.state
        sim.admitted = false // the gate refuses the old account's token
        assertEquals(ListResult.NotReady, sim.apply(ListEvent.Edit(oldTicket, toB)).result)
        assertEquals(ListResult.Drop, sim.apply(ListEvent.Dispatch(oldTicket, DispatchKind.Ordinary(listB))).result)
        assertEquals(ListResult.IdentityChanged, sim.apply(ListEvent.Read).result)
        sim.log.takeLast(3).forEach {
            assertIs<ListOutcome.Refused>(outcome(it))
            assertFalse(it.decision.drifted)
            assertTrue(it.effects.isEmpty())
        }
        assertEquals(before, sim.state)
        assertTrue(sim.sent.isEmpty() && sim.storage[3] == listA)
    }

    @Test
    fun scenarioInstallSpanningASwitchIsNotReadyAndWritesNeitherSlot() {
        val sim = Sim(idA).hydrated(listA)
        sim.storage[4] = listB
        val ticket = sim.ticket() // taken before the manifest fetch
        sim.apply(ListEvent.Reset)
        sim.cur = idNewRow
        sim.serve()
        val st = sim.apply(ListEvent.Edit(ticket, ListOp { it + AddonEntry("https://new.example/manifest.json") }))
        assertEquals(ListResult.NotReady, st.result)
        assertEquals(listA, sim.storage[3])
        assertEquals(listB, sim.storage[4])
        assertEquals(listB, sim.state.list)
    }

    @Test
    fun scenarioEditDuringAReservedPullStaysAndRetriesOnce() {
        val sim = Sim(idA).hydrated(listA)
        sim.apply(ListEvent.BeginPull)
        val pull = sim.fetches.last()
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        sim.completePull(pull, PullData.Rows(listA))
        assertEquals(listB, sim.state.list, "the edit stays")
        assertEquals(1, sim.retries)
    }

    @Test
    fun scenarioStaleCompletionAfterReallocationIsDropped() {
        val sim = Sim(idA).hydrated(listA)
        sim.apply(ListEvent.BeginPull)
        val pull7 = sim.fetches.last()
        sim.completePull(pull7, PullData.Cancelled)
        sim.apply(ListEvent.BeginPull)
        val pull8 = sim.fetches.last()
        assertTrue(pull8.reservation != pull7.reservation)
        assertEquals(ListOutcome.Stale, outcome(sim.completePull(pull7, PullData.Rows(listB))))
        assertEquals(listA, sim.state.list)
        assertEquals(ListOutcome.Row(ListRow.P1), outcome(sim.completePull(pull8, PullData.Rows(listB))))
        assertEquals(listB, sim.state.list)
    }

    @Test
    fun scenarioEditDuringMigrationBeforeDispatchIsCarriedByTheMigrationSend() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.serve()
        sim.completePull()
        val st = sim.apply(ListEvent.Edit(sim.ticket(), toB))
        assertEquals(ListResult.Applied, st.result)
        assertTrue(sim.pushesScheduled.isEmpty())
        val rev = assertNotNull(sim.dispatchMigration())
        assertEquals(listB, sim.server[3])
        sim.apply(ListEvent.MigrationDone(sim.migrations.last(), MigrationOutcome.Ok(rev)))
        assertTrue(sim.pushesScheduled.isEmpty(), "no ordinary push needed")
        assertEquals(Hydration.ServerApplied, sim.state.hydration)
    }

    @Test
    fun scenarioEditDuringMigrationAfterDispatchIsOneOrdinaryPush() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.serve()
        sim.completePull()
        val rev = assertNotNull(sim.dispatchMigration())
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        sim.apply(ListEvent.MigrationDone(sim.migrations.last(), MigrationOutcome.Ok(rev)))
        assertEquals(1, sim.pushesScheduled.size)
        assertEquals(ListResult.Send(listB, null), sim.flushPush(sim.pending.getValue(3)))
        assertEquals(listB, sim.server[3])
    }

    /**
     * W3a review r3 #1 (base: `pulledFromServer = true` before the migration RPC): P4 sets the
     * carry, so a failed migration is not retried by the next empty pull. That pull is P5b: the
     * local list (with the edit made meanwhile) is kept and becomes ServerApplied; nothing is sent.
     */
    @Test
    fun scenarioMigrationFailedKeepsEditsAndTheNextEmptyPullDoesNotMigrateAgain() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.serve()
        assertEquals(ListOutcome.Row(ListRow.P4), outcome(sim.completePull()))
        assertTrue(sim.state.pullAppliedSinceSelection, "P4 sets the carry")
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        sim.apply(ListEvent.MigrationDone(sim.migrations.last(), MigrationOutcome.Failed))
        assertEquals(Hydration.Local, sim.state.hydration)
        assertEquals(listB, sim.state.list)
        assertEquals(PullOutcome.Failed, sim.state.lastPull)
        sim.apply(ListEvent.BeginPull)
        assertEquals(ListOutcome.Row(ListRow.P5b), outcome(sim.completePull()))
        assertEquals(Hydration.ServerApplied, sim.state.hydration)
        assertEquals(listB, sim.state.list)
        assertEquals(1, sim.migrations.size, "no second migration")
        assertTrue(sim.sent.isEmpty())
    }

    /** As above with a cancelled migration, then a sharing drift: the drift keeps the carry, still no migration. */
    @Test
    fun scenarioMigrationCancelledThenDriftNeverMigratesAgain() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.storage[1] = listB
        sim.serve()
        sim.completePull()
        sim.apply(ListEvent.MigrationDone(sim.migrations.last(), MigrationOutcome.Cancelled))
        assertEquals(Hydration.Local, sim.state.hydration)
        // A sharing change moves the effective slot (3 → 1, not read-only here so P4 is reachable).
        sim.cur = idShared
        val st = sim.serve()
        assertTrue(st.decision.drifted)
        assertTrue(sim.state.pullAppliedSinceSelection, "the drift reset keeps the carry P4 set")
        assertEquals(listB, sim.state.list)
        assertEquals(ListOutcome.Row(ListRow.P5b), outcome(sim.completePull()))
        // And back to the own slot: still no migration.
        sim.cur = idA
        assertTrue(sim.serve().decision.drifted)
        assertEquals(ListOutcome.Row(ListRow.P5b), outcome(sim.completePull()))
        assertEquals(listA, sim.state.list)
        assertEquals(1, sim.migrations.size, "no second migration")
        assertTrue(sim.sent.isEmpty())
    }

    @Test
    fun scenarioResetWithEveryEffectOutstandingDropsEachCompletion() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.serve()
        val bootstrapPull = sim.fetches.last()
        sim.completePull()
        val migration = sim.migrations.last()
        val rev = sim.dispatchMigration()!!
        sim.apply(ListEvent.MigrationDone(migration, MigrationOutcome.Ok(rev)))
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        val push = sim.pending.getValue(3)
        sim.apply(ListEvent.BeginPull)
        val pull = sim.fetches.last()
        val editTicket = sim.ticket()
        sim.apply(ListEvent.Reset)
        assertTrue(sim.pending.isEmpty())
        val completions = listOf(
            ListEvent.PullResult(pull, PullData.Rows(listA)),
            ListEvent.PullResult(bootstrapPull, PullData.Empty),
            ListEvent.MigrationDone(migration, MigrationOutcome.Ok(rev)),
            ListEvent.Dispatch(migration, DispatchKind.Migration),
            ListEvent.Dispatch(push.ticket, DispatchKind.Ordinary(push.snapshot)),
            ListEvent.Edit(editTicket, toA),
        )
        val sentBefore = sim.sent.size
        for (ev in completions) assertEquals(ListOutcome.Stale, outcome(sim.apply(ev)), "$ev")
        assertEquals(sentBefore, sim.sent.size)
        assertEquals(1, sim.bootstraps)
        sim.serve()
        sim.serve()
        assertEquals(2, sim.bootstraps, "one bootstrap for the new key")
    }

    @Test
    fun scenarioEditThenSelectionInsideTheDebounce() {
        // The drain waits for the registered push: sent before the selection applies…
        val sent = Sim(idA).hydrated(listA)
        sent.apply(ListEvent.Edit(sent.ticket(), toB))
        assertEquals(ListResult.Send(listB, null), sent.flushPush(sent.pending.getValue(3)))
        sent.apply(ListEvent.Reset)
        assertEquals(listOf(3 to listB), sent.sent)
        // …or cut at 2 s: the selection's Reset drops it.
        val cut = Sim(idA).hydrated(listA)
        cut.apply(ListEvent.Edit(cut.ticket(), toB))
        val push = cut.pending.getValue(3)
        cut.apply(ListEvent.Reset)
        assertTrue(cut.pending.isEmpty())
        assertEquals(ListResult.Drop, cut.flushPush(push))
        assertTrue(cut.sent.isEmpty())
    }

    @Test
    fun scenarioTwoStaleTokenServeRefusalsThenOneBootstrap() {
        // The model's half of the debt rule: the debt is kept across refusals; V2 runs once. The
        // one-retry-per-epoch handoff (retryPosted / retryEpoch) is the owner's, not the model's.
        val sim = Sim(idA)
        sim.admitted = false
        assertEquals(ListOutcome.Row(ListRow.V1), outcome(sim.serve()))
        assertEquals(ListOutcome.Row(ListRow.V1), outcome(sim.serve()))
        assertTrue(sim.state.owedInit)
        assertEquals(Hydration.None, sim.state.hydration)
        sim.admitted = true
        sim.serve()
        sim.serve()
        assertEquals(1, sim.bootstraps)
        assertFalse(sim.state.owedInit)
    }

    @Test
    fun scenarioEditThenDriftInsideTheDebounceDropsThePush() {
        val sim = Sim(idA).hydrated(listA)
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        val push = sim.pending.getValue(3)
        sim.cur = idShared // a sharing change: the effective slot moves 3 → 1
        sim.readOnly = true
        sim.apply(ListEvent.BeginPull) // any apply sees the drift
        assertTrue(sim.pending.isEmpty())
        assertEquals(ListResult.Drop, sim.flushPush(push))
        assertTrue(sim.sent.isEmpty())
    }

    @Test
    fun scenarioSharingSecondaryEveryEditPathIsReadOnly() {
        val sim = Sim(idShared, readOnly = true)
        sim.storage[1] = listA
        sim.server[1] = listA
        sim.serve()
        sim.completePull()
        val t = sim.ticket()
        val ops = listOf(
            ListEvent.Edit(t, toB), ListEvent.Edit(t, identity), ListEvent.Edit(t, identity, supersede = true),
            ListEvent.Edit(t, ListOp { emptyList() }), ListEvent.Edit(t, ListOp { it.reversed() + entryB }),
        )
        for (ev in ops) assertEquals(ListResult.ReadOnly, sim.apply(ev).result)
        assertEquals(ListResult.Drop, sim.apply(ListEvent.Dispatch(t, DispatchKind.Ordinary(listB))).result)
        assertEquals(listA, sim.storage[1])
        assertTrue(sim.pushesScheduled.isEmpty() && sim.sent.isEmpty())
        assertEquals(listA, sim.state.list)
    }

    /**
     * Review r1 #2: a sharing secondary with a stored slot-1 list and an empty server pull settles
     * (P5, lastPull Empty) without a migration or any send; the primary's emptied list stays empty.
     */
    @Test
    fun scenarioSharingSecondaryEmptyPullSettlesWithoutAMigration() {
        val sim = Sim(idShared, readOnly = true)
        sim.storage[1] = listA
        sim.serve()
        assertEquals(Hydration.Local, sim.state.hydration)
        val st = sim.completePull()
        assertEquals(ListOutcome.Row(ListRow.P5), outcome(st))
        assertEquals(PullOutcome.Empty, sim.state.lastPull)
        assertTrue(AddonListRules.serverPullSettled(sim.state))
        assertTrue(sim.migrations.isEmpty(), "no migration admitted")
        assertEquals(listA, sim.state.list, "never a wipe")
        assertTrue(sim.sent.isEmpty())
        assertTrue(sim.server[1].isNullOrEmpty())
    }

    @Test
    fun scenarioMoveAfterRestoringAnOrderInPlaceReplacesThePendingPush() {
        val sim = Sim(idA).hydrated(listA + entryB)
        sim.apply(ListEvent.Edit(sim.ticket(), ListOp { it.reversed() }))
        val first = sim.pending.getValue(3)
        assertEquals(listOf(entryB, entryA), first.snapshot)
        // The cancel restores an order that is already in place: unchanged, but supersede pushes.
        val st = sim.apply(ListEvent.Edit(sim.ticket(), ListOp { listOf(entryB, entryA) }, supersede = true))
        assertEquals(ListResult.Unchanged, st.result)
        assertEquals(2, sim.pushesScheduled.size)
        assertEquals(sim.state.list, sim.pending.getValue(3).snapshot)
        // Without supersede nothing is pushed.
        sim.apply(ListEvent.Edit(sim.ticket(), identity))
        assertEquals(2, sim.pushesScheduled.size)
    }

    @Test
    fun scenarioServeRefusedAfterTheOpenEmissionThenOneRetryBootstraps() {
        val sim = Sim(idA)
        sim.admitted = false
        sim.serve()
        assertTrue(sim.state.owedInit)
        sim.admitted = true // the retry's fresh token
        sim.serve()
        assertEquals(1, sim.bootstraps)
        assertEquals(Hydration.Local, sim.state.hydration)
    }

    @Test
    fun scenarioFailedPullWithEmptyLocalListAllowsALocalSeed() {
        val sim = Sim(idA)
        sim.serve()
        assertFalse(AddonListRules.seedingAllowed(sim.state, acct))
        sim.completePull(data = PullData.Failed)
        assertEquals(PullOutcome.Failed, sim.state.lastPull)
        assertTrue(AddonListRules.seedingAllowed(sim.state, acct))
        val st = sim.apply(ListEvent.Edit(sim.ticket(), toA))
        assertEquals(ListOutcome.Row(ListRow.E4), outcome(st))
        assertTrue(sim.pushesScheduled.isEmpty(), "the seed is not pushed")
        assertEquals(listA, sim.storage[3])
    }

    @Test
    fun scenarioSameSlotSelectionBumpsTheGenerationAndDropsTheOldPull() {
        val sim = Sim(idA).hydrated(listA)
        sim.apply(ListEvent.BeginPull)
        val old = sim.fetches.last()
        val gen = sim.state.key!!.generation
        sim.apply(ListEvent.Reset)
        sim.serve()
        assertEquals(gen + 1, sim.state.key!!.generation)
        assertEquals(ListOutcome.Stale, outcome(sim.completePull(old, PullData.Rows(listB))))
    }

    @Test
    fun scenarioSharedPrimarySettleAdmitsSlotOne() {
        val sim = Sim(idShared, readOnly = true)
        sim.storage[1] = listA
        sim.server[1] = listA
        sim.serve()
        assertEquals(1, sim.state.key!!.id.slot)
        val read = assertIs<ListResult.ReadReady>(sim.apply(ListEvent.Read).result)
        assertEquals(listA, read.list)
        assertEquals(
            ListResult.Settle(SettledCheck.Ready),
            sim.apply(ListEvent.CheckSettled(read.key.generation, read.revision)).result,
        )
    }

    // -----------------------------------------------------------------------------------------
    // shouldBlockUnhydratedAddonPush (AddonSyncGuardsTest) semantics, now H2 / D2
    // -----------------------------------------------------------------------------------------

    @Test
    fun signedInAccountNeverPulledDropsAnOrdinaryPush() {
        val sim = Sim(idA)
        sim.storage[3] = listA
        sim.serve()
        assertEquals(Hydration.Local, sim.state.hydration)
        assertEquals(ListResult.Drop, sim.apply(ListEvent.Dispatch(sim.ticket(), DispatchKind.Ordinary(listA))).result)
    }

    @Test
    fun signedInAccountOncePulledSendsAnOrdinaryPush() {
        val sim = Sim(idA).hydrated(listA)
        assertEquals(ListResult.Send(listA, null), sim.apply(ListEvent.Dispatch(sim.ticket(), DispatchKind.Ordinary(listA))).result)
    }

    @Test
    fun anonymousGuestNeverPullsAndNeverPushes() {
        // Changed on purpose (9.2.2 g10): today an anonymous session's push was allowed.
        val sim = Sim(ListId(AccountKey.Guest("anon"), 1))
        sim.storage[1] = listA
        sim.serve()
        assertTrue(sim.fetches.isEmpty())
        assertEquals(ListOutcome.Row(ListRow.B2), outcome(sim.apply(ListEvent.BeginPull)))
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        assertTrue(sim.pushesScheduled.isEmpty())
        assertEquals(ListResult.Drop, sim.apply(ListEvent.Dispatch(sim.ticket(), DispatchKind.Ordinary(listB))).result)
        assertTrue(AddonListRules.seedingAllowed(sim.state, AccountKey.Guest("anon")))
    }

    @Test
    fun pushEligibilityFollowsTheAuthStateLikeUpstream() {
        // Upstream's AddonSyncEligibilityTest (c72103eca) cases, run through AccountKey.of and the
        // reducer: only a registered account ever sends, and only after its pull applied rows.
        val nonAccount = listOf(
            AuthState.Loading,
            AuthState.Unauthenticated,
            AuthState.Authenticated("guest-id", null, isAnonymous = true),
        )
        for (state in nonAccount) {
            val sim = Sim(ListId(AccountKey.of(state), 1))
            sim.storage[1] = listA
            sim.serve()
            assertTrue(sim.fetches.isEmpty(), "$state fetched")
            assertEquals(Hydration.Local, sim.state.hydration, "$state hydration")
            sim.apply(ListEvent.Edit(sim.ticket(), toB))
            assertEquals(listB, sim.state.list, "$state list")
            assertTrue(sim.pushesScheduled.isEmpty(), "$state scheduled a push")
            assertEquals(
                ListResult.Drop,
                sim.apply(ListEvent.Dispatch(sim.ticket(), DispatchKind.Ordinary(listB))).result,
                "$state dispatch",
            )
        }

        val member = AuthState.Authenticated("member-id", "member@example.com", isAnonymous = false)
        val sim = Sim(ListId(AccountKey.of(member), 1))
        sim.storage[1] = listA
        sim.serve()
        assertEquals(1, sim.fetches.size)
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        assertTrue(sim.pushesScheduled.isEmpty())
        assertEquals(
            ListResult.Drop,
            sim.apply(ListEvent.Dispatch(sim.ticket(), DispatchKind.Ordinary(listB))).result,
        )
        sim.completePull(data = PullData.Rows(listA))
        assertEquals(Hydration.ServerApplied, sim.state.hydration)
        assertEquals(listA, sim.state.list)
        sim.apply(ListEvent.Edit(sim.ticket(), toB))
        assertEquals(1, sim.pushesScheduled.size)
        assertEquals(listB, sim.pushesScheduled.single().snapshot)
        assertEquals(
            ListResult.Send(listB, null),
            sim.apply(ListEvent.Dispatch(sim.ticket(), DispatchKind.Ordinary(listB))).result,
        )
    }

    @Test
    fun seedingWaitsForTheFirstSettledPullOnlyForAnAccount() {
        val sim = Sim(idA)
        sim.serve()
        assertFalse(AddonListRules.seedingAllowed(sim.state, acct))
        sim.completePull()
        assertTrue(AddonListRules.seedingAllowed(sim.state, acct))
        assertTrue(AddonListRules.seedingAllowed(ListState.Initial, AccountKey.None))
    }
}
