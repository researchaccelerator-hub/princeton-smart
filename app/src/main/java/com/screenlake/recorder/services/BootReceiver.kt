package com.screenlake.recorder.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.screenlake.data.repository.GeneralOperationsRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.di.IoDispatcher
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Logs the phone powering on and off as `PHONE_POWER_STATE` log events, which are uploaded with
 * the other log events. This lets researchers tell a gap caused by the phone being off from one
 * caused by the app.
 *
 * Boot arrives through the manifest registration. Since Android 9, `ACTION_SHUTDOWN` is only
 * delivered to receivers registered at runtime, so [ScreenshotService] also registers an
 * instance for it while recording.
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {
    @Inject
    lateinit var generalOperationsRepository: GeneralOperationsRepository

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent) {
        val state = powerStateFor(intent.action) ?: return

        // Keep the receiver alive until the event is written; shutdown leaves little time.
        val pendingResult = goAsync()
        appScope.launch(ioDispatcher) {
            try {
                generalOperationsRepository.saveLogForStoredUser(POWER_STATE_EVENT, state)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val POWER_STATE_EVENT = "PHONE_POWER_STATE"

        /** Actions to register at runtime; the manifest registration never receives them. */
        val RUNTIME_ACTIONS = listOf(Intent.ACTION_SHUTDOWN)

        fun powerStateFor(action: String?): String? = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> "POWER_ON"

            Intent.ACTION_SHUTDOWN,
            "android.intent.action.QUICKBOOT_POWEROFF" -> "POWER_OFF"

            else -> null
        }
    }
}
