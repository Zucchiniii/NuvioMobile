package com.nuvio.app.features.addons

expect object AddonStorage {
    fun loadInstalledAddonUrls(profileId: Int): List<String>
    fun saveInstalledAddonUrls(profileId: Int, urls: List<String>)
    fun loadAddonEnabledStates(profileId: Int): Map<String, Boolean>
    fun saveAddonEnabledStates(profileId: Int, states: Map<String, Boolean>)

    /**
     * Fork (scope identity W3a review r1 #1): the profile row id that last wrote [profileId]'s list
     * (see `AddonSlotStamp`), or null for a list written before the stamp existed (or none).
     */
    fun loadListOwnerRow(profileId: Int): String?
    fun saveListOwnerRow(profileId: Int, rowId: String)

    /** Fork (W3a review r1 #1): removes [profileId]'s list, flags and stamp (a deleted profile's slot). */
    fun eraseSlot(profileId: Int)
}

data class RawHttpResponse(
    val status: Int,
    val statusText: String,
    val url: String,
    val body: String,
    val headers: Map<String, String>,
    /** The response body before charset decoding (upstream 12621c65). */
    val bodyBytes: ByteArray = body.encodeToByteArray(),
)

/** Default safety limit for generic and plugin-provided HTTP responses. */
internal const val DefaultRawHttpResponseMaxBytes = 1024 * 1024

expect suspend fun httpGetText(url: String): String

expect suspend fun httpPostJson(url: String, body: String): String

expect suspend fun httpGetTextWithHeaders(
    url: String,
    headers: Map<String, String>,
): String

expect suspend fun httpPostJsonWithHeaders(
    url: String,
    body: String,
    headers: Map<String, String>,
): String

expect suspend fun httpRequestRaw(
    method: String,
    url: String,
    headers: Map<String, String>,
    body: String,
    followRedirects: Boolean = true,
    maxResponseBodyBytes: Int = DefaultRawHttpResponseMaxBytes,
    /** When present, sends these bytes verbatim instead of UTF-8 encoding [body] (upstream 12621c65). */
    bodyBytes: ByteArray? = null,
): RawHttpResponse
