package com.nuvio.app.features.simkl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 2 (review A2): [SimklRefreshKeys]. Equal (generation, identity) composites get one
 * key; different composites never share one, also when only the identity differs (an old and a new
 * epoch at the same snapshot generation) or only the generation does; eviction only issues a fresh
 * key, never a reused one.
 */
class SimklRefreshKeysTest {
    @Test
    fun equalCompositesShareAKeyAndDifferentOnesNever() {
        val keys = SimklRefreshKeys<String>()
        val composites = listOf(1L to "epoch-5", 1L to "epoch-6", 2L to "epoch-5", 2L to "epoch-6")
        val issued = composites.map { (generation, identity) -> keys.keyFor(generation, identity) }
        assertEquals(issued.size, issued.toSet().size, "distinct composites, distinct keys: $issued")
        composites.forEachIndexed { index, (generation, identity) ->
            assertEquals(issued[index], keys.keyFor(generation, identity), "the same composite, the same key")
        }
    }

    @Test
    fun anOldAndANewEpochAtOneGenerationNeverCoalesce() {
        val keys = SimklRefreshKeys<String>()
        assertNotEquals(keys.keyFor(9L, "old-epoch"), keys.keyFor(9L, "new-epoch"))
    }

    @Test
    fun evictionIssuesAFreshKeyNeverAReusedOne() {
        val keys = SimklRefreshKeys<Int>(capacity = 2)
        val first = keys.keyFor(1L, 1)
        val seen = mutableSetOf(first)
        for (identity in 2..5) assertTrue(seen.add(keys.keyFor(1L, identity)), "a new key for identity $identity")
        val again = keys.keyFor(1L, 1)
        assertTrue(again !in seen, "an evicted composite gets a fresh key ($again), never another composite's")
    }
}
