package com.screenlake.recorder.authentication

import com.amplifyframework.auth.AuthCategoryBehavior
import com.amplifyframework.auth.AuthException
import com.amplifyframework.auth.AuthUserAttributeKey
import com.amplifyframework.auth.cognito.options.AWSCognitoAuthSignInOptions
import com.amplifyframework.auth.cognito.options.AuthFlowType
import com.amplifyframework.auth.options.AuthSignUpOptions
import com.amplifyframework.auth.result.step.AuthSignInStep
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber

/** The outcome of a Cognito account call: it worked, or it failed with an error to show the participant. */
sealed interface AuthResult {
    object Success : AuthResult

    data class Failure(val error: Exception) : AuthResult
}

/** The outcome of a sign-in. Only [Done] signs the participant in; the app handles no other next step. */
sealed interface SignInResult {
    /** Signed in. [nextStep] describes Cognito's answer, for the log. */
    data class Done(val nextStep: String) : SignInResult

    /** Cognito asked for another step (MFA, new password and so on). [nextStep] describes it, for the log. */
    data class NextStep(val nextStep: String) : SignInResult

    /** The account exists but its email was never confirmed. */
    data class UserNotConfirmed(val error: Exception) : SignInResult

    data class Failure(val error: Exception) : SignInResult
}

/**
 * The participant's Cognito account: sign-up and its confirmation code, sign-in, password reset
 * and sign-out. Screens and [CloudAuthentication] use this instead of calling Amplify, so the
 * Amplify 2.x migration (AC-1557 step 4.7) changes only the implementation.
 *
 * Checking the current session stays in [com.screenlake.data.repository.AmplifyRepository], and
 * the silent re-login in [CognitoSessionAuthenticator].
 */
interface AuthRepository {
    suspend fun signUp(email: String, password: String): AuthResult

    suspend fun confirmSignUp(email: String, code: String): AuthResult

    suspend fun resendSignUpCode(email: String): AuthResult

    /** Signs in with SRP, the flow the app's Amplify configuration also sets as the default. */
    suspend fun signIn(email: String, password: String): SignInResult

    suspend fun resetPassword(email: String): AuthResult

    suspend fun confirmResetPassword(newPassword: String, code: String): AuthResult

    suspend fun signOut(): AuthResult
}

/** [AuthRepository] on Amplify 1.x's callback API. */
@Singleton
class AmplifyAuthRepository @Inject constructor(private val auth: AuthCategoryBehavior) : AuthRepository {

    override suspend fun signUp(email: String, password: String): AuthResult =
        call("Sign up result") { onSuccess, onError ->
            val options = AuthSignUpOptions.builder().userAttribute(AuthUserAttributeKey.email(), email).build()
            auth.signUp(email, password, options, { onSuccess(it) }, onError)
        }

    override suspend fun confirmSignUp(email: String, code: String): AuthResult =
        call("Confirmed sign up") { onSuccess, onError ->
            auth.confirmSignUp(email, code, { onSuccess(it) }, onError)
        }

    override suspend fun resendSignUpCode(email: String): AuthResult =
        call("Code was sent again") { onSuccess, onError ->
            auth.resendSignUpCode(email, { onSuccess(it) }, onError)
        }

    override suspend fun signIn(email: String, password: String): SignInResult = suspendCancellableCoroutine { cont ->
        val options = AWSCognitoAuthSignInOptions.builder().authFlowType(AuthFlowType.USER_SRP_AUTH).build()
        auth.signIn(
            email,
            password,
            options,
            { result ->
                val nextStep = result.nextStep
                if (nextStep.signInStep == AuthSignInStep.DONE) {
                    cont.resume(SignInResult.Done(nextStep.toString()))
                } else {
                    log("Sign-in needs ${nextStep.signInStep}, additional info: ${nextStep.additionalInfo}")
                    cont.resume(SignInResult.NextStep(nextStep.toString()))
                }
            },
            { error ->
                cont.resume(
                    if (error is AuthException.UserNotConfirmedException) {
                        SignInResult.UserNotConfirmed(error)
                    } else {
                        SignInResult.Failure(error)
                    }
                )
            }
        )
    }

    override suspend fun resetPassword(email: String): AuthResult = call("Password reset OK") { onSuccess, onError ->
        auth.resetPassword(email, { onSuccess(it) }, onError)
    }

    override suspend fun confirmResetPassword(newPassword: String, code: String): AuthResult =
        call("New password confirmed") { onSuccess, onError ->
            auth.confirmResetPassword(newPassword, code, { onSuccess(null) }, onError)
        }

    override suspend fun signOut(): AuthResult = call("Signed out") { onSuccess, onError ->
        auth.signOut({ onSuccess(null) }, onError)
    }

    /**
     * Runs one callback call and resumes with its outcome, logging [successLabel] with Amplify's
     * result on success.
     */
    private suspend fun call(
        successLabel: String,
        start: (onSuccess: (Any?) -> Unit, onError: (AuthException) -> Unit) -> Unit
    ): AuthResult = suspendCancellableCoroutine { cont ->
        start(
            { result ->
                log(if (result == null) successLabel else "$successLabel: $result")
                cont.resume(AuthResult.Success)
            },
            { error -> cont.resume(AuthResult.Failure(error)) }
        )
    }

    private fun log(message: String) = Timber.tag(TAG).d(message)

    private companion object {
        const val TAG = "AuthRepository"
    }
}
