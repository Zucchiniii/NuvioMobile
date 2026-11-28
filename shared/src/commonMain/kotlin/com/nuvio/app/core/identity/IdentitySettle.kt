package com.nuvio.app.core.identity

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.AddonListOwner
import com.nuvio.app.features.addons.AddonRead
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.SettledCheck
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Fork (scope identity W3a; docs/batch-scope-identity-spec.md 9.2.6): what a stream request waits
 * for before it reads the add-on list, and the check it makes at its completion point. Both are
 * owner admissions under the CALLER's token, so a request started under one identity can never be
 * answered from another's list. The Swift request owners (StreamsViewModel, NextEpisodeAutoPlay)
 * call these; nothing here is shared state between requests.
 *
 * Log lines (the DEBUG console mirror copies `[AddonSettle]`): epoch, generation and revision only.
 */

sealed interface AddonSettle {
    /** The list is ready for this token: the owner's [generation] and content [revision] at that read. */
    data class Settled(val generation: Long, val revision: Long) : AddonSettle
    /** The token no longer holds (another profile, account or session). */
    data object IdentityChanged : AddonSettle
    data object TimedOut : AddonSettle
}

object IdentitySettle {
    private val log = Logger.withTag("AddonSettle")
    const val DEFAULT_TIMEOUT_MS: Long = 8_000

    /**
     * Calls `initialize()`, then on each owner publication runs `read(token)`: IdentityChanged →
     * IdentityChanged; Ready → Settled(generation, revision) of that same read; NotReady → keep
     * waiting; [timeoutMs] → TimedOut.
     */
    suspend fun awaitAddonsSettled(token: IdentityToken?, timeoutMs: Long = DEFAULT_TIMEOUT_MS): AddonSettle =
        awaitAddonsSettled(AddonRepository.owner, token, timeoutMs) { AddonRepository.initialize() }

    /** At a request's completion point: Ready only for the same generation and content revision, under [token]. */
    fun checkAddonsSettled(token: IdentityToken?, generation: Long, revision: Long): SettledCheck =
        AddonRepository.owner.checkSettled(token, generation, revision)

    internal suspend fun awaitAddonsSettled(
        owner: AddonListOwner,
        token: IdentityToken?,
        timeoutMs: Long,
        initialize: () -> Unit,
    ): AddonSettle {
        initialize()
        var outcome: AddonSettle? = null
        withTimeoutOrNull(timeoutMs) {
            owner.publications.first {
                outcome = when (val read = owner.read(token)) {
                    is AddonRead.Ready -> AddonSettle.Settled(read.key.generation, read.revision)
                    AddonRead.IdentityChanged -> AddonSettle.IdentityChanged
                    AddonRead.NotReady -> null
                }
                outcome != null
            }
        }
        val epoch = token?.epoch?.value
        return when (val result = outcome) {
            is AddonSettle.Settled -> result.also {
                log.i { "[AddonSettle] settled epoch=$epoch generation=${it.generation} revision=${it.revision}" }
            }
            AddonSettle.IdentityChanged -> result.also { log.i { "[AddonSettle] identity changed epoch=$epoch" } }
            else -> AddonSettle.TimedOut.also { log.w { "[AddonSettle] timed out epoch=$epoch ms=$timeoutMs" } }
        }
    }
}
