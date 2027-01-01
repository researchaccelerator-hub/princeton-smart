package com.screenlake.ui.settings

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.MainActivity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.SignOutPhase
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.constants.ConstantSettings.SCREENSHOT_MAPPING
import com.screenlake.recorder.services.ExportWork
import com.screenlake.recorder.services.RecordingState
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.ui.register.RegistrationSetup
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** The sign-out dialog on screen, if any. */
enum class SignOutDialog {
    /** Sign out keeping the data, delete it and sign out, or cancel. */
    CHOICE,

    /** Deleting the data cannot be undone: confirm it. */
    CONFIRM_DELETE
}

data class SettingsUiState(
    val dialog: SignOutDialog? = null,
    /** Signing out: a loading dialog shows and the choice cannot be made again. */
    val signingOut: Boolean = false,
    /**
     * A data step of the sign-out failed, so the participant is still signed in. The error shows
     * with Retry; the value is whether the failed sign-out was deleting the data.
     */
    val failedSignOutDeletingData: Boolean? = null,
    /** Counts failed sign-outs, so two failures in a row are distinct states (each shows its error). */
    val signOutFailures: Int = 0
)

sealed interface SettingsEffect {
    /**
     * Signed out: leave the signed-in screens. [confirmed]: the cloud sign-out is known to have
     * succeeded. Not confirmed (it was still being asked), the chooser settles it first.
     */
    data class SignedOut(val deletedData: Boolean, val confirmed: Boolean = true) : SettingsEffect {
        val destination: SignedOutDestination
            get() = if (confirmed && !deletedData) SignedOutDestination.LOGIN else SignedOutDestination.CHOOSER
    }
}

enum class SignedOutDestination {
    /** Kept data, and signed out for certain: straight to login for the same account. */
    LOGIN,

    /** The register-or-login chooser, which settles an unfinished sign-out before routing. */
    CHOOSER
}

/**
 * Whether the screen should show [state]'s sign-out error now: the current failure whenever no
 * dialog shows it (after the view is recreated, say), or a new failure (each has its own count),
 * replacing an earlier dialog.
 */
fun shouldShowSignOutError(state: SettingsUiState, dialogShowing: Boolean, shownFailure: Int): Boolean =
    state.failedSignOutDeletingData != null && (!dialogShowing || state.signOutFailures != shownFailure)

