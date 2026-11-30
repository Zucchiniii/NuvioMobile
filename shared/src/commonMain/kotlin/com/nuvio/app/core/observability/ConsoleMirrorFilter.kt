package com.nuvio.app.core.observability

/**
 * Fork (scope identity W3a; W4 adds the settings sync family): which Kermit lines the DEBUG console mirror copies to stdout (Kermit's
 * platform writer never reaches the device console). The identity, Cloud and add-on owner line
 * families the device rows are judged by. Review r1 #5: no line that carries an add-on's name is
 * mirrored (a user-set or manifest name can hold a configured URL or token); the per-add-on stream
 * result is mirrored only as [streamSourceLine], which holds positions and counts. Pure.
 */
object ConsoleMirrorFilter {
    private val prefixes = listOf("[Identity]", "[CloudLib]", "[AddonOwner]", "[AddonSettle]", "[SettingsSync]", "[Simkl]")

    fun shouldMirror(tag: String, message: String): Boolean =
        prefixes.any { message.startsWith(it) }

    /**
     * The stream search's per-add-on result for the mirror: [index] is the add-on's position in the
     * search's stream add-on list (the enabled stream add-ons in installed order, from 0), [streams]
     * the number of streams it returned, null when its fetch failed. No name, id or URL.
     */
    fun streamSourceLine(index: Int, streams: Int?): String =
        if (streams != null) "[AddonOwner] stream source index=$index got=$streams" else "[AddonOwner] stream source index=$index failed"
}
