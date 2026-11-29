package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.TimeSource

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4a): `ProviderCredentialSync` as it behaves for one
 * identity, recorded at the seam (what was pulled, seeded and pushed, in order, with which
 * payload) and on the stores. Recorded on the seam commit and run unchanged after every later
 * W4 commit; a difference is a P1 against the later tip. No identity change anywhere here.
 *
 * The MDBList key is the credential every case edits (the other providers stay blank).
 */
class ProviderCredentialSyncCharacterisationTest {

    private class FakeRemote : ProviderCredentialSync.Remote {
        val calls = mutableListOf<String>()
        var rows: List<SupabaseProviderCredential> = emptyList()
        var pushFailures = 0
        var pullGate: CompletableDeferred<Unit>? = null
        var pullEntered: CompletableDeferred<Unit>? = null

        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            calls += "pull $profileId"
            pullEntered?.complete(Unit)
            pullGate?.await()
            return rows
        }

        override suspend fun seed(parameters: JsonObject) {
            calls += "seed ${summary(parameters)}"
        }

        override suspend fun push(parameters: JsonObject) {
            val line = "push ${summary(parameters)}"
            if (pushFailures > 0) {
                pushFailures--
                calls += "$line failed"
                error("scripted push failure")
            }
            calls += line
        }

        /**
         * `p_profile_id`, "all" when the payload also carries blank providers (a whole snapshot)
         * or "only" when it carries just its non-blank ones (a restricted replay or a seed), and
         * the non-blank providers with their values, sorted.
         */
        private fun summary(parameters: JsonObject): String {
            val profile = parameters["p_profile_id"]?.jsonPrimitive?.content
            val values = (parameters["p_credentials"] as JsonArray).map { element ->
                val credential = element.jsonObject
                val provider = credential["provider"]!!.jsonPrimitive.content
                val value = credential["credential_json"]!!.jsonObject.values.single().jsonPrimitive.content
                provider to value
            }
            val shape = if (values.any { it.second.isBlank() }) "all" else "only"
            val nonBlank = values.filter { it.second.isNotBlank() }.map { "${it.first}=${it.second}" }.sorted()
            return "$shape p$profile ${nonBlank.joinToString(",")}"
        }
    }

    private val remote = FakeRemote()

    private fun row(provider: String, value: String) = SupabaseProviderCredential(
        provider = provider,
        credentialJson = buildJsonObject { put(PROVIDER_API_KEY_FIELD, value) },
    )

    private fun mdbList(value: String) = row(ProviderCredentialIds.MDBLIST, value)

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false) }
        SettingsSyncTestHooks.activeSlotForTest = null
        ProviderCredentialSync.clearAccountState()
        ProviderCredentialSync.remoteForTest = remote
        MdbListSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.setApiKey("")
    }

    @AfterTest
    fun tearDown() {
        ProviderCredentialSync.clearAccountState()
        ProviderCredentialSync.remoteForTest = null
        MdbListSettingsRepository.setApiKey("")
        SettingsSyncTestHooks.resetForTest()
    }

    private fun real(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(20_000) { block() } } }

    private suspend fun eventually(what: String, condition: () -> Boolean) {
        val mark = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (mark.elapsedNow().inWholeMilliseconds > 5_000) error("timed out waiting for $what: ${remote.calls}")
            delay(20)
        }
    }

    private fun localKey() = MdbListSettingsRepository.snapshot().apiKey

    /** The server holds A for MDBList, and so does this device (a first pull baselines it). */
    private suspend fun baselinedAt(value: String) {
        MdbListSettingsRepository.setApiKey(value)
        remote.rows = listOf(mdbList(value))
        ProviderCredentialSync.syncFromRemote(1)
        ProviderCredentialSync.startObserving()
        delay(800) // the observer's first emission (debounced) only meets the baseline
        remote.calls.clear()
    }

    /** An observer push that fails holds the edit; the edit is made here. */
    private suspend fun heldEdit(value: String) {
        remote.pushFailures = 1
        MdbListSettingsRepository.setApiKey(value)
        eventually("the failed observer push") { remote.calls.any { it.endsWith("failed") } }
    }

    @Test
    fun aHeldEditThenTheServerAgrees() = real {
        baselinedAt("A")
        heldEdit("B")
        remote.rows = listOf(mdbList("B"))
        ProviderCredentialSync.syncFromRemote(1)
        // Settled: the server already has B, so nothing is replayed, and nothing is held any more.
        remote.rows = listOf(mdbList("C"))
        ProviderCredentialSync.syncFromRemote(1)
        assertEquals(listOf("push all p1 mdblist=B failed", "pull 1", "pull 1"), remote.calls)
        assertEquals("C", localKey(), "with the debt retired the server's later value applies")
    }

    @Test
    fun anEditThenAnUndo() = real {
        baselinedAt("A")
        heldEdit("B")
        MdbListSettingsRepository.setApiKey("A")
        delay(800) // the observer sees A again: back at the baseline, the held edit is dropped
        remote.rows = listOf(mdbList("A"))
        ProviderCredentialSync.syncFromRemote(1)
        assertEquals(listOf("push all p1 mdblist=B failed", "pull 1"), remote.calls)
        assertEquals("A", localKey())
    }

    @Test
    fun aFailedReplayThenARetry() = real {
        baselinedAt("A")
        heldEdit("B")
        remote.pushFailures = 1
        ProviderCredentialSync.syncFromRemote(1) // replay fails: B is held again
        assertEquals("B", localKey(), "the local edit wins over the server's A")
        ProviderCredentialSync.syncFromRemote(1) // the retry replays B
        remote.rows = listOf(mdbList("B"))
        ProviderCredentialSync.syncFromRemote(1) // nothing owed any more
        assertEquals(
            listOf("push all p1 mdblist=B failed", "pull 1", "push only p1 mdblist=B failed", "pull 1", "push only p1 mdblist=B", "pull 1"),
            remote.calls,
        )
        assertEquals("B", localKey())
    }

    @Test
    fun aFailedObserverPushThenARetry() = real {
        baselinedAt("A")
        heldEdit("B")
        ProviderCredentialSync.syncFromRemote(1) // the next pull replays the held provider only
        assertEquals(listOf("push all p1 mdblist=B failed", "pull 1", "push only p1 mdblist=B"), remote.calls)
        assertEquals("B", localKey())
    }

    @Test
    fun aConcurrentEditDuringAPull() = real {
        MdbListSettingsRepository.setApiKey("A")
        remote.rows = listOf(mdbList("A"))
        ProviderCredentialSync.syncFromRemote(1)
        remote.calls.clear()
        remote.pullGate = CompletableDeferred()
        remote.pullEntered = CompletableDeferred()
        val pull = async { ProviderCredentialSync.syncFromRemote(1) }
        remote.pullEntered!!.await()
        MdbListSettingsRepository.setApiKey("C") // the user edits while the rows are in flight
        remote.pullGate!!.complete(Unit)
        pull.await()
        assertEquals(listOf("pull 1", "push only p1 mdblist=C"), remote.calls, "the live edit is replayed on its own")
        assertEquals("C", localKey(), "the live edit wins over the row the pull returned")
    }
}
