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

    /**
     * The last sign-out could not finish (its cleanup failed, or its cloud answer could not be
     * checked): show that with Retry, never the choices, since no other account may start.
     */
    CLEANUP_FAILED,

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
            // An unfinished sign-out is settled first: until it is, the user row is not trusted
            // (no route to recording) and no other account may sign in or register.
            val settled = accountRepository.resolveSignOutPhase()
            _state.value = when {
                !settled -> ChooserState.CLEANUP_FAILED
                recoveryPending() -> ChooserState.TO_LOGIN
                userRepository.userExists() -> ChooserState.TO_RECORDING
                else -> ChooserState.SHOW_CHOICES
            }
        }
    }

    /** Retry from [ChooserState.CLEANUP_FAILED]: settle the sign-out and decide again. */
    fun onRetryCleanup() {
        if (_state.value != ChooserState.CLEANUP_FAILED) return
        _state.value = ChooserState.ROUTED
        onShown()
    }

    /** The screen navigated for [ChooserState.TO_LOGIN] or [ChooserState.TO_RECORDING]. */
    fun onRouted() {
        _state.value = ChooserState.ROUTED
    }
}