/**
 * The settings screen (AC-1557 step 5.1): sign-out, with its dialogs, and passing changed settings
 * to the capture service. The preferences themselves are stored by the preference screen.
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accountRepository: AccountRepository,
    private val userRepository: UserRepository,
    private val logRepository: LogRepository,
    private val captureState: CaptureStateRepository,
    private val registrationSetup: RegistrationSetup,
    private val participantData: ParticipantDataGate
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private val _effects = Channel<SettingsEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsEffect> = _effects.receiveAsFlow()

    // Test seams for the app-wide state that sign-out touches.
    internal var markLoggedIn: (Boolean) -> Unit = { MainActivity.isLoggedIn.postValue(it) }
    internal var clearRecordingState: () -> Unit = { RecordingState.clearForSignOut(context) }
    internal var cancelWaitingExportWork: suspend () -> Set<String> = { ExportWork.cancelWaiting(context) }
    internal var requeueExportWork: (Set<String>) -> Unit = { ExportWork.requeue(context, it) }
    internal var signOutPhase: () -> SignOutPhase = { AccountRepository.signOutPhase(context) }

    /** What this sign-out cancelled; asked for again if it ends without signing out. */
    private var cancelledExportWork: Set<String> = emptySet()

    internal var stopRecordingIfRunning: () -> Unit = {
        // Only reach a service that is running. A Stop ends the service, and startService() on a
        // stopped one would create it again just to stop it, saving an empty session and trying a
        // foreground start without screen sharing consent. clearForSignOut covers that case.
        if (RecordingState.serviceAliveInProcess) {
            context.startService(
                Intent(context, ScreenshotService::class.java)
                    .setAction(ConstantSettings.ACTION_STOP_SERVICE)
                    .putExtra(ScreenshotService.EXTRA_SIGN_OUT, true)
            )
        }
    }

    fun onLogoutClicked() {
        if (_state.value.signingOut) return
        _state.update { it.copy(dialog = SignOutDialog.CHOICE) }
    }

    fun onKeepDataChosen() = signOut(deleteLocalData = false)

    fun onDeleteDataChosen() {
        if (_state.value.signingOut) return
        _state.update { it.copy(dialog = SignOutDialog.CONFIRM_DELETE) }
    }

    fun onDeleteConfirmed() = signOut(deleteLocalData = true)

    /** Fail closed: still signed in, with the error and Retry. [reason] is a type name, no personal data. */
    private fun failSignOut(deleteLocalData: Boolean, reason: String) {
        Timber.tag(TAG).e("Sign-out's data step failed (%s); still signed in", reason)
        logRepository.saveLogInBackground("SIGN_OUT_DATA_STEP_FAILED", reason)
        _state.value = SettingsUiState(
            failedSignOutDeletingData = deleteLocalData,
            signOutFailures = _state.value.signOutFailures + 1
        )
    }

    /** Retry after a failed sign-out, with the same choice. */
    fun onRetrySignOut() {
        val deleting = _state.value.failedSignOutDeletingData ?: return
        signOut(deleting)
    }

    /** The failed sign-out's error was closed without retrying: the participant stays signed in. */
    fun onSignOutErrorDismissed() {
        _state.update { it.copy(failedSignOutDeletingData = null) }
    }

    /** [dialog] was closed without a choice (Cancel, Back or a tap outside). */
    fun onDialogDismissed(dialog: SignOutDialog) {
        _state.update { if (it.dialog == dialog) it.copy(dialog = null) else it }
    }

    fun onScreenshotRateChanged(value: String?) {
        captureState.setScreenshotInterval(SCREENSHOT_MAPPING[value?.toDoubleOrNull()])
    }

    fun onUploadOverWifiOnlyChanged(enabled: Boolean) = captureState.setUploadOverWifi(enabled)

    fun onUploadWhileChargingOnlyChanged(enabled: Boolean) = captureState.setUploadOverPower(enabled)

    private fun signOut(deleteLocalData: Boolean) {
        if (_state.value.signingOut) return
        _state.value = SettingsUiState(signingOut = true, signOutFailures = _state.value.signOutFailures)
        // An account change from here until the sign-out ends (signed out, failed or abandoned):
        // no writer of participant data starts, running ones stop at their next check, and a
        // forced sign-out cannot run alongside. Refused if a forced sign-out is in progress.
        if (!participantData.beginChange()) {
            failSignOut(deleteLocalData, "AccountChangeInProgress")
            return
        }
        cancelledExportWork = emptySet()
        viewModelScope.launch {
            var signedOut = false
            try {
                signedOut = signOutOrFail(deleteLocalData)
            } finally {
                participantData.endChange()
                // Not signed out: the uploads this sign-out cancelled are asked for again, now
                // that writers are admitted.
                if (!signedOut && cancelledExportWork.isNotEmpty()) {
                    runCatching { requeueExportWork(cancelledExportWork) }
                }
                cancelledExportWork = emptySet()
            }
        }
    }

    /**
     * Every way a sign-out ends is a UI state, never an exception: an unexpected one ends as the
     * saved phase says. Before the cloud sign-out (NONE) it failed and the participant is still
     * signed in; after it was asked (SIGNING_OUT or CLEANUP_PENDING) the start settles it.
     *
     * @return true when the participant is shown as signed out.
     */
    private suspend fun signOutOrFail(deleteLocalData: Boolean): Boolean = try {
        signOutSteps(deleteLocalData)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The exception type only: its message could name files or the participant.
        val reason = e.javaClass.simpleName
        val phase = signOutPhase()
        if (phase == SignOutPhase.NONE) {
            failSignOut(deleteLocalData, reason)
            false
        } else {
            showSignedOut(deleteLocalData, deferredReason = reason, confirmed = phase == SignOutPhase.CLEANUP_PENDING)
            true
        }
    }

    private suspend fun showSignedOut(deleteLocalData: Boolean, deferredReason: String?, confirmed: Boolean) {
        if (deferredReason != null) {
            // Only the local cleanup (or the cloud answer) is outstanding: it stays pending,
            // committed by the repository, and the next start settles it.
            logRepository.saveLogInBackground("SIGN_OUT_CLEANUP_DEFERRED", deferredReason)
            // The steps stopped before marking it (a signed-out run marks it in finishSignOut).
            markLoggedIn(false)
        }
        delay(SIGN_OUT_PAUSE_MS)
        _effects.send(SettingsEffect.SignedOut(deleteLocalData, confirmed))
    }

    /** @return true when the participant is shown as signed out. */
    private suspend fun signOutSteps(deleteLocalData: Boolean): Boolean {
        // Recording stops first, so nothing new is captured while the data is dealt with.
        // A registration's setup still running (it signs in and saves the new participant's
        // credentials) must finish or be stopped first, or it could write after this
        // sign-out and sign the participant back in.
        registrationSetup.finishOrStop()
        clearRecordingState()
        stopRecordingIfRunning()
        // The Stop, OCR and the final session save write asynchronously: wait until nothing
        // of the recording can write, or their rows could land after the data step and stay
        // behind. Covers a Stop joined to an earlier one and OCR already running.
        val idle = withTimeoutOrNull(STOP_WAIT_MS) { captureState.captureIdle.first { it } }
        if (idle == null) {
            failSignOut(deleteLocalData, "StopTimeout")
            return false
        }
        // OCR could queue a zip while the recording stopped: cancel what is queued. Then wait
        // for every writer already running (a zip or upload worker, an accessibility insert)
        // to finish.
        cancelledExportWork = cancelWaitingExportWork()
        if (!participantData.awaitWriters(ParticipantDataGate.WRITER_WAIT_MS)) {
            failSignOut(deleteLocalData, "WriterTimeout")
            return false
        }
        // Fail closed: the data steps come before the sign-out, and the user row goes only
        // after the cloud sign-out succeeded. If any of them fails the participant stays
        // signed in, with the user row. Signing out with the old participant's rows or user row
        // left behind could let them be packaged under the next account.
        try {
            if (deleteLocalData) {
                accountRepository.clearPhone()
            } else {
                // Keeps data and records who it belongs to; the same account signing in
                // again uploads it, a different account wipes it after a warning.
                // A failed lookup fails the sign-out. No user row is accepted only when the
                // data's owner is already recorded (a retry after a step that deleted it).
                val user = if (userRepository.userExists()) {
                    userRepository.getUser()
                } else {
                    check(accountRepository.hasPendingReauthUser()) {
                        "No user row and no recorded owner for the data"
                    }
                    null
                }
                accountRepository.prepareSignOutKeepingData(user)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The exception type only: its message could name files or the participant.
            failSignOut(deleteLocalData, e.javaClass.simpleName)
            return false
        }
        // From here the steps run to their end even if the screen goes away, so the account
        // change ends only once the cloud sign-out has answered (bounded by the same wait).
        var signedOutOfCloud = false
        val failure = withContext(NonCancellable) {
            var reason: String? = "SignOutTimeout"
            withTimeoutOrNull(ParticipantDataGate.WRITER_WAIT_MS) {
                reason = finishSignOut(deleteLocalData) { signedOutOfCloud = true }
            }
            reason
        }
        // Signed out of the cloud with only the local cleanup left, or out of time while the
        // cloud was being asked (the phase is not NONE): shown as signed out, and the start
        // settles it from the real session. Otherwise nothing was changed: still signed in.
        if (failure != null && !signedOutOfCloud && signOutPhase() == SignOutPhase.NONE) {
            failSignOut(deleteLocalData, failure)
            return false
        }
        showSignedOut(
            deleteLocalData,
            deferredReason = failure,
            confirmed = signedOutOfCloud || signOutPhase() == SignOutPhase.CLEANUP_PENDING
        )
        return true
    }

    /**
     * Signs out of the cloud account and, only if that worked, removes the user row (or leaves
     * it marked for the next start).
     *
     * @return null when signed out, otherwise why the sign-out failed.
     */
    private suspend fun finishSignOut(deleteLocalData: Boolean, onSignedOutOfCloud: () -> Unit): String? {
        if (!accountRepository.signOutOfCloud()) return "SignOutFailed"
        onSignedOutOfCloud()
        // Logged while the user row is still there, so the entry names the participant.
        logRepository.saveLog(if (deleteLocalData) ConstantSettings.LOGGED_OUT else "MANUAL_LOGOUT_DATA_RETAINED", "")
        // Signed out from here on: a failed removal is left marked and finished on the next start.
        accountRepository.removeSignedOutUserOrMarkPending()
        // Here, inside the steps that run to their end, not after them: leaving that block
        // rethrows a cancellation (the screen went away), which would skip it.
        markLoggedIn(false)
        return null
    }

    internal companion object {
        const val TAG = "SettingsViewModel"
        const val SIGN_OUT_PAUSE_MS = 2_000L

        /** How long sign-out waits for the recording to stop and its writers to finish. */
        const val STOP_WAIT_MS = 10_000L
    }
}
