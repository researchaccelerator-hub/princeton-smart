package com.screenlake.ui.register

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.R
import com.screenlake.data.repository.AccountEntry
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.services.util.CognitoErrorHelper
import com.screenlake.recorder.utilities.HardwareChecks
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/** What the registration password screen shows. */
data class RegisterPasswordUiState(
    @StringRes val nextLabel: Int = R.string.next,
    @StringRes val passwordError: Int? = null,
    @StringRes val confirmationError: Int? = null
) {
    /** The account is being created; another tap is ignored. */
    val inProgress: Boolean get() = nextLabel == R.string.loading
}

sealed interface RegisterPasswordEffect {
    /** The account was created and a confirmation code sent. */
    data object OpenConfirmEmail : RegisterPasswordEffect

    /** Creating the account failed; [message] is readable. */
    data class ShowSignUpError(val message: String) : RegisterPasswordEffect
}

/**
 * The registration password screen (AC-1557 step 5.1): checks the password rules and that both
 * entries match, then creates the Cognito account for the email from the previous screen.
 */
@HiltViewModel
class RegisterPasswordViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authRepository: AuthRepository,
    private val amplifyRepository: AmplifyRepository,
    private val accountRepository: AccountRepository
) : ViewModel() {

    private val _state = MutableStateFlow(RegisterPasswordUiState())
    val state: StateFlow<RegisterPasswordUiState> = _state.asStateFlow()

    private val _effects = Channel<RegisterPasswordEffect>(Channel.BUFFERED)
    val effects: Flow<RegisterPasswordEffect> = _effects.receiveAsFlow()

    /** Connection check; replaceable in tests. */
    internal var isConnected: () -> Boolean = { HardwareChecks.isConnected(context) }

    /** Shows the first rule the password breaks while it is typed. */
    fun onPasswordChanged(password: String) {
        _state.update { it.copy(passwordError = PasswordRules.firstProblem(password), confirmationError = null) }
    }

    fun onConfirmationChanged() {
        _state.update { it.copy(confirmationError = null) }
    }

    fun onNextClicked(password: String, confirmation: String) {
        if (_state.value.inProgress) return
        val first = password.trim()
        val second = confirmation.trim()
        when {
            first.isBlank() -> _state.update { it.copy(passwordError = R.string.must_not_be_empty) }

            second.isBlank() -> _state.update { it.copy(confirmationError = R.string.must_not_be_empty) }

            first != second -> _state.update { it.copy(confirmationError = R.string.passwords_must_match) }

            PasswordRules.firstProblem(first) != null ->
                _state.update { it.copy(passwordError = PasswordRules.firstProblem(first)) }

            else -> signUp(first)
        }
    }

    /** The error dialog was dismissed. */
    fun onErrorDismissed() {
        _state.update { it.copy(nextLabel = R.string.next) }
    }

    private fun signUp(password: String) {
        amplifyRepository.password = password
        if (!isConnected()) {
            _state.update { it.copy(nextLabel = R.string.connect_to_wifi) }
            return
        }
        _state.update { it.copy(nextLabel = R.string.loading, passwordError = null, confirmationError = null) }
        viewModelScope.launch {
            // Runs as an account change: never alongside a sign-out, and only once the last one
            // is settled (no new account while its user row is still there).
            var signUp: AuthResult? = null
            val entry = accountRepository.enterAccount {
                signUp =
                    authRepository.signUp(amplifyRepository.email, password)
            }
            val refusal = when (entry) {
                AccountEntry.ENTERED -> null
                AccountEntry.SIGN_OUT_IN_PROGRESS -> R.string.sign_out_in_progress
                AccountEntry.SIGN_OUT_UNFINISHED -> R.string.sign_out_cleanup_failed
            }
            if (refusal != null) {
                _state.update { it.copy(nextLabel = R.string.next) }
                _effects.send(RegisterPasswordEffect.ShowSignUpError(context.getString(refusal)))
                return@launch
            }
            when (val result = checkNotNull(signUp)) {
                AuthResult.Success -> {
                    _state.update { it.copy(nextLabel = R.string.next) }
                    _effects.send(RegisterPasswordEffect.OpenConfirmEmail)
                }

                is AuthResult.Failure -> {
                    Timber.tag(TAG).e("Sign up error: ${result.error.javaClass.simpleName}")
                    _state.update { it.copy(nextLabel = R.string.next) }
                    _effects.send(
                        RegisterPasswordEffect.ShowSignUpError(
                            CognitoErrorHelper.getSignUpMessage(context, result.error)
                        )
                    )
                }
            }
        }
    }

    private companion object {
        const val TAG = "RegisterPasswordViewModel"
    }
}

/** The app's password rules, checked before Cognito sees the password. */
object PasswordRules {
    private val lowercase = Regex("[a-z]")
    private val uppercase = Regex("[A-Z]")
    private val digit = Regex("[0-9]")
    private val special = Regex("[@#$%^&+!=]")

    /** The message for the first rule [password] breaks, or null when it meets them all. */
    @StringRes
    fun firstProblem(password: String): Int? = when {
        !lowercase.containsMatchIn(password) -> R.string.password_must_include_a_lower_case
        !uppercase.containsMatchIn(password) -> R.string.password_must_include_a_upper_case
        !digit.containsMatchIn(password) -> R.string.password_must_include_a_number
        !special.containsMatchIn(password) -> R.string.password_must_include_a_special_character
        password.length < 8 -> R.string.password_must_be_8_characters_long
        else -> null
    }
}
