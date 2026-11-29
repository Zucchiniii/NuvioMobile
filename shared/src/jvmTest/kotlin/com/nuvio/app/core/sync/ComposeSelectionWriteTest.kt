package com.nuvio.app.core.sync

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.ProfileIdentityRouterProvider
import com.nuvio.app.features.home.HomeCatalogSettingsRepository
import com.nuvio.app.features.home.HomeCatalogSettingsStorage
import com.nuvio.app.features.home.HomeCatalogSettingsSyncService
import com.nuvio.app.features.home.SupabaseHomeCatalogSettingsBlob
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingSourceSettingsSyncService
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktCommentsStorage
import com.nuvio.app.features.trakt.TraktSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.2 and 10.9, "composeApp"): the Compose app runs the
 * base code path (`IdentityGate.barrierMode` off, the DEFAULT profile router). After a normal
 * profile selection (1, then 2) a settings pull, a credential seed and the settings pushes of the
 * three services land in profile 2, every call made through the library seam exactly as at the
 * base: the recorded call list below was recorded on the base (`c53b77823`, before the home-catalog
 * and tracking-source services were bound) and is compared unchanged on the tip.
 */
class ComposeSelectionWriteTest {

    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun JsonObject.profile() = this["p_profile_id"]!!.jsonPrimitive.content

    private val settingsRemote = object : ProfileSettingsSync.Remote {
        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            calls += "settings pull p$profileId ${if (platform == SyncPlatformProvider.platform) "own" else platform}"
            return if (platform == SyncPlatformProvider.platform) ownBlob else null
        }

