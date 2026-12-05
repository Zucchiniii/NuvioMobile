package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals

/** JVM-runnable copy of the add-on subtitle filter cases in composeApp's PlayerTrackSelectionTest. */
class PlayerAddonSubtitleFilterTest {

    @Test
    fun preferredOnlyWithoutAPreferredLanguageReturnsEveryAddonSubtitleInOrder() {
        val subtitles = listOf(
            addonSubtitle(id = "ja", language = "ja"),
            addonSubtitle(id = "und", language = "und"),
            addonSubtitle(id = "en", language = "en"),
        )
        val settings = PlayerSettingsUiState(
            preferredSubtitleLanguage = SubtitleLanguageOption.NONE,
            secondaryPreferredSubtitleLanguage = null,
            subtitleStyle = SubtitleStyleState.DEFAULT.copy(showOnlyPreferredLanguages = true),
        )

        assertEquals(listOf("ja", "und", "en"), filterAddonSubtitlesForSettings(subtitles, settings).map { it.id })
    }

    @Test
    fun preferredOnlyWithTargetsKeepsOnlyMatchingLanguages() {
        val subtitles = listOf(
            addonSubtitle(id = "und", language = "und"),
            addonSubtitle(id = "unk", language = "unk"),
            addonSubtitle(id = "unknown", language = "unknown"),
            addonSubtitle(id = "blank", language = " "),
            addonSubtitle(id = "ja", language = "ja"),
            addonSubtitle(id = "en", language = "en"),
        )
        val settings = PlayerSettingsUiState(
            preferredSubtitleLanguage = "en",
            subtitleStyle = SubtitleStyleState.DEFAULT.copy(showOnlyPreferredLanguages = true),
        )

        assertEquals(listOf("en"), filterAddonSubtitlesForSettings(subtitles, settings).map { it.id })
    }

    @Test
    fun preferredOnlyOffReturnsEveryAddonSubtitleUnchanged() {
        val subtitles = listOf(
            addonSubtitle(id = "und", language = "und"),
            addonSubtitle(id = "ja", language = "ja"),
            addonSubtitle(id = "en", language = "en"),
        )
        val settings = PlayerSettingsUiState(
            preferredSubtitleLanguage = "en",
            subtitleStyle = SubtitleStyleState.DEFAULT.copy(showOnlyPreferredLanguages = false),
        )

        assertEquals(listOf("und", "ja", "en"), filterAddonSubtitlesForSettings(subtitles, settings).map { it.id })
    }

    private fun addonSubtitle(
        id: String,
        language: String,
        url: String = "https://example.com/$id.srt",
    ) = AddonSubtitle(
        id = id,
        url = url,
        language = language,
        display = id,
        addonName = "Addon",
    )
}
