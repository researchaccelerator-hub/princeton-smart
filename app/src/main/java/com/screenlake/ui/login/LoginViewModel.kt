package com.screenlake.ui.login

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountEntry
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.authentication.SignInResult
import com.screenlake.recorder.services.AuthRecoveryCoordinator
import com.screenlake.recorder.services.UploadWorker
import com.screenlake.recorder.utilities.HardwareChecks
import com.screenlake.ui.register.RegistrationSetup
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.lang.ref.WeakReference
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/** What the login screen shows. */
data class LoginUiState(
    val button: LoginButton = LoginButton.LOGIN,
    @StringRes val emailError: Int? = null,
    @StringRes val passwordError: Int? = null,
    /**
     * Another participant's data is waiting to upload: the screen asks before signing in as this
     * email. Kept in the state, not sent as an effect, so the question is shown again after the
     * activity is recreated, until it is answered.
     */
    val confirmDifferentAccount: String? = null
) {
    /** A login is running; another tap on the button is ignored. */
    val inProgress: Boolean get() = button == LoginButton.LOGGING_IN

    /** Back and Reset Password are off while a login runs, so it never finishes on another screen. */
    val navigationEnabled: Boolean get() = !inProgress
}

enum class LoginButton(@StringRes val label: Int) {
    LOGIN(R.string.login),
    LOGGING_IN(R.string.logging_in),
    CONNECT_TO_WIFI(R.string.connect_to_wifi)
}

/** One-time things the login screen does: dialogs, messages and navigation. */
sealed interface LoginEffect {
    /** Upload recovery could not show its notification, so the screen says it instead. */
    data object ShowRecoveryMessage : LoginEffect

    /** The sign-in was refused: say so and clear the password. */
    data object ShowLoginFailed : LoginEffect

    /** An unexpected error, shown as a readable message. */
    data class ShowError(val error: Exception) : LoginEffect

    /** A message to show, by string resource. */
    data class ShowMessage(val message: Int) : LoginEffect

    /** Signed in: record it in the activity's preferences. */
    data object MarkSignedIn : LoginEffect

    data object OpenHome : LoginEffect

    /** The account exists but its email was never confirmed; a new code was sent. */
    data object OpenConfirmEmail : LoginEffect
}

/**
 * The login screen's logic (AC-1557 step 5.1): checks the fields and the connection, signs in,
 * then saves the participant, or resumes the one whose upload recovery is pending, or asks before
 * replacing another participant's waiting data.
 */
