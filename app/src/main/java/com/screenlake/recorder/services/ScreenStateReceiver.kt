package com.screenlake.recorder.services

import android.R
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.NOTIFICATION_SERVICE
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.recorder.services.ScreenshotService.Companion.CHANNEL_ID
import com.screenlake.recorder.services.ScreenshotService.Companion.RESTART_NOTIFICATION_ID
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber

@AndroidEntryPoint
class ScreenStateReceiver(private val callback: ScreenStateCallback, private val captureState: CaptureStateRepository) :
    BroadcastReceiver() {
    companion object {
        private const val TAG = "ScreenStateReceiver"
    }

    interface ScreenStateCallback {
        fun onScreenOn()
        fun onScreenOff()
        fun onScreenUnlocked()
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SCREEN_OFF -> {
                // showProjectionStoppedNotification(context)
                if (captureState.isScreenOffGateArmed == true) {
                    Log.d(TAG, "Screen OFF")
                    callback.onScreenOff()
                    captureState.postScreenOffGateArmed(false)
                }
            }

            Intent.ACTION_SCREEN_ON -> {
                Log.d(TAG, "Screen ON")
                callback.onScreenOn()
            }

            Intent.ACTION_USER_PRESENT -> {
                Log.d(TAG, "Screen UNLOCKED")
                callback.onScreenUnlocked()
                captureState.postScreenOffGateArmed(true)
            }
        }
    }

    fun register(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_EXPORTED)
        Log.d(TAG, "Screen state receiver registered")
    }

    fun unregister(context: Context) {
        try {
            context.unregisterReceiver(this)
            Log.d(TAG, "Screen state receiver unregistered")
        } catch (e: IllegalArgumentException) {
            // Receiver not registered
            Log.e(TAG, "Error unregistering receiver: ${e.message}")
        }
    }

    private fun showProjectionStoppedNotification(context: Context) {
        try {
            // Create a notification to inform the user that projection stopped
            val notificationManager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

            val notification = NotificationCompat.Builder(context, ScreenshotService.CHANNEL_ID)
                .setContentTitle(context.getString(com.screenlake.R.string.notif_service_stopped_title))
                .setContentText(context.getString(com.screenlake.R.string.notif_projection_revoked_text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setSmallIcon(R.drawable.ic_menu_camera)
                .setContentIntent(NotificationHelper(context).getMainActivityPendingIntent())
                .setAutoCancel(true)
                .build()

            notificationManager.notify(RESTART_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Timber.e(e, "Error showing projection stopped notification")
        }
    }
}
