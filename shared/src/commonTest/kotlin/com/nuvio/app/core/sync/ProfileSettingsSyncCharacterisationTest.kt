package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.home.HomeCatalogSettingsSyncService
import com.nuvio.app.features.home.SupabaseHomeCatalogSettingsBlob
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.tracking.TrackingSourceSettingsSyncService
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktCommentsStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4a): `ProfileSettingsSync` as it behaves for one
 * identity, recorded at the seam (what was pulled and pushed, in order, with which payload) and on
 * the stores. Recorded on the seam commit and run unchanged after every later W4 commit; a
 * difference is a P1 against the later tip. No account or profile change anywhere here.
 *
 * The setting every case edits is the Trakt comments toggle (`trakt_comments_settings`); the
 * credential is the MDBList key. Remote blobs carry only the features a case needs (the pull is
 * presence-gated), or are this device's own export captured through a push.
 */
class ProfileSettingsSyncCharacterisationTest {

    private class SettingsRemote : ProfileSettingsSync.Remote {
        val calls = mutableListOf<String>()
        val blobs = mutableMapOf<String, JsonObject?>()
        val failingPlatforms = mutableSetOf<String>()
        var lastPushedBlob: JsonObject? = null
        var pushFailures = 0
        var pullGate: CompletableDeferred<Unit>? = null
        var pullEntered: CompletableDeferred<Unit>? = null

        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            val name = platformName(platform)
            pullEntered?.complete(Unit)
            pullGate?.await()
            if (platform in failingPlatforms) {
                calls += "pull $name failed"
                error("scripted pull failure")
            }
            calls += "pull $name"
            return blobs[platform]
        }

        override suspend fun push(parameters: JsonObject) {
            val blob = parameters["p_settings_json"]!!.jsonObject
            val features = blob["features"]!!.jsonObject
            val comments = features["trakt_comments_settings"]?.jsonObject?.decodeSyncBoolean("comments_enabled")
            val key = features["mdblist_settings"]?.jsonObject?.decodeSyncString("mdblist_api_key")
            val platform = platformName(parameters["p_platform"]!!.jsonPrimitive.content)
            val line = "push $platform p${parameters["p_profile_id"]!!.jsonPrimitive.content} " +
                "comments=${comments ?: "-"} mdblistKey=${key ?: "-"}"
            if (pushFailures > 0) {
                pushFailures--
                calls += "$line failed"
                error("scripted push failure")
            }
            calls += line
            lastPushedBlob = blob
        }

