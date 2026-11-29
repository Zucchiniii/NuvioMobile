package com.nuvio.app.core.sync

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * W4 review C2 r4, part C, finding 3: [completeConfirmedSettingsWrite], the one completion of a
 * confirmed bound settings write. The result section's bookkeeping runs when it commits; when it is
 * refused, the guarded delivered bookkeeping runs, unless the account was wiped since the send
 * started; base mode always commits.
 *
 * Deliberate break: drop the generation check in [SettingsAccountGeneration.runIfUnwiped] → the
 * wiped row runs the bookkeeping and fails.
 */
class CompleteConfirmedSettingsWriteTest {

    private val account = AccountKey.Account("user-a")
    private val slot = 3

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = slot, serial = 1)
        IdentityGate.barrierMode = true
        open(IdentityEpoch(2))
    }

    @AfterTest
    fun tearDown() {
        IdentityGate.barrierMode = false
        resetIdentityForTest()
    }

    private fun open(epoch: IdentityEpoch) = IdentityRuntime.setForTest(
        BarrierState.initial(slot).copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = epoch),
    )

    private fun complete(generation: SettingsAccountGeneration, sentAt: Long, log: MutableList<String>) =
        completeConfirmedSettingsWrite(
            stamp = stamp,
            site = "testResult",
            what = "test result",
            slot = slot,
            inSection = { log += "in section" },
            whenRefused = GuardedDeliveredBookkeeping(generation, sentAt) { log += "guarded" },
        )

    private lateinit var stamp: com.nuvio.app.core.identity.WorkStamp

    @Test
    fun theTable() {
        val generation = SettingsAccountGeneration()
        stamp = assertNotNull(IdentityGate.stamp())

        // Committed: the result section's bookkeeping, nothing else.
        val committed = mutableListOf<String>()
        assertEquals(ConfirmedWriteSettled.InSection, complete(generation, generation.generation(), committed))
        assertEquals(listOf("in section"), committed)

        // Refused (the identity moved on), not wiped: the guarded bookkeeping runs.
        val sentAt = generation.generation()
        open(IdentityEpoch(3))
        val refused = mutableListOf<String>()
        assertEquals(ConfirmedWriteSettled.GuardedOutsideSection, complete(generation, sentAt, refused))
        assertEquals(listOf("guarded"), refused)

        // Refused and wiped since the send started: nothing runs.
        val cleared = mutableListOf<String>()
        generation.clear { cleared += "clear" }
        val wiped = mutableListOf<String>()
        assertEquals(ConfirmedWriteSettled.Dropped, complete(generation, sentAt, wiped))
        assertEquals(emptyList(), wiped)
        assertEquals(listOf("clear"), cleared)

        // Refused with nothing owed outside the section (the home catalog): nothing runs.
        assertEquals(
            ConfirmedWriteSettled.Dropped,
            completeConfirmedSettingsWrite(stamp, "testResult", "test result", slot, inSection = {}, whenRefused = null),
        )
    }

    @Test
    fun baseModeAlwaysRunsTheResultSection() {
        IdentityGate.barrierMode = false
        stamp = assertNotNull(IdentityGate.stamp())
        val generation = SettingsAccountGeneration()
        val log = mutableListOf<String>()
        assertEquals(ConfirmedWriteSettled.InSection, complete(generation, generation.generation(), log))
        assertEquals(listOf("in section"), log)
    }
}
