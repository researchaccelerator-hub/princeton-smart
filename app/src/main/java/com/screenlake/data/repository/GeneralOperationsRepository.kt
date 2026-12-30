package com.screenlake.data.repository

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.database.dao.PanelDao
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.dao.ScreenshotDao
import com.screenlake.data.database.dao.ScreenshotZipDao
import com.screenlake.data.database.dao.UploadDailyDao
import com.screenlake.data.database.dao.UploadHistoryDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.database.entity.ScreenshotZipEntity
import com.screenlake.data.database.entity.UploadDailyEntity
import com.screenlake.data.database.entity.UploadHistoryEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.services.RecordingState
import com.screenlake.recorder.services.ScreenshotService
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

@Singleton
class GeneralOperationsRepository @Inject constructor(
    private val context: Context,
    private val panelDao: PanelDao,
    private val screenshotDao: ScreenshotDao,
    private val screenshotZipDao: ScreenshotZipDao,
    private val userDao: UserDao,
    private val uploadHistoryDao: UploadHistoryDao,
    private val uploadDailyDao: UploadDailyDao,
    private val restrictedAppDao: RestrictedAppDao
) {

    @Inject
    lateinit var cloudAuthentication: CloudAuthentication

    @Inject
    lateinit var amplifyRepository: AmplifyRepository

    @Inject
    lateinit var captureState: CaptureStateRepository

    @Inject
    lateinit var logRepository: LogRepository

    @Inject
    lateinit var accessibilityEventRepository: AccessibilityEventRepository

    @Inject
    lateinit var packageEventRepository: PackageEventRepository

    @Inject
    lateinit var sessionRepository: SessionRepository

    private val framesPerSecondConst: Double = ScreenshotService.framesPerSecondConst

    suspend fun clearPhone() {
        val path = context.filesDir?.path

        if (path != null) {
            File(path).walk().filter {
                it.name.endsWith("jpg") ||
                    it.name.endsWith("zip") ||
                    it.name.endsWith("csv") ||
                    (it.name.endsWith("json") && it.name.contains("screenshot_data"))
            }.forEach {
                it.delete()
                Timber.tag("ClearPhone").d("Deleted file ${it.name} from phone.")
            }
        }

        context.getSharedPreferences(getString(R.string.payment_handle), 0)?.edit()?.clear()
            ?.apply()
        context.getSharedPreferences(getString(R.string.payment_handle_type), 0)?.edit()?.clear()
            ?.apply()
        context.getSharedPreferences(getString(R.string.limit_data_usage), 0)?.edit()?.clear()
            ?.apply()
        context.getSharedPreferences(getString(R.string.limit_power_usage), 0)?.edit()?.clear()
            ?.apply()

        // If a user registers and immediately logsout, this could still be in volatile memory.
        cloudAuthentication.clearUserAuth()

        deleteUser()

        deleteAllScreenshot()

        deleteAllScreenshotZip()

        deleteAllPanels()

        sessionRepository.deleteAll()

        accessibilityEventRepository.deleteAll()

        packageEventRepository.deleteAll()

        captureState.postInitialScreenAndOcrFlags()
        captureState.setUserRestrictedAppNames(emptySet())
        captureState.resetSettings(ConstantSettings.SCREENSHOT_MAPPING[framesPerSecondConst])
        captureState.postInitialRunState()
        captureState.resetCapturedThisRun()

        logRepository.saveLog(ConstantSettings.LOGGED_OUT)
    }

    suspend fun clearPhoneOnUpdate() {
        val path = context.filesDir?.path

        if (path != null) {
            File(path).walk().filter {
                it.name.endsWith("jpg") ||
                    it.name.endsWith("zip") ||
                    it.name.endsWith("csv") ||
                    (it.name.endsWith("json") && it.name.contains("screenshot_data"))
            }.forEach {
                it.delete()
                Timber.tag("ClearPhone").d("Deleted file ${it.name} from phone.")
            }
        }

        deleteAllScreenshot()

        deleteAllScreenshotZip()

        sessionRepository.deleteAll()
    }

    fun getString(resId: Int) = context.getString(resId)

    suspend fun setScreenToOcrComplete(screenshot: ScreenshotEntity) {
        screenshotDao.setOcrComplete(
            screenshot.id!!,
            true,
            screenshot.text ?: ""
        )
    }

    private suspend fun deleteUser() {
        userDao.deleteUser()
    }

    private suspend fun deleteAllScreenshot() {
        screenshotDao.nukeTable()
    }

    private suspend fun deleteAllScreenshotZip() {
        screenshotZipDao.nukeTable()
    }

    private suspend fun deleteAllPanels() {
        panelDao.deletePanels()
    }

    suspend fun deleteZip(id: Int) {
        screenshotZipDao.delete(id)
    }

    suspend fun getUser(): UserEntity = userDao.getUser()

    suspend fun userExists(): Boolean = userDao.userExists()

    fun incrementCredentialFailureCount(): Int {
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        val next = prefs.getInt(CREDENTIAL_FAILURE_COUNT_KEY, 0) + 1
        prefs.edit().putInt(CREDENTIAL_FAILURE_COUNT_KEY, next).apply()
        return next
    }

    fun resetCredentialFailureCount() {
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        prefs.edit().putInt(CREDENTIAL_FAILURE_COUNT_KEY, 0).apply()
    }

    fun getCredentialFailureCount(): Int {
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        return prefs.getInt(CREDENTIAL_FAILURE_COUNT_KEY, 0)
    }

    /**
     * Forces a sign-out and clears the local user record after credential recovery has
     * permanently failed (the consecutive-failure notification threshold), so the app routes to
     * the login screen the next time it's opened. Pending screenshot/upload data is deliberately
     * left in place here -- it's only wiped later, in [reconcilePendingReauthUser], if a
     * DIFFERENT user ends up logging back in.
     *
     * Also records the outgoing user's invite code (emailHash) and tenant/panel assignment, since
     * a fresh login only ever creates a bare UserEntity with just an email (LoginFragment does not
     * fetch the rest of the profile from the backend) -- without this, the same participant
     * reconnecting would lose their invite code and have to be re-prompted, and until then any
     * upload would go out under a missing/placeholder identifier.
     *
     * Resets the failure counter so this doesn't re-fire (re-signing-out an already-signed-out
     * session, re-showing the same notification) on every subsequent attempt while the user has
     * not yet re-logged in -- it escalates again only after another full run of failures.
     *
     * Also force-stops any in-progress recording session, the same way SettingsFragment's manual
     * sign-out does (ACTION_STOP_SERVICE). This runs from a background WorkManager task with no
     * Activity/Fragment, so it can't rely on ScreenRecordFragment's own isLoggedIn observer, which
     * only stops recording if that fragment happens to still be alive -- without this, capture
     * would keep running under a signed-out (or about-to-switch) identity, bypassing the
     * invite-code/setup checks that only run when a NEW recording session starts.
     *
     * [stopActiveRecording] is fire-and-forget: it does not wait for the service's own async
     * session-save to finish before [deleteUser] runs right after. This is currently safe only
     * because that save reads the in-memory CaptureStateRepository.user, not the DB row being deleted
     * here -- if that ever changes, this ordering would need to become dependent instead.
     */
    suspend fun forceSignOutForCredentialExpiry(currentUser: UserEntity?) {
        recordPendingReauthUser(currentUser)
        cloudAuthentication.signOut(MainActivity.isLoggedOut)
        // isLoggedOut must be set before isLoggedIn turns false: ScreenRecordFragment only
        // routes to the login screen when it sees both, and signOut() sets isLoggedOut later,
        // in Amplify's callback.
        MainActivity.isLoggedOut.postValue(true)
        MainActivity.isLoggedIn.postValue(false)
        stopActiveRecording()
        deleteUser()
        resetCredentialFailureCount()
    }

    /**
     * Manual sign-out that keeps the participant's collected data on the phone (Settings >
     * Logout > keep data). Records the same reconnect marker as a forced sign-out, so signing in
     * again with the same account restores the invite code and panel and resumes uploads, and a
     * different account wipes this participant's pending data first
     * (see [reconcilePendingReauthUser]).
     */
    suspend fun signOutKeepingData(currentUser: UserEntity?) {
        recordPendingReauthUser(currentUser)
        stopActiveRecording()
        deleteUser()
        resetCredentialFailureCount()
    }

    private fun stopActiveRecording() {
        // Only send this when the service is actually running. Sending it unconditionally would
        // cold-start ScreenshotService (a FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION foreground
        // service) purely to stop it -- and starting a foreground service from this background
        // WorkManager context throws ForegroundServiceStartNotAllowedException on Android 12+,
        // uncaught by the worker's own try/catch, crashing the exact retry path this fix exists
        // to protect.
        RecordingState.clearForSignOut(context)
        if (captureState.isRunning != true) return

        Intent(context, ScreenshotService::class.java).apply {
            action = ConstantSettings.ACTION_STOP_SERVICE
            putExtra(ScreenshotService.EXTRA_SIGN_OUT, true)
            context.startService(this)
        }
    }

    /**
     * Called after a fresh login completes, before the new [UserEntity] is inserted. If a prior
     * forced sign-out (see [forceSignOutForCredentialExpiry]) is pending reconciliation, compares
     * the newly signed-in user's email against the one that was signed out:
     * - Same user: restores their invite code (emailHash) and tenant/panel assignment onto [user]
     *   in place (a fresh login only populates email), so they aren't silently uploading under a
     *   missing/placeholder identifier and don't have to re-enter their invite code. Pending
     *   research data is left untouched.
     * - Different user: wipes the previous participant's pending research data, since it may
     *   contain sensitive screen captures, and leaves [user] as-is -- a genuinely new participant
     *   is expected to (re-)enter their own invite code through the normal flow.
     */
    suspend fun reconcilePendingReauthUser(user: UserEntity) {
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        val pendingUser = prefs.getString(PENDING_REAUTH_USER_KEY, null) ?: return

        val newEmail = user.email
        if (newEmail.isNullOrBlank()) {
            Timber.tag("ReconcilePendingReauthUser").w(
                "Cannot reconcile pending reauth user: incoming user has no email. Leaving pending research data and marker untouched."
            )
            return
        }

        if (pendingUser == normalizeEmail(newEmail)) {
            user.emailHash = prefs.getString(PENDING_REAUTH_EMAIL_HASH_KEY, null)
            user.tenantId = prefs.getString(PENDING_REAUTH_TENANT_ID_KEY, null) ?: user.tenantId
            user.tenantName = prefs.getString(PENDING_REAUTH_TENANT_NAME_KEY, null) ?: user.tenantName
            user.panelId = prefs.getString(PENDING_REAUTH_PANEL_ID_KEY, null) ?: user.panelId
            user.panelName = prefs.getString(PENDING_REAUTH_PANEL_NAME_KEY, null) ?: user.panelName
        } else {
            Timber.tag("ReconcilePendingReauthUser").w(
                "Different user logged in after a forced credential-expiry sign-out; wiping pending research data."
            )
            wipePendingResearchData()
        }

        clearPendingReauthMarkers(prefs)
    }

    /**
     * True when signing in with [email] would wipe another participant's data that has not
     * uploaded yet (see [reconcilePendingReauthUser]), so the login screen can ask first.
     */
    fun pendingReauthUserDiffersFrom(email: String): Boolean {
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        val pendingUser = prefs.getString(PENDING_REAUTH_USER_KEY, null) ?: return false
        return email.isNotBlank() && pendingUser != normalizeEmail(email)
    }

    private fun recordPendingReauthUser(user: UserEntity?) {
        val email = user?.email
        if (email.isNullOrBlank()) return
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(PENDING_REAUTH_USER_KEY, normalizeEmail(email))
            .putString(PENDING_REAUTH_EMAIL_HASH_KEY, user.emailHash)
            .putString(PENDING_REAUTH_TENANT_ID_KEY, user.tenantId)
            .putString(PENDING_REAUTH_TENANT_NAME_KEY, user.tenantName)
            .putString(PENDING_REAUTH_PANEL_ID_KEY, user.panelId)
            .putString(PENDING_REAUTH_PANEL_NAME_KEY, user.panelName)
            .apply()
    }

    private fun clearPendingReauthMarkers(prefs: SharedPreferences) {
        prefs.edit()
            .remove(PENDING_REAUTH_USER_KEY)
            .remove(PENDING_REAUTH_EMAIL_HASH_KEY)
            .remove(PENDING_REAUTH_TENANT_ID_KEY)
            .remove(PENDING_REAUTH_TENANT_NAME_KEY)
            .remove(PENDING_REAUTH_PANEL_ID_KEY)
            .remove(PENDING_REAUTH_PANEL_NAME_KEY)
            .apply()
    }

    // Emails are compared case- and whitespace-insensitively so the same participant retyping
    // their email with different casing on re-login isn't misidentified as a different user,
    // which would otherwise wipe their own legitimate pending research data.
    private fun normalizeEmail(email: String) = email.trim().lowercase()

    private suspend fun wipePendingResearchData() {
        val path = context.filesDir?.path

        if (path != null) {
            File(path).walk().filter {
                it.name.endsWith("jpg") ||
                    it.name.endsWith("zip") ||
                    it.name.endsWith("csv") ||
                    (it.name.endsWith("json") && it.name.contains("screenshot_data"))
            }.forEach {
                it.delete()
                Timber.tag("ReconcilePendingReauthUser").d("Deleted file ${it.name} from phone.")
            }
        }

        deleteAllScreenshot()
        deleteAllScreenshotZip()
        deleteAllPanels()
        sessionRepository.deleteAll()
        accessibilityEventRepository.deleteAll()
        packageEventRepository.deleteAll()
    }

    fun getALlApps(): List<RestrictedAppPersistentEntity> = restrictedAppDao.getAllRestrictedApps()

    suspend fun insertScreenshot(screenshotData: ScreenshotEntity) {
        screenshotDao.insertScreenshot(screenshotData)
    }

    fun deleteScreenshots(screenshots: List<Int>) {
        screenshotDao.deleteScreenshots(screenshots)
    }

    fun insertScreenshotZip(screenshotZip: ScreenshotZipEntity) {
        screenshotZipDao.insertZipObj(screenshotZip)
    }

    fun deleteScreenshotZip(screenshotZip: ScreenshotZipEntity) {
        screenshotZipDao.deleteZipObjSync(screenshotZip)
    }

    suspend fun getZipCount(): Int = screenshotZipDao.getZipCount()

    suspend fun getZipsToUpload(): List<ScreenshotZipEntity> = screenshotZipDao.getAllZipObjs()

    suspend fun getUploadDaily(id: String): UploadDailyEntity = uploadDailyDao.get(id)

    suspend fun getUploadTotal(): UploadHistoryEntity = uploadHistoryDao.get()

    suspend fun upsertDaily(uploadDaily: UploadDailyEntity) {
        uploadDailyDao.upsert(uploadDaily)
    }

    suspend fun upsertHistory(uploadHistory: UploadHistoryEntity) {
        uploadHistoryDao.upsert(uploadHistory)
    }

    suspend fun getScreenshotCount(): Int = screenshotDao.getOcrCompleteOrRestrictedCount()

    /** Screenshots waiting for OCR, oldest first, up to the row with id [maxId]. */
    suspend fun getScreenshotsToOcr(limit: Int, maxId: Int = Int.MAX_VALUE): List<ScreenshotEntity> =
        screenshotDao.getAllScreenshotsSortedByDateWhereOcrIsNotComplete(
            limit = limit,
            offset = 0,
            maxId = maxId
        )

    suspend fun getMaxScreenshotId(): Int = screenshotDao.getMaxId() ?: 0

    suspend fun getAllScreenshotsSortedByDateWhereOcrIsComplete(limit: Int, offset: Int): List<ScreenshotEntity> =
        screenshotDao.getAllScreenshotsSortedByDateWhereOcrIsComplete(
            limit = limit,
            offset = offset
        )

    fun getPaginateScreenshotsById(start: Long, lastId: Int?, limit: Int): List<ScreenshotEntity> {
        // Instead of using OFFSET, use a WHERE clause with the last ID
        return if (lastId == null) {
            // First query - get the first batch
            screenshotDao.getScreenshotsBatchByTime(start, limit)
        } else {
            // Subsequent queries - get records with ID > lastId
            screenshotDao.getScreenshotsBatchByTimeAndId(start, lastId, limit)
        }
    }

    companion object {
        private const val CREDENTIAL_RECOVERY_PREFS = "credential_recovery_prefs"
        private const val CREDENTIAL_FAILURE_COUNT_KEY = "consecutive_credential_failures"
        private const val PENDING_REAUTH_USER_KEY = "pending_reauth_user_email"
        private const val PENDING_REAUTH_EMAIL_HASH_KEY = "pending_reauth_email_hash"
        private const val PENDING_REAUTH_TENANT_ID_KEY = "pending_reauth_tenant_id"
        private const val PENDING_REAUTH_TENANT_NAME_KEY = "pending_reauth_tenant_name"
        private const val PENDING_REAUTH_PANEL_ID_KEY = "pending_reauth_panel_id"
        private const val PENDING_REAUTH_PANEL_NAME_KEY = "pending_reauth_panel_name"
    }
}
