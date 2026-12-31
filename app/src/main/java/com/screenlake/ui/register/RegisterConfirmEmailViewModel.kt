package com.screenlake.ui.register

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.R
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.services.util.CognitoErrorHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/** What the confirm-email screen shows. */
data class RegisterConfirmEmailUiState(
    @StringRes val confirmLabel: Int = R.string.confirm_cap,
    /** A readable message under the code field, or null. */
    val codeError: String? = null,
    @StringRes val resendLabel: Int = R.string.confirm_email_resend_capitalized
) {
    /** The code is being checked, or was accepted; another tap is ignored. */
    val confirmBusy: Boolean get() = confirmLabel != R.string.confirm_cap
}

sealed interface RegisterConfirmEmailEffect {
    data object OpenLoading : RegisterConfirmEmailEffect
}

/**
 * The confirm-email screen (AC-1557 step 5.1): confirms the new account with the emailed code,
 * or sends the code again.
 */
@HiltViewModel
class RegisterConfirmEmailViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authRepository: AuthRepository,
    private val amplifyRepository: AmplifyRepository
) : ViewModel() {

    private val _state = MutableStateFlow(RegisterConfirmEmailUiState())
    val state: StateFlow<RegisterConfirmEmailUiState> = _state.asStateFlow()

    private val _effects = Channel<RegisterConfirmEmailEffect>(Channel.BUFFERED)
    val effects: Flow<RegisterConfirmEmailEffect> = _effects.receiveAsFlow()

    fun onCodeChanged() {
        _state.update { it.copy(codeError = null) }
    }

    fun onConfirmClicked(code: String) {
        if (_state.value.confirmBusy) return
        val enteredCode = code.trim()
        if (enteredCode.isBlank()) {
            _state.update { it.copy(codeError = context.getString(R.string.confirmation_failed_badly_formatted_code)) }
            return
        }
        // The email whose code this is, taken now: other screens can change the shared field.
        val email = amplifyRepository.email
        _state.update { it.copy(confirmLabel = R.string.confirming, codeError = null) }
        viewModelScope.launch {
            when (val result = authRepository.confirmSignUp(email, enteredCode)) {
                AuthResult.Success -> {
                    _state.update { it.copy(confirmLabel = R.string.confirmed) }
                    delay(CONFIRMED_PAUSE_MS)
                    _effects.send(RegisterConfirmEmailEffect.OpenLoading)
                }

                is AuthResult.Failure -> {
                    Timber.tag(TAG).e("Failed to confirm sign up: ${result.error.javaClass.simpleName}")
                    _state.update {
                        it.copy(
                            confirmLabel = R.string.confirm_cap,
                            codeError = CognitoErrorHelper.getReadableMessage(context, result.error)
                        )
                    }
                }
            }
        }
    }

    fun onResendClicked() {
        if (_state.value.resendLabel == R.string.confirm_email_code_sent) return
        val email = amplifyRepository.email
        viewModelScope.launch {
            val result = authRepository.resendSignUpCode(email)
            if (result is AuthResult.Failure) {
                Timber.tag(TAG).e("Failed to resend code: ${result.error.javaClass.simpleName}")
            }
            // As before, the label says the code was sent either way, for a few seconds.
            _state.update { it.copy(resendLabel = R.string.confirm_email_code_sent) }
            delay(CODE_SENT_LABEL_MS)
            _state.update { it.copy(resendLabel = R.string.confirm_email_resend_capitalized) }
        }
    }

    private companion object {
        const val TAG = "RegisterConfirmEmail"
        const val CONFIRMED_PAUSE_MS = 1_500L
        const val CODE_SENT_LABEL_MS = 3_000L
    }
}
