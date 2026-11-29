package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.TimeSource

/**
 * W4 review C2 r4, part A, finding 1: `ProviderCredentialSync`'s observer in base mode
 * (`IdentityGate.barrierMode` off, the Compose app) books what it observes by slot BEFORE it reads
 * the scope, and the profile re-baseline records the observed snapshot by slot whether or not
 * there is a scope, exactly as the base did. The expected calls were recorded against the seam
 * commit's version of the file (no behaviour change from the base) and are run unchanged at the
 * tip. Real time (the observer debounces 500 ms); the MDBList key is the credential edited, and
 * every value is a fake.
 *
 * Deliberate break: the observer's early return before booking when there is no scope.
 */
class ProviderCredentialSyncBaseModeObserverTest {

    private class FakeRemote : ProviderCredentialSync.Remote {
        val calls = mutableListOf<String>()

        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            calls += "pull $profileId"
            return emptyList()
        }

        override suspend fun seed(parameters: JsonObject) {
            calls += "seed ${summary(parameters)}"
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "push ${summary(parameters)}"
        }

        private fun summary(parameters: JsonObject): String {
            val profile = parameters["p_profile_id"]?.jsonPrimitive?.content
            val values = (parameters["p_credentials"] as JsonArray).map { element ->
                val credential = element.jsonObject
                credential["provider"]!!.jsonPrimitive.content to
                    credential["credential_json"]!!.jsonObject.values.single().jsonPrimitive.content
            }
            val shape = if (values.any { it.second.isBlank() }) "all" else "only"
            val nonBlank = values.filter { it.second.isNotBlank() }.map { "${it.first}=${it.second}" }.sorted()
            return "$shape p$profile ${nonBlank.joinToString(",")}"
        }
    }

    private val remote = FakeRemote()

    @Volatile
    private var signedIn = false

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.authStateForTest = {
            if (signedIn) AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false) else AuthState.Unauthenticated
        }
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

    private val slot get() = settingsSyncActiveSlot()

    /**
     * The observer sees A while signed out; sign-in arrives with no credential emission; the user
     * changes A to B before any pull → the base pushes B (A was booked by slot, so B is an edit).
     */
    @Test
    fun anEditAfterSignInWithNoEmissionIsPushed() = real {
        MdbListSettingsRepository.setApiKey("A")
        ProviderCredentialSync.startObserving()
        delay(800) // the observer's first emission, signed out
        signedIn = true // no credential-flow emission
        MdbListSettingsRepository.setApiKey("B")
        eventually("the observer push") { remote.calls.isNotEmpty() }
        delay(200)
        assertEquals(listOf("push all p$slot mdblist=B"), remote.calls)
    }

    /**
     * Signed out, observing A; the user sets B and the profile re-baseline runs before the
     * observer's debounce (it books B by slot with no scope); sign-in; the queued emission meets
     * the booked B → the base sends nothing.
     */
    @Test
    fun aRebaselineWithNoScopeBooksTheObservedSnapshotBySlot() = real {
        MdbListSettingsRepository.setApiKey("A")
        ProviderCredentialSync.startObserving()
        delay(800) // the observer's first emission, signed out
        MdbListSettingsRepository.setApiKey("B")
        ProviderCredentialSync.onProfileChanged() // ahead of the debounce
        signedIn = true
        delay(1_200) // the queued emission for B
        assertEquals(emptyList(), remote.calls)
    }
}
