package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.home.HomeCatalogSettingsSyncService
import com.nuvio.app.features.home.SupabaseHomeCatalogSettingsBlob
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.tracking.TrackingSourceSettingsSyncService
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktCommentsStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * W4 review C2 r4, part B, finding 2: base mode (`IdentityGate.barrierMode` off, the Compose app)
 * keeps the base's single pending gated-push slot across a profile change. A's observer records a
 * gated edit; the profile changes to B; B's first pull finds an empty namespace and its settle
 * spends the single slot, so (after the pull's marker reset) B's current settings are pushed; a
 * later return to A spends nothing.
 *
 * The expected calls were recorded with the base's `ProfileSettingsSync.kt` (the seam commit
 * 7d3d36a37, base behaviour plus the test seams) in place. Same harness as
 * [ProfileSettingsSyncCharacterisationTest]; the profile change moves the active slot the sync
 * services read (the stores themselves stay on one profile, so A's edit is still B's state).
 *
 * Deliberate break: the per-identity debt in base mode → B's settle pushes nothing and A's return
 * pushes A's edit.
 */
class ProfileSettingsSyncBaseModeProfileSwitchTest {

    private class SettingsRemote : ProfileSettingsSync.Remote {
        val calls = mutableListOf<String>()

        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            calls += "pull p$profileId ${if (platform == SyncPlatformProvider.platform) "own" else platform}"
            return null
        }

        override suspend fun push(parameters: JsonObject) {
            val features = parameters["p_settings_json"]!!.jsonObject["features"]!!.jsonObject
            val comments = features["trakt_comments_settings"]?.jsonObject?.decodeSyncBoolean("comments_enabled")
            calls += "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} comments=${comments ?: "-"}"
        }
    }

    private class SilentCredentialRemote : ProviderCredentialSync.Remote {
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> = emptyList()
        override suspend fun seed(parameters: JsonObject) = Unit
        override suspend fun push(parameters: JsonObject) = Unit
    }

    private class SilentTrackingRemote : TrackingSourceSettingsSyncService.Remote {
        override suspend fun pullSettingsJson(profileId: Int): JsonObject? = null
        override suspend fun push(parameters: JsonObject) = Unit
    }

    private class SilentHomeRemote : HomeCatalogSettingsSyncService.Remote {
        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? = null
        override suspend fun push(parameters: JsonObject) = Unit
    }

    private val remote = SettingsRemote()
    private var savedLegacyPlatforms: List<String> = emptyList()
    private val slotA = 1
    private val slotB = 2

    @Volatile
    private var active = slotA

    @BeforeTest
    fun setUp() {
        IdentityGate.barrierMode = false
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false) }
        active = slotA
        SettingsSyncTestHooks.activeSlotForTest = { active }
        ProfileSettingsSync.clearAccountState()
        ProfileSettingsSync.remoteForTest = remote
        ProviderCredentialSync.remoteForTest = SilentCredentialRemote()
        TrackingSourceSettingsSyncService.remoteForTest = SilentTrackingRemote()
        HomeCatalogSettingsSyncService.remoteForTest = SilentHomeRemote()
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

    private suspend fun afterDebounce() = delay(2_200)

    @Test
    fun aGatedEditBeforeAProfileChangeIsSpentByTheNextProfilesFirstSettle() = real {
        ProfileSettingsSync.startObserving()
        delay(300) // the observer's first emission is dropped; edits come after it
        TraktCommentsSettings.setEnabled(false) // A's edit, before A's first pull settles
        afterDebounce() // gated: recorded, not pushed
        active = slotB // the profile change, as the fan-out ends it
        ProfileSettingsSync.onProfileChanged()
        assertFalse(ProfileSettingsSync.pull(slotB), "B's namespace is provably empty: settles")
        afterDebounce()
        active = slotA // back to A
        ProfileSettingsSync.onProfileChanged()
        assertFalse(ProfileSettingsSync.pull(slotA), "A's namespace is provably empty: settles")
        afterDebounce()
        assertEquals(
            listOf("pull p$slotB own", "push p$slotB comments=false", "pull p$slotA own"),
            remote.calls,
            "the base: B's settle spends the single pending slot; A's return spends nothing",
        )
    }
}
