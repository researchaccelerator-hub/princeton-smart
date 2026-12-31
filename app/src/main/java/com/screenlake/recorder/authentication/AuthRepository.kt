package com.screenlake.recorder.authentication

import com.amplifyframework.auth.AuthCategoryBehavior
import com.amplifyframework.auth.AuthException
import com.amplifyframework.auth.AuthUserAttributeKey
import com.amplifyframework.auth.cognito.exceptions.invalidstate.SignedInException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotConfirmedException
import com.amplifyframework.auth.cognito.options.AWSCognitoAuthSignInOptions
import com.amplifyframework.auth.cognito.options.AuthFlowType
import com.amplifyframework.auth.cognito.result.AWSCognitoAuthSignOutResult
import com.amplifyframework.auth.options.AuthSignUpOptions
import com.amplifyframework.auth.result.AuthSignOutResult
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
 * and sign-out. Screens and [CloudAuthentication] use this instead of calling Amplify, so a
 * change of SDK changes only the implementation.
 *
 * Checking the current session stays in [com.screenlake.data.repository.AmplifyRepository], and
 * the silent re-login in [CognitoSessionAuthenticator].
 */
interface AuthRepository {
    suspend fun signUp(email: String, password: String): AuthResult

    suspend fun confirmSignUp(email: String, code: String): AuthResult

    suspend fun resendSignUpCode(email: String): AuthResult

    /**
     * Signs in with SRP, the flow the app's Amplify configuration also sets as the default. If a
     * session is already open on the phone, it is signed out locally first.
     */
    suspend fun signIn(email: String, password: String): SignInResult

    suspend fun resetPassword(email: String): AuthResult

    /** Sets [newPassword] for [email] with the [code] that [resetPassword] sent. */
    suspend fun confirmResetPassword(email: String, newPassword: String, code: String): AuthResult

    suspend fun signOut(): AuthResult
}

/** [AuthRepository] on Amplify 2.x's callback API. */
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

    override suspend fun signIn(email: String, password: String): SignInResult {
        val result = signInOnce(email, password)
        if (result !is SignInResult.Failure || result.error !is SignedInException) return result
        // Amplify 2.x refuses a sign-in while a session is open (Amplify 1.x replaced it). That
        // session is stale, or the caller would not be signing in, so close it on the phone.
        log("A session is already open; signing it out locally first")
        if (signOutResult() is AWSCognitoAuthSignOutResult.FailedSignOut) return result
        return signInOnce(email, password)
    }

    private suspend fun signInOnce(email: String, password: String): SignInResult =
        suspendCancellableCoroutine { cont ->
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
                        if (error is UserNotConfirmedException) {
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

    override suspend fun confirmResetPassword(email: String, newPassword: String, code: String): AuthResult =
        call("New password confirmed") { onSuccess, onError ->
            auth.confirmResetPassword(email, newPassword, code, { onSuccess(null) }, onError)
        }

    /**
     * Signs out on the phone and asks Cognito to revoke the tokens. Only a failure to clear the
     * phone's session is a failure; if only the revoke fails, the phone is still signed out.
     */
    override suspend fun signOut(): AuthResult = when (val result = signOutResult()) {
        is AWSCognitoAuthSignOutResult.FailedSignOut -> AuthResult.Failure(result.exception)

        is AWSCognitoAuthSignOutResult.PartialSignOut -> {
            log("Signed out on the phone; Cognito did not confirm the token revoke")
            AuthResult.Success
        }

        else -> {
            log("Signed out")
            AuthResult.Success
        }
    }

    private suspend fun signOutResult(): AuthSignOutResult = suspendCancellableCoroutine { cont ->
        auth.signOut { cont.resume(it) }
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
