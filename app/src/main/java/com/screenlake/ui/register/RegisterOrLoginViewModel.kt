package com.screenlake.ui.register

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.services.AuthRecoveryCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the register-or-login chooser shows, or where it sends the participant. */
enum class ChooserState {
    /** Waiting for a registration's setup, or deciding: nothing is shown. */
    WAITING_FOR_SETUP,

    /** Signed out by upload recovery: only a sign-in is needed. */
    TO_LOGIN,

    /** Already signed in. */
    TO_RECORDING,

    /** Show the register and login choices. */
    SHOW_CHOICES,

    /** Routed away; decided again when the chooser is shown again. */
    ROUTED
}

/**
 * The register-or-login chooser. Login and registration change the account, so they are offered
 * only once a registration's setup still running in this process has finished or been stopped.
 * The decision is state, so a screen that was stopped while it was made acts on it when started.
 */
@HiltViewModel
class RegisterOrLoginViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userRepository: UserRepository,
    private val registrationSetup: RegistrationSetup,
    private val accountRepository: AccountRepository
) : ViewModel() {

    private val _state = MutableStateFlow(ChooserState.WAITING_FOR_SETUP)
    val state: StateFlow<ChooserState> = _state.asStateFlow()

    internal var recoveryPending: () -> Boolean = { AuthRecoveryCoordinator.isPending(context) }

    private var check: Job? = null

    /** The chooser's view was created: decide, unless a decision is waiting or being made. */
    fun onShown() {
        // Decided once per showing: on the first view, and again after routing away and back.
        if (check != null && _state.value != ChooserState.ROUTED) return
        _state.value = ChooserState.WAITING_FOR_SETUP
        check = viewModelScope.launch {
            registrationSetup.finishOrStop()
            // A sign-out that could not remove its user row finishes first: until it has, that
            // row must not route to recording.
            val cleanedUp = accountRepository.finishPendingLocalCleanup()
            _state.value = when {
                recoveryPending() -> ChooserState.TO_LOGIN
                !cleanedUp -> ChooserState.SHOW_CHOICES
                userRepository.userExists() -> ChooserState.TO_RECORDING
                else -> ChooserState.SHOW_CHOICES
            }
        }
    }

    /** The screen navigated for [ChooserState.TO_LOGIN] or [ChooserState.TO_RECORDING]. */
    fun onRouted() {
        _state.value = ChooserState.ROUTED
    }
}
