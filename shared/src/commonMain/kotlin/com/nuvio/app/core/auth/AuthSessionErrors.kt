package com.nuvio.app.core.auth

import io.github.jan.supabase.exceptions.RestException

private val invalidSessionMarkers = listOf(
    "session not found",
    "session_not_found",
    "invalid session",
    "invalid token",
    "invalid jwt",
    "user not found",
    "user does not exist",
)

private val invalidRefreshMarkers = listOf(
    "invalid refresh token",
    "refresh token is not valid",
    "refresh token not found",
    "refresh_token_not_found",
    "invalid_grant",
    "session not found",
    "session_not_found",
    "invalid session",
)

internal inline fun <reified T : Throwable> Throwable.findCause(): T? {
    var current: Throwable? = this
    while (current != null) {
        if (current is T) return current
        current = current.cause
    }
    return null
}

internal fun Throwable.isJwtExpiredError(): Boolean = authMessages().hasJwtExpiredMarker()

internal fun Throwable.isInvalidSessionError(): Boolean {
    if (findCause<RestException>()?.statusCode == 401) return true
    val messages = authMessages()
    return invalidSessionMarkers.any(messages::contains) || isDeletedAccountError()
}

internal fun Throwable.isInvalidRefreshError(): Boolean {
    val statusCode = findCause<RestException>()?.statusCode ?: return false
    if (statusCode !in setOf(400, 401, 403)) return false
    val messages = authMessages()
    return invalidRefreshMarkers.any(messages::contains)
}

internal fun Throwable.isDeletedAccountError(): Boolean = authMessages().hasDeletedAccountMarker()

/**
 * W4 (10.3, revision 36): [sessionErrorKind]'s rule applied to error text the caller already holds
 * (the raw request path keeps the error body's fields instead of a library exception). Same
 * markers, same order: JWT expired, then deleted account, else other.
 */
internal fun sessionErrorKindOfText(text: String): SessionErrorKind {
    val messages = text.lowercase()
    return when {
        messages.hasJwtExpiredMarker() -> SessionErrorKind.JwtExpired
        messages.hasDeletedAccountMarker() -> SessionErrorKind.DeletedAccount
        else -> SessionErrorKind.Other
    }
}

/** On lower-cased text. */
private fun String.hasJwtExpiredMarker(): Boolean = "jwt expired" in this

/** On lower-cased text. */
private fun String.hasDeletedAccountMarker(): Boolean =
    (
        "user" in this &&
            ("does not exist" in this || "not found" in this || "deleted" in this)
        ) || (
        "foreign key" in this &&
            ("auth.users" in this || "user_id" in this)
        )

private fun Throwable.authMessages(): String = buildString {
    var current: Throwable? = this@authMessages
    while (current != null) {
        append(current.message.orEmpty())
        append(' ')
        if (current is RestException) {
            append(current.error)
            append(' ')
            append(current.description.orEmpty())
            append(' ')
        }
        current = current.cause
    }
}.lowercase()
