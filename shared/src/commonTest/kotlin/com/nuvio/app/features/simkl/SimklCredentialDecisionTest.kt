package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.identity.WorkStamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (docs/batch-scope-identity-spec.md, 10.16.4): every row of tables 2, 3 and 5–11, every
 * input of the small decisions, and each larger decision against an independently written oracle
 * over all its input combinations (capture, publication: 54 cases, hygiene: 32 cases). The oracles
 * state each outcome's full condition (its row's condition and the negation of every earlier row)
 * and require exactly one to hold, so they share no first-match code with the decisions.
 * Breaks (10.16.4): capture rows 2/3 swapped, row 0 after row 1, row 5 dropped; StaleCredential
 * with a current snapshot committing; publication rows 2 and 3 dropped, row 4 comparing the flow
 * generation only; hygiene rows 1 and 5 dropped.
 */
class SimklCredentialDecisionTest {

    private val a = 1
    private val b = 2
    private val now = 1_000_000L
    private val skew = SIMKL_TOKEN_EXPIRY_SKEW_MS

    private fun stamp(slot: Int, epoch: Long = 1, account: String = "user-a") =
        WorkStamp(IdentityToken(IdentityScope(AccountKey.Account(account), slot), IdentityEpoch(epoch), 7))

    private fun credential(profile: Int = a, generation: Long = 5, token: String = "tok-x") =
        SimklCredential(stamp(profile), profile, generation, token)

    // ---------------------------------------------------------------------
    // 1. Values
    // ---------------------------------------------------------------------

    @Test
    fun aCredentialIsForItsStampsSlotAndNeverPrintsItsToken() {
        assertFailsWith<IllegalArgumentException> { SimklCredential(stamp(a), b, 1, "tok") }
        val printed = credential(token = "secret-token").toString()
        assertFalse(printed.contains("secret-token"), printed)
        assertFalse(SimklCaptureOutcome.Capture("secret-token").toString().contains("secret-token"))
        assertFalse(
            SimklCaptureInput(null, a, a, "secret-token", null, now, null).toString().contains("secret-token"),
        )
    }

    @Test
    fun theFlowCheckGivesTheDecisionsFlowInput() {
        val current = SimklFlowGen(flow = 3, profile = 4)
        var asked: WorkStamp? = null
        assertEquals(SimklFlowInput.NoFlow, SimklFlowCheck.NoFlow.against(current) { asked = it; true })
        assertNull(asked) // no stamp to ask about
        val flowStamp = stamp(a, epoch = 2)
        val expected = SimklFlowGen(flow = 3, profile = 9)
        for (commits in listOf(true, false)) {
            asked = null
            assertEquals(
                SimklFlowInput.Compare(expected, current, stampCommits = commits),
                SimklFlowCheck.Expected(expected, flowStamp).against(current) { asked = it; commits },
            )
            assertEquals(flowStamp, asked) // the flow's original stamp is the one decided
        }
    }

    @Test
    fun admittedCarriesTheValueOrTheDropReason() {
        assertEquals(4, SimklAdmitted.Applied(4).valueOrNull())
        for (reason in SimklDropReason.entries) {
            val dropped: SimklAdmitted<Int> = SimklAdmitted.Dropped(reason)
            assertNull(dropped.valueOrNull())
            assertEquals(reason, (dropped as SimklAdmitted.Dropped).reason)
        }
        assertEquals(SimklEntry.Stamped(null), SimklEntry.Stamped(null))
        assertEquals(SimklSettingsStored("x"), SimklSettingsStored("x"))
    }

    // ---------------------------------------------------------------------
    // 2. The entry rule
    // ---------------------------------------------------------------------

    @Test
    fun theEntryRuleOverEveryInput() {
        for (acting in listOf(a, b)) {
            assertTrue(simklEntryAdmits(null, acting))
            assertTrue(simklEntryAdmits(acting, acting))
            assertFalse(simklEntryAdmits(if (acting == a) b else a, acting))
        }
    }

    // ---------------------------------------------------------------------
    // 3. Capture
    // ---------------------------------------------------------------------

    private fun input(
        requested: Int? = null,
        stampSlot: Int = a,
        loaded: Int? = a,
        token: String? = "tok-x",
        expiresAt: Long? = null,
        snapshot: SimklSnapshotSide? = null,
        afterLoad: Boolean = false,
    ) = SimklCaptureInput(requested, stampSlot, loaded, token, expiresAt, now, snapshot, afterLoad)

    private fun side(claimed: Int? = a, published: Boolean = true, generation: Long = 4, expected: Long? = 4) =
        SimklSnapshotSide(claimed, published, generation, expected)

