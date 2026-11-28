package com.nuvio.app.core.observability

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConsoleMirrorFilterTest {
    @Test
    fun mirrorsTheDeviceRowFamiliesOnly() {
        assertTrue(ConsoleMirrorFilter.shouldMirror("Identity", "[Identity] reject StaleEpoch cloudRefresh"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("CloudLib", "[CloudLib] hold end epoch=4"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("AddonOwner", "[AddonOwner] push delivered slot=3 status=200"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("AddonOwner", "[AddonSettle] settled epoch=5 generation=2 revision=11"))
        assertTrue(ConsoleMirrorFilter.shouldMirror("StreamSearch", "Got 12 streams from Torrentio"))
        assertFalse(ConsoleMirrorFilter.shouldMirror("StreamSearch", "Fetching streams from: https://example.invalid/config/stream"), "never a configured URL")
        assertFalse(ConsoleMirrorFilter.shouldMirror("Other", "Got 3 streams from X"))
        assertFalse(ConsoleMirrorFilter.shouldMirror("Identity", "some other line"))
    }
}
