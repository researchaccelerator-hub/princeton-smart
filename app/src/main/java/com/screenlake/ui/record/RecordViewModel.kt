package com.screenlake.ui.record

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.RunState
import com.screenlake.data.repository.UploadProgress
import com.screenlake.data.repository.UserRepository
import com.screenlake.di.IoDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
 * The record screen's state (AC-1557 step 5.2, part one): the run state, the upload counters and
 * the confirmation code, worked out here and rendered by ScreenRecordFragment. The actions stay in
 * the fragment for now.
 */
@HiltViewModel
class RecordViewModel @Inject constructor(
    captureState: CaptureStateRepository,
    private val userRepository: UserRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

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
