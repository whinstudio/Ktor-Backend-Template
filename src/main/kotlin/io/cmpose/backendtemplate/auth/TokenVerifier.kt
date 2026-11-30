package io.cmpose.backendtemplate.auth

import java.security.MessageDigest

/**
 * Who a valid token says the caller is: the sign-in [provider] and its [subject] (for Firebase the uid), plus the
 * optional profile claims. An [email] that is not [emailVerified] is never stored nor shown (see
 * `UserRepository.resolveOrCreate`). [authTime] is when the user signed in (`auth_time`, epoch seconds): refreshing a
 * token keeps it, only a new sign-in moves it; null when the verifier does not know it.
 */
data class VerifiedIdentity(
    val provider: String,
    val subject: String,
    val email: String?,
    val emailVerified: Boolean,
    val name: String?,
    val authTime: Long? = null,
)

/**
 * The SHA-256 of `provider:subject` in hex: a stable key for an identity that does not show the subject itself (the
 * rate limiter's key, the record of a deleted account).
 */
fun identityHash(provider: String, subject: String): String =
    MessageDigest.getInstance("SHA-256").digest("$provider:$subject".toByteArray())
        .joinToString("") { "%02x".format(it) }

/** Checks a bearer token. Null means the token is invalid (a 401). */
fun interface TokenVerifier {
    /** @throws AuthUnavailableException when the signing keys cannot be fetched and none is cached (a 503). */
    suspend fun verify(token: String): VerifiedIdentity?
}

/** The token could not be checked because the signing keys are unreachable: the caller's fault is unknown. */
class AuthUnavailableException(cause: Throwable? = null) : RuntimeException("Signing keys unavailable", cause)
