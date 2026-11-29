package com.nuvio.app.features.home

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.sync.SettingsSyncTestHooks
import com.nuvio.app.core.sync.settingsSyncActiveSlot
import kotlinx.coroutines.CoroutineScope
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4a): `HomeCatalogSettingsSyncService` as it behaves for
 * one identity, recorded at the seam (what was pulled and pushed, in order, with which payload) and
 * on `HomeCatalogSettingsRepository`. Recorded on the seam commit and run unchanged after every
 * later W4 commit; a difference is a P1 against the later tip. No account or profile change here.
 */
class HomeCatalogSettingsSyncServiceCharacterisationTest {

    private class FakeRemote : HomeCatalogSettingsSyncService.Remote {
        val calls = mutableListOf<String>()
        var blob: JsonObject? = null
        var pushFailures = 0

        override suspend fun pullBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? {
            calls += "pull $profileId"
            return blob?.let { SupabaseHomeCatalogSettingsBlob(profileId = profileId, settingsJson = it) }
        }

        override suspend fun push(parameters: JsonObject) {
            val json = parameters["p_settings_json"]!!.jsonObject
            fun flag(key: String) = json[key]?.jsonPrimitive?.booleanOrNull?.toString() ?: "-"
            val items = (json["items"] as? JsonArray)?.joinToString(",") { it.jsonObject["key"]!!.jsonPrimitive.content } ?: "-"
            val line = "push p${parameters["p_profile_id"]!!.jsonPrimitive.content} discover=${flag("hide_discover")} " +
                "underline=${flag("hide_catalog_underline")} items=$items foreign=${json["foreign"]?.jsonPrimitive?.content ?: "-"}"
            if (pushFailures > 0) {
                pushFailures--
                calls += "$line failed"
                error("scripted push failure")
            }
            calls += line
        }
    }

    private val remote = FakeRemote()
    private val slot get() = settingsSyncActiveSlot()

    @BeforeTest
    fun setUp() {
        SettingsSyncTestHooks.authStateForTest = { AuthState.Authenticated(userId = "user-a", email = null, isAnonymous = false) }
        SettingsSyncTestHooks.activeSlotForTest = null
        HomeCatalogSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.remoteForTest = remote
        HomeCatalogSettingsSyncService.isSyncingFromRemote = false
        resetRepository()
    }

    @AfterTest
    fun tearDown() {
        HomeCatalogSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.isSyncingFromRemote = false
        resetRepository()
        HomeCatalogSettingsSyncService.remoteForTest = null
        SettingsSyncTestHooks.resetForTest()
    }

    private fun resetRepository() {
        HomeCatalogSettingsStorage.savePayload("")
        HomeCatalogSettingsRepository.onProfileChanged()
    }

    private fun real(block: suspend CoroutineScope.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { withTimeout(30_000) { block() } } }

    /** Longer than `triggerPush`'s 500 ms debounce plus the push. */
    private suspend fun afterDebounce() = delay(900)

    private fun item(key: String, order: Int) = buildJsonObject {
        put("addon_id", key.substringBefore(':'))
        put("type", "movie")
        put("catalog_id", key.substringAfterLast(':'))
        put("enabled", true)
        put("order", order)
        put("key", key)
    }

    private fun payload(
        hideDiscover: Boolean? = null,
        hideUnderline: Boolean? = null,
        items: List<String> = emptyList(),
        foreign: String? = null,
    ) = buildJsonObject {
        hideDiscover?.let { put("hide_discover", it) }
        hideUnderline?.let { put("hide_catalog_underline", it) }
        putJsonArray("items") { items.forEachIndexed { index, key -> add(item(key, index)) } }
        foreign?.let { put("foreign", it) }
    }

    private fun localKeys() = HomeCatalogSettingsRepository.exportToSyncPayload().items.map { it.key }
    private fun local() = HomeCatalogSettingsRepository.exportToSyncPayload()

    @Test
    fun aGatedEditIsPushedOnceByItsSettle() = real {
        HomeCatalogSettingsRepository.setHideDiscover(true)
        afterDebounce() // before the initial pull: recorded, not pushed
        HomeCatalogSettingsSyncService.pullFromServer(slot) // no remote blob: settles
        afterDebounce()
        HomeCatalogSettingsSyncService.pullFromServer(slot) // the debt was consumed: nothing more
        afterDebounce()
        assertEquals(
            listOf("pull $slot", "push p$slot discover=true underline=false items= foreign=-", "pull $slot"),
            remote.calls,
        )
    }

