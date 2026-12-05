// Shared-module twin of the normalizeLanguageCode cases in composeApp's
// PlayerLanguagePreferencesTest (upstream 2f1336879), so the precomputed alias order and the
// space guard also run under :shared:jvmTest and the tvOS-native gate.
package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals

class PlayerLanguageNormalizationTest {

    @Test
    fun prefersTheLongestLanguageNameInATrackTitle() {
        assertEquals("vi", normalizeLanguageCode("Lao Vietnamese"))
        assertEquals("vi", normalizeLanguageCode("Vietnamese Lao"))
    }

    @Test
    fun breaksTiesBetweenEqualLengthNamesByDeclarationOrder() {
        assertEquals("nl", normalizeLanguageCode("Hindi Dutch"))
        assertEquals("nl", normalizeLanguageCode("Dutch Hindi"))
    }

    @Test
    fun collapsesWhitespaceRunsBeforeMatchingNames() {
        assertEquals("en", normalizeLanguageCode("English  \t SDH"))
        assertEquals("ml", normalizeLanguageCode("Malayalam SDH"))
    }
}
