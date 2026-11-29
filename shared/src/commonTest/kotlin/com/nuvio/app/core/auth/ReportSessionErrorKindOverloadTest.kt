package com.nuvio.app.core.auth

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * W4 (10.3, revision 36): `AuthRepository.reportSessionError(ticket, kind, source)` reports exactly
 * what the Throwable overload reports for an error of the same kind. Both run on the app's driver
 * as a test process leaves it (not initialised, so no session is ever cleared here): for each kind,
 * an old ticket and the current ticket, the two overloads return the same answer. The Throwable
 * overload derives the kind with `sessionErrorKind()` and then takes the kind overload's path.
 */
class ReportSessionErrorKindOverloadTest {
    private fun errorOf(kind: SessionErrorKind): Throwable = when (kind) {
        SessionErrorKind.JwtExpired -> RuntimeException("JWT expired")
        SessionErrorKind.DeletedAccount -> RuntimeException("insert violates foreign key constraint on auth.users")
        SessionErrorKind.Other -> RuntimeException("timeout")
    }

    @Test
    fun theKindOverloadAnswersAsTheThrowableOverload() = runTest {
        SessionErrorKind.entries.forEach { kind ->
            assertEquals(kind, errorOf(kind).sessionErrorKind(), "fixture for $kind")
            listOf(AuthTicket(-1), AuthRepository.sessionTicket()).forEach { ticket ->
                val viaThrowable = AuthRepository.reportSessionError(ticket, errorOf(kind), "test")
                val viaKind = AuthRepository.reportSessionError(ticket, kind, "test")
                assertEquals(viaThrowable, viaKind, "$kind with $ticket")
                assertFalse(viaKind, "nothing is cleared on an uninitialised driver ($kind, $ticket)")
            }
        }
    }
}
