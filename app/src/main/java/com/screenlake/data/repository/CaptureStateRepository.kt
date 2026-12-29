package com.screenlake.data.repository

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide runtime state shared between the capture service, the workers and the screens,
 * replacing the `ScreenshotService` companion statics one group at a time (AC-1563).
 *
 * Each group is one immutable value in a [StateFlow]. Writers change it with [MutableStateFlow.update],
 * so writers on different threads cannot overwrite each other's fields. Screens collect it with
 * `repeatOnLifecycle(STARTED)`. Nothing here survives process death.
 */
@Singleton
class CaptureStateRepository @Inject constructor() {

    private val _uploadProgress = MutableStateFlow(UploadProgress())

    /** Upload and capture counters shown on the record screen. */
    val uploadProgress: StateFlow<UploadProgress> = _uploadProgress.asStateFlow()

    fun setCapturedThisRun(count: Int) = _uploadProgress.update { it.copy(capturedThisRun = count) }

    fun setUploadCounts(uploadedTotal: Int, lastBatch: Int) =
        _uploadProgress.update { it.copy(uploadedTotal = uploadedTotal, lastBatchUploaded = lastBatch) }

    fun setNotUploaded(count: Int) = _uploadProgress.update { it.copy(notUploaded = count) }

    fun setUploadFractionComplete(fraction: Double) =
        _uploadProgress.update { it.copy(uploadFractionComplete = fraction) }

    /** A new capture run, or sign-out: the run's capture count starts again at 0. */
    fun resetCapturedThisRun() = setCapturedThisRun(0)
}

/**
 * Counters for the record screen. A null field has not been reported yet in this process, and the
 * screen leaves that view as it is. Only [capturedThisRun] is visible today; the upload counters
 * and progress bar sit in layout groups that are `gone`.
 */
data class UploadProgress(
    /** Restricted-app placeholder rows the service produced since it last reset (shown in `tvUpdates`). */
    val capturedThisRun: Int? = null,
    /** All screenshots uploaded, from the upload history table. */
    val uploadedTotal: Int? = null,
    /** Files in the most recent zip batch (shown under the "this week" label). */
    val lastBatchUploaded: Int? = null,
    /** Screenshots waiting in zip files that have not been uploaded. */
    val notUploaded: Int? = null,
    /** Progress of the current upload run, from 0.0 to 1.0. */
    val uploadFractionComplete: Double? = null
)