        private fun platformName(platform: String) = if (platform == SyncPlatformProvider.platform) "own" else platform
    }

    /** The credential service's seam: records the seed only (no rows on the server for this profile). */
    private class CredentialRemote : ProviderCredentialSync.Remote {
        val calls = mutableListOf<String>()
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            calls += "pull $profileId"
            return emptyList()
        }

        override suspend fun seed(parameters: JsonObject) {
            calls += "seed ${nonBlank(parameters)}"
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "push ${nonBlank(parameters)}"
        }

        private fun nonBlank(parameters: JsonObject): String =
            (parameters["p_credentials"] as JsonArray).map { it.jsonObject }
                .map { it["provider"]!!.jsonPrimitive.content to it["credential_json"]!!.jsonObject.values.single().jsonPrimitive.content }
                .filter { it.second.isNotBlank() }
                .map { "${it.first}=${it.second}" }
                .sorted()
                .joinToString(",")
    }

    /** `startObserving` also starts the tracking observer; nothing here pulls it, so it never pushes. */
    private class SilentTrackingRemote : TrackingSourceSettingsSyncService.Remote {
        val calls = mutableListOf<String>()
        override suspend fun pullSettingsJson(profileId: Int): JsonObject? = null.also { calls += "pull" }
        override suspend fun push(parameters: JsonObject) {
            calls += "push"
        }
    }

    private class SilentHomeRemote : HomeCatalogSettingsSyncService.Remote {
        val calls = mutableListOf<String>()
        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? = null.also { calls += "pull" }
        override suspend fun push(parameters: JsonObject) {
            calls += "push"
        }
    }

    private val remote = SettingsRemote()
    private val credentials = CredentialRemote()
    private val tracking = SilentTrackingRemote()
    private val home = SilentHomeRemote()
    private var savedLegacyPlatforms: List<String> = emptyList()
    private val slot get() = settingsSyncActiveSlot()

    private val signedIn = AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false)

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.authStateForTest = { signedIn }
        SettingsSyncTestHooks.activeSlotForTest = null
        ProfileSettingsSync.clearAccountState() // also the credential, tracking and home services
        ProfileSettingsSync.remoteForTest = remote
        ProviderCredentialSync.remoteForTest = credentials
        TrackingSourceSettingsSyncService.remoteForTest = tracking
        HomeCatalogSettingsSyncService.remoteForTest = home
        savedLegacyPlatforms = SyncPlatformProvider.legacySettingsPlatforms
        SyncPlatformProvider.legacySettingsPlatforms = emptyList()
        resetStores()
    }

    @AfterTest
    fun tearDown() {
        ProfileSettingsSync.clearAccountState()
        resetStores()
        ProfileSettingsSync.remoteForTest = null
        ProviderCredentialSync.remoteForTest = null
        TrackingSourceSettingsSyncService.remoteForTest = null
        HomeCatalogSettingsSyncService.remoteForTest = null
        SyncPlatformProvider.legacySettingsPlatforms = savedLegacyPlatforms
        SettingsSyncTestHooks.resetForTest()
    }

    private fun resetStores() {
        TraktCommentsStorage.replaceFromSyncPayload(JsonObject(emptyMap()))
        TraktCommentsSettings.onProfileChanged()
        MdbListSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.setApiKey("")
    }

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(60_000) { block() } } }

    /** Longer than the observer's 1.5 s debounce plus the push. */
    private suspend fun afterDebounce() = delay(2_200)

    private fun comments() = TraktCommentsSettings.enabled.value

    private fun blob(comments: Boolean? = null, mdbListKey: String? = null) = buildJsonObject {
        put("version", 4)
        put("features", buildJsonObject {
            if (comments != null) put("trakt_comments_settings", buildJsonObject { put("comments_enabled", encodeSyncBoolean(comments)) })
            if (mdbListKey != null) put("mdblist_settings", buildJsonObject { put("mdblist_api_key", encodeSyncString(mdbListKey)) })
        })
    }

    /** This device's own export as the server would hold it, captured through a push, then forgotten. */
    private suspend fun ownExport(): JsonObject {
        assertTrue(ProfileSettingsSync.pushCurrentProfileToRemote())
        val export = remote.lastPushedBlob!!
        remote.calls.clear()
        return export
    }

    /** The server holds exactly this device's settings; a pull settles the gate without applying. */
    private suspend fun settledByAMatchingPull() {
        remote.blobs[SyncPlatformProvider.platform] = ownExport()
        assertFalse(ProfileSettingsSync.pull(slot))
        remote.calls.clear()
    }

    private suspend fun observing() {
        ProfileSettingsSync.startObserving()
        delay(300) // the observer's first emission is dropped; edits come after it
    }

    @Test
    fun anAppliedPullsEchoIsSuppressedOnceAndLaterEditsPush() = real {
        observing()
        remote.blobs[SyncPlatformProvider.platform] = blob(comments = false)
        assertTrue(ProfileSettingsSync.pull(slot), "a differing remote blob applies")
        assertFalse(comments())
        afterDebounce() // the apply's echo: the skip marker matches it, no push
        TraktCommentsSettings.setEnabled(true)
        afterDebounce() // a mismatch: pushed
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // back to the applied state: the marker was spent on the echo, so this pushes
        assertEquals(
            listOf("pull own", "push own p$slot comments=true mdblistKey=-", "push own p$slot comments=false mdblistKey=-"),
            remote.calls,
        )
    }

    @Test
    fun aMarkerArmedBeforeTheFirstPullIsDroppedByThatPull() = real {
        remote.blobs[SyncPlatformProvider.platform] = ownExport()
        observing()
        ProfileSettingsSync.onProfileChanged() // arms the marker with the current state S
        assertFalse(ProfileSettingsSync.pull(slot), "matches: settles without applying")
        // S -> T -> S inside one debounce window: distinct passes T then S, debounce keeps S.
        TraktCommentsSettings.setEnabled(false)
        delay(300)
        TraktCommentsSettings.setEnabled(true)
        afterDebounce()
        assertEquals(listOf("pull own", "push own p$slot comments=true mdblistKey=-"), remote.calls, "S is pushed: no marker survived the pull")
    }

    @Test
    fun signaturesAreComparedWithoutCredentialsButACredentialBearingBlobAppliesOnce() = real {
        val export = ownExport()
        remote.blobs[SyncPlatformProvider.platform] = export
        assertFalse(ProfileSettingsSync.pull(slot), "equal to local: nothing applied")
        val withKey = JsonObject(
            export + ("features" to JsonObject(
                export["features"]!!.jsonObject + ("mdblist_settings" to blob(mdbListKey = "K-remote")["features"]!!.jsonObject["mdblist_settings"]!!),
            )),
        )
        remote.blobs[SyncPlatformProvider.platform] = withKey
        assertTrue(ProfileSettingsSync.pull(slot), "equal once stripped, but it carries a credential: applied once (the migration)")
        assertEquals("", MdbListSettingsRepository.snapshot().apiKey, "the blob's credential is stripped from the apply, not imported")
        assertEquals(listOf("pull own", "pull own"), remote.calls, "no push")
        // The stripped credential was staged: the credential pull fills the void and seeds it.
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals("K-remote", MdbListSettingsRepository.snapshot().apiKey)
        assertEquals(listOf("pull $slot", "seed mdblist=K-remote"), credentials.calls)
    }

    @Test
    fun theLegacyMigrationSeedsOurNamespaceWithTheLegacyCredentials() = real {
        SyncPlatformProvider.legacySettingsPlatforms = listOf("legacy-a", "legacy-b")
        remote.blobs[SyncPlatformProvider.platform] = null
        remote.blobs["legacy-a"] = null
        remote.blobs["legacy-b"] = blob(comments = false, mdbListKey = "K-legacy")
        assertTrue(ProfileSettingsSync.pull(slot))
        assertFalse(comments(), "the legacy blob applied")
        assertEquals("", MdbListSettingsRepository.snapshot().apiKey, "its credential is staged, not applied")
        assertEquals(
            listOf("pull own", "pull legacy-a", "pull legacy-b", "push own p$slot comments=false mdblistKey=K-legacy"),
            remote.calls,
            "our namespace is seeded with the export plus the legacy credentials",
        )
        // The credential pull migrates the staged key, then the blob is rewritten sanitised.
        ProviderCredentialSync.syncFromRemote(slot)
        assertEquals("K-legacy", MdbListSettingsRepository.snapshot().apiKey)
        assertEquals(listOf("pull $slot", "seed mdblist=K-legacy"), credentials.calls)
        assertEquals("push own p$slot comments=false mdblistKey=-", remote.calls.last(), "the sanitised rewrite")
        assertEquals(5, remote.calls.size)
    }

    @Test
    fun aGatedEditWaitsForTheSettleAndAnInconclusiveLegacyLookupKeepsTheGateClosed() = real {
        SyncPlatformProvider.legacySettingsPlatforms = listOf("legacy-a")
        remote.blobs[SyncPlatformProvider.platform] = null
        remote.failingPlatforms += "legacy-a"
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // before the first settled pull: deferred, not pushed
        assertFalse(ProfileSettingsSync.pull(slot), "a legacy fetch that threw is inconclusive")
        afterDebounce()
        assertEquals(listOf("pull own", "pull legacy-a failed"), remote.calls, "the gate stays closed")
        remote.failingPlatforms.clear()
        remote.blobs["legacy-a"] = null
        assertFalse(ProfileSettingsSync.pull(slot), "provably empty: settles")
        afterDebounce()
        assertEquals(
            listOf("pull own", "pull legacy-a failed", "pull own", "pull legacy-a", "push own p$slot comments=false mdblistKey=-"),
            remote.calls,
            "the settle replays the deferred edit",
        )
    }

    @Test
    fun aGatedEditThatThePullOverwritesIsNotReplayedButTheApplysEchoPushes() = real {
        observing()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // deferred
        remote.blobs[SyncPlatformProvider.platform] = blob(comments = true)
        assertTrue(ProfileSettingsSync.pull(slot))
        assertTrue(comments(), "remote wins over the pre-settle edit")
        afterDebounce()
        assertEquals(listOf("pull own", "push own p$slot comments=true mdblistKey=-"), remote.calls)
    }

    @Test
    fun anonymousAndSignedOutEmissionsNeverPush() = real {
        settledByAMatchingPull()
        observing()
        SettingsSyncTestHooks.authStateForTest = { signedIn.copy(isAnonymous = true) }
        TraktCommentsSettings.setEnabled(false)
        afterDebounce()
        SettingsSyncTestHooks.authStateForTest = { AuthState.Unauthenticated }
        TraktCommentsSettings.setEnabled(true)
        afterDebounce()
        assertEquals(emptyList(), remote.calls)
        SettingsSyncTestHooks.authStateForTest = { signedIn }
        TraktCommentsSettings.setEnabled(false)
        afterDebounce()
        assertEquals(listOf("push own p$slot comments=false mdblistKey=-"), remote.calls)
    }

    @Test
    fun aFailedPushIsNotRetriedUntilTheNextTrigger() = real {
        settledByAMatchingPull()
        observing()
        remote.pushFailures = 1
        TraktCommentsSettings.setEnabled(false)
        afterDebounce()
        afterDebounce()
        assertEquals(listOf("push own p$slot comments=false mdblistKey=- failed"), remote.calls, "no retry of its own")
        TraktCommentsSettings.setEnabled(true)
        afterDebounce()
        assertEquals(
            listOf("push own p$slot comments=false mdblistKey=- failed", "push own p$slot comments=true mdblistKey=-"),
            remote.calls,
        )
    }

    @Test
    fun anEditWhoseEmissionLandsWhileAPullIsInFlightIsNotPushed() = real {
        settledByAMatchingPull()
        observing()
        remote.pullGate = CompletableDeferred()
        remote.pullEntered = CompletableDeferred()
        val pull = async { ProfileSettingsSync.pull(slot) }
        remote.pullEntered!!.await()
        TraktCommentsSettings.setEnabled(false)
        afterDebounce() // the emission arrives while the server sync is in flight: dropped
        remote.pullGate!!.complete(Unit)
        assertFalse(pull.await(), "the remote matches the export taken before the fetch")
        afterDebounce()
        assertEquals(listOf("pull own"), remote.calls)
        assertFalse(comments(), "the edit stays local")
    }
}
