package com.nuvio.app.features.simkl

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.math.max
import kotlin.random.Random

private const val SIMKL_MAX_RESPONSE_BODY_BYTES = 8 * 1024 * 1024
private val simklSyncLog = Logger.withTag("SimklSync")

internal enum class SimklHttpMethod {
    GET,
    POST,
    DELETE,
}

internal enum class SimklRetryPolicy {
    TRANSIENT_FAILURES,
    SYNC_WRITE,
    NEVER,
}

internal data class SimklApiRequest(
    val method: SimklHttpMethod,
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val body: String = "",
    val requiresAuthentication: Boolean = true,
    val retryPolicy: SimklRetryPolicy = SimklRetryPolicy.TRANSIENT_FAILURES,
    val scrobbleStopConflictIsSuccess: Boolean = false,
)

internal data class SimklApiResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val isSoftSuccess: Boolean = false,
)

internal class SimklApiException(
    val status: Int?,
    val errorCode: String?,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun interface SimklHttpEngine {
    suspend fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String,
    ): RawHttpResponse
}

/**
 * W4 C3 (10.16.3, Send): a failed pre-send check. Distinct from [SimklApiException] (which is final)
 * so the attempt's transport catch can never retry or sleep on it; [SimklApiClient] maps it back to
 * a [SimklApiException] carrying [code] before that catch.
 */
internal class SimklPreSendAbort(val code: String, val reason: SimklStaleReason) : Exception("Simkl request aborted: $code")

/**
 * Base mode (`IdentityGate.barrierMode` false), and every unauthenticated request in both modes,
 * run today's body: the token is [accessToken], read once per request inside the request mutex,
 * and a 401 calls [onUnauthorized].
 *
 * W4 C3 (10.16.3, Send), barrier mode, authenticated requests: the header carries the token of the
 * [SimklCredential] the request was given (one per operation; [captureCredential] begins one at the
 * request when the caller passed none, and without one the request is not sent,
 * `credential_missing`); each attempt runs the rate wait, then [preSendCheck], then the engine call,
 * with no suspension between the check and the call; a 401 calls [onCredentialUnauthorized] with
 * that credential.
 */
