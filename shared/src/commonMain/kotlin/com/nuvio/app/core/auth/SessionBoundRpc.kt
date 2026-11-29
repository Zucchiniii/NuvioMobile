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
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import io.github.jan.supabase.supabaseJson
import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.util.Attributes
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/**
 * The live account session as the auth lane sees it. The token never reaches toString. W4 (10.3,
 * revision 36): [ticket] is the session's [AuthTicket], read in the same lane step as the token
 * (null only from test lanes).
 */
internal class LaneSession(val accessToken: String, val expiresAtEpochMs: Long?, val ticket: AuthTicket? = null) {
    override fun toString(): String = "LaneSession(expiresAtEpochMs=$expiresAtEpochMs)"
}

/** What [SessionBoundRpc.capture] took: the credentials and destination of one push, fixed at capture. */
internal class PushCapture internal constructor(
    internal val accessToken: String,
    /** The primary REST base (`…/rest/v1/`), never the fallback. */
    internal val restBaseUrl: String,
    internal val apiKey: String,
    /**
     * W4 (10.3, revision 36): the captured session's ticket, taken with the token under the auth
     * lane, so a session error is reported against the session that actually sent the write.
     */
    internal val ticket: AuthTicket? = null,
) {
    override fun toString(): String = "PushCapture(<redacted>)"
}

internal sealed interface PushOutcome {
    /** A 2xx response; the body is ignored. */
    data class Delivered(val status: Int) : PushOutcome

    /**
     * [error] (W4, 10.3, revision 36) is the error body's fields, kept only by a classifying call
     * (`post(…, classifyErrors = true)`) and only for a response ([PushFailure.Rejected] or
     * [PushFailure.Status]); null otherwise, so the add-on push's outcomes are unchanged.
     */
    data class Failed(
        val failure: PushFailure,
        val error: RpcErrorBody? = null,
        /**
         * Review r4 part C, finding 5: whether the call opted in (`classifyErrors = true`). A failure
         * with no response (transport, timeout) is classified only when this is true, so a call that
         * did not opt in (the add-on push) is never classified, whatever the failure.
         */
        val classified: Boolean = false,
        /**
         * Review r5 part C, finding 1: a classifying call's response failure, classified at the
         * response by `Throwable.sessionErrorKind()` on the library's own `PostgrestRestException`
         * built for that request and response ([libraryErrorKind]). Null otherwise.
         */
        val kind: SessionErrorKind? = null,
    ) : PushOutcome
}

/**
 * W4 (10.3, revision 36): a failed response's PostgREST error fields, as the library's
 * `PostgrestRestException` carries them (message, code, hint, details). Each is null when the
 * body has no such field or is not a JSON object. Never logged: [toString] keeps only the code.
 */
internal class RpcErrorBody(val code: String?, val message: String?, val hint: String?, val details: String?) {
    override fun equals(other: Any?): Boolean =
        other is RpcErrorBody && code == other.code && message == other.message && hint == other.hint && details == other.details

    override fun hashCode(): Int = listOf(code, message, hint, details).hashCode()

    override fun toString(): String = "RpcErrorBody(code=$code)"

    internal companion object {
        /**
         * Review r4 part C, finding 4: decodes [body] EXACTLY as the library's
         * `PostgrestImpl.parseErrorResponse` (postgrest-kt 3.4.1) does before it builds a
         * `PostgrestRestException`: `supabaseJson.decodeFromString(PostgrestErrorResponse.serializer(), body)`
         * (the same Json instance; [LibraryErrorResponse] is a field-for-field copy of the library's
         * internal `PostgrestErrorResponse`: `message` a required string, `hint`/`code` optional
         * strings, `details` any optional JSON), and on a `SerializationException` (not JSON, an
         * empty body, a missing `message`, a field of the wrong type, an array) the library's
         * fallback, `PostgrestErrorResponse("Unknown error")` with no other field. Partial JSON is
         * never read field by field, so a body the library rejects can never be classified on a
         * hint or details it would not have carried. Any other decoding failure (the library would
         * throw out of its parser) gives the same fallback: classified [SessionErrorKind.Other].
         */
        fun parse(body: String): RpcErrorBody = of(LibraryErrorResponse.decode(body))

        /** The fields of a decoded (or fallback) response, details as its text. */
        fun of(decoded: LibraryErrorResponse): RpcErrorBody {
            val details = when (val value = decoded.details) {
                null -> null
                is JsonPrimitive -> value.content
                else -> value.toString()
            }
            return RpcErrorBody(code = decoded.code, message = decoded.message, hint = decoded.hint, details = details)
        }

        /** The message the library gives an error body it cannot decode (PostgrestImpl.parseErrorResponse). */
        internal const val LIBRARY_FALLBACK_MESSAGE = "Unknown error"
    }
}

