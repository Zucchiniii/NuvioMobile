package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 entry rule, 10.16.5 `SimklStandaloneSettingsFetchTest`): `refreshUserSettings(A)`
 * with the active profile already B when it takes its stamp: refused at capture (row 0), so nothing
 * is sent and nothing persisted on either profile.
 * Break: capture without the requested profile (the fetch then runs for B with Y).
 */
class SimklStandaloneSettingsFetchTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aFetchForAProfileThatIsNotLiveSendsNothing() = runBlocking {
        fx.connect(A, TOKEN_X)
        fx.connect(B, TOKEN_Y)
        fx.switchTo(B)
        fx.engine.respond = { ok("""{"user":{"name":"fake-name"}}""") }
        val payloadA = SimklAuthStorage.loadPayload(A)
        val payloadB = SimklAuthStorage.loadPayload(B)

        assertNull(SimklAuthRepository.refreshUserSettings(A))

        assertTrue(fx.engine.calls.isEmpty(), "nothing sent")
        assertEquals(payloadA, SimklAuthStorage.loadPayload(A))
        assertEquals(payloadB, SimklAuthStorage.loadPayload(B))
        assertNull(SimklAuthRepository.uiState.value.username)
    }
}
