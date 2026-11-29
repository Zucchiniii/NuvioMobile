package com.nuvio.app.core.observability

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.features.streams.ScriptedSearchFetcher
import com.nuvio.app.features.streams.SearchFixtures
import com.nuvio.app.features.streams.StreamSearchSessionStore
import com.nuvio.app.features.streams.StreamSearchTargets
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConsoleMirrorFilterTest {
    @Test
    fun mirrorsTheDeviceRowFamiliesOnly() {
        assertTrue(ConsoleMirrorFilter.shouldMirror("Identity", "[Identity] reject StaleEpoch cloudRefresh"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("CloudLib", "[CloudLib] hold end epoch=4"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("AddonOwner", "[AddonOwner] push delivered slot=3 status=200"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("AddonOwner", "[AddonSettle] settled epoch=5 generation=2 revision=11"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("StreamSearchSessions", "[AddonOwner] stream source index=0 got=12"))
        assertFalse(ConsoleMirrorFilter.shouldMirror("StreamSearch", "Fetching streams from: https://example.invalid/config/stream"), "never a configured URL")
        assertFalse(ConsoleMirrorFilter.shouldMirror("StreamSearch", "Got 12 streams from Torrentio"), "review r1 #5: never a name")
        assertFalse(ConsoleMirrorFilter.shouldMirror("Identity", "some other line"))
    }

    /** W4 (10.9, rows X2 and X5): the settings sync lines the device rows read are mirrored. */
    @Test
    fun mirrorsTheSettingsSyncLines() {
        assertTrue(ConsoleMirrorFilter.shouldMirror("SettingsSync", "[SettingsSync] push delivered slot=3 status=204"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("ProfileSettingsSync", "[SettingsSync] apply held=4 slot=3"))
        assertFalse(ConsoleMirrorFilter.shouldMirror("ProfileSettingsSync", "pull(profileId=3) — applied remote settings blob"))
    }

    @Test
    fun streamSourceLineHoldsPositionsAndCountsOnly() {
        assertEquals("[AddonOwner] stream source index=2 got=12", ConsoleMirrorFilter.streamSourceLine(2, 12))
        assertEquals("[AddonOwner] stream source index=0 failed", ConsoleMirrorFilter.streamSourceLine(0, null))
    }

    /**
     * Review r1 #5: an add-on whose name holds a credential-bearing URL. Every line a stream search
     * logs goes through the mirror's filter; the secret never reaches the mirror, and the structured
     * result line does. Break: keep mirroring the "Got <n> streams from <name>" line (and log it
     * from the search) → the name reaches the mirror.
     */
    @Test
    fun aCredentialInAnAddonNameNeverReachesTheMirror() = runTest {
        val secret = "s3cr3t-token"
        val name = "https://user:$secret@addon.example.invalid/$secret/manifest.json"
        val mirrored = mutableListOf<String>()
        val lock = SynchronizedObject()
        val writer = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (ConsoleMirrorFilter.shouldMirror(tag, message)) synchronized(lock) { mirrored += message }
            }
        }
        val before = Logger.config.logWriterList
        Logger.addLogWriter(writer)
        try {
            // The live fetcher's own result line, logged as LiveStreamSearchFetcher logs it.
            Logger.withTag("StreamSearch").d { "Got 3 streams from $name" }
            Logger.withTag("StreamSearch").w { "Failed to fetch streams from $name" }
            val fetcher = ScriptedSearchFetcher()
            val store = StreamSearchSessionStore(fetcher, now = { testScheduler.currentTime }, scope = backgroundScope)
            val base = SearchFixtures.targets(addons = listOf("a", "b"))
            val targets = StreamSearchTargets(
                type = base.type, videoId = base.videoId, season = base.season, episode = base.episode,
                streamAddons = base.streamAddons.map { it.copy(addonName = name) },
                pluginProviderGroups = emptyList(), debrid = base.debrid,
            )
            store.search(1, targets, forceRefresh = false).toList()
        } finally {
            Logger.setLogWriters(before)
        }
        val lines = synchronized(lock) { mirrored.toList() }
        assertTrue(lines.none { secret in it || "addon.example.invalid" in it }, "$lines")
        assertTrue("[AddonOwner] stream source index=0 got=1" in lines, "$lines")
        assertTrue("[AddonOwner] stream source index=1 got=1" in lines, "$lines")
    }
}
