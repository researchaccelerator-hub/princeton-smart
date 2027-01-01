package com.screenlake.recorder.authentication

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.MutableLiveData
import com.amplifyframework.auth.cognito.AWSCognitoAuthSession
import com.amplifyframework.auth.exceptions.SignedOutException
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.recorder.services.util.CognitoErrorHelper
import com.screenlake.recorder.upload.UploadGateway
import com.screenlake.ui.fragments.onboarding.RegisterConfirmPassword
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@Singleton
class CloudAuthentication @Inject constructor(
    private val amplifyRepository: AmplifyRepository,
    private val credentialStore: CredentialStore,
    private val authRepository: AuthRepository,
    private val uploadGateway: UploadGateway,
    @ApplicationScope private val appScope: CoroutineScope
) {

    /**
     * Fetches the current authentication session.
     *
     * @param onBadSession Invoked when the session is signed out, errored, or otherwise
     * not usable — callers can use this to trigger recovery. Defaults to a no-op so existing
     * callers that only want the logging behavior are unaffected.
     */
    fun fetchCurrentAuthSession(onBadSession: () -> Unit = {}) {
        amplifyRepository.fetchAuthSession(
            onSuccess = { authSession ->
                val session = authSession as AWSCognitoAuthSession
                if (session.isSignedIn) {
                    Timber.d("User is signed in")
                } else if (session.awsCredentialsResult.error is SignedOutException ||
                    session.userSubResult.error is SignedOutException
                ) {
                    Timber.d("User is signed out")
                    onBadSession()
                } else if (session.awsCredentialsResult.error == null) {
                    Timber.d("Session is valid")
                } else {
                    Timber.w(
                        "Session is not signed in and not a recognized signed-out state: ${session.awsCredentialsResult.error}"
                    )
                    onBadSession()
                }
            },
            onError = { error ->
                Timber.e("Fetch auth session error: $error")
                onBadSession()
            }
        )
    }

    /**
     * Automatically signs in the user with the stored credentials. Returns at once; the sign-in
     * finishes in the background and its result is only logged.
     */
    fun autoSignIn() {
        // Read before the credentials: a logout after this point makes the sign-in give up
        // instead of signing the logged-out participant back in with what was read here.
        val generation = authRepository.currentSignOutGeneration()
        val creds = credentialStore.getStoredCredentials()
        appScope.launch {
            when (val result = authRepository.signIn(creds.email, creds.password, generation)) {
                is SignInResult.Done -> Timber.d("Sign in result: ${result.nextStep}")
                is SignInResult.NextStep -> Timber.d("Sign in result: ${result.nextStep}")
                is SignInResult.UserNotConfirmed -> Timber.e("Sign in error: ${result.error}")
                is SignInResult.Failure -> Timber.e("Sign in error: ${result.error}")
            }
        }
    }

    /**
     * Clears the user authentication data.
     */
    fun clearUserAuth() {
        // Implement the logic to clear user authentication data
    }

    /**
     * Saves the credentials of the participant who just signed in, so silent sign-in
     * ([autoSignIn], [AuthRecoveryManager]) uses the password that works now rather than one
     * saved at registration, which may have been reset since or be missing.
     */
    fun rememberCredentials(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) return
        credentialStore.storeCredentials(email, password)
    }

    /**
     * Signs out the user and clears their stored credentials, so their password does not stay
     * on the phone and silent sign-in cannot sign them back in.
     *
     * @param isLoggedOut The live data to update the logged-out status.
     */
    fun signOut(isLoggedOut: MutableLiveData<Boolean>) {
        credentialStore.clearCredentials()
        uploadGateway.clearUploadSession()
        // Undispatched: the logout takes its place in the session queue (and moves the sign-out
        // count) before this returns, so a login asked for afterwards is queued after it.
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                authRepository.signOut()
            } finally {
                // An upload may have loaded the old session's credentials after the first clear,
                // while the sign-out was still running; they must not outlive it either.
                uploadGateway.clearUploadSession()
            }
            when (result) {
                AuthResult.Success -> isLoggedOut.postValue(true)
                is AuthResult.Failure -> Timber.e("Sign out error: ${result.error}")
            }
        }
    }

    /**
     * Signs up the user with the provided password.
     *
     * @param password The password.
     */
    fun signUp(password: String, context: Context) {
        val email = amplifyRepository.email
        appScope.launch {
            when (val result = authRepository.signUp(email, password)) {
                AuthResult.Success -> RegisterConfirmPassword.isRegisteredIn.postValue(true)

                is AuthResult.Failure -> {
                    val error = result.error
                    RegisterConfirmPassword.isRegisteredIn.postValue(false)
                    val errorMessage = CognitoErrorHelper.getSignUpMessage(context, error)
                    RegisterConfirmPassword.loginErrorMsg.postValue(errorMessage)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, errorMessage, Toast.LENGTH_LONG).show()
                    }
                    Timber.e("Sign up error: $error")
                }
            }
        }
    }
}
