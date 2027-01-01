package com.screenlake.recorder.authentication

import com.amplifyframework.auth.cognito.exceptions.service.InvalidPasswordException
import com.amplifyframework.auth.cognito.exceptions.service.PasswordResetRequiredException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotConfirmedException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotFoundException
import com.amplifyframework.auth.exceptions.NotAuthorizedException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * [CognitoSessionAuthenticator] on [AuthRepository]: one Amplify sign-in, bounded by a timeout,
 * with its result sorted into a rejection or Cognito being unavailable.
 */
@Singleton
class RealCognitoSessionAuthenticator @Inject constructor(private val authRepository: AuthRepository) :
    CognitoSessionAuthenticator {

    override fun currentSignOutGeneration(): Long = authRepository.currentSignOutGeneration()

    override suspend fun signIn(email: String, password: String, expectedGeneration: Long?): SignInOutcome {
        val result = withTimeoutOrNull(SIGN_IN_TIMEOUT_MS) {
            authRepository.signIn(email, password, expectedGeneration)
        }
        return when (result) {
            null -> {
                Timber.tag(TAG).w("Re-auth sign-in timed out.")
                SignInOutcome.UNAVAILABLE
            }

            is SignInResult.Done -> SignInOutcome.SIGNED_IN

            // The app handles no extra sign-in step, and an unconfirmed account cannot sign in.
            is SignInResult.NextStep, is SignInResult.UserNotConfirmed -> SignInOutcome.REJECTED

            is SignInResult.Failure -> {
                Timber.tag(TAG).w("Re-auth sign-in failed: ${result.error.javaClass.simpleName}")
                if (isRejection(result.error)) SignInOutcome.REJECTED else SignInOutcome.UNAVAILABLE
            }
        }
    }

    companion object {
        private val TAG = RealCognitoSessionAuthenticator::class.java.simpleName
        private const val SIGN_IN_TIMEOUT_MS = 15_000L

        /** Errors that mean the stored credentials no longer work, as opposed to Cognito being unreachable. */
        internal fun isRejection(error: Exception): Boolean = error is NotAuthorizedException ||
            error is UserNotFoundException ||
            error is UserNotConfirmedException ||
            error is PasswordResetRequiredException ||
            error is UnsupportedSignInStepException ||
            error is InvalidPasswordException
    }
}
