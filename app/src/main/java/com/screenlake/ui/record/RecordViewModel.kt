package com.screenlake.ui.record

import android.content.Intent
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.R
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.data.repository.RunState
import com.screenlake.data.repository.UploadProgress
import com.screenlake.data.repository.UserRepository
import com.screenlake.di.DefaultDispatcher
import com.screenlake.di.IoDispatcher
import com.screenlake.recorder.constants.ConstantSettings.RECORD_TRIGGERED
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.utilities.InviteCode
import com.screenlake.recorder.utilities.PermissionChecks
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The status line under the record button. */
enum class RecordStatus { NOT_RECORDING, RECORDING, PAUSED }

/** The participant's saved panel confirmation code (stored as emailHash). */
sealed interface ConfirmationCode {
    /** Not read yet: the screen leaves what it shows. */
    data object Loading : ConfirmationCode

    data object NotSet : ConfirmationCode

    data class Shown(val code: String) : ConfirmationCode
}

/** One-off things the record screen does for the ViewModel. */
sealed interface RecordEffect {
    /** No invite code is saved: ask for it before recording. */
    data object AskForInviteCode : RecordEffect

    /** Usage access is missing: explain and offer the system setting. */
    data object AskForUsageAccess : RecordEffect

    /**
     * Open the system's screen sharing consent dialog. The screen takes the consent gate itself,
     * right before it opens the dialog, so a request it never acts on holds nothing.
     */
    data object AskForScreenCapture : RecordEffect

    /** Choose how long to pause. */
    data object ChoosePauseLength : RecordEffect

    /** A pause was cancelled and recording resumes: the pause button shows Pause again. */
    data object Resumed : RecordEffect

    data class Message(@StringRes val text: Int, val arg: Any? = null, val long: Boolean = false) : RecordEffect
}

/** What the record screen shows. */
data class RecordUiState(
    /** Capture is running; null until the service has said, so the screen leaves its layout as is. */
    val isRunning: Boolean? = null,
    /** The participant paused capture; null until set. */
    val isPaused: Boolean? = null,
    /** The status line; null until the run state is known, so the layout's text stays. */
    val status: RecordStatus? = null,
    /** The pause countdown, shown while paused. */
    val pausedTimer: String = "",
    /** The counters; a null field has not been reported yet and leaves its view as it is. */
    val upload: UploadProgress = UploadProgress(),
    val confirmationCode: ConfirmationCode = ConfirmationCode.Loading
)

/**
 * The record screen (AC-1557 step 5.2): the run state, the upload counters and the confirmation
 * code, rendered by ScreenRecordFragment, and its actions: record, stop, pause and resume, the
 * screen sharing consent, upload and the invite code. The fragment keeps what needs the Activity:
 * the gestures, the dialogs and launching the consent dialog.
 */
