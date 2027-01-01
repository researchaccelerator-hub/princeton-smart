package com.screenlake.recorder.services

import android.content.Context
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.recorder.constants.ConstantSettings

/**
 * What happens when uploads keep failing because the participant's sign-in cannot be renewed.
 *
 * Each upload run that ends in [UploadResult.AUTHENTICATION_FAILURE] (silent re-login already
 * tried and failed) counts once. At [ConstantSettings.CREDENTIAL_FAILURE_NOTIFICATION_THRESHOLD]
 * consecutive failures, recovery begins, once:
 * - a persisted "recovery pending" flag stops further upload attempts until the participant signs in;
 * - a notification opens the login screen, or, if notifications are blocked, the login screen
 *   shows the message on its next visit;
 * - the participant is signed out without deleting data
 *   ([AccountRepository.forceSignOutForCredentialExpiry]): signing in again with the
 *   same account restores their invite code and panel and resumes uploads; a different account
 *   wipes the previous participant's pending data.
 */
class AuthRecoveryCoordinator(
    private val context: Context,
    private val repository: AccountRepository,
    private val logRepository: LogRepository
) {
    fun isPending(): Boolean = isPending(context)

    /**
     * Counts one failure. @return true when the threshold is reached: recovery should begin
     * ([beginRecovery]) and uploads stop until the participant signs in.
     */
    suspend fun recordFailure(reason: String): Boolean {
        val failures = repository.incrementCredentialFailureCount()
        logRepository.saveLog(
            ConstantSettings.UPLOAD_CREDENTIAL_FAILURE,
            "reason=$reason;consecutiveFailures=$failures"
        )
        return failures >= ConstantSettings.CREDENTIAL_FAILURE_NOTIFICATION_THRESHOLD
    }

    /**
     * Begins recovery, once: the forced sign-out. It is an account change, so the caller runs it
     * inside [com.screenlake.data.repository.ParticipantDataGate.exclusive], outside any writer.
     */
    suspend fun beginRecovery(user: UserEntity?, reason: String) {
        if (isPending()) return
        // Synchronous so a kill right after still finds recovery pending; LoginFragment finishes
        // a recovery that was interrupted before the sign-out below.
        preferences(context).edit().putBoolean(PREF_PENDING, true).commit()
        logRepository.saveLog("AUTH_RECOVERY_STARTED", reason)

        val notifications = NotificationHelper(context)
        notifications.createNotificationChannel()
        if (notifications.showAuthenticationRecoveryNotification()) {
            logRepository.saveLog("AUTH_RECOVERY_NOTIFICATION_SHOWN", "")
        } else {
            preferences(context).edit().putBoolean(PREF_SHOW_IN_APP, true).apply()
        }

        if (!repository.forceSignOutForCredentialExpiry(user)) {
            // Still signed in, with nothing removed: no longer pending, so a later upload run
            // that fails authentication tries again.
            // Nor is there anything to sign in again for: take back the notification and the
            // in-app fallback shown above.
            preferences(context).edit().remove(PREF_PENDING).remove(PREF_SHOW_IN_APP).commit()
            notifications.cancelNotification(ConstantSettings.CREDENTIAL_EXPIRED_NOTIFICATION_ID)
            logRepository.saveLog("AUTH_RECOVERY_SIGN_OUT_FAILED", reason)
        }
    }

    companion object {
        private const val PREFS_NAME = "auth_recovery"
        private const val PREF_PENDING = "auth_recovery_pending"
        private const val PREF_SHOW_IN_APP = "auth_recovery_show_in_app"

        private fun preferences(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun isPending(context: Context): Boolean = preferences(context).getBoolean(PREF_PENDING, false)

        /** True once, for the login screen, when the recovery notification could not be shown. */
        fun consumeInAppMessage(context: Context): Boolean {
            val prefs = preferences(context)
            val show = prefs.getBoolean(PREF_SHOW_IN_APP, false)
            if (show) prefs.edit().remove(PREF_SHOW_IN_APP).apply()
            return show
        }

        /**
         * The participant signed in again. Uploads may resume.
         * @return true if recovery was pending.
         */
        fun onLoginSucceeded(context: Context): Boolean {
            val wasPending = isPending(context)
            preferences(context).edit().remove(PREF_PENDING).remove(PREF_SHOW_IN_APP).apply()
            NotificationHelper(context).cancelNotification(ConstantSettings.CREDENTIAL_EXPIRED_NOTIFICATION_ID)
            return wasPending
        }
    }
}