/**
 * Review r4 part C, finding 4: a field-for-field copy of postgrest-kt 3.4.1's internal
 * `io.github.jan.supabase.postgrest.PostgrestErrorResponse` (read from the jar's bytecode: the
 * serial descriptor lists `message`, `hint`, `details`, `code` in that order; the constructor
 * defaults the last three to null, so only `message` is required). The library class is internal,
 * so [RpcErrorBody.parse] decodes into this copy with the library's own Json instance;
 * SessionBoundRpcErrorKindTest feeds the same bodies through the library and pins equality.
 */
@Serializable
internal data class LibraryErrorResponse(
    val message: String,
    val hint: String? = null,
    val details: JsonElement? = null,
    val code: String? = null,
) {
    internal companion object {
        /**
         * [body] decoded as `PostgrestImpl.parseErrorResponse` decodes it (see [RpcErrorBody.parse]):
         * the library's Json, and on any decoding failure the library's fallback, `"Unknown error"`
         * with no other field.
         */
        @OptIn(SupabaseInternal::class) // supabaseJson: the Json instance the library decodes with
        fun decode(body: String): LibraryErrorResponse = try {
            supabaseJson.decodeFromString(serializer(), body)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            LibraryErrorResponse(RpcErrorBody.LIBRARY_FALLBACK_MESSAGE)
        }
    }
}

/**
 * Review r5 part C, finding 1 (the second finding on this classification, so fixed structurally):
 * the raw path has ONE classifier, the library path's own. For a failed response it builds the
 * exception the library's `PostgrestImpl.parseErrorResponse` (postgrest-kt 3.4.1) would throw for
 * the same request and response, `PostgrestRestException(message, hint, details, code, response)`
 * (public constructor; the library builds its message and `error`/`description` itself), and runs
 * `Throwable.sessionErrorKind()` on it, so the kind is the library's for that request, quirks
 * included: the exception text carries the message, the labelled `Code:` / `Hint:` / `Details:`
 * lines (details as JSON text), the masked URL, the masked request headers (the header name
 * `User-Agent` supplies "user") and the HTTP method.
 *
 * The response's request is the one the raw path sent: [url], POST, [requestHeaders] in the
 * library request's header order ([LIBRARY_HEADER_ORDER]) with `Content-Type` carried by the body
 * as the library carries it (its request headers have no `Content-Type`), and the response's
 * status, headers and body. SessionBoundRpcErrorKindTest compares this exception's message to the
 * library's own, byte for byte, for the same response.
 *
 * Any failure to build it classifies [SessionErrorKind.Other]: a wrong DeletedAccount wipes a
 * person's data, a wrong Other only waits for the next pull (which goes through the library).
 */
internal fun libraryErrorKind(
    url: String,
    requestHeaders: Map<String, String>,
    requestBody: String,
    response: RawHttpResponse,
): SessionErrorKind = try {
    libraryRestException(url, requestHeaders, requestBody, response).sessionErrorKind()
} catch (error: CancellationException) {
    throw error
} catch (_: Throwable) {
    SessionErrorKind.Other
}

/** The library's exception for this request and response (see [libraryErrorKind]). Never logged. */
@OptIn(InternalAPI::class) // HttpClientCall / HttpRequestData / HttpResponseData constructors, as an engine builds them
internal fun libraryRestException(
    url: String,
    requestHeaders: Map<String, String>,
    requestBody: String,
    response: RawHttpResponse,
): PostgrestRestException {
    val decoded = LibraryErrorResponse.decode(response.body)
    val contentType = requestHeaders.entries.firstOrNull { it.key.equals(CONTENT_TYPE, ignoreCase = true) }?.value
    val sent = requestHeaders.filterKeys { !it.equals(CONTENT_TYPE, ignoreCase = true) }
    val headers = Headers.build {
        LIBRARY_HEADER_ORDER.forEach { name -> sent.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.let { append(it.key, it.value) } }
        sent.forEach { (name, value) -> if (LIBRARY_HEADER_ORDER.none { it.equals(name, ignoreCase = true) }) append(name, value) }
    }
    val request = HttpRequestData(
        url = Url(url),
        method = HttpMethod.Post,
        headers = headers,
        body = TextContent(requestBody, contentType?.let(ContentType::parse) ?: ContentType.Application.Json),
        executionContext = Job(),
        attributes = Attributes(),
    )
    val responseData = HttpResponseData(
        statusCode = HttpStatusCode.fromValue(response.status),
        requestTime = GMTDate(),
        headers = Headers.build { response.headers.forEach { (name, value) -> append(name, value) } },
        version = HttpProtocolVersion.HTTP_1_1,
        body = ByteReadChannel(response.bodyBytes),
        callContext = Job(),
    )
    val call = HttpClientCall(ErrorTextClient.client, request, responseData)
    return PostgrestRestException(decoded.message, decoded.hint, decoded.details, decoded.code, call.response)
}