@HiltViewModel
class RecordViewModel @Inject constructor(
    private val captureState: CaptureStateRepository,
    private val userRepository: UserRepository,
    private val restrictedAppRepository: RestrictedAppRepository,
    private val permissions: PermissionChecks,
    private val commands: RecordingCommands,
    private val logRepository: LogRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _effects = Channel<RecordEffect>(Channel.BUFFERED)
    val effects: Flow<RecordEffect> = _effects.receiveAsFlow()

    /** Whether screenshots are part of this study; replaceable in tests. */
    internal var screenshotsEnabled: () -> Boolean = { ResearchConfig.SCREENSHOTS_ENABLED }

    init {
        viewModelScope.launch {
            // The capture filter's restricted apps, as saved.
            val restricted = withContext(defaultDispatcher) {
                restrictedAppRepository.getAllApps().filter { it.isUserRestricted }.map { it.appName }.toHashSet()
            }
            captureState.setUserRestrictedAppNames(restricted)
        }
    }

    /** The accessibility service is off: the screen explains and offers the system setting. */
    fun accessibilityPromptNeeded(): Boolean = !permissions.isAccessibilityServiceEnabled()

    /**
     * A hold to record is being handled: from the hold until its checks fail, it starts without
     * consent, or the consent dialog's result (or a launch that did not happen) comes back.
     * Further holds meanwhile are ignored, so repeated holds ask for consent once, and a second
     * request cannot reopen the dialog after the first was denied.
     */
    private val recordRequestInFlight = AtomicBoolean(false)

    /**
     * The record button was held. [showingStop]: the button showed Stop, so this stops. Otherwise
     * it records, once an invite code is saved and usage access is granted; it stops instead if
     * the service is already running (the button can lag behind it).
     */
    fun onRecordHeld(showingStop: Boolean) {
        if (showingStop) {
            stop()
            return
        }
        if (!recordRequestInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            var askedForConsent = false
            try {
                val user = userRepository.getUser()
                if (user.emailHash.isNullOrEmpty()) {
                    _effects.send(RecordEffect.AskForInviteCode)
                } else if (captureState.isRunning == true) {
                    stop()
                } else if (!permissions.hasUsageAccess()) {
                    _effects.send(RecordEffect.AskForUsageAccess)
                } else {
                    askedForConsent = requestScreenCapture()
                }
            } finally {
                // Until the consent result, the request stays in flight.
                if (!askedForConsent) recordRequestInFlight.set(false)
            }
        }
    }

    /** True when it asked for the consent dialog; false when it started without one. */
    private suspend fun requestScreenCapture(): Boolean {
        if (!screenshotsEnabled()) {
            // Accessibility-only studies need no screen sharing consent.
            commands.startAccessibilityOnly()
            _effects.send(RecordEffect.Message(R.string.accessibility_only_service_started))
            return false
        }
        _effects.send(RecordEffect.AskForScreenCapture)
        return true
    }

    /**
     * Takes the consent gate shared with MainActivity, so only one consent dialog can be open.
     * False if one already is; the screen then does not open the dialog, and this hold is over.
     * Released by the result, or by [onScreenCaptureUnavailable].
     */
    fun claimScreenCaptureGate(): Boolean = captureState.tryStartProjectionPrompt().also { claimed ->
        if (!claimed) recordRequestInFlight.set(false)
    }

    /** The consent dialog could not be opened: release the gate. */
    fun onScreenCaptureUnavailable() {
        captureState.endProjectionPrompt()
        recordRequestInFlight.set(false)
    }

    /** The participant allowed screen sharing: start capture. The service ends the gate. */
    fun onScreenCaptureAllowed(resultCode: Int, data: Intent, restartProjection: Boolean) {
        recordRequestInFlight.set(false)
        captureState.setProjectionPromptSuppressedUntilUnlock(false)
        commands.startCapture(resultCode, data, restartProjection)
        _effects.trySend(RecordEffect.Message(R.string.record_service_started))
    }

    /** The participant cancelled or denied screen sharing. */
    fun onScreenCaptureDenied() {
        recordRequestInFlight.set(false)
        captureState.endProjectionPrompt()
        // MainActivity.onResume runs next; don't let it reopen the dialog just denied.
        captureState.setProjectionPromptSuppressedUntilUnlock(true)
        _effects.trySend(RecordEffect.Message(R.string.record_permission_denied))
        viewModelScope.launch {
            logRepository.saveLog("SCREEN_CAPTURE_DENIED", "User cancelled or denied the media projection prompt")
        }
    }

    /**
     * Stops recording. The service clears the running and paused state itself once capture
     * stops, so the screen only shows "not recording" once it has.
     */
    fun stop(signOut: Boolean = false) {
        commands.stop(signOut)
        _effects.trySend(RecordEffect.Message(R.string.recording_stopped, long = true))
        viewModelScope.launch { logRepository.saveLog(RECORD_TRIGGERED, "false") }
    }

    /** The pause button was held. [showingCancel]: it showed Cancel (paused), so this resumes. */
    fun onPauseHeld(showingCancel: Boolean) {
        // Null (never set in this process) or false: not recording.
        if (captureState.isRunning != true) {
            _effects.trySend(RecordEffect.Message(R.string.record_must_be_recording_to_pause))
            return
        }
        if (showingCancel) {
            _effects.trySend(RecordEffect.Resumed)
            commands.resume()
        } else {
            _effects.trySend(RecordEffect.ChoosePauseLength)
        }
    }

    fun onPauseLengthChosen(minutes: Int) = captureState.postPauseTiming(minutes * 60_000L)

    fun onPauseConfirmed() = commands.pause()

    /** Upload: the recording service runs OCR now, then zips and uploads. */
    fun onUploadClicked() = captureState.postOcrRequested(true)

    /** A code entered in the Missing ID dialog. */
    fun onInviteCodeEntered(code: String) {
        when {
            code.isEmpty() -> _effects.trySend(RecordEffect.Message(R.string.record_enter_valid_invite_code_toast))

            !InviteCode.isValid(code) ->
                _effects.trySend(
                    RecordEffect.Message(R.string.invalid_invite_code_toast, ResearchConfig.INVITE_CODE_LENGTH)
                )

            else -> {
                viewModelScope.launch {
                    val user = userRepository.getUser()
                    user.emailHash = code
                    userRepository.insertUser(user)
                    captureState.setUser(user)
                    refreshConfirmationCode()
                }
                _effects.trySend(RecordEffect.Message(R.string.record_invite_code_toast, code))
            }
        }
    }

    private val confirmationCode = MutableStateFlow<ConfirmationCode>(ConfirmationCode.Loading)

    val state: StateFlow<RecordUiState> =
        combine(captureState.runState, captureState.uploadProgress, confirmationCode, ::uiState)
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                uiState(captureState.runState.value, captureState.uploadProgress.value, confirmationCode.value)
            )

    /** Reads the confirmation code again (on return to the screen, and after it is set). */
    fun refreshConfirmationCode() {
        viewModelScope.launch {
            val code = withContext(ioDispatcher) {
                runCatching { if (userRepository.userExists()) userRepository.getUser().emailHash else null }
                    .getOrNull()
            }
            confirmationCode.value = if (code.isNullOrBlank()) ConfirmationCode.NotSet else ConfirmationCode.Shown(code)
        }
    }

    private fun uiState(run: RunState, upload: UploadProgress, code: ConfirmationCode) = RecordUiState(
        isRunning = run.isRunning,
        isPaused = run.isPaused,
        status = statusFor(run),
        pausedTimer = run.pausedTimer.orEmpty(),
        upload = upload,
        confirmationCode = code
    )

    internal companion object {
        /**
         * Worked out from the whole run state: "not recording", the pause countdown or
         * "recording". Three observers used to write the line, so a stale countdown could stay
         * after a resume.
         */
        fun statusFor(run: RunState): RecordStatus? = when (run.isRunning) {
            null -> null
            false -> RecordStatus.NOT_RECORDING
            true -> if (run.isPaused == true) RecordStatus.PAUSED else RecordStatus.RECORDING
        }
    }
}
