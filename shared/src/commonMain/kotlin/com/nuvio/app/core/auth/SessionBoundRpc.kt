package com.nuvio.app.core.auth

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.SupabaseEndpointConfig
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.network.shouldApplyBackendCooldown
import com.nuvio.app.core.sync.putSyncOriginClientId
import com.nuvio.app.features.addons.AddonPushItem
import com.nuvio.app.features.addons.AddonPushJson
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.addons.httpRequestRaw
import io.github.jan.supabase.BuildConfig
import io.github.jan.supabase.OSInformation
import io.github.jan.supabase.annotations.SupabaseInternal
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/*
 * Scope identity W3a (docs/batch-scope-identity-spec.md, 9.2.5): the add-on push as a
 * session-bound request. [SessionBoundRpc.capture] takes the session's access token inside the
 * auth lane and the identity gate (lane released before it returns); [SessionBoundRpc.post] sends
 * the raw `sync_push_addons` request with that token, holding no lane, so a sign-out never waits
 * for a slow push and a later session's token can never be attached to it.
 *
 * Nothing here logs a token, key, URL or body.
 */

/**
 * W4 (10.3): the RPCs a session-bound request sends. Each is the library's own `rpc(function)`
 * request, sent with the session captured for one stamp. The seed's name is read from
 * `ProviderCredentialSync.seedSnapshot`.
 */
internal enum class SessionRpc(val function: String, internal val logTag: String) {
    PushAddons("sync_push_addons", "AddonOwner"),
    PushProfileSettingsBlob("sync_push_profile_settings_blob", "SettingsSync"),
    PushHomeCatalogSettings("sync_push_home_catalog_settings", "SettingsSync"),
    PushProviderCredentials("sync_push_provider_credentials", "SettingsSync"),
    SeedProviderCredentials("sync_seed_provider_credentials", "SettingsSync"),
    ;

    /** Relative to the primary REST base, as the library builds it. */
    val path: String get() = "rpc/$function"
}

/** The live account session as the auth lane sees it. The token never reaches toString. */
internal class LaneSession(val accessToken: String, val expiresAtEpochMs: Long?) {
    override fun toString(): String = "LaneSession(expiresAtEpochMs=$expiresAtEpochMs)"
}

/** What [SessionBoundRpc.capture] took: the credentials and destination of one push, fixed at capture. */
internal class PushCapture internal constructor(
    internal val accessToken: String,
    /** The primary REST base (`…/rest/v1/`), never the fallback. */
    internal val restBaseUrl: String,
    internal val apiKey: String,
) {
    override fun toString(): String = "PushCapture(<redacted>)"
}

internal sealed interface PushOutcome {
    /** A 2xx response; the body is ignored. */
    data class Delivered(val status: Int) : PushOutcome
    data class Failed(val failure: PushFailure) : PushOutcome
}

internal sealed interface PushFailure {
    /** 401 or 403: never delivered and never reported as a session error. */
    data class Rejected(val status: Int) : PushFailure
    /** Any other non-2xx status (3xx, 408, 429, 5xx, …). */
    data class Status(val status: Int, val bodyLength: Int) : PushFailure
    /** The transport threw (no retry). Only the exception's type is kept. */
    data class Transport(val errorType: String) : PushFailure
    data object TimedOut : PushFailure
}

/** Runs a non-suspending block inside the auth lane with the live account session (AuthRepository in production). */
internal interface SessionLane {
    suspend fun <T> run(block: (LaneSession?) -> T): T
}

/** One POST, as `httpRequestRaw` sends it. Injectable for SessionBoundRpcTransportTest. */
internal fun interface PushTransport {
    suspend fun post(url: String, headers: Map<String, String>, body: String): RawHttpResponse
}

/** Where a capture sends: the primary REST base and the publishable key, read under the lane. */
internal class PushEndpoint(val restBaseUrl: String, val apiKey: String) {
    override fun toString(): String = "PushEndpoint(<redacted>)"
}

