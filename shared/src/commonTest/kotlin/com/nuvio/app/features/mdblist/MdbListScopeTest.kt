package com.nuvio.app.features.mdblist

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * W4 C3 (docs/batch-scope-identity-spec.md 10.16.5 `MdbListScopeTest`, tests only; 10.1 row D13):
 * MDBList is already bound and this batch does not change it. These cases pin the two guards 10.1
 * read in it, so a later change to the Simkl-adjacent tracker cannot quietly drop them:
 * - the 401 is a **compare-and-clear**: `clearAuth(scope, …, accessToken)` clears only while the
 *   stored token is still the one that was rejected (`MdbListApiClient.execute`, the second 401);
 * - the **per-select generation**: every profile select (and reset, clear and authorize) moves the
 *   scope's generation, so a scope captured before it is never current again, even after
 *   selecting the same profile back, and nothing is written or cleared through it.
 * Break: clear without comparing (drop the token comparison in `MdbListAuthStore.clearAuth`): the
 * replay's stale 401 then clears the token another caller refreshed in the meantime.
 */
class MdbListScopeTest {
    @Test
    fun aStaleUnauthorizedClearsNothingWhenTheTokenWasReplacedInTheSameScope() = runTest {
        val harness = MdbListTestHarness()
        harness.connected()
        val scope = harness.store.scope()
        harness.reply(401) // the request with access-one
        harness.reply(body = MdbListTestHarness.TOKEN_RESPONSE) // refreshed to access-two
        harness.reply(401) // the replay with access-two is rejected too
        harness.engine.intercept = { request ->
            // While the replay is in flight, another caller refreshes the tokens of the same scope
            // (no generation move): the stored token is now access-three.
            if (request.path == "/sync/watched" && request.accessToken == "access-two") {
                val current = harness.store.authorization()!!
                assertTrue(harness.store.refreshTokens(MdbListTokens("access-three", "refresh-three", harness.now + 120_000L), current))
            }
        }

        expectMdbListFailure<MdbListAuthException> { harness.api.post("/sync/watched", "movie-body", scope = scope) }

        assertEquals(listOf("access-one", "access-two"), harness.engine.requests.filter { it.path == "/sync/watched" }.map { it.accessToken })
        assertEquals("access-three", harness.store.authorization()?.tokens?.accessToken, "the newer token survives the stale 401")
        assertTrue(harness.store.state.value.isAuthenticated)
        assertTrue(harness.persistence.profiles.getValue(1).contains("access-three"), "and stays stored")
        assertEquals(scope, harness.store.scope(), "a token refresh does not move the generation")
    }

    @Test
    fun aCurrentUnauthorizedClearsTheRejectedToken() = runTest {
        val harness = MdbListTestHarness()
        harness.connected()
        harness.reply(401)
        harness.reply(body = MdbListTestHarness.TOKEN_RESPONSE)
        harness.reply(401)

        expectMdbListFailure<MdbListAuthException> { harness.api.post("/sync/watched", "movie-body") }

        assertFalse(harness.store.state.value.isAuthenticated, "the rejected token is cleared")
        assertEquals(null, harness.store.authorization())
    }

    @Test
    fun theCompareAndClearRefusesAnotherToken() {
        val harness = MdbListTestHarness()
        harness.connected()
        val scope = harness.store.scope()

        assertFalse(harness.store.clearAuth(scope, MdbListAuthError.AUTHORIZATION_REVOKED, "access-stale"))
        assertEquals("access-one", harness.store.authorization()?.tokens?.accessToken)

        assertTrue(harness.store.clearAuth(scope, MdbListAuthError.AUTHORIZATION_REVOKED, "access-one"))
        assertEquals(null, harness.store.authorization())
    }

    @Test
    fun everyProfileSelectMovesTheGeneration() {
        val harness = MdbListTestHarness()
        harness.connected()
        val first = harness.store.scope()
        harness.persistence.profiles[2] = harness.persistence.profiles.getValue(1).replace("access-one", "access-two")

        harness.store.selectProfile(2)
        val second = harness.store.scope()
        assertEquals(2, second.profileId)
        assertNotEquals(first.generation, second.generation)
        assertFalse(harness.store.isCurrent(first))

        harness.store.selectProfile(1)
        val back = harness.store.scope()
        assertEquals(1, back.profileId)
        assertNotEquals(first, back, "selecting the same profile back is a new generation")
        assertFalse(harness.store.isCurrent(first), "a scope from before the selects never commits again")
        assertFalse(harness.store.isCurrent(second))
        assertTrue(runCatching { harness.store.checkScope(first) }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun aScopeFromBeforeASelectWritesAndClearsNothing() {
        val harness = MdbListTestHarness()
        harness.connected()
        val stale = harness.store.scope()
        val profileOne = harness.persistence.profiles.getValue(1)
        harness.persistence.profiles[2] = profileOne.replace("access-one", "access-two")
        harness.store.selectProfile(2)

        assertFalse(harness.store.clearAuth(stale, MdbListAuthError.AUTHORIZATION_REVOKED, "access-one"), "a stale 401 for profile 1")
        assertFalse(harness.store.saveUser(MdbListUser(id = 7L, username = "fake-user"), stale))
        assertFalse(harness.store.authorize(MdbListTokens("access-x", "refresh-x", harness.now + 1L), stale))

        assertEquals("access-two", harness.store.authorization()?.tokens?.accessToken, "profile 2 is untouched")
        assertEquals(profileOne, harness.persistence.profiles.getValue(1), "profile 1's stored credential is untouched")
    }

    @Test
    fun aRequestOvertakenByASelectNeverReachesItsUnauthorizedClear() = runTest {
        val harness = MdbListTestHarness()
        harness.connected()
        val scope = harness.store.scope()
        harness.persistence.profiles[2] = harness.persistence.profiles.getValue(1).replace("access-one", "access-two")
        harness.reply(401)
        harness.engine.intercept = { harness.store.selectProfile(2) } // the switch lands while the request is in flight

        val failure = runCatching { harness.api.post("/sync/watched", "movie-body", scope = scope) }.exceptionOrNull()

        assertTrue(failure is CancellationException, "the scope check ends the request: $failure")
        assertEquals(1, harness.engine.requests.size, "no token refresh, no replay")
        assertEquals("access-two", harness.store.authorization()?.tokens?.accessToken, "profile 2 kept")
        assertTrue(harness.persistence.profiles.getValue(1).contains("access-one"), "profile 1 kept")
    }
}
