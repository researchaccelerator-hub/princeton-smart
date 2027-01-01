package com.screenlake.recorder.authentication

/**
 * Signs the participant in to Cognito with a known email and password, and says why it did or
 * did not work. Consumed by [AuthRecoveryManager] to re-establish the session when stored
 * credentials have expired.
 */
interface CognitoSessionAuthenticator {
    /** See [AuthRepository.signIn] for [expectedGeneration]. */
    suspend fun signIn(email: String, password: String, expectedGeneration: Long? = null): SignInOutcome

    /** See [AuthRepository.currentSignOutGeneration]. */
    fun currentSignOutGeneration(): Long
}

/**
 * Why a sign-in did or did not work, so a phone that is offline (or a Cognito outage) is never
 * treated as wrong credentials.
 */
enum class SignInOutcome {
    SIGNED_IN,

    /** Cognito rejected the stored credentials (wrong password, user gone, reset required). */
    REJECTED,

    /** Could not reach Cognito, timed out, throttled, or another error; try again later. */
    UNAVAILABLE
}