    @Test
    fun everyCaptureRow() {
        // 0: another profile requested; it wins over a profile to load
        assertEquals(SimklCaptureOutcome.Refused(SimklCaptureRefusal.OtherProfile), simklCapture(input(requested = b)))
        assertEquals(SimklCaptureOutcome.Refused(SimklCaptureRefusal.OtherProfile), simklCapture(input(requested = b, loaded = b)))
        // 1: another profile loaded; the second decision refuses
        assertEquals(SimklCaptureOutcome.LoadThenDecide, simklCapture(input(loaded = b)))
        assertEquals(SimklCaptureOutcome.LoadThenDecide, simklCapture(input(loaded = null)))
        assertEquals(SimklCaptureOutcome.Refused(SimklCaptureRefusal.NotLoaded), simklCapture(input(loaded = b, afterLoad = true)))
        // 2: no token, or a blank one; it wins over an expiry
        assertEquals(SimklCaptureOutcome.NoCredential, simklCapture(input(token = null)))
        assertEquals(SimklCaptureOutcome.NoCredential, simklCapture(input(token = "  ")))
        assertEquals(SimklCaptureOutcome.NoCredential, simklCapture(input(token = " ", expiresAt = now)))
        // 3: expired at the skew and after; not before it
        assertEquals(SimklCaptureOutcome.ExpiredClear, simklCapture(input(expiresAt = now + skew)))
        assertEquals(SimklCaptureOutcome.ExpiredClear, simklCapture(input(expiresAt = now)))
        assertEquals(SimklCaptureOutcome.Capture("tok-x"), simklCapture(input(expiresAt = now + skew + 1)))
        // 4: the snapshot claimed by another profile, or by none
        assertEquals(SimklCaptureOutcome.SnapshotMoved, simklCapture(input(snapshot = side(claimed = b))))
        assertEquals(SimklCaptureOutcome.SnapshotMoved, simklCapture(input(snapshot = side(claimed = null))))
        // 5: claimed but unpublished; it wins over a moved generation
        assertEquals(SimklCaptureOutcome.SnapshotNotLoaded, simklCapture(input(snapshot = side(published = false))))
        assertEquals(SimklCaptureOutcome.SnapshotNotLoaded, simklCapture(input(snapshot = side(published = false, expected = 3))))
        // 6: the expected generation moved
        assertEquals(SimklCaptureOutcome.SnapshotMoved, simklCapture(input(snapshot = side(expected = 3))))
        // 7: capture, with the trimmed token; an auth operation has no snapshot side
        assertEquals(SimklCaptureOutcome.Capture("tok-x"), simklCapture(input(token = "  tok-x ", snapshot = side(expected = null))))
        assertEquals(SimklCaptureOutcome.Capture("tok-x"), simklCapture(input(requested = a, snapshot = side())))
        assertEquals(SimklCaptureOutcome.Capture("tok-x"), simklCapture(input(snapshot = null)))
    }

    /** Each outcome with its full condition; exactly one must hold. */
    private fun captureOracle(i: SimklCaptureInput): SimklCaptureOutcome {
        val admitted = i.requested == null || i.requested == i.stampSlot
        val loaded = i.loadedProfile == i.stampSlot
        val trimmed = i.token?.trim().orEmpty()
        val hasToken = trimmed.isNotEmpty()
        val expiresAt = i.expiresAtMs
        val expired = expiresAt != null && i.nowMs + i.expirySkewMs >= expiresAt
        val s = i.snapshot
        val sideClaimedHere = s == null || s.claimedProfile == i.stampSlot
        val sidePublished = s == null || s.published
        val sideGenerationOk = s == null || s.expected == null || s.expected == s.generation
        val ready = admitted && loaded && hasToken && !expired
        val candidates = listOf(
            SimklCaptureOutcome.Refused(SimklCaptureRefusal.OtherProfile) to !admitted,
            SimklCaptureOutcome.LoadThenDecide to (admitted && !loaded && !i.afterLoad),
            SimklCaptureOutcome.Refused(SimklCaptureRefusal.NotLoaded) to (admitted && !loaded && i.afterLoad),
            SimklCaptureOutcome.NoCredential to (admitted && loaded && !hasToken),
            SimklCaptureOutcome.ExpiredClear to (admitted && loaded && hasToken && expired),
            SimklCaptureOutcome.SnapshotMoved to (ready && (!sideClaimedHere || (sidePublished && !sideGenerationOk))),
            SimklCaptureOutcome.SnapshotNotLoaded to (ready && sideClaimedHere && !sidePublished),
            SimklCaptureOutcome.Capture(trimmed) to (ready && sideClaimedHere && sidePublished && sideGenerationOk),
        ).filter { it.second }.map { it.first }
        assertEquals(1, candidates.size, "oracle: exactly one outcome for $i, got $candidates")
        return candidates.single()
    }