        override suspend fun push(parameters: JsonObject) {
            val features = parameters["p_settings_json"]!!.jsonObject["features"]!!.jsonObject
            val comments = features["trakt_comments_settings"]?.jsonObject?.decodeSyncBoolean("comments_enabled")
            calls += "settings push p${parameters.profile()} comments=${comments ?: "-"}"
        }
    }

    private val credentialRemote = object : ProviderCredentialSync.Remote {
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            calls += "credential pull p$profileId"
            return emptyList()
        }

        override suspend fun seed(parameters: JsonObject) {
            calls += "credential seed p${parameters.profile()} n=${(parameters["p_credentials"] as JsonArray).size}"
        }

        override suspend fun push(parameters: JsonObject) {
            calls += "credential push p${parameters.profile()}"
        }
    }

    private val homeRemote = object : HomeCatalogSettingsSyncService.Remote {
        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? {
            calls += "home pull p$profileId"
            return SupabaseHomeCatalogSettingsBlob(
                profileId = profileId,
                settingsJson = buildJsonObject {
                    put("hide_discover", true)
                    putJsonArray("items") { }
                },
            )
        }

        override suspend fun push(parameters: JsonObject) {
            val discover = parameters["p_settings_json"]!!.jsonObject["hide_discover"]?.jsonPrimitive?.booleanOrNull
            calls += "home push p${parameters.profile()} discover=$discover"
        }
    }

    private val trackingRemote = object : TrackingSourceSettingsSyncService.Remote {
        override suspend fun pullSettingsJson(profileId: Int): JsonObject? {
            calls += "tracking pull p$profileId"
            return null
        }

        override suspend fun push(parameters: JsonObject) {
            val cap = parameters["p_settings_json"]!!.jsonObject["continue_watching_days_cap"]?.jsonPrimitive?.content
            calls += "tracking push p${parameters.profile()} cap=$cap"
        }
    }

    private var ownBlob: JsonObject? = null
    private var originalSlot = 1
    private var savedLegacyPlatforms: List<String> = emptyList()

    @BeforeTest
    fun setUp() {
        IdentityGate.barrierMode = false
        SettingsSyncTestHooks.activeSlotForTest = null
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false) }
        originalSlot = ProfileRepository.activeProfileId
        savedLegacyPlatforms = SyncPlatformProvider.legacySettingsPlatforms
        SyncPlatformProvider.legacySettingsPlatforms = emptyList()
        ProfileSettingsSync.clearAccountState()
        HomeCatalogSettingsSyncService.clearAccountState()
        TrackingSourceSettingsSyncService.clearAccountState()
        ProfileSettingsSync.remoteForTest = settingsRemote
        ProviderCredentialSync.remoteForTest = credentialRemote
        HomeCatalogSettingsSyncService.remoteForTest = homeRemote
        TrackingSourceSettingsSyncService.remoteForTest = trackingRemote
        resetStores()
    }

    @AfterTest
    fun tearDown() {
        ProfileSettingsSync.clearAccountState()
        HomeCatalogSettingsSyncService.clearAccountState()
        TrackingSourceSettingsSyncService.clearAccountState()
        resetStores()
        ProfileRepository.selectProfile(originalSlot)
        ProfileSettingsSync.remoteForTest = null
        ProviderCredentialSync.remoteForTest = null
        HomeCatalogSettingsSyncService.remoteForTest = null
        TrackingSourceSettingsSyncService.remoteForTest = null
        SyncPlatformProvider.legacySettingsPlatforms = savedLegacyPlatforms
        SettingsSyncTestHooks.resetForTest()
    }

    private fun resetStores() {
        TraktCommentsStorage.replaceFromSyncPayload(JsonObject(emptyMap()))
        TraktCommentsSettings.onProfileChanged()
        MdbListSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.setApiKey("")
        HomeCatalogSettingsStorage.savePayload("")
        HomeCatalogSettingsRepository.onProfileChanged()
        TraktSettingsRepository.ensureLoaded()
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.TRAKT, LibrarySourceMode.LOCAL, 60)
        TraktSettingsRepository.clearLocalState()
        TraktSettingsRepository.ensureLoaded()
    }

    @Test
    fun afterANormalProfileSelectionEveryWriteLandsInTheSelectedProfileAsAtTheBase() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(60_000) {
                assertEquals(
                    "DefaultProfileIdentityRouter",
                    ProfileIdentityRouterProvider.router::class.simpleName,
                    "the Compose app's router",
                )
                ProfileRepository.selectProfile(1)
                ProfileRepository.selectProfile(2)
                assertEquals(2, settingsSyncActiveSlot())

                // (b) a settings pull for 2 applies, and stages the blob's credential for (account, 2)
                ownBlob = buildJsonObject {
                    put("version", 4)
                    put("features", buildJsonObject {
                        put("trakt_comments_settings", buildJsonObject { put("comments_enabled", encodeSyncBoolean(false)) })
                        put("mdblist_settings", buildJsonObject { put("mdblist_api_key", encodeSyncString("K-compose")) })
                    })
                }
                assertTrue(ProfileSettingsSync.pull(2), "applied")
                assertFalse(TraktCommentsSettings.enabled.value)

                // (c) the staged entry for (account, 2) seeds
                ProviderCredentialSync.syncFromRemote(2)

                // the home catalog and tracking source pulls for 2 apply / seed
                HomeCatalogSettingsSyncService.pullFromServer(2)
                assertTrue(HomeCatalogSettingsRepository.exportToSyncPayload().hideDiscover)
                TrackingSourceSettingsSyncService.pullFromServer(2)

                // (a) edits push p_profile_id = 2
                HomeCatalogSettingsRepository.setHideDiscover(false)
                delay(900)
                assertTrue(ProfileSettingsSync.pushCurrentProfileToRemote())

                assertEquals(RECORDED_AT_THE_BASE, calls.toList())
            }
        }
    }

    private companion object {
        /** Recorded on the base (see the class comment); no refusal, delay or dropped write differs. */
        val RECORDED_AT_THE_BASE = listOf(
            "settings pull p2 own",
            "credential pull p2",
            "credential seed p2 n=1",
            "settings push p2 comments=false", // the credential migration's sanitising rewrite
            "home pull p2",
            "tracking pull p2",
            "tracking push p2 cap=60", // the tracking source seed
            "home push p2 discover=false",
            "settings push p2 comments=false",
        )
    }
}
