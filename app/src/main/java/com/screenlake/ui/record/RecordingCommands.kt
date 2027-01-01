package com.screenlake.ui.record

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.screenlake.recorder.constants.ConstantSettings.ACTION_PAUSE_SERVICE
import com.screenlake.recorder.constants.ConstantSettings.ACTION_STOP_SERVICE
import com.screenlake.recorder.services.ScreenshotService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The commands the record screen sends to the recording service. */
interface RecordingCommands {
    /** Starts capture with the screen sharing consent in [data]. */
    fun startCapture(resultCode: Int, data: Intent, restartProjection: Boolean)

    /** Starts an accessibility-only study, which needs no screen sharing consent. */
    fun startAccessibilityOnly()

    fun pause()

    fun resume()

    fun stop(signOut: Boolean)
}

/** Sends the commands as intents to [ScreenshotService], as the record screen did itself. */
@Singleton
class ServiceRecordingCommands @Inject constructor(@ApplicationContext private val context: Context) :
    RecordingCommands {

    override fun startCapture(resultCode: Int, data: Intent, restartProjection: Boolean) {
        val intent = Intent(context, ScreenshotService::class.java).apply {
            putExtra(ScreenshotService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenshotService.EXTRA_DATA, data)
            // Restarting after screen sharing was lost.
            if (restartProjection) action = ScreenshotService.ACTION_RESTART_PROJECTION
        }
        ContextCompat.startForegroundService(context, intent)
    }

    override fun startAccessibilityOnly() {
        ContextCompat.startForegroundService(context, Intent(context, ScreenshotService::class.java))
    }

    override fun pause() = sendForeground(ACTION_PAUSE_SERVICE)

    override fun resume() = sendForeground(ScreenshotService.ACTION_RESUME_SERVICE)

    override fun stop(signOut: Boolean) {
        val intent = Intent(context, ScreenshotService::class.java).apply {
            action = ACTION_STOP_SERVICE
            if (signOut) putExtra(ScreenshotService.EXTRA_SIGN_OUT, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startService(intent)
    }

    private fun sendForeground(action: String) {
        val intent = Intent(context, ScreenshotService::class.java).apply {
            this.action = action
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        ContextCompat.startForegroundService(context, intent)
    }
}
