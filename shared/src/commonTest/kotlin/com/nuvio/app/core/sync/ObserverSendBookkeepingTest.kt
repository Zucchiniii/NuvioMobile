package com.nuvio.app.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * W4 (review C2 r3): [observerSendBookkeeping], as a table. A send delivered B for the "k"
 * provider (the server and the believed-server baseline held A, B was held as this send's debt),
 * crossed with what the scope's local value did since the send: unchanged (B), edited again (C),
 * undone (A), unknown (no observed snapshot). The other provider "o" is unchanged (sent o1 over a
 * baseline of o1); a provider outside the edit set that moved is the r4 table below. The two
 * guard rows of the review's table (scope wiped since; another account on the slot) are the
 * wiring's: covered by `ProviderCredentialSyncIdentityTest.credentialDeliveredAcrossAnAccountWipe_…`
 * and by the scope key every entry is stored under.
 */
class ObserverSendBookkeepingTest {

    private fun snapshot(k: String, o: String = "o1") = ProviderCredentialSnapshot(
        profileId = 1,
        values = listOf(ProviderCredentialValue("k", "api_key", k), ProviderCredentialValue("o", "api_key", o)),
    )

    private val sent = snapshot("B")
    private val before = ObserverScopeBookkeeping(baseline = snapshot("A"), pending = mapOf("k" to "B"))
    private val edits = mapOf("k" to "B")

    private fun run(outcome: ObserverSendOutcome, local: String?) = observerSendBookkeeping(
        outcome = outcome,
        sent = sent,
        edits = edits,
        before = before,
        observed = local?.let { snapshot(it) },
    )

    @Test
    fun theTable() {
        data class Row(val outcome: ObserverSendOutcome, val local: String?, val baselineK: String, val pending: Map<String, String>)
        val rows = listOf(
            // The base's success: baseline is the sent snapshot, nothing held, whatever happened locally.
            Row(ObserverSendOutcome.Committed, "B", "B", emptyMap()),
            Row(ObserverSendOutcome.Committed, "C", "B", emptyMap()),
            Row(ObserverSendOutcome.Committed, "A", "B", emptyMap()),
            Row(ObserverSendOutcome.Committed, null, "B", emptyMap()),
            // The base's failure: the edits held, the baseline unchanged.
            Row(ObserverSendOutcome.NotDelivered, "B", "A", mapOf("k" to "B")),
            Row(ObserverSendOutcome.NotDelivered, "C", "A", mapOf("k" to "B")),
            Row(ObserverSendOutcome.NotDelivered, "A", "A", mapOf("k" to "B")),
            Row(ObserverSendOutcome.NotDelivered, null, "A", mapOf("k" to "B")),
            // Confirmed, result section refused: the server's B is baselined; the debt settles only
            // where local is still B (or unknown); an edit or an undo since is owed against B.
            Row(ObserverSendOutcome.DeliveredResultRefused, "B", "B", emptyMap()),
            Row(ObserverSendOutcome.DeliveredResultRefused, "C", "B", mapOf("k" to "C")),
            Row(ObserverSendOutcome.DeliveredResultRefused, "A", "B", mapOf("k" to "A")),
            Row(ObserverSendOutcome.DeliveredResultRefused, null, "B", emptyMap()),
        )
        rows.forEach { row ->
            val after = run(row.outcome, row.local)
            val baseline = after.baseline!!.values.associate { it.provider to it.value }
            assertEquals(row.baselineK, baseline["k"], "$row: baseline")
            assertEquals("o1", baseline["o"], "$row: the other provider's baseline is untouched")
            assertEquals(row.pending, after.pending, "$row: pending")
        }
    }

    /**
     * Review C2 r5, part A, finding 1: on a confirmed delivery a carried provider whose local value
     * still equals what was sent retires ANY held entry, this send's or an older one (the server
     * now holds the local value, as at the base); one whose local value differs is held at the
     * local value. Rows for a provider OUTSIDE the edit set ("o", sent o1) with a pre-existing held
     * entry (o2), and for the edit-set provider ("k", sent B) with an older entry at another value
     * (D). Break: retire only this send's entries (`edits[p] == value && pending[p] == value`) →
     * the "local equals sent" rows keep the old debt and fail.
     */
    @Test
    fun aPreExistingHeldEntryIsRetiredWhenLocalStillEqualsWhatWasSent() {
        data class Row(val observedK: String?, val observedO: String?, val pending: Map<String, String>)
        val rows = listOf(
            Row("B", "o1", emptyMap()),
            Row(null, null, emptyMap()),
            Row("B", "o3", mapOf("o" to "o3")),
            Row("C", "o1", mapOf("k" to "C")),
            Row("C", "o3", mapOf("k" to "C", "o" to "o3")),
        )
        rows.forEach { row ->
            val after = observerSendBookkeeping(
                outcome = ObserverSendOutcome.DeliveredResultRefused,
                sent = sent,
                edits = edits,
                before = before.copy(pending = mapOf("k" to "D", "o" to "o2")),
                observed = if (row.observedK == null) null else snapshot(row.observedK, o = row.observedO!!),
            )
            assertEquals(mapOf("k" to "B", "o" to "o1"), after.baseline!!.values.associate { it.provider to it.value }, "$row: baseline")
            assertEquals(row.pending, after.pending, "$row: pending")
        }
    }

    /**
     * Review C2 r4, part A, finding 3: the send carried the whole snapshot, so a provider OUTSIDE
     * the edit set ("o": the send carried o1, the believed-server baseline had since been
     * re-baselined to o9 by a profile return) is reconciled too: baselined at what was sent, and
     * held at the local value when that differs. Rows: local o unchanged since the send (o1),
     * edited since (o9), unknown. Break: reconcile only the edit set.
     */
    @Test
    fun aProviderOutsideTheEditSetIsReconciledAgainstWhatTheSendCarried() {
        data class Row(val observedO: String?, val baselineO: String, val pending: Map<String, String>)
        val rows = listOf(
            Row("o1", "o1", emptyMap()),
            Row("o9", "o1", mapOf("o" to "o9")),
            Row(null, "o1", emptyMap()),
        )
        rows.forEach { row ->
            val after = observerSendBookkeeping(
                outcome = ObserverSendOutcome.DeliveredResultRefused,
                sent = sent,
                edits = edits,
                before = ObserverScopeBookkeeping(baseline = snapshot("A", o = "o9"), pending = mapOf("k" to "B")),
                observed = row.observedO?.let { snapshot("B", o = it) },
            )
            val baseline = after.baseline!!.values.associate { it.provider to it.value }
            assertEquals("B", baseline["k"], "$row: the edit is baselined")
            assertEquals(row.baselineO, baseline["o"], "$row: the carried provider is baselined at what was sent")
            assertEquals(row.pending, after.pending, "$row: pending")
        }
    }

    /** A provider the send could not carry (not syncable) keeps its baseline and is never held. */
    @Test
    fun aProviderTheSendCouldNotCarryIsLeft() {
        val after = observerSendBookkeeping(
            outcome = ObserverSendOutcome.DeliveredResultRefused,
            sent = sent,
            edits = edits,
            before = ObserverScopeBookkeeping(baseline = snapshot("A", o = "o9"), pending = mapOf("k" to "B")),
            observed = snapshot("B", o = "o9"),
            syncable = { it != "o" },
        )
        assertEquals(mapOf("k" to "B", "o" to "o9"), after.baseline!!.values.associate { it.provider to it.value })
        assertEquals(emptyMap(), after.pending)
    }
}
