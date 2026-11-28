package com.nuvio.app.features.addons

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One row of the `sync_push_addons` payload (`p_addons`). Moved unchanged out of AddonRepository
 * (scope identity W3a) so SessionBoundRpc can encode the same shape.
 */
@Serializable
internal data class AddonPushItem(
    val url: String,
    val name: String = "",
    val enabled: Boolean = true,
    @SerialName("sort_order") val sortOrder: Int = 0,
)

/** The same settings as AddonRepository's own `json`, which encodes the push today. */
internal val AddonPushJson: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