internal class SimklApiClient(
    private val engine: SimklHttpEngine,
    private val accessToken: () -> String?,
    private val onUnauthorized: () -> Unit,
    private val nowEpochMs: () -> Long = SimklPlatformClock::nowEpochMs,
    private val sleep: suspend (Long) -> Unit = { delayMs -> delay(delayMs) },
    private val retryJitterMs: () -> Long = { Random.nextLong(RETRY_JITTER_BOUND_MS + 1L) },
    private val captureCredential: () -> SimklCredential? = { null },
    private val preSendCheck: (SimklCredential) -> SimklPreSend = { SimklPreSend.Send },
    private val onCredentialUnauthorized: (SimklCredential) -> Unit = {},
) {
    private val requestMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var nextGetAtEpochMs = 0L
    private var nextPostAtEpochMs = 0L

    suspend fun execute(request: SimklApiRequest, credential: SimklCredential? = null): SimklApiResponse {
        if (IdentityGate.barrierMode && request.requiresAuthentication) return executeBound(request, credential)
        return requestMutex.withLock {
        val token = if (request.requiresAuthentication) {
            accessToken()?.takeIf(String::isNotBlank)
                ?: throw SimklApiException(
                    status = 401,
                    errorCode = "authentication_required",
                    message = "Simkl authentication is required",
                )
        } else {
            null
        }

        val maxAttempts = when (request.retryPolicy) {
            SimklRetryPolicy.TRANSIENT_FAILURES,
            SimklRetryPolicy.SYNC_WRITE,
            -> MAX_ATTEMPTS
            SimklRetryPolicy.NEVER -> 1
        }
        var syncWriteLockRetried = false
        for (attempt in 0 until maxAttempts) {
            val response = try {
                executeRateLimited(request.method) {
                    engine.execute(
                        method = request.method.name,
                        url = buildSimklApiUrl(request.path, request.query),
                        headers = simklRequestHeaders(
                            accessToken = token,
                            contentTypeJson = request.method == SimklHttpMethod.POST,
                        ),
                        body = request.body,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (attempt == maxAttempts - 1) {
                    throw SimklApiException(
                        status = null,
                        errorCode = "transport_failure",
                        message = "Simkl request failed",
                        cause = error,
                    )
                }
                sleep(retryDelayMs(attempt, retryAfterHeader = null, retryJitterMs()))
                continue
            }

            logSyncReadResponse(
                request = request,
                response = response,
                attempt = attempt + 1,
            )

            if (
                request.retryPolicy == SimklRetryPolicy.SYNC_WRITE &&
                response.status == 400 &&
                !syncWriteLockRetried &&
                response.errorCode(json) == "rate_limit" &&
                attempt < maxAttempts - 1
            ) {
                syncWriteLockRetried = true
                sleep(SYNC_WRITE_LOCK_RETRY_DELAY_MS)
                continue
            }

            when (classifySimklResponse(response.status, request.scrobbleStopConflictIsSuccess)) {
                SimklResponseAction.SUCCESS -> return@withLock response.toApiResponse()
                SimklResponseAction.SOFT_SUCCESS -> {
                    return@withLock response.toApiResponse(isSoftSuccess = true)
                }
                SimklResponseAction.REAUTHENTICATE -> {
                    if (request.requiresAuthentication) onUnauthorized()
                    throw response.toApiException(json)
                }
                SimklResponseAction.FAIL -> throw response.toApiException(json)
                SimklResponseAction.RETRY -> {
                    if (attempt == maxAttempts - 1) throw response.toApiException(json)
                    sleep(
                        retryDelayMs(
                            attempt = attempt,
                            retryAfterHeader = response.headers.headerValue("retry-after"),
                            jitterMs = retryJitterMs(),
                        ),
                    )
                }
            }
        }

        error("Simkl request loop completed without a response")
        }
    }

    /**
     * W4 C3 barrier body for an authenticated request (10.16.3, Send). Today's retry, rate-limit and
     * response handling, with three differences: the header is [supplied]'s token (or the one
     * [captureCredential] begins here, once per request, as today's token read); the pre-send check
     * runs after each rate wait and immediately before the engine call, and its abort is mapped to
     * [SimklApiException] before the transport catch (never retried, never slept on); a 401 hands
     * the request's credential to [onCredentialUnauthorized].
     */
    private suspend fun executeBound(request: SimklApiRequest, supplied: SimklCredential?): SimklApiResponse = requestMutex.withLock {
        val credential = supplied ?: captureCredential()
            ?: throw SimklApiException(
                status = null,
                errorCode = SIMKL_CREDENTIAL_MISSING,
                message = "Simkl authentication is required",
            )

        val maxAttempts = when (request.retryPolicy) {
            SimklRetryPolicy.TRANSIENT_FAILURES,
            SimklRetryPolicy.SYNC_WRITE,
            -> MAX_ATTEMPTS
            SimklRetryPolicy.NEVER -> 1
        }
        var syncWriteLockRetried = false
        for (attempt in 0 until maxAttempts) {
            val response = try {
                awaitRateLimit(request.method)
                // No suspension between the check and the engine call (best-effort, P11b).
                when (val check = preSendCheck(credential)) {
                    SimklPreSend.Send -> Unit
                    is SimklPreSend.Abort -> throw SimklPreSendAbort(check.code, check.reason)
                }
                SimklTestHooks.pause(SimklTestHooks.AFTER_PRE_SEND)
                try {
                    engine.execute(
                        method = request.method.name,
                        url = buildSimklApiUrl(request.path, request.query),
                        headers = simklRequestHeaders(
                            accessToken = credential.accessToken,
                            contentTypeJson = request.method == SimklHttpMethod.POST,
                        ),
                        body = request.body,
                    )
                } finally {
                    recordRateLimitCompletion(request.method)
                }
            } catch (abort: SimklPreSendAbort) {
                throw SimklApiException(
                    status = null,
                    errorCode = abort.code,
                    message = "Simkl request aborted",
                    cause = abort,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (attempt == maxAttempts - 1) {
                    throw SimklApiException(
                        status = null,
                        errorCode = "transport_failure",
                        message = "Simkl request failed",
                        cause = error,
                    )
                }
                sleep(retryDelayMs(attempt, retryAfterHeader = null, retryJitterMs()))
                continue
            }

            logSyncReadResponse(
                request = request,
                response = response,
                attempt = attempt + 1,
            )

            if (
                request.retryPolicy == SimklRetryPolicy.SYNC_WRITE &&
                response.status == 400 &&
                !syncWriteLockRetried &&
                response.errorCode(json) == "rate_limit" &&
                attempt < maxAttempts - 1
            ) {
                syncWriteLockRetried = true
                sleep(SYNC_WRITE_LOCK_RETRY_DELAY_MS)
                continue
            }

            when (classifySimklResponse(response.status, request.scrobbleStopConflictIsSuccess)) {
                SimklResponseAction.SUCCESS -> return@withLock response.toApiResponse()
                SimklResponseAction.SOFT_SUCCESS -> {
                    return@withLock response.toApiResponse(isSoftSuccess = true)
                }
                SimklResponseAction.REAUTHENTICATE -> {
                    onCredentialUnauthorized(credential)
                    throw response.toApiException(json)
                }
                SimklResponseAction.FAIL -> throw response.toApiException(json)
                SimklResponseAction.RETRY -> {
                    if (attempt == maxAttempts - 1) throw response.toApiException(json)
                    sleep(
                        retryDelayMs(
                            attempt = attempt,
                            retryAfterHeader = response.headers.headerValue("retry-after"),
                            jitterMs = retryJitterMs(),
                        ),
                    )
                }
            }
        }

        error("Simkl request loop completed without a response")
    }

    private suspend fun <T> executeRateLimited(
        method: SimklHttpMethod,
        block: suspend () -> T,
    ): T {
        awaitRateLimit(method)
        return try {
            block()
        } finally {
            recordRateLimitCompletion(method)
        }
    }

    private suspend fun awaitRateLimit(method: SimklHttpMethod) {
        val now = nowEpochMs()
        val scheduledAt = when (method) {
            SimklHttpMethod.GET -> nextGetAtEpochMs
            SimklHttpMethod.POST, SimklHttpMethod.DELETE -> nextPostAtEpochMs
        }
        if (scheduledAt > now) sleep(scheduledAt - now)
    }

    private fun recordRateLimitCompletion(method: SimklHttpMethod) {
        val completedAt = nowEpochMs()
        when (method) {
            SimklHttpMethod.GET -> {
                nextGetAtEpochMs = max(nextGetAtEpochMs, completedAt + GET_INTERVAL_MS)
            }
            SimklHttpMethod.POST, SimklHttpMethod.DELETE -> {
                nextPostAtEpochMs = max(nextPostAtEpochMs, completedAt + POST_INTERVAL_MS)
            }
        }
    }

    private companion object {
        const val GET_INTERVAL_MS = 100L
        const val POST_INTERVAL_MS = 1_000L
        const val MAX_ATTEMPTS = 5
        const val SYNC_WRITE_LOCK_RETRY_DELAY_MS = 3_000L
        const val RETRY_JITTER_BOUND_MS = 1_000L
    }
}

private fun logSyncReadResponse(
    request: SimklApiRequest,
    response: RawHttpResponse,
    attempt: Int,
) {
    if (request.method != SimklHttpMethod.GET || !request.path.startsWith("/sync/")) return

    simklSyncLog.d { simklSyncResponseLogMessage(request, response, attempt) }
}

internal fun simklSyncResponseLogMessage(
    request: SimklApiRequest,
    response: RawHttpResponse,
    attempt: Int,
): String {
    val queryKeys = request.query.keys.sorted().joinToString(prefix = "[", postfix = "]")
    val contentType = response.headers.headerValue("content-type") ?: "<missing>"
    return "Simkl HTTP response: method=${request.method} path=${request.path} " +
        "queryKeys=$queryKeys status=${response.status} attempt=$attempt " +
        "contentType=$contentType bodyChars=${response.body.length}"
}

internal object SimklApi {
    /**
     * Test seam (W4 C3, spec 10.16.5 commit 1): when set, every request of [client] goes to this
     * engine instead of the network. Read per call, so a test can set it after [client] was built.
     * Null in production.
     */
    @kotlin.concurrent.Volatile
    var engineForTest: SimklHttpEngine? = null

    val client: SimklApiClient by lazy {
        SimklApiClient(
            engine = SimklHttpEngine { method, url, headers, body ->
                val testEngine = engineForTest
                if (testEngine != null) {
                    testEngine.execute(method, url, headers, body)
                } else {
                    httpRequestRaw(
                        method = method,
                        url = url,
                        headers = headers,
                        body = body,
                        maxResponseBodyBytes = SIMKL_MAX_RESPONSE_BODY_BYTES,
                    )
                }
            },
            accessToken = SimklAuthRepository::authorizedAccessToken,
            onUnauthorized = SimklAuthRepository::onUnauthorizedResponse,
            captureCredential = SimklAuthRepository::captureForRequest,
            preSendCheck = SimklAuthRepository::preSendCheck,
            onCredentialUnauthorized = SimklAuthRepository::onCredentialUnauthorized,
        )
    }
}

internal enum class SimklResponseAction {
    SUCCESS,
    SOFT_SUCCESS,
    REAUTHENTICATE,
    RETRY,
    FAIL,
}

internal fun classifySimklResponse(
    status: Int,
    scrobbleStopConflictIsSuccess: Boolean = false,
): SimklResponseAction = when {
    status in 200..299 -> SimklResponseAction.SUCCESS
    status == 409 && scrobbleStopConflictIsSuccess -> SimklResponseAction.SOFT_SUCCESS
    status == 401 -> SimklResponseAction.REAUTHENTICATE
    status == 429 || status == 500 || status == 502 || status == 503 -> SimklResponseAction.RETRY
    else -> SimklResponseAction.FAIL
}

internal fun retryDelayMs(
    attempt: Int,
    retryAfterHeader: String?,
    jitterMs: Long,
): Long {
    require(attempt in 0..4) { "Retry attempt must be between 0 and 4" }
    val exponentialDelayMs = 1_000L shl attempt
    val retryAfterMs = retryAfterHeader
        ?.substringBefore(',')
        ?.trim()
        ?.toLongOrNull()
        ?.coerceAtLeast(0L)
        ?.times(1_000L)
        ?: 0L
    return (max(exponentialDelayMs, retryAfterMs) + jitterMs.coerceIn(0L, 1_000L))
        .coerceAtMost(60_000L)
}

private fun RawHttpResponse.toApiResponse(isSoftSuccess: Boolean = false): SimklApiResponse =
    SimklApiResponse(
        status = status,
        body = body,
        headers = headers,
        isSoftSuccess = isSoftSuccess,
    )

private fun RawHttpResponse.toApiException(json: Json): SimklApiException {
    val envelope = errorEnvelope(json)
    return SimklApiException(
        status = status,
        errorCode = envelope?.error,
        message = envelope?.message?.takeIf(String::isNotBlank)
            ?: envelope?.errorDescription?.takeIf(String::isNotBlank)
            ?: envelope?.error?.takeIf(String::isNotBlank)
            ?: "Simkl request failed with HTTP $status",
    )
}

private fun RawHttpResponse.errorCode(json: Json): String? = errorEnvelope(json)?.error

private fun RawHttpResponse.errorEnvelope(json: Json): SimklErrorEnvelope? =
    body.takeIf(String::isNotBlank)?.let { payload ->
        runCatching { json.decodeFromString<SimklErrorEnvelope>(payload) }.getOrNull()
    }

private fun Map<String, String>.headerValue(name: String): String? =
    entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }?.value

@Serializable
private data class SimklErrorEnvelope(
    val error: String? = null,
    val code: Int? = null,
    val message: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
)
