package com.nuvio.app.features.simkl

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * W4 C3 fix round 2 (review A3): [simklLoaderClaim], exhaustively. A claim is the loader's own iff
 * the current id is its id, the generation has not moved and nothing has published over it; an
 * owner reads, publishes on a live gate (releases on a closed one) and releases on exit; anyone else
 * does nothing, whatever the other inputs.
 */
class SimklLoaderClaimDecisionTest {
    private val mine = 7L

    @Test
    fun everyInputCombination() {
        var cases = 0
        for (stage in SimklLoaderStage.entries) {
            for (current in listOf<Long?>(null, mine, mine - 1L, mine + 1L)) {
                for (published in listOf(false, true)) {
                    for (live in listOf(false, true)) {
                        for (moved in listOf(false, true)) {
                            cases += 1
                            val owns = current == mine && !published && !moved
                            val expected = when {
                                !owns -> SimklLoaderAction.Nothing
                                stage == SimklLoaderStage.BeforeRead -> SimklLoaderAction.Read
                                stage == SimklLoaderStage.AtPublication && live -> SimklLoaderAction.Publish
                                else -> SimklLoaderAction.Release
                            }
                            assertEquals(
                                expected,
                                simklLoaderClaim(stage, mine, current, published, live, moved),
                                "stage=$stage current=$current published=$published live=$live moved=$moved",
                            )
                        }
                    }
                }
            }
        }
        assertEquals(3 * 4 * 2 * 2 * 2, cases)
    }

    @Test
    fun aLaterClaimOnTheSameProfileAndGenerationIsNeverTheEarlierLoaders() {
        for (stage in SimklLoaderStage.entries) {
            assertEquals(SimklLoaderAction.Nothing, simklLoaderClaim(stage, mine, mine + 1L, published = false, liveOnProfile = true, generationMoved = false))
        }
    }

    @Test
    fun aReleaseHappensAtMostOnce() {
        // The owner releases at publication (closed gate); the release clears the current id, so its exit finds nothing.
        assertEquals(SimklLoaderAction.Release, simklLoaderClaim(SimklLoaderStage.AtPublication, mine, mine, false, liveOnProfile = false, generationMoved = false))
        assertEquals(SimklLoaderAction.Nothing, simklLoaderClaim(SimklLoaderStage.OnExit, mine, current = null, false, liveOnProfile = false, generationMoved = false))
        // After its own publication, its exit releases nothing.
        assertEquals(SimklLoaderAction.Nothing, simklLoaderClaim(SimklLoaderStage.OnExit, mine, mine, published = true, liveOnProfile = true, generationMoved = false))
    }
}