    @Test
    fun aFailedOwedPushStaysOwedUntilTheNextSettle() = real {
        remote.pushFailures = 1
        HomeCatalogSettingsRepository.setHideDiscover(true)
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        afterDebounce()
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        afterDebounce()
        assertEquals(
            listOf(
                "pull $slot", "push p$slot discover=true underline=false items= foreign=- failed",
                "pull $slot", "push p$slot discover=true underline=false items= foreign=-",
            ),
            remote.calls,
        )
    }

    @Test
    fun aMalformedBlobFailsTheStepUnlessARacedEditRepairsIt() = real {
        remote.blob = buildJsonObject { put("items", "not-a-list") }
        assertFails { HomeCatalogSettingsSyncService.pullFromServer(slot) }
        HomeCatalogSettingsRepository.setHideDiscover(true) // still gated: owed
        remote.pushFailures = 1
        assertFails { HomeCatalogSettingsSyncService.pullFromServer(slot) } // the repair push fails: still owed
        HomeCatalogSettingsSyncService.pullFromServer(slot) // the retried step repairs it
        afterDebounce()
        assertEquals(
            listOf(
                "pull $slot",
                "pull $slot", "push p$slot discover=true underline=false items= foreign=- failed",
                "pull $slot", "push p$slot discover=true underline=false items= foreign=-",
            ),
            remote.calls,
            "the second repair succeeds, and no deferred duplicate follows it",
        )
    }

    @Test
    fun emptyRemoteItemsKeepTheLocalOrderAndAbsentTogglesKeepTheLocalValues() = real {
        remote.blob = payload(hideDiscover = false, hideUnderline = false, items = listOf("a:movie:one", "b:movie:two"))
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        assertEquals(listOf("a:movie:one", "b:movie:two"), localKeys())
        HomeCatalogSettingsRepository.setHideDiscover(true)
        afterDebounce()
        remote.blob = payload(hideUnderline = true) // no items, no hide_discover
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        assertEquals(listOf("a:movie:one", "b:movie:two"), localKeys(), "empty remote items keep the local order")
        assertEquals(true, local().hideDiscover, "an absent toggle keeps the local value")
        assertEquals(true, local().hideCatalogUnderline, "a present toggle applies")
        HomeCatalogSettingsRepository.setHideDiscover(false)
        afterDebounce()
        assertEquals(
            listOf(
                "pull $slot", "push p$slot discover=true underline=false items=a:movie:one,b:movie:two foreign=-",
                "pull $slot", "push p$slot discover=false underline=true items=a:movie:one,b:movie:two foreign=-",
            ),
            remote.calls,
        )
    }

    @Test
    fun aPushIsSkippedWhileARemoteApplyRunsAndABurstPushesOnce() = real {
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        HomeCatalogSettingsSyncService.isSyncingFromRemote = true
        HomeCatalogSettingsRepository.setHideDiscover(true)
        afterDebounce() // its debounced push finds a remote apply running: skipped
        HomeCatalogSettingsSyncService.isSyncingFromRemote = false
        HomeCatalogSettingsRepository.setHideDiscover(false)
        HomeCatalogSettingsRepository.setHideCatalogUnderline(true)
        afterDebounce() // two edits inside one debounce: one push of the state it exports then
        assertEquals(listOf("pull $slot", "push p$slot discover=false underline=true items= foreign=-"), remote.calls)
    }

    @Test
    fun theCachedRemoteBlobIsMergedIntoPushesUntilTheAccountStateIsCleared() = real {
        remote.blob = payload(hideDiscover = false, items = listOf("a:movie:one"), foreign = "x")
        HomeCatalogSettingsSyncService.pullFromServer(slot)
        HomeCatalogSettingsRepository.setHideDiscover(true)
        afterDebounce()
        HomeCatalogSettingsRepository.setHideCatalogUnderline(true)
        afterDebounce() // the cache is now the last push, which still carries the foreign key
        HomeCatalogSettingsSyncService.clearAccountState() // gate closed, cache and debts dropped
        HomeCatalogSettingsRepository.setHideDiscover(false)
        afterDebounce() // gated: owed
        remote.blob = null
        HomeCatalogSettingsSyncService.pullFromServer(slot) // settles with an empty cache
        afterDebounce()
        assertEquals(
            listOf(
                "pull $slot",
                "push p$slot discover=true underline=false items=a:movie:one foreign=x",
                "push p$slot discover=true underline=true items=a:movie:one foreign=x",
                "pull $slot",
                "push p$slot discover=false underline=true items=a:movie:one foreign=-",
            ),
            remote.calls,
        )
    }
}