private const val CONTENT_TYPE = "Content-Type"

/**
 * The order the library's `rpc` request carries its headers in (recorded from its request on a
 * MockEngine: auth plugin, Postgrest builder, client defaults, UserAgent, Accept). Only the text
 * of the exception depends on it (no session-error marker can span two header entries);
 * SessionBoundRpcErrorKindTest pins the exact message.
 */
private val LIBRARY_HEADER_ORDER = listOf(
    "Authorization",
    "Prefer",
    "Content-Profile",
    "apikey",
    "X-Client-Info",
    "X-Supabase-Client-Platform",
    "X-Supabase-Client-Platform-Version",
    "User-Agent",
    "Accept",
)

/** A client that never sends: it only owns the [HttpClientCall] an exception's response hangs from. */
private object ErrorTextClient {
    val client: HttpClient by lazy { HttpClient(NoRequestEngine()) }

    private class NoRequestEngine : HttpClientEngineBase("session-bound-rpc-error") {
        override val config: HttpClientEngineConfig = HttpClientEngineConfig()

        @InternalAPI
        override suspend fun execute(data: HttpRequestData): HttpResponseData = error("never sends")
    }
}

/**
 * W4 (10.3, revision 36): the session-error kind of a raw outcome, by the rule
 * `Throwable.sessionErrorKind()` applies to the library's exception for the same response.
 * - [PushOutcome.Delivered]: null (no failure).
 * - A failure with no response (transport, timeout) from a classifying call: [SessionErrorKind.Other].
 * - A response failure from a classifying call: `Throwable.sessionErrorKind()` on the library's
 *   own exception for that request and response ([libraryErrorKind]).
 * - Any failure from a call that did not opt in (the add-on push): null, never classified
 *   (review r4 part C, finding 5: transport failures and timeouts included).
 */
internal fun sessionErrorKindOf(outcome: PushOutcome): SessionErrorKind? = when (outcome) {
    is PushOutcome.Delivered -> null
    is PushOutcome.Failed -> when (outcome.failure) {
        is PushFailure.Transport, PushFailure.TimedOut -> if (outcome.classified) SessionErrorKind.Other else null
        // Review r5 part C, finding 1: the library classifier's kind, taken at the response.
        is PushFailure.Rejected, is PushFailure.Status -> outcome.kind
    }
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
                    else -> endpoint()?.let { CaptureRead.Taken(PushCapture(session.accessToken, it.restBaseUrl, it.apiKey, session.ticket)) }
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
     * (never a token, key, URL or body). [classifyErrors] (W4, revision 36; opt-in per call) keeps
     * a failed response's error body on the outcome for [sessionErrorKindOf]; the add-on push
     * leaves it off.
     */
    suspend fun post(
        capture: PushCapture,
        rpc: SessionRpc,
        params: JsonObject,
        label: String = "rpc=${rpc.function}",
        classifyErrors: Boolean = false,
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
            return PushOutcome.Failed(PushFailure.Transport(type), classified = classifyErrors)
        }
        if (response == null) {
            log.w { "$tag push failed timeout ms=$timeoutMs" }
            return PushOutcome.Failed(PushFailure.TimedOut, classified = classifyErrors)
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
                PushOutcome.Failed(PushFailure.Rejected(status), errorBody(classifyErrors, response), classifyErrors, errorKind(classifyErrors, url, headers, body, response))
            }
            else -> {
                val length = response.bodyBytes.size
                log.w { "$tag push failed status=$status bodyLength=$length" }
                PushOutcome.Failed(PushFailure.Status(status, length), errorBody(classifyErrors, response), classifyErrors, errorKind(classifyErrors, url, headers, body, response))
            }
        }
    }

    private fun errorBody(classifyErrors: Boolean, response: RawHttpResponse): RpcErrorBody? =
        if (classifyErrors) RpcErrorBody.parse(response.body) else null

    private fun errorKind(
        classifyErrors: Boolean,
        url: String,
        headers: Map<String, String>,
        body: String,
        response: RawHttpResponse,
    ): SessionErrorKind? = if (classifyErrors) libraryErrorKind(url, headers, body, response) else null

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