    @Test
    fun captureAgainstTheOracleOverEveryCombination() {
        val generation = 4L
        val sides: List<SimklSnapshotSide?> = listOf<SimklSnapshotSide?>(null) + buildList {
            for (claimed in listOf(null, a, b)) {
                for (published in listOf(false, true)) {
                    for (expected in listOf(null, generation, generation + 1)) {
                        add(SimklSnapshotSide(claimed, published, generation, expected))
                    }
                }
            }
        }
        val expiries = listOf(null, now + skew + 1, now + skew, now) // none, before the skew, at it, after it
        var cases = 0
        val seen = mutableMapOf<String, Int>()
        for (requested in listOf(null, a, b)) {
            for (stampSlot in listOf(a, b)) {
                for (loaded in listOf(null, a, b)) {
                    for (token in listOf(null, "   ", " tok-x ")) {
                        for (expiresAt in expiries) {
                            for (snapshot in sides) {
                                for (afterLoad in listOf(false, true)) {
                                    val i = SimklCaptureInput(requested, stampSlot, loaded, token, expiresAt, now, snapshot, afterLoad)
                                    val actual = simklCapture(i)
                                    assertEquals(captureOracle(i), actual, "simklCapture($i)")
                                    seen[actual::class.simpleName + (actual as? SimklCaptureOutcome.Refused)?.reason] =
                                        (seen[actual::class.simpleName + (actual as? SimklCaptureOutcome.Refused)?.reason] ?: 0) + 1
                                    cases++
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(3 * 2 * 3 * 3 * 4 * 19 * 2, cases)
        assertEquals(8, seen.size, "every outcome is reached: $seen")
    }

    // ---------------------------------------------------------------------
    // 4. Credential current
    // ---------------------------------------------------------------------

    @Test
    fun credentialCurrentOverProfileGenerationAndToken() {
        val c = credential(profile = a, generation = 5, token = "tok-x")
        for (sameProfile in listOf(true, false)) {
            for (sameGeneration in listOf(true, false)) {
                for (sameToken in listOf(true, false)) {
                    val actual = simklCredentialCurrent(
                        c,
                        loadedProfile = if (sameProfile) a else b,
                        generation = if (sameGeneration) 5 else 6,
                        token = if (sameToken) "tok-x" else "tok-y",
                    )
                    assertEquals(sameProfile && sameGeneration && sameToken, actual, "$sameProfile $sameGeneration $sameToken")
                }
            }
        }
        assertTrue(simklCredentialCurrent(c, a, 5, "  tok-x\n")) // surrounding whitespace only
        assertFalse(simklCredentialCurrent(c, a, 5, "tok -x"))
        assertFalse(simklCredentialCurrent(c, a, 5, null))
        assertFalse(simklCredentialCurrent(c, null, 5, "tok-x"))
    }

    // ---------------------------------------------------------------------
    // 5–9. Proceed and its mappings
    // ---------------------------------------------------------------------

    @Test
    fun proceedOverEveryInput() {
        assertEquals(SimklProceed.StaleIdentity, simklProceed(identityCommits = false, credentialCurrent = false))
        assertEquals(SimklProceed.StaleIdentity, simklProceed(identityCommits = false, credentialCurrent = true))
        assertEquals(SimklProceed.StaleCredential, simklProceed(identityCommits = true, credentialCurrent = false))
        assertEquals(SimklProceed.Proceed, simklProceed(identityCommits = true, credentialCurrent = true))
    }

    @Test
    fun thePreSendMapping() {
        assertEquals(SimklPreSend.Send, simklPreSend(SimklProceed.Proceed))
        assertEquals(SimklPreSend.Abort("credential_replaced", SimklStaleReason.Identity), simklPreSend(SimklProceed.StaleIdentity))
        assertEquals(SimklPreSend.Abort("credential_replaced", SimklStaleReason.Credential), simklPreSend(SimklProceed.StaleCredential))
        assertEquals("credential_missing", SIMKL_CREDENTIAL_MISSING)
    }

    @Test
    fun theUnauthorizedMapping() {
        assertEquals(SimklUnauthorizedAction.Invalidate, simklUnauthorized(SimklProceed.Proceed))
        assertEquals(SimklUnauthorizedAction.Drop(SimklStaleReason.Identity), simklUnauthorized(SimklProceed.StaleIdentity))
        assertEquals(SimklUnauthorizedAction.Drop(SimklStaleReason.Credential), simklUnauthorized(SimklProceed.StaleCredential))
    }

    @Test
    fun theAuthSinkVerdict() {
        assertEquals(SimklAuthSinkVerdict.Commit, simklAuthSinkVerdict(SimklProceed.Proceed))
        assertEquals(SimklAuthSinkVerdict.RefusedIdentity, simklAuthSinkVerdict(SimklProceed.StaleIdentity))
        assertEquals(SimklAuthSinkVerdict.RefusedCredential, simklAuthSinkVerdict(SimklProceed.StaleCredential))
    }

    @Test
    fun theSnapshotSinkVerdictOverEveryInput() {
        val table = mapOf(
            (SimklProceed.StaleIdentity to false) to SimklSnapshotSinkVerdict.RefusedIdentity,
            (SimklProceed.StaleIdentity to true) to SimklSnapshotSinkVerdict.RefusedIdentity,
            (SimklProceed.StaleCredential to false) to SimklSnapshotSinkVerdict.RefusedCredential,
            (SimklProceed.StaleCredential to true) to SimklSnapshotSinkVerdict.RefusedCredential,
            (SimklProceed.Proceed to false) to SimklSnapshotSinkVerdict.RefusedSnapshot,
            (SimklProceed.Proceed to true) to SimklSnapshotSinkVerdict.Commit,
        )
        assertEquals(SimklProceed.entries.size * 2, table.size)
        for ((key, verdict) in table) {
            assertEquals(verdict, simklSnapshotSinkVerdict(key.first, key.second), "$key")
        }
    }

    // ---------------------------------------------------------------------
    // 10. Publication
    // ---------------------------------------------------------------------

    private val gen = SimklFlowGen(flow = 3, profile = 4)

    @Test
    fun everyPublicationRow() {
        val equal = SimklFlowInput.Compare(gen, gen, stampCommits = true)
        // 1: closed, whatever the flow
        assertEquals(SimklPublication.Drop(SimklDropReason.Closed), simklPublication(a, null, SimklFlowInput.NoFlow))
        assertEquals(SimklPublication.Drop(SimklDropReason.Closed), simklPublication(a, null, equal))
        // 2: another profile live
        assertEquals(SimklPublication.Drop(SimklDropReason.OtherProfile), simklPublication(a, b, SimklFlowInput.NoFlow))
        assertEquals(SimklPublication.Drop(SimklDropReason.OtherProfile), simklPublication(a, b, equal))
        // 3: the flow's stamp no longer commits, with equal generations; it wins over row 4
        assertEquals(SimklPublication.Drop(SimklDropReason.StaleFlowIdentity), simklPublication(a, a, equal.copy(stampCommits = false)))
        assertEquals(
            SimklPublication.Drop(SimklDropReason.StaleFlowIdentity),
            simklPublication(a, a, SimklFlowInput.Compare(gen, gen.copy(flow = 9), stampCommits = false)),
        )
        // 4: the flow generation, or the profile generation alone, moved
        assertEquals(SimklPublication.Drop(SimklDropReason.FlowReplaced), simklPublication(a, a, equal.copy(current = gen.copy(flow = 9))))
        assertEquals(SimklPublication.Drop(SimklDropReason.FlowReplaced), simklPublication(a, a, equal.copy(current = gen.copy(profile = 9))))
        // 5
        assertEquals(SimklPublication.Apply, simklPublication(a, a, SimklFlowInput.NoFlow))
        assertEquals(SimklPublication.Apply, simklPublication(a, a, equal))
    }

    private fun publicationOracle(effect: Int, gateSlot: Int?, flow: SimklFlowInput): SimklPublication {
        val live = gateSlot != null
        val here = live && gateSlot == effect
        val compare = flow as? SimklFlowInput.Compare
        val stampOk = compare == null || compare.stampCommits
        val genOk = compare == null || (compare.expected.flow == compare.current.flow && compare.expected.profile == compare.current.profile)
        val candidates = listOf(
            SimklPublication.Drop(SimklDropReason.Closed) to !live,
            SimklPublication.Drop(SimklDropReason.OtherProfile) to (live && !here),
            SimklPublication.Drop(SimklDropReason.StaleFlowIdentity) to (here && !stampOk),
            SimklPublication.Drop(SimklDropReason.FlowReplaced) to (here && stampOk && !genOk),
            SimklPublication.Apply to (here && stampOk && genOk),
        ).filter { it.second }.map { it.first }
        assertEquals(1, candidates.size, "oracle: exactly one outcome, got $candidates")
        return candidates.single()
    }

    @Test
    fun publicationAgainstTheOracleOver54Cases() {
        val flows = listOf<SimklFlowInput>(SimklFlowInput.NoFlow) + buildList {
            for (commits in listOf(true, false)) {
                for (current in listOf(gen, gen.copy(flow = 9), gen.copy(profile = 9), SimklFlowGen(9, 9))) {
                    add(SimklFlowInput.Compare(gen, current, commits))
                }
            }
        }
        var cases = 0
        val reasons = mutableSetOf<SimklPublication>()
        for (gateSlot in listOf(null, a, b)) {
            for (effect in listOf(a, b)) {
                for (flow in flows) {
                    val actual = simklPublication(effect, gateSlot, flow)
                    assertEquals(publicationOracle(effect, gateSlot, flow), actual, "simklPublication($effect, $gateSlot, $flow)")
                    reasons += actual
                    cases++
                }
            }
        }
        assertEquals(54, cases)
        assertEquals(5, reasons.size)
    }

    @Test
    fun everyDropRowMapsToItsReason() {
        val compare = SimklFlowInput.Compare(gen, gen, stampCommits = true)
        val byRow = listOf(
            simklPublication(a, null, compare),
            simklPublication(a, b, compare),
            simklPublication(a, a, compare.copy(stampCommits = false)),
            simklPublication(a, a, compare.copy(current = gen.copy(flow = 9))),
        ).map { (it as SimklPublication.Drop).reason }
        assertEquals(SimklDropReason.entries.toList(), byRow) // one reason per Drop row, in row order, none unused
    }

    // ---------------------------------------------------------------------
    // 11. Retired-flow hygiene
    // ---------------------------------------------------------------------

    @Test
    fun everyHygieneRow() {
        fun h(gate: Boolean = true, stored: Boolean = true, commits: Boolean = false, retiring: Boolean = true, live: Boolean = true) =
            simklFlowHygiene(gate, stored, commits, retiring, live)
        assertEquals(SimklHygiene.Leave(SimklHygieneLeave.GateClosed), h(gate = false, stored = false, live = false))
        assertEquals(SimklHygiene.Leave(SimklHygieneLeave.NothingStored), h(stored = false, live = false))
        assertEquals(SimklHygiene.Leave(SimklHygieneLeave.FlowLive), h(commits = true, retiring = false))
        assertEquals(SimklHygiene.Leave(SimklHygieneLeave.Replaced), h(retiring = false, live = false))
        assertEquals(SimklHygiene.Leave(SimklHygieneLeave.ProfileNotLive), h(live = false))
        assertEquals(SimklHygiene.Clear, h())
    }

    @Test
    fun hygieneAgainstTheOracleOver32Cases() {
        val bools = listOf(false, true)
        var cases = 0
        var clears = 0
        val leaves = mutableMapOf<SimklHygieneLeave, Int>()
        for (gate in bools) for (stored in bools) for (commits in bools) for (retiring in bools) for (live in bools) {
            val candidates = listOf(
                SimklHygiene.Leave(SimklHygieneLeave.GateClosed) to !gate,
                SimklHygiene.Leave(SimklHygieneLeave.NothingStored) to (gate && !stored),
                SimklHygiene.Leave(SimklHygieneLeave.FlowLive) to (gate && stored && commits),
                SimklHygiene.Leave(SimklHygieneLeave.Replaced) to (gate && stored && !commits && !retiring),
                SimklHygiene.Leave(SimklHygieneLeave.ProfileNotLive) to (gate && stored && !commits && retiring && !live),
                SimklHygiene.Clear to (gate && stored && !commits && retiring && live),
            ).filter { it.second }.map { it.first }
            assertEquals(1, candidates.size)
            val actual = simklFlowHygiene(gate, stored, commits, retiring, live)
            assertEquals(candidates.single(), actual, "simklFlowHygiene($gate, $stored, $commits, $retiring, $live)")
            when (actual) {
                SimklHygiene.Clear -> clears++
                is SimklHygiene.Leave -> leaves[actual.reason] = (leaves[actual.reason] ?: 0) + 1
            }
            cases++
        }
        assertEquals(32, cases)
        assertEquals(1, clears)
        assertEquals(mapOf(
            SimklHygieneLeave.GateClosed to 16,
            SimklHygieneLeave.NothingStored to 8,
            SimklHygieneLeave.FlowLive to 4,
            SimklHygieneLeave.Replaced to 2,
            SimklHygieneLeave.ProfileNotLive to 1,
        ), leaves)
    }
}
