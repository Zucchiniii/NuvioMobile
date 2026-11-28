package com.nuvio.app.core.observability

/**
 * Fork (scope identity W3a): which Kermit lines the DEBUG console mirror copies to stdout (Kermit's
 * platform writer never reaches the device console). The identity, Cloud and add-on owner line
 * families the device rows are judged by, plus the stream search's per-add-on result line, which
 * names the add-on but carries no URL (the "Fetching streams from" line has the configured URL, so it
 * is never mirrored). Pure.
 */
object ConsoleMirrorFilter {
    private val prefixes = listOf("[Identity]", "[CloudLib]", "[AddonOwner]", "[AddonSettle]")

    fun shouldMirror(tag: String, message: String): Boolean =
        prefixes.any { message.startsWith(it) } ||
            (tag == "StreamSearch" && message.startsWith("Got ") && " streams from " in message)
}
