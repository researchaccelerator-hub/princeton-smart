package com.screenlake.ui.register

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import com.screenlake.R
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.authentication.SignInResult
import com.screenlake.recorder.utilities.BaseUtility
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import timber.log.Timber

sealed interface RegisterLoadingEffect {
    data object OpenInfo : RegisterLoadingEffect
}

/**
 * The screen shown while a new account is set up (AC-1557 step 5.1): saves the participant and
 * their credentials, signs them in (awaited), then opens the info screen once, when setup finishes or after
 * [TIMEOUT_MS], whichever comes first.
 */
@HiltViewModel
class RegisterLoadingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val amplifyRepository: AmplifyRepository,
    private val userRepository: UserRepository,
    private val accountRepository: AccountRepository,
    private val credentialStore: CredentialStore,
    private val authRepository: AuthRepository,
    @ApplicationScope private val appScope: CoroutineScope,
    private val registrationSetup: RegistrationSetup
) : ViewModel() {

    private val _effects = Channel<RegisterLoadingEffect>(Channel.BUFFERED)
    val effects: Flow<RegisterLoadingEffect> = _effects.receiveAsFlow()

    /** Device details for the saved participant; replaceable in tests. */
    internal var deviceUser: (email: String, code: String) -> UserEntity = { email, code ->
        UserEntity(
            email = email,
            emailHash = code,
            model = BaseUtility.getDeviceName(),
            sdk = Build.VERSION.SDK,
            device = Build.DEVICE,
            product = Build.PRODUCT,
            isEmulator = Build.MODEL.contains("Emulator")
        )
    }

    private var started = false
    private var infoOpened = false

    /** Starts setup once per ViewModel, so a recreated screen does not add the participant twice. */
    fun start() {
        if (started) return
        started = true
        // The registration screens' email, code and password, taken once.
        val email = amplifyRepository.email
        val code = amplifyRepository.code
        val password = amplifyRepository.password
        amplifyRepository.username = UUID.randomUUID().toString()

        // Setup runs in the app's scope: it must finish even if the timeout opens the info screen
        // first and this screen, with its ViewModel, leaves the back stack. A later login waits for
        // it, or stops it, before touching the credentials (RegistrationSetup).
        val user = deviceUser(email, code)
        val setup = registrationSetup.launch(appScope) {
            delay(SETUP_PAUSE_MS)
            try {
                setUp(user, password)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Setting up the new participant failed")
                false
            }
        }
        viewModelScope.launch {
            delay(TIMEOUT_MS)
            openInfo()
        }
        viewModelScope.launch {
            // A failed setup still moves the participant on at the timeout, as before.
            if (!setup.await()) return@launch
            delay(SETUP_PAUSE_MS)
            openInfo()
        }
    }

    private suspend fun setUp(user: UserEntity, password: String) {
        if (!userRepository.userExists()) {
            accountRepository.reconcilePendingReauthUser(user)
            userRepository.insertUser(user)
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putBoolean(context.getString(R.string.limit_data_usage), true)
        }
        val email = user.email ?: return
        credentialStore.storeCredentials(email, password)
        // Awaited here, not fired off (as CloudAuthentication.autoSignIn does), so the setup job
        // that a later login waits for (RegistrationSetup) includes the sign-in.
        val result = authRepository.signIn(email, password)
        Timber.tag(TAG).d("Sign-in after registration: %s", result.javaClass.simpleName)
        val error = when (result) {
            is SignInResult.Failure -> result.error
            is SignInResult.UserNotConfirmed -> result.error
            else -> null
        }
        // The error's type and its cause's type (Cognito's service error) only: the messages can
        // quote the email address.
        if (error != null) {
            Timber.tag(TAG).w(
                "Sign-in after registration failed: %s (cause %s)",
                error.javaClass.simpleName,
                error.cause?.javaClass?.simpleName ?: "none"
            )
        }
    }

    private suspend fun openInfo() {
        if (infoOpened) return
        infoOpened = true
        _effects.send(RegisterLoadingEffect.OpenInfo)
    }

    internal companion object {
        const val TAG = "RegisterLoading"
        const val SETUP_PAUSE_MS = 1_500L
        const val TIMEOUT_MS = 10_000L
    }
}
