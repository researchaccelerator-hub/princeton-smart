package com.screenlake.recorder.services

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.screenlake.R
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.recorder.constants.ResearchConfig
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class MetricWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val captureState: CaptureStateRepository
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val context = this@MetricWorker.applicationContext
        var notificationID = 2

        if (isOlderThanThirtyMinutes(captureState.status.value.lastIsAliveTime)) {
            val notiManager = NotificationHelper(context)
            notiManager.createNotificationChannel()

            NotificationHelper(context).showNotification(
                context.getString(R.string.app_name),
                context.getString(
                    if (ResearchConfig.SCREENSHOTS_ENABLED) {
                        R.string.please_re_enable_screen_recording
                    } else {
                        R.string.please_reopen_app_to_resume_recording
                    }
                ),
                notificationID
            )
        }

        return Result.success()
    }

    /**
     * Checks if the provided timestamp is older than 30 minutes compared to the current time.
     *
     * @param timestamp The timestamp to check, in milliseconds since epoch
     * @return true if the timestamp is more than 30 minutes old, false otherwise
     */
    fun isOlderThanThirtyMinutes(timestamp: Long): Boolean {
        val fiveMinutesInMillis = 30 * 60 * 1000L // 5 minutes in milliseconds
        val currentTime = System.currentTimeMillis()
        val elapsedTime = currentTime - timestamp

        return elapsedTime > fiveMinutesInMillis
    }
}