@HiltViewModel
class LoginViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authRepository: AuthRepository,
    private val credentialStore: CredentialStore,
    private val cloudAuthentication: CloudAuthentication,
    private val accountRepository: AccountRepository,
    private val userRepository: UserRepository,
    private val amplifyRepository: AmplifyRepository,
    private val logRepository: LogRepository,
    private val registrationSetup: RegistrationSetup
) : ViewModel() {

    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    private val _effects = Channel<LoginEffect>(Channel.BUFFERED)

    /** Delivered once each, and kept until the screen collects them. */
    val effects: Flow<LoginEffect> = _effects.receiveAsFlow()

    /** Connection check; replaceable in tests. */
    internal var isConnected: suspend () -> Boolean = { HardwareChecks.isConnectedAsync(WeakReference(context)) }

    /** Reports an unexpected error to Crashlytics; replaceable in tests. */
    internal var recordException: (Throwable) -> Unit = { FirebaseCrashlytics.getInstance().recordException(it) }

    /** Starts an upload run; replaceable in tests. */
    internal var enqueueUpload: () -> Unit = { UploadWorker.enqueue(context) }

    /** The participant waiting on the different-account question, with the password that signed in. */
    private var pendingLogin: PendingLogin? = null

    /**
     * The email and password of one login attempt. Taken when Login is tapped and used for the
     * whole attempt: the shared [AmplifyRepository] fields can be changed meanwhile by other screens.
     */
    private data class PendingLogin(val user: UserEntity, val password: String)

    init {
        if (AuthRecoveryCoordinator.consumeInAppMessage(context)) _effects.trySend(LoginEffect.ShowRecoveryMessage)
    }

    /** The email or password changed: their errors no longer apply. */
    fun onInputChanged() {
        _state.update { it.copy(emailError = null, passwordError = null) }
    }

    fun onLoginClicked(email: String, password: String) {
        if (_state.value.inProgress) return
        when {
            email.isEmpty() -> _state.update { it.copy(emailError = R.string.email_cannot_be_empty) }

            password.isEmpty() -> _state.update { it.copy(passwordError = R.string.password_cannot_be_empty) }

            else -> {
                _state.update { it.copy(button = LoginButton.LOGGING_IN) }
                viewModelScope.launch { login(email, password) }
            }
        }
    }

    fun onDifferentAccountConfirmed() {
        val login = pendingLogin ?: return
        pendingLogin = null
        _state.update { it.copy(confirmDifferentAccount = null) }
        viewModelScope.launch {
            guarded {
                logRepository.saveLog("REAUTH_DIFFERENT_ACCOUNT_CONFIRMED", "")
                completeLogin(login.user, login.password)
            }
        }
    }

    fun onDifferentAccountCancelled() {
        if (pendingLogin == null) return
        pendingLogin = null
        _state.update { it.copy(confirmDifferentAccount = null) }
        viewModelScope.launch {
            guarded {
                logRepository.saveLog("REAUTH_DIFFERENT_ACCOUNT_CANCELLED", "")
                cancelLogin()
            }
        }
    }

    private suspend fun login(email: String, password: String) {
        guarded {
            if (!isConnected()) {
                _state.update { it.copy(button = LoginButton.CONNECT_TO_WIFI) }
                return@guarded
            }
            // A registration's setup still running in the background must not overwrite this
            // login's credentials: let it finish, or stop it.
            registrationSetup.finishOrStop()
            // Runs as an account change: never alongside a sign-out, and only once the last one
            // is settled (its user row is still there until then).
            when (accountRepository.enterAccount { signIn(email, password) }) {
                AccountEntry.ENTERED -> Unit

                AccountEntry.SIGN_OUT_IN_PROGRESS -> {
                    showIdle()
                    _effects.send(LoginEffect.ShowMessage(R.string.sign_out_in_progress))
                }

                AccountEntry.SIGN_OUT_UNFINISHED -> {
                    showIdle()
                    _effects.send(LoginEffect.ShowMessage(R.string.sign_out_cleanup_failed))
                }
            }
        }
    }

    /**
     * Runs one step of a login. An unexpected error (a database failure, for example) is
     * reported and shown, and the screen is left ready to try again instead of crashing.
     */
    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showIdle()
            logRepository.saveLogInBackground("Exception", e.stackTraceToString())
            recordException(e)
            _effects.send(LoginEffect.ShowError(e))
        }
    }

    private suspend fun signIn(email: String, password: String) {
        // The registration screens and the event log read the participant's email from here.
        amplifyRepository.email = email
        amplifyRepository.password = password

        when (val result = authRepository.signIn(email, password)) {
            is SignInResult.Done -> {
                logRepository.saveLog("SIGNIN", result.nextStep)
                MainActivity.isLoggedIn.value = true
                MainActivity.isLoggedOut.value = false
                _effects.send(LoginEffect.MarkSignedIn)
                afterSignIn(email, password)
            }

            // The app has no screens for MFA, a new password or a custom challenge.
            is SignInResult.NextStep -> {
                logRepository.saveLog("SIGNIN", result.nextStep)
                showIdle()
            }

            is SignInResult.UserNotConfirmed -> {
                logRepository.saveLog("Exception", result.error.stackTraceToString())
                resendConfirmationCode(email)
            }

            is SignInResult.Failure -> {
                logRepository.saveLog("Exception", result.error.stackTraceToString())
                Timber.tag(TAG).e("Failed sign in: ${result.error.javaClass.simpleName}")
                loginFailed()
            }
        }
    }

    private suspend fun resendConfirmationCode(email: String) {
        when (val result = authRepository.resendSignUpCode(email)) {
            AuthResult.Success -> {
                showIdle()
                _effects.send(LoginEffect.OpenConfirmEmail)
            }

            is AuthResult.Failure -> {
                logRepository.saveLog("Exception", result.error.stackTraceToString())
                loginFailed()
            }
        }
    }

    /**
     * After a sign-in: resume the participant whose recovery is pending, or save the new one,
     * asking first if another participant's data is waiting to upload.
     */
    private suspend fun afterSignIn(email: String, password: String) {
        if (userRepository.userExists() && AuthRecoveryCoordinator.isPending(context)) {
            // Recovery was interrupted before the sign-out deleted the user (process killed).
            // Finish it now: the stored user is the same participant only if the email matches.
            val stored = runCatching { userRepository.getUser() }.getOrNull()
            if (stored?.email.equals(email, ignoreCase = true)) {
                AuthRecoveryCoordinator.onLoginSucceeded(context)
                rememberCredentials(email, password)
                logRepository.saveLog("AUTH_RECOVERY_LOGIN_SUCCEEDED", "resumed")
                enqueueUpload()
                MainActivity.isLoggedOut.postValue(false)
                openHome()
                return
            }
            // A different account: record whose data it is and remove that user without signing
            // out the account that just signed in; the different-account warning follows.
            accountRepository.signOutKeepingData(stored)
        }

        if (userRepository.userExists()) {
            // A participant is already saved and no recovery is pending: nothing to do here.
            showIdle()
            return
        }
        val user = UserEntity(email = email)
        val userEmail = user.email
        if (userEmail.isNullOrBlank()) {
            logRepository.saveLog("Exception", "User null -> ${user.username}")
            cancelLogin()
        } else if (accountRepository.pendingReauthUserDiffersFrom(userEmail)) {
            pendingLogin = PendingLogin(user, password)
            _state.update { it.copy(confirmDifferentAccount = userEmail) }
        } else {
            completeLogin(user, password)
        }
    }

    /**
     * Saves the signed-in participant and their credentials, and resumes uploads. The same
     * participant signing in after a sign-out that kept data gets their invite code and panel
     * back (AccountRepository.reconcilePendingReauthUser).
     */
    private suspend fun completeLogin(user: UserEntity, password: String) {
        accountRepository.reconcilePendingReauthUser(user)
        userRepository.insertUser(user)
        // Only now is this account the app's participant (a cancelled different-account login
        // never gets here), so its credentials replace any saved at registration.
        rememberCredentials(user.email.orEmpty(), password)
        if (AuthRecoveryCoordinator.onLoginSucceeded(context)) {
            logRepository.saveLog("AUTH_RECOVERY_LOGIN_SUCCEEDED", "")
        }
        enqueueUpload()
        MainActivity.isLoggedOut.postValue(false)
        openHome()
    }

    /** The login is finished: the screen goes back to idle, so it is never left disabled. */
    private suspend fun openHome() {
        showIdle()
        _effects.send(LoginEffect.OpenHome)
    }

    /** Signs the account that just signed in out again, and lets the participant try again. */
    private fun cancelLogin() {
        showIdle()
        MainActivity.isLoggedIn.postValue(false)
        cloudAuthentication.signOut(MainActivity.isLoggedOut)
    }

    /**
     * Saves the credentials that just worked, so silent sign-in uses them rather than ones saved
     * at registration, which may have been reset since or be missing.
     */
    private fun rememberCredentials(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) return
        credentialStore.storeCredentials(email, password)
    }

    private suspend fun loginFailed() {
        showIdle()
        _effects.send(LoginEffect.ShowLoginFailed)
    }

    private fun showIdle() {
        _state.update { it.copy(button = LoginButton.LOGIN) }
    }

    private companion object {
        const val TAG = "LoginViewModel"
    }
}