internal class SessionBoundRpc(
    private val lane: SessionLane,
    private val transport: PushTransport,
    private val rateLimit: BackendRateLimitCoordinator,
    private val endpoint: () -> PushEndpoint?,
    private val userAgent: () -> String,
    private val nowEpochMs: () -> Long = { GMTDate().timestamp },
    /** The library's own request timeout for this call is 10 s (SupabaseClientBuilder.requestTimeout; observed by the test). */
    private val timeoutMs: Long = PUSH_TIMEOUT_MS,
) {
    private val log = Logger.withTag("AddonOwner")

    /**
     * Inside the auth lane: `IdentityGate.commit(token, RemoteSend, "addonPushCapture")` reads the
     * live session's access token and the endpoint. Null when the gate refuses, there is no account
     * session, no server is configured, or the token's expiry has already passed (P20i).
     */
    suspend fun capture(token: IdentityToken): PushCapture? {
        val result = lane.run { session ->
            IdentityGate.commit(token, CommitKind.RemoteSend, CAPTURE_SITE) {
                when {
                    session == null -> CaptureRead.NoSession
                    session.expiresAtEpochMs != null && session.expiresAtEpochMs <= nowEpochMs() -> CaptureRead.Expired
                    else -> endpoint()?.let { CaptureRead.Taken(PushCapture(session.accessToken, it.restBaseUrl, it.apiKey)) }
                        ?: CaptureRead.NoEndpoint
                }
            }
        }
        return when (result) {
            is CommitResult.Rejected -> {
                log.i { "[AddonOwner] push capture refused reason=${result.reason}" }
                null
            }
            is CommitResult.Committed -> when (val read = result.value) {
                is CaptureRead.Taken -> read.capture
                CaptureRead.NoSession -> null.also { log.i { "[AddonOwner] push capture refused reason=noSession" } }
                CaptureRead.Expired -> null.also { log.i { "[AddonOwner] push capture refused reason=tokenExpired" } }
                CaptureRead.NoEndpoint -> null.also { log.i { "[AddonOwner] push capture refused reason=noServer" } }
            }
        }
    }

    /**
     * The raw `sync_push_addons` request (W3a). W4 (10.3): kept, and delegates to the general
     * [post]; the body, headers, URL and log lines are what they were.
     */
    suspend fun post(capture: PushCapture, slot: Int, items: List<AddonPushItem>): PushOutcome =
        post(capture, SessionRpc.PushAddons, pushParams(slot, items), "slot=$slot")

    /**
     * W4 (10.3): the raw request for [rpc] with [params] as its JSON body: primary URL only, no
     * retry, no fallback, the client's rate-limit cooldown before and after, [timeoutMs]. Every
     * failure is a [PushOutcome.Failed]; cancellation propagates. [label] goes into the log lines
     * (never a token, key, URL or body).
     */
    suspend fun post(
        capture: PushCapture,
        rpc: SessionRpc,
        params: JsonObject,
        label: String = "rpc=${rpc.function}",
    ): PushOutcome {
        val log = Logger.withTag(rpc.logTag)
        val tag = "[${rpc.logTag}]"
        val body = params.toString()
        val headers = pushHeaders(capture, userAgent())
        val url = capture.restBaseUrl + rpc.path
        // As BackendRateLimitPlugin.onRequest: before the request, outside the request timeout.
        rateLimit.awaitPermission()
        val response = try {
            withTimeoutOrNull(timeoutMs) { transport.post(url, headers, body) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val type = error::class.simpleName ?: "Throwable"
            log.w { "$tag push failed transport=$type" }
            return PushOutcome.Failed(PushFailure.Transport(type))
        }
        if (response == null) {
            log.w { "$tag push failed timeout ms=$timeoutMs" }
            return PushOutcome.Failed(PushFailure.TimedOut)
        }
        val status = response.status
        val retryAfter = response.headers.entries.firstOrNull { it.key.equals(RETRY_AFTER, ignoreCase = true) }?.value
        // As BackendRateLimitPlugin.onResponse.
        if (shouldApplyBackendCooldown(status, retryAfter)) rateLimit.record(retryAfter)
        return when (status) {
            in 200..299 -> {
                log.i { "$tag push delivered $label status=$status" }
                PushOutcome.Delivered(status)
            }
            401, 403 -> {
                log.w { "$tag push rejected status=$status" }
                PushOutcome.Failed(PushFailure.Rejected(status))
            }
            else -> {
                val length = response.bodyBytes.size
                log.w { "$tag push failed status=$status bodyLength=$length" }
                PushOutcome.Failed(PushFailure.Status(status, length))
            }
        }
    }

    private sealed interface CaptureRead {
        class Taken(val capture: PushCapture) : CaptureRead
        data object NoSession : CaptureRead
        data object Expired : CaptureRead
        data object NoEndpoint : CaptureRead
    }

    companion object {
        internal const val PUSH_TIMEOUT_MS = 10_000L
        /** The add-on push's path (= [SessionRpc.PushAddons]'s). */
        internal const val RPC_PATH = "rpc/sync_push_addons"
        private const val CAPTURE_SITE = "addonPushCapture"
        private const val RETRY_AFTER = "Retry-After"
        private const val POSTGREST_SCHEMA = "public"

        /** The app's instance: the auth lane, `httpRequestRaw`, the client's rate-limit coordinator. */
        val Default: SessionBoundRpc by lazy {
            SessionBoundRpc(
                lane = object : SessionLane {
                    override suspend fun <T> run(block: (LaneSession?) -> T): T = AuthRepository.withLaneSession(block)
                },
                transport = { url, headers, body ->
                    // POST redirects are not followed, as the library's Ktor client (HttpRedirect follows GET/HEAD only).
                    httpRequestRaw(method = "POST", url = url, headers = headers, body = body, followRedirects = false)
                },
                rateLimit = SupabaseProvider.rateLimitCoordinator,
                endpoint = {
                    SupabaseEndpointConfig.restEndpointUrls().firstOrNull()?.let { rest ->
                        PushEndpoint(rest, ServerConfigurationRepository.active.value.publishableKey)
                    }
                },
                userAgent = { SupabaseProvider.userAgent },
            )
        }

        /** The body the library's `rpc("sync_push_addons", params)` sends today (AddonRepository.pushToServer). */
        internal fun pushBody(slot: Int, items: List<AddonPushItem>): String = pushParams(slot, items).toString()

        /** The add-on push's parameters, as [pushBody] serialises them. */
        internal fun pushParams(slot: Int, items: List<AddonPushItem>): JsonObject =
            buildJsonObject {
                put("p_profile_id", slot)
                put("p_addons", AddonPushJson.encodeToJsonElement(items))
                putSyncOriginClientId()
            }

        /**
         * Every header the library's own `rpc` request carries (SessionBoundRpcTransportTest records
         * it on a MockEngine and compares), with the captured token as the bearer.
         */
        @OptIn(SupabaseInternal::class) // OSInformation.CURRENT: the value the library's own client sends
        internal fun pushHeaders(capture: PushCapture, userAgent: String): Map<String, String> = buildMap {
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            put("apikey", capture.apiKey)
            put("Authorization", "Bearer ${capture.accessToken}")
            put("User-Agent", userAgent)
            // Postgrest's rpc sends the schema (the client's default, "public") and an empty Prefer
            // (no count, no return preference); copied as recorded. A transport that drops an empty
            // header sends the same request as far as PostgREST is concerned.
            put("Content-Profile", POSTGREST_SCHEMA)
            put("Prefer", "")
            put("X-Client-Info", "supabase-kt/${BuildConfig.PROJECT_VERSION}")
            val os = OSInformation.CURRENT
            if (os != null) {
                put("X-Supabase-Client-Platform", os.name)
                os.version?.let { put("X-Supabase-Client-Platform-Version", it) }
            }
        }
    }
}
