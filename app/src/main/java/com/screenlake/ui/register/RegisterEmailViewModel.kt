package com.screenlake.ui.register

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.R
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.recorder.authentication.UserExistsCheck
import com.screenlake.recorder.utilities.HardwareChecks
import com.screenlake.recorder.utilities.InviteCode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/** What the registration email and invite code screen shows. */
data class RegisterEmailUiState(
    @StringRes val nextLabel: Int = R.string.next,
    /** False while the email is being checked, so there is one check at a time. */
    val nextEnabled: Boolean = true,
    @StringRes val emailError: Int? = null,
    /** An invite code message; [R.string.invalid_invite_code] takes the code length as its argument. */
    @StringRes val codeError: Int? = null
)

sealed interface RegisterEmailEffect {
    data object OpenPassword : RegisterEmailEffect
}

/**
 * The first registration screen (AC-1557 step 5.1): checks the invite code, the terms and the
 * connection, then, if the optional user-exists check allows it, keeps the email and code for the
 * next screens and moves on.
 */
@HiltViewModel
class RegisterEmailViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val amplifyRepository: AmplifyRepository
) : ViewModel() {

    private val _state = MutableStateFlow(RegisterEmailUiState())
    val state: StateFlow<RegisterEmailUiState> = _state.asStateFlow()

    private val _effects = Channel<RegisterEmailEffect>(Channel.BUFFERED)
    val effects: Flow<RegisterEmailEffect> = _effects.receiveAsFlow()

    /** Connection check; replaceable in tests. */
    internal var isConnected: () -> Boolean = { HardwareChecks.isConnected(context) }

    /** Whether an email is already registered; replaceable in tests. */
    internal var emailTaken: suspend (String) -> Boolean = { UserExistsCheck().exists(it) }

    /** The email field's text now, so a check's answer is applied only to the email it checked. */
    private var currentEmail = ""

    /** The running email check, cancelled if the participant closes registration. */
    private var checkJob: Job? = null

    /** Set by [onCloseClicked]: this registration is abandoned and changes nothing more. */
    private var closed = false

    /**
     * The participant closed registration: a running email check is dropped, so its late answer
     * cannot write the shared email or open the next screen over a newer registration.
     */
    fun onCloseClicked() {
        closed = true
        checkJob?.cancel()
        checkJob = null
    }

    fun onEmailChanged(email: String) {
        currentEmail = normalize(email)
        _state.update { it.copy(emailError = null) }
    }

    /** Shows whether the invite code is valid while it is typed. */
    fun onCodeChanged(code: String) {
        _state.update { it.copy(codeError = if (InviteCode.isValid(code)) null else R.string.invalid_invite_code) }
    }

    /** One of the two terms boxes changed: once both are ticked the button says Next again. */
    fun onTermsChanged(bothAccepted: Boolean) {
        if (bothAccepted) _state.update { it.copy(nextLabel = R.string.next) }
    }

    fun onNextClicked(email: String, code: String, termsAccepted: Boolean) {
        if (closed || !_state.value.nextEnabled) return
        if (!isConnected()) {
            _state.update { it.copy(nextLabel = R.string.connect_to_wifi) }
            return
        }
        val enteredCode = code.trim()
        when {
            enteredCode.isBlank() -> _state.update { it.copy(codeError = R.string.confirmation_code_cannot_be_empty) }

            !InviteCode.isValid(enteredCode) -> _state.update { it.copy(codeError = R.string.code_invalid) }

            else -> {
                amplifyRepository.code = enteredCode
                if (termsAccepted) {
                    checkEmailThenContinue(normalize(email).also { currentEmail = it })
                } else {
                    _state.update { it.copy(nextLabel = R.string.accept_terms_above) }
                }
            }
        }
    }

    /**
     * Runs the optional user-exists check for [checkedEmail] with Next disabled, and acts on the
     * answer only if the email field still holds that email.
     */
    private fun checkEmailThenContinue(checkedEmail: String) {
        _state.update { it.copy(nextEnabled = false) }
        checkJob = viewModelScope.launch {
            // The check is optional: if it fails unexpectedly, sign-up continues, as when it is off.
            val taken = try {
                emailTaken(checkedEmail)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "User-exists check failed; continuing sign-up.")
                false
            } finally {
                _state.update { it.copy(nextEnabled = true) }
            }
            if (closed || currentEmail != checkedEmail) return@launch
            when {
                taken -> _state.update { it.copy(emailError = R.string.email_taken, nextLabel = R.string.next) }

                checkedEmail.isBlank() -> _state.update { it.copy(emailError = R.string.must_not_be_empty) }

                else -> {
                    _state.update { it.copy(emailError = null) }
                    amplifyRepository.email = checkedEmail
                    _effects.send(RegisterEmailEffect.OpenPassword)
                }
            }
        }
    }

    private fun normalize(email: String) = email.trim().lowercase(Locale.ROOT)
}
