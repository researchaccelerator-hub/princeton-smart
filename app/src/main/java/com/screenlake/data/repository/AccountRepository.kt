package com.screenlake.data.repository

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.database.dao.PanelDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.authentication.CloudSessionCheck
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.services.ExportWork
import com.screenlake.recorder.services.RecordingState
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.recorder.services.ZipFileWorker
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * The participant's account on this phone: signing out (clearing or keeping their data), the
 * clean-up on update, the consecutive credential failure count, and reconnecting after a sign-out
 * that kept data. What remained of GeneralOperationsRepository after AC-1564 split out the data
 * tables; user lookups are in [UserRepository] and the app list in [RestrictedAppRepository].
 */
@Singleton
class AccountRepository @Inject constructor(
    private val context: Context,
    private val panelDao: PanelDao,
    private val userDao: UserDao,
    private val cloudAuthentication: CloudAuthentication,
    private val captureState: CaptureStateRepository,
    private val logRepository: LogRepository,
    private val accessibilityEventRepository: AccessibilityEventRepository,
    private val packageEventRepository: PackageEventRepository,
    private val sessionRepository: SessionRepository,
    private val screenshotRepository: ScreenshotRepository,
    private val screenshotZipRepository: ScreenshotZipRepository,
    private val authRepository: AuthRepository,
    private val credentialStore: CredentialStore,
    private val cloudSession: CloudSessionCheck,
    private val participantData: ParticipantDataGate
) {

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

        screenshotRepository.deleteAll()

        screenshotZipRepository.deleteAll()

        deleteAllPanels()

        sessionRepository.deleteAll()

        accessibilityEventRepository.deleteAll()

        packageEventRepository.deleteAll()

        captureState.postInitialScreenAndOcrFlags()
        captureState.setUserRestrictedAppNames(emptySet())
        captureState.resetSettings(ConstantSettings.SCREENSHOT_MAPPING[framesPerSecondConst])
        captureState.postInitialRunState()
        captureState.resetCapturedThisRun()

        // All data is gone, so no reconnect or ownership marker (left by an earlier failed
        // keep-data sign-out, say) may outlive it.
        clearPendingReauthMarkers(context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE))
        // The account is left: the sign-out removes it (removeSignedOutUser) only once the cloud
        // sign-out has succeeded, so a failure anywhere leaves the participant fully signed in,
        // with the user row the home screen needs, and sign-out can be retried.
    }

    /**
     * After a confirmed cloud sign-out the participant is signed out, whatever happens here. The
     * phase is already [SignOutPhase.CLEANUP_PENDING] (committed by [signOutOfCloud]): removes
     * the signed-out user and ends the sign-out, or leaves it pending for the next start
     * ([resolveSignOutPhase]).
     *
     * @return true when the user was removed.
     */
    suspend fun removeSignedOutUserOrMarkPending(): Boolean {
        setSignOutPhase(context, SignOutPhase.CLEANUP_PENDING)
        // Signed out of the cloud: shown as signed out, and any recording still alive (a forced
        // sign-out cut short before it stopped one, or a retry after a restart) is told to stop.
        // Otherwise the wait below could never succeed and each retry would time out.
        markLoggedOut()
        stopActiveRecording()
        // The recording's own writes (the Stop, OCR, the final session save) are not counted by
        // the gate: they must be finished first, or their rows could land after the removal.
        // Still busy: left pending, and the next start (or login) finishes it.
        if (!awaitCaptureIdle()) {
            logRepository.saveLog("LOCAL_CLEANUP_PENDING", "CaptureBusy")
            return false
        }
        return try {
            removeSignedOutUser()
            // Not saved: still pending (held in memory), so nothing signs in until a retry saves
            // it. Otherwise, after a restart, the saved CLEANUP_PENDING would remove the next
            // participant's user row.
            if (!setSignOutPhase(context, SignOutPhase.NONE)) {
                logRepository.saveLog("LOCAL_CLEANUP_PENDING", "PhaseWriteFailed")
                return false
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logRepository.saveLog("LOCAL_CLEANUP_PENDING", e.javaClass.simpleName)
            false
        }
    }

    /**
     * Settles a sign-out left unfinished (the app was killed, or its cleanup failed). Run before
     * anything trusts the user row: at start, and before a login or registration.
     * - [SignOutPhase.SIGNING_OUT]: the cloud answer was never seen. Asks Amplify: signed out
     *   goes on to the cleanup, still signed in ends the sign-out as if it failed.
     * - [SignOutPhase.CLEANUP_PENDING]: retries removing the signed-out user.
     *
     * Runs as an account change (inside the gate), so never alongside a live sign-out: while one
     * is in progress it is left to that sign-out, and this returns false.
     *
     * @return true when no sign-out is left unfinished.
     */
    suspend fun resolveSignOutPhase(): Boolean {
        if (signOutPhase(context) == SignOutPhase.NONE && !participantData.changing.value) return true
        val outcome = participantData.exclusive(ParticipantDataGate.WRITER_WAIT_MS) { settleSignOutPhase() }
        requeueExportsIfStillSignedIn()
        return (outcome as? ParticipantDataGate.ChangeOutcome.Done)?.value == true
    }

    /** Set when a sign-out turned out not to have happened: see [requeueExportsIfStillSignedIn]. */
    @Volatile
    private var exportsToRequeue = false

    /**
     * An unconfirmed sign-out cancelled the on-demand zip and upload waiting at the time; settled
     * as still signed in, they are asked for again. After the account change has ended, or they
     * would be refused.
     */
    private fun requeueExportsIfStillSignedIn() {
        if (!exportsToRequeue) return
        exportsToRequeue = false
        try {
            requeueExports()
        } catch (e: Exception) {
            Timber.w(e, "Could not queue the exports again")
        }
    }

    @VisibleForTesting
    internal var markLoggedOut: () -> Unit = { MainActivity.isLoggedIn.postValue(false) }

    @VisibleForTesting
    internal var requeueExports: () -> Unit = {
        ExportWork.requeue(context, setOf(ZipFileWorker.ZIP_ON_DEMAND_WORK))
    }

    /**
     * Runs a login's or registration's account step as an account change, once any unfinished
     * sign-out is settled: never alongside a sign-out (a forced one from an upload run, say).
     */
    suspend fun enterAccount(block: suspend () -> Unit): AccountEntry {
        val outcome = participantData.exclusive(ParticipantDataGate.WRITER_WAIT_MS) {
            if (settleSignOutPhase()) {
                block()
                AccountEntry.ENTERED
            } else {
                AccountEntry.SIGN_OUT_UNFINISHED
            }
        }
        requeueExportsIfStillSignedIn()
        return (outcome as? ParticipantDataGate.ChangeOutcome.Done)?.value ?: AccountEntry.SIGN_OUT_IN_PROGRESS
    }

    /** Waits, at most [CAPTURE_IDLE_WAIT_MS], until nothing of the recording can still write. */
    private suspend fun awaitCaptureIdle(): Boolean =
        withTimeoutOrNull(CAPTURE_IDLE_WAIT_MS) { captureState.captureIdle.first { it } } != null

    /** Settles the phase; runs only inside an account change. */
    private suspend fun settleSignOutPhase(): Boolean = when (signOutPhase(context)) {
        SignOutPhase.NONE -> true

        SignOutPhase.SIGNING_OUT -> when (cloudSession.isSignedIn()) {
            true -> {
                logRepository.saveLog("SIGN_OUT_RESOLVED", "still signed in")
                // Settled only once NONE is saved: not saved, it stays SIGNING_OUT (held in
                // memory) and the caller sees the sign-out as unfinished.
                setSignOutPhase(context, SignOutPhase.NONE).also { settled -> if (settled) exportsToRequeue = true }
            }

            false -> {
                logRepository.saveLog("SIGN_OUT_RESOLVED", "signed out")
                onCloudSignedOut()
                removeSignedOutUserOrMarkPending()
            }

            null -> false
        }

        SignOutPhase.CLEANUP_PENDING -> removeSignedOutUserOrMarkPending()
    }

    /**
     * The last step of a manual sign-out, after the cloud sign-out succeeded: forgets the
     * in-memory auth, deletes the user row and resets the credential failure count.
     */
    suspend fun removeSignedOutUser() {
        // If a user registers and immediately logs out, this could still be in volatile memory.
        cloudAuthentication.clearUserAuth()
        deleteUser()
        resetCredentialFailureCount()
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

        screenshotRepository.deleteAll()

        screenshotZipRepository.deleteAll()

        sessionRepository.deleteAll()
    }

    private fun getString(resId: Int) = context.getString(resId)

    private suspend fun deleteUser() {
        userDao.deleteUser()
        // Nothing collected from here on is stamped with the signed-out participant.
        captureState.clearUser()
    }

    private suspend fun deleteAllPanels() {
        panelDao.deletePanels()
    }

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
    suspend fun forceSignOutForCredentialExpiry(currentUser: UserEntity?): Boolean {
        // Whose data it is, committed before the cloud is asked: a kill at any point after the
        // cloud sign-out still finds the owner when the next start finishes the sign-out.
        // Not saved: no sign-out. The participant stays signed in, and recovery tries again on a
        // later upload run.
        if (!recordPendingReauthUser(currentUser)) {
            clearPendingReauthMarkers(context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE))
            logRepository.saveLog("SIGN_OUT_FAILED", "OwnerWriteFailed")
            return false
        }
        // The cloud sign-out comes next: if it fails, nothing is left changed and recovery
        // tries again on a later upload run.
        if (!signOutOfCloud()) return false
        // isLoggedOut must be set before isLoggedIn turns false: ScreenRecordFragment only
        // routes to the login screen when it sees both.
        MainActivity.isLoggedOut.postValue(true)
        MainActivity.isLoggedIn.postValue(false)
        // Signed out from here on. The removal stops the recording first. The removal waits for the recording to stop writing; if it
        // cannot finish now (still busy, or it fails), the sign-out stays CLEANUP_PENDING and the
        // next start finishes it.
        removeSignedOutUserOrMarkPending()
        return true
    }

    /**
     * Signs out of the cloud account and waits for Amplify's answer. CloudAuthentication.signOut
     * returns at once; a sign-out runs this inside its account change (see ParticipantDataGate),
     * so nothing can start under the old account until it is done.
     */
    suspend fun signOutOfCloud(): Boolean {
        // Committed before asking, so a kill before the answer is settled on the next start
        // (resolveSignOutPhase) instead of trusting the user row.
        // Not saved: the cloud is not asked, and the participant stays signed in.
        if (!setSignOutPhase(context, SignOutPhase.SIGNING_OUT)) {
            setSignOutPhase(context, SignOutPhase.NONE)
            clearPendingReauthMarkers(context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE))
            logRepository.saveLog("SIGN_OUT_FAILED", "PhaseWriteFailed")
            return false
        }
        return when (val result = authRepository.signOut()) {
            AuthResult.Success -> {
                // Committed at once: from here the participant is signed out, and only the local
                // cleanup is left. Not saved: still signed out with cleanup pending, held in
                // memory for this process; after a kill the next start asks the real session
                // (the saved phase is still SIGNING_OUT).
                if (!setSignOutPhase(context, SignOutPhase.CLEANUP_PENDING)) {
                    logRepository.saveLog("SIGN_OUT_PHASE_IN_MEMORY", SignOutPhase.CLEANUP_PENDING.name)
                }
                onCloudSignedOut()
                true
            }

            is AuthResult.Failure -> {
                // Still signed in, with the user row and credentials: no sign-out in progress, and
                // no owner marker (recorded before the cloud was asked) left to outlive it.
                clearPendingReauthMarkers(context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE))
                setSignOutPhase(context, SignOutPhase.NONE)
                Timber.e("Sign out error: %s", result.error.javaClass.simpleName)
                logRepository.saveLog("SIGN_OUT_FAILED", result.error.javaClass.simpleName)
                false
            }
        }
    }

    /** Only once signed out: until then the participant keeps the credentials uploads need. */
    private fun onCloudSignedOut() {
        credentialStore.clearCredentials()
        MainActivity.isLoggedOut.postValue(true)
    }

    /**
     * Manual sign-out that keeps the participant's collected data on the phone (Settings >
     * Logout > keep data). Records the same reconnect marker as a forced sign-out, so signing in
     * again with the same account restores the invite code and panel and resumes uploads, and a
     * different account wipes this participant's pending data first
     * (see [reconcilePendingReauthUser]).
     */
    suspend fun signOutKeepingData(currentUser: UserEntity?) {
        prepareSignOutKeepingData(currentUser)
        deleteUser()
        resetCredentialFailureCount()
    }

    /**
     * The data step of a manual sign-out that keeps the data: records who it belongs to and
     * stops recording, leaving the user row until the cloud sign-out has succeeded
     * ([removeSignedOutUser]).
     */
    suspend fun prepareSignOutKeepingData(currentUser: UserEntity?) {
        // Not saved: the sign-out fails (the caller keeps the participant signed in), since
        // nothing would record whose data is left on the phone.
        if (!recordPendingReauthUser(currentUser)) {
            clearPendingReauthMarkers(context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE))
            throw IllegalStateException("OwnerWriteFailed")
        }
        stopActiveRecording()
    }

    private fun stopActiveRecording() {
        // Only send this when the service is actually running. Sending it unconditionally would
        // cold-start ScreenshotService (a FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION foreground
        // service) purely to stop it -- and starting a foreground service from this background
        // WorkManager context throws ForegroundServiceStartNotAllowedException on Android 12+,
        // uncaught by the worker's own try/catch, crashing the exact retry path this fix exists
        // to protect.
        RecordingState.clearForSignOut(context)
        // Any live service, not only a recording one: one waiting for screen sharing consent, or
        // whose start failed, still counts as busy, and the cleanup waits for it to end.
        if (!RecordingState.serviceAliveInProcess) return

        try {
            Intent(context, ScreenshotService::class.java).apply {
                action = ConstantSettings.ACTION_STOP_SERVICE
                putExtra(ScreenshotService.EXTRA_SIGN_OUT, true)
                context.startService(this)
            }
        } catch (e: Exception) {
            // Already signed out of the cloud here: not a reason to fail. The cleanup then waits
            // for the recording, and is left pending if it does not end.
            Timber.e(e, "Could not stop the recording for the sign-out")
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

    /** Whether a signed-out account's ownership of the data on the phone is recorded. */
    fun hasPendingReauthUser(): Boolean = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        .getString(PENDING_REAUTH_USER_KEY, null) != null

    /**
     * True when signing in with [email] would wipe another participant's data that has not
     * uploaded yet (see [reconcilePendingReauthUser]), so the login screen can ask first.
     */
    fun pendingReauthUserDiffersFrom(email: String): Boolean {
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        val pendingUser = prefs.getString(PENDING_REAUTH_USER_KEY, null) ?: return false
        return email.isNotBlank() && pendingUser != normalizeEmail(email)
    }

    /** @return false if the marker could not be saved; true when saved or there is no one to record. */
    private fun recordPendingReauthUser(user: UserEntity?): Boolean {
        val email = user?.email
        if (email.isNullOrBlank()) return true
        val prefs = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
        return prefs.edit()
            .putString(PENDING_REAUTH_USER_KEY, normalizeEmail(email))
            .putString(PENDING_REAUTH_EMAIL_HASH_KEY, user.emailHash)
            .putString(PENDING_REAUTH_TENANT_ID_KEY, user.tenantId)
            .putString(PENDING_REAUTH_TENANT_NAME_KEY, user.tenantName)
            .putString(PENDING_REAUTH_PANEL_ID_KEY, user.panelId)
            .putString(PENDING_REAUTH_PANEL_NAME_KEY, user.panelName)
            .commit()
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

        screenshotRepository.deleteAll()
        screenshotZipRepository.deleteAll()
        deleteAllPanels()
        sessionRepository.deleteAll()
        accessibilityEventRepository.deleteAll()
        packageEventRepository.deleteAll()
    }

    companion object {
        private const val CREDENTIAL_RECOVERY_PREFS = "credential_recovery_prefs"
        private const val SIGN_OUT_PHASE_KEY = "sign_out_phase"

        /**
         * A phase whose write was not saved, held for this process. After a kill the saved phase
         * is settled on the next start as usual: a SIGNING_OUT left on disk is settled from the
         * real session, a CLEANUP_PENDING by retrying the removal.
         */
        @Volatile
        private var phaseInMemory: SignOutPhase? = null

        @VisibleForTesting
        internal fun forgetPhaseInMemory() {
            phaseInMemory = null
        }

        /** Where a sign-out is, committed at each step so a killed process resumes it. */
        fun signOutPhase(context: Context): SignOutPhase =
            phaseInMemory ?: context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
                .getString(SIGN_OUT_PHASE_KEY, null)
                ?.let { stored -> SignOutPhase.entries.firstOrNull { it.name == stored } }
                ?: SignOutPhase.NONE

        /**
         * A sign-out is unfinished: nobody may write participant data, record, sign in or
         * register, or route to the signed-in screens, until [resolveSignOutPhase] settles it.
         */
        fun isSignOutUnfinished(context: Context): Boolean = signOutPhase(context) != SignOutPhase.NONE

        /**
         * @return false if not saved. The phase is then held in memory for this process: [phase]
         * itself, except that an unsaved NONE keeps the unfinished phase it was meant to end, so
         * the sign-out is not treated as finished until NONE is saved.
         */
        private fun setSignOutPhase(context: Context, phase: SignOutPhase): Boolean {
            val previous = signOutPhase(context)
            val saved = context.getSharedPreferences(CREDENTIAL_RECOVERY_PREFS, Context.MODE_PRIVATE)
                .edit().putString(SIGN_OUT_PHASE_KEY, phase.name).commit()
            phaseInMemory = when {
                saved -> null
                phase == SignOutPhase.NONE -> previous
                else -> phase
            }
            return saved
        }

        /** How long a sign-out's cleanup waits for the recording to stop writing. */
        private const val CAPTURE_IDLE_WAIT_MS = 10_000L

        private const val CREDENTIAL_FAILURE_COUNT_KEY = "consecutive_credential_failures"
        private const val PENDING_REAUTH_USER_KEY = "pending_reauth_user_email"
        private const val PENDING_REAUTH_EMAIL_HASH_KEY = "pending_reauth_email_hash"
        private const val PENDING_REAUTH_TENANT_ID_KEY = "pending_reauth_tenant_id"
        private const val PENDING_REAUTH_TENANT_NAME_KEY = "pending_reauth_tenant_name"
        private const val PENDING_REAUTH_PANEL_ID_KEY = "pending_reauth_panel_id"
        private const val PENDING_REAUTH_PANEL_NAME_KEY = "pending_reauth_panel_name"
    }
}

/** A sign-out's progress: [NONE] to [SIGNING_OUT] to [CLEANUP_PENDING] to [NONE]. */
enum class SignOutPhase {
    /** No sign-out is under way. */
    NONE,

    /** Asked the cloud to sign out; its answer is not known yet. */
    SIGNING_OUT,

    /** Signed out of the cloud; the signed-out user is still to be removed from the phone. */
    CLEANUP_PENDING
}

/** Whether a login's or registration's account step ran ([AccountRepository.enterAccount]). */
enum class AccountEntry {
    ENTERED,

    /** A sign-out is in progress (a forced one, say): try again shortly. */
    SIGN_OUT_IN_PROGRESS,

    /** The last sign-out could not be finished yet: nothing else may start until it is. */
    SIGN_OUT_UNFINISHED
}
