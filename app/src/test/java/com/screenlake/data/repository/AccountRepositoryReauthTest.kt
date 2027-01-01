package com.screenlake.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.dao.PanelDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.authentication.CloudSessionCheck
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.services.RecordingState
import com.screenlake.recorder.services.ScreenshotService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Covers the same-user/different-user reconciliation added alongside the credential-expiry
 * forced sign-out: pending research data (screenshots, zips, sessions) must survive the same
 * participant reconnecting, but must be wiped if a different participant logs in afterward,
 * since it may contain sensitive screen captures. Also covers restoring the invite code
 * (emailHash) and tenant/panel assignment for the same-user case, since a fresh login only ever
 * creates a bare UserEntity with just an email.
 */
@RunWith(RobolectricTestRunner::class)
class AccountRepositoryReauthTest {

    private lateinit var userDao: UserDao
    private lateinit var screenshotRepository: ScreenshotRepository
    private lateinit var screenshotZipRepository: ScreenshotZipRepository
    private lateinit var sessionRepository: SessionRepository
    private lateinit var accessibilityEventRepository: AccessibilityEventRepository
    private lateinit var packageEventRepository: PackageEventRepository
    private lateinit var panelDao: PanelDao
    private lateinit var cloudAuthentication: CloudAuthentication
    private val authRepository = mockk<com.screenlake.recorder.authentication.AuthRepository>(relaxed = true)
    private val cloudSession = mockk<CloudSessionCheck>()
    private val participantData = ParticipantDataGate()

    private val captureState = CaptureStateRepository()

    private val logRepository = mockk<LogRepository>(relaxed = true)
    private var requeues = 0

    @After
    fun forgetPhaseInMemory() {
        AccountRepository.forgetPhaseInMemory()
        RecordingState.serviceAliveInProcess = false
    }

    private fun buildRepository(context: Context = ApplicationProvider.getApplicationContext()): AccountRepository {
        userDao = mockk(relaxed = true)
        screenshotRepository = mockk(relaxed = true)
        screenshotZipRepository = mockk(relaxed = true)
        sessionRepository = mockk(relaxed = true)
        accessibilityEventRepository = mockk(relaxed = true)
        packageEventRepository = mockk(relaxed = true)
        panelDao = mockk(relaxed = true)
        cloudAuthentication = mockk(relaxed = true)

        coEvery { authRepository.signOut() } returns AuthResult.Success
        val repo = AccountRepository(
            context = context,
            panelDao = panelDao,
            userDao = userDao,
            cloudAuthentication = cloudAuthentication,
            captureState = captureState,
            logRepository = logRepository,
            accessibilityEventRepository = accessibilityEventRepository,
            packageEventRepository = packageEventRepository,
            sessionRepository = sessionRepository,
            screenshotRepository = screenshotRepository,
            screenshotZipRepository = screenshotZipRepository,
            authRepository = authRepository,
            credentialStore = mockk(relaxed = true),
            cloudSession = cloudSession,
            participantData = participantData
        ).also { it.requeueExports = { requeues++ } }
        return repo
    }

    private fun outgoingUser(
        email: String,
        emailHash: String = "1234",
        tenantId: String = "acme_tenant",
        tenantName: String = "Acme",
        panelId: String = "panel_9",
        panelName: String = "Acme Panel"
    ) = UserEntity(
        email = email,
        emailHash = emailHash,
        tenantId = tenantId,
        tenantName = tenantName,
        panelId = panelId,
        panelName = panelName
    )

    private fun bareLoggedInUser(email: String) = UserEntity(email = email)

    @Test
    fun `forceSignOutForCredentialExpiry signs out and deletes the local user record`() = runTest {
        val repo = buildRepository()

        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        coVerify { authRepository.signOut() }
        verify(exactly = 0) { cloudAuthentication.signOut(any()) }
        coVerify { userDao.deleteUser() }
    }

    @Test
    fun `forceSignOutForCredentialExpiry stops the recording service when it is alive`() = runTest {
        val repo = buildRepository()
        val context: Application = ApplicationProvider.getApplicationContext()
        captureState.setRunning(true)
        RecordingState.serviceAliveInProcess = true

        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        val startedService = shadowOf(context).nextStartedService
        assertNotNull("expected a stop-service Intent to be sent", startedService)
        assertEquals(ScreenshotService::class.java.name, startedService.component?.className)
        assertEquals(ConstantSettings.ACTION_STOP_SERVICE, startedService.action)
    }

    @Test
    fun `the forced sign-out also stops a service that is alive but not recording`() = runTest {
        val repo = buildRepository()
        val context: Application = ApplicationProvider.getApplicationContext()
        // Waiting for screen sharing consent, or its start failed: still counted as busy, so
        // the cleanup would wait for it forever if it were left running.
        captureState.setRunning(false)
        RecordingState.serviceAliveInProcess = true

        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        assertEquals(ConstantSettings.ACTION_STOP_SERVICE, shadowOf(context).nextStartedService?.action)
    }

    @Test
    fun `forceSignOutForCredentialExpiry does not start the service when recording is not active`() = runTest {
        val repo = buildRepository()
        val context: Application = ApplicationProvider.getApplicationContext()
        captureState.setRunning(false)
        RecordingState.serviceAliveInProcess = false

        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        // Must not cold-start the foreground service just to stop it -- doing so from this
        // background WorkManager context would throw ForegroundServiceStartNotAllowedException
        // on Android 12+, crashing the retry path this fix exists to protect.
        assertNull("expected no service Intent when recording is not active", shadowOf(context).nextStartedService)
    }

    @Test
    fun `same user reconnecting does not wipe pending research data`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        repo.reconcilePendingReauthUser(bareLoggedInUser("participant@example.com"))

        coVerify(exactly = 0) { screenshotRepository.deleteAll() }
        coVerify(exactly = 0) { screenshotZipRepository.deleteAll() }
        coVerify(exactly = 0) { sessionRepository.deleteAll() }
    }

    @Test
    fun `same user reconnecting has their invite code and panel assignment restored`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(
            outgoingUser(
                "participant@example.com",
                emailHash = "9821",
                tenantId = "acme_tenant",
                tenantName = "Acme",
                panelId = "panel_9",
                panelName = "Acme Panel"
            )
        )

        val freshLogin = bareLoggedInUser("participant@example.com")
        repo.reconcilePendingReauthUser(freshLogin)

        assertEquals("9821", freshLogin.emailHash)
        assertEquals("acme_tenant", freshLogin.tenantId)
        assertEquals("Acme", freshLogin.tenantName)
        assertEquals("panel_9", freshLogin.panelId)
        assertEquals("Acme Panel", freshLogin.panelName)
    }

    @Test
    fun `different user logging in wipes pending research data and does not inherit the invite code`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(outgoingUser("participant-a@example.com", emailHash = "1111"))

        val newParticipant = bareLoggedInUser("participant-b@example.com")
        repo.reconcilePendingReauthUser(newParticipant)

        coVerify { screenshotRepository.deleteAll() }
        coVerify { screenshotZipRepository.deleteAll() }
        coVerify { sessionRepository.deleteAll() }
        coVerify { accessibilityEventRepository.deleteAll() }
        coVerify { packageEventRepository.deleteAll() }
        coVerify { panelDao.deletePanels() }
        // A genuinely new participant must not inherit the previous participant's invite code.
        assertEquals(null, newParticipant.emailHash)
    }

    @Test
    fun `reconciling twice only wipes once (marker is cleared after reconciling)`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(outgoingUser("participant-a@example.com"))

        repo.reconcilePendingReauthUser(bareLoggedInUser("participant-b@example.com"))
        repo.reconcilePendingReauthUser(bareLoggedInUser("participant-c@example.com"))

        coVerify(exactly = 1) { screenshotRepository.deleteAll() }
    }

    @Test
    fun `reconciling with no pending marker is a no-op`() = runTest {
        val repo = buildRepository()

        repo.reconcilePendingReauthUser(bareLoggedInUser("anyone@example.com"))

        coVerify(exactly = 0) { screenshotRepository.deleteAll() }
        coVerify(exactly = 0) { userDao.deleteUser() }
    }

    @Test
    fun `same user reconnecting with different email casing is not treated as a different user`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(outgoingUser("Participant@Example.com"))

        repo.reconcilePendingReauthUser(bareLoggedInUser("participant@example.com"))

        coVerify(exactly = 0) { screenshotRepository.deleteAll() }
    }

    @Test
    fun `same user reconnecting with surrounding whitespace is not treated as a different user`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        repo.reconcilePendingReauthUser(bareLoggedInUser("  participant@example.com  "))

        coVerify(exactly = 0) { screenshotRepository.deleteAll() }
    }

    @Test
    fun `reconciling with a blank incoming email does not wipe or clear the marker`() = runTest {
        val repo = buildRepository()
        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        repo.reconcilePendingReauthUser(bareLoggedInUser(""))

        coVerify(exactly = 0) { screenshotRepository.deleteAll() }
        // Marker should still be pending -- a real reconciliation should still catch a mismatch later.
        repo.reconcilePendingReauthUser(bareLoggedInUser("someone-else@example.com"))
        coVerify(exactly = 1) { screenshotRepository.deleteAll() }
    }

    @Test
    fun `forceSignOutForCredentialExpiry resets the consecutive failure counter`() = runTest {
        val repo = buildRepository()
        repo.incrementCredentialFailureCount()
        repo.incrementCredentialFailureCount()

        repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com"))

        assertEquals(0, repo.getCredentialFailureCount())
    }

    @Test
    fun `keeping data deletes the user but not the data, and the same user gets their invite code back`() = runTest {
        val repo = buildRepository()
        repo.signOutKeepingData(outgoingUser("participant@example.com", emailHash = "4321"))

        coVerify { userDao.deleteUser() }
        coVerify(exactly = 0) { screenshotRepository.deleteAll() }

        val returning = bareLoggedInUser("participant@example.com")
        repo.reconcilePendingReauthUser(returning)
        assertEquals("4321", returning.emailHash)
    }

    @Test
    fun `the login screen is warned only when a different account would wipe pending data`() = runTest {
        val repo = buildRepository()
        assertEquals(false, repo.pendingReauthUserDiffersFrom("someone@example.com"))

        repo.signOutKeepingData(outgoingUser("participant@example.com"))

        assertEquals(false, repo.pendingReauthUserDiffersFrom(" Participant@Example.com "))
        assertEquals(true, repo.pendingReauthUserDiffersFrom("someone@example.com"))
    }

    @Test
    fun `a failed clearPhone step leaves the user row and sign-in intact`() = runBlocking {
        val repo = buildRepository()
        coEvery { screenshotZipRepository.deleteAll() } throws IllegalStateException("db")

        val failed = runCatching { repo.clearPhone() }.isFailure

        assertTrue(failed)
        coVerify(exactly = 0) { userDao.deleteUser() }
        verify(exactly = 0) { cloudAuthentication.clearUserAuth() }
    }

    @Test
    fun `clearPhone deletes the data but leaves the account for after the cloud sign-out`() = runBlocking {
        val repo = buildRepository()

        repo.clearPhone()

        coVerify { screenshotRepository.deleteAll() }
        coVerify { packageEventRepository.deleteAll() }
        coVerify(exactly = 0) { userDao.deleteUser() }
        verify(exactly = 0) { cloudAuthentication.clearUserAuth() }

        repo.removeSignedOutUser()
        coVerify(exactly = 1) { userDao.deleteUser() }
        verify(exactly = 1) { cloudAuthentication.clearUserAuth() }
    }

    @Test
    fun `a failed cloud sign-out changes nothing`() = runBlocking {
        val repo = buildRepository()
        val credentialStore = mockk<CredentialStore>(relaxed = true)
        val failing = AccountRepository(
            context = ApplicationProvider.getApplicationContext(),
            panelDao = panelDao,
            userDao = userDao,
            cloudAuthentication = cloudAuthentication,
            captureState = captureState,
            logRepository = mockk(relaxed = true),
            accessibilityEventRepository = accessibilityEventRepository,
            packageEventRepository = packageEventRepository,
            sessionRepository = sessionRepository,
            screenshotRepository = screenshotRepository,
            screenshotZipRepository = screenshotZipRepository,
            authRepository = authRepository,
            credentialStore = credentialStore,
            cloudSession = cloudSession,
            participantData = participantData
        )
        coEvery { authRepository.signOut() } returns AuthResult.Failure(IllegalStateException("offline"))

        assertFalse(failing.signOutOfCloud())
        assertFalse(failing.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))

        coVerify(exactly = 0) { userDao.deleteUser() }
        verify(exactly = 0) { credentialStore.clearCredentials() }
        assertFalse(repo.hasPendingReauthUser())
    }

    @Test
    fun `a removal that fails after the cloud sign-out is left pending, and the next start finishes it`() =
        runBlocking {
            val repo = buildRepository()
            val context: Context = ApplicationProvider.getApplicationContext()
            coEvery { userDao.deleteUser() } throws IllegalStateException("db") andThen Unit

            assertTrue(repo.signOutOfCloud())
            assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))
            assertFalse(repo.removeSignedOutUserOrMarkPending())
            assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))

            assertTrue(repo.resolveSignOutPhase())
            assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
            coVerify(exactly = 2) { userDao.deleteUser() }

            // Nothing unfinished: nothing to do.
            assertTrue(repo.resolveSignOutPhase())
            coVerify(exactly = 2) { userDao.deleteUser() }
        }

    @Test
    fun `a confirmed cloud sign-out failure ends the sign-out, with nothing removed`() = runBlocking {
        val repo = buildRepository()
        val context: Context = ApplicationProvider.getApplicationContext()
        coEvery { authRepository.signOut() } returns AuthResult.Failure(IllegalStateException("offline"))

        assertFalse(repo.signOutOfCloud())

        assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
        assertFalse(AccountRepository.isSignOutUnfinished(context))
    }

    @Test
    fun `a kill before the cloud answer is settled at the next start by the real session`() = runBlocking {
        val repo = buildRepository()
        val context: Context = ApplicationProvider.getApplicationContext()
        // The process dies while Amplify's sign-out is pending: SIGNING_OUT is left committed.
        coEvery { authRepository.signOut() } throws IllegalStateException("killed")
        runCatching { repo.signOutOfCloud() }
        assertEquals(SignOutPhase.SIGNING_OUT, AccountRepository.signOutPhase(context))

        // Cannot tell yet: stays unfinished, and the user row is not trusted.
        coEvery { cloudSession.isSignedIn() } returns null
        assertFalse(repo.resolveSignOutPhase())
        assertEquals(SignOutPhase.SIGNING_OUT, AccountRepository.signOutPhase(context))

        // Signed out after all: the cleanup runs and the sign-out ends.
        coEvery { cloudSession.isSignedIn() } returns false
        assertTrue(repo.resolveSignOutPhase())
        assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
        coVerify(exactly = 1) { userDao.deleteUser() }
    }

    @Test
    fun `a kill before the cloud answer, still signed in, ends the sign-out with the participant kept`() = runBlocking {
        val repo = buildRepository()
        val context: Context = ApplicationProvider.getApplicationContext()
        coEvery { authRepository.signOut() } throws IllegalStateException("killed")
        runCatching { repo.signOutOfCloud() }
        coEvery { cloudSession.isSignedIn() } returns true

        assertTrue(repo.resolveSignOutPhase())

        assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
        coVerify(exactly = 0) { userDao.deleteUser() }
    }

    @Test
    fun `a failed keep-data sign-out's owner marker is cleared by a later delete-data sign-out`() = runBlocking {
        val repo = buildRepository()
        repo.prepareSignOutKeepingData(outgoingUser("participant@example.com"))
        assertTrue(repo.hasPendingReauthUser())

        repo.clearPhone()

        assertFalse(repo.hasPendingReauthUser())
    }

    @Test
    fun `an unfinished sign-out is not settled while another sign-out holds the gate`() = runBlocking {
        val repo = buildRepository()
        coEvery { userDao.deleteUser() } throws IllegalStateException("db") andThen Unit
        assertTrue(repo.signOutOfCloud())
        assertFalse(repo.removeSignedOutUserOrMarkPending())
        coVerify(exactly = 1) { userDao.deleteUser() }

        participantData.beginChange() // a forced sign-out is running
        assertFalse(repo.resolveSignOutPhase())
        coVerify(exactly = 1) { userDao.deleteUser() }

        participantData.endChange()
        assertTrue(repo.resolveSignOutPhase())
        coVerify(exactly = 2) { userDao.deleteUser() }
    }

    @Test
    fun `a login's account step runs as an account change, never alongside a sign-out`() = runBlocking {
        val repo = buildRepository()
        var ran = false
        var changingWhileRunning = false

        participantData.beginChange()
        assertEquals(AccountEntry.SIGN_OUT_IN_PROGRESS, repo.enterAccount { ran = true })
        assertFalse(ran)
        participantData.endChange()

        assertEquals(
            AccountEntry.ENTERED,
            repo.enterAccount {
                ran = true
                changingWhileRunning = participantData.changing.value
            }
        )
        assertTrue(ran)
        assertTrue(changingWhileRunning)
        assertFalse(participantData.changing.value)
    }

    @Test
    fun `a login waits for an unfinished sign-out, and is refused while it cannot finish`() = runBlocking {
        val repo = buildRepository()
        coEvery { authRepository.signOut() } throws IllegalStateException("killed")
        runCatching { repo.signOutOfCloud() }
        coEvery { cloudSession.isSignedIn() } returns null
        var ran = false

        assertEquals(AccountEntry.SIGN_OUT_UNFINISHED, repo.enterAccount { ran = true })
        assertFalse(ran)
    }

    @Test
    fun `the forced sign-out records the owner before asking the cloud, and a kill keeps it for the next start`() =
        runBlocking {
            val repo = buildRepository()
            val context: Context = ApplicationProvider.getApplicationContext()
            var ownerRecordedFirst = false
            coEvery { authRepository.signOut() } coAnswers {
                ownerRecordedFirst = repo.hasPendingReauthUser()
                throw IllegalStateException("killed")
            }

            runCatching { repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")) }
            assertTrue(ownerRecordedFirst)
            assertEquals(SignOutPhase.SIGNING_OUT, AccountRepository.signOutPhase(context))

            // The next start finds the session signed out and finishes: the owner is kept for
            // the reconnect, and the user row removed.
            coEvery { cloudSession.isSignedIn() } returns false
            assertTrue(repo.resolveSignOutPhase())
            assertTrue(repo.hasPendingReauthUser())
            coVerify(exactly = 1) { userDao.deleteUser() }
        }

    @Test
    fun `a confirmed cloud sign-out failure clears the owner marker it recorded`() = runBlocking {
        val repo = buildRepository()
        coEvery { authRepository.signOut() } returns AuthResult.Failure(IllegalStateException("offline"))

        assertFalse(repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))

        assertFalse(repo.hasPendingReauthUser())
    }

    @Test
    fun `the forced sign-out removes the user only once the recording has stopped writing`() = runTest {
        val repo = buildRepository()
        val context: Context = ApplicationProvider.getApplicationContext()
        captureState.onCaptureServiceCreated()

        val result = async { repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")) }
        runCurrent()
        coVerify(exactly = 0) { userDao.deleteUser() }
        assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))

        captureState.onCaptureServiceDestroyed()
        assertTrue(result.await())
        coVerify(exactly = 1) { userDao.deleteUser() }
        assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
    }

    @Test
    fun `a recording that does not stop in time leaves the forced sign-out pending until it does`() = runTest {
        val repo = buildRepository()
        val context: Context = ApplicationProvider.getApplicationContext()
        captureState.onCaptureServiceCreated()

        // Signed out, with the cleanup left for later.
        assertTrue(repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))
        assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))
        coVerify(exactly = 0) { userDao.deleteUser() }

        // Still busy: settling the phase waits too, and leaves it pending.
        assertFalse(repo.resolveSignOutPhase())
        coVerify(exactly = 0) { userDao.deleteUser() }

        captureState.onCaptureServiceDestroyed()
        assertTrue(repo.resolveSignOutPhase())
        coVerify(exactly = 1) { userDao.deleteUser() }
    }

    @Test
    fun `a sign-out phase that cannot be saved stops the sign-out before the cloud is asked`() = runBlocking {
        val context = CommitFailingContext { key, value ->
            key == "sign_out_phase" &&
                value == SignOutPhase.SIGNING_OUT.name
        }
        val repo = buildRepository(context)

        assertFalse(repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))

        coVerify(exactly = 0) { authRepository.signOut() }
        assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
        assertFalse(repo.hasPendingReauthUser())
        coVerify { logRepository.saveLog("SIGN_OUT_FAILED", "PhaseWriteFailed") }
    }

    @Test
    fun `an owner marker that cannot be saved stops the forced sign-out before the cloud is asked`() = runBlocking {
        val context = CommitFailingContext { key, _ -> key == "pending_reauth_user_email" }
        val repo = buildRepository(context)

        assertFalse(repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))

        coVerify(exactly = 0) { authRepository.signOut() }
        assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
        coVerify { logRepository.saveLog("SIGN_OUT_FAILED", "OwnerWriteFailed") }
    }

    @Test
    fun `an owner marker that cannot be saved fails the sign-out that keeps data`() = runBlocking {
        val context = CommitFailingContext { key, _ -> key == "pending_reauth_user_email" }
        val repo = buildRepository(context)

        try {
            repo.prepareSignOutKeepingData(outgoingUser("participant@example.com"))
            fail("expected the sign-out to fail")
        } catch (expected: IllegalStateException) {
            assertEquals("OwnerWriteFailed", expected.message)
        }
        assertFalse(repo.hasPendingReauthUser())
    }

    @Test
    fun `after the cloud sign-out, a cleanup phase that cannot be saved is held in memory`() = runBlocking {
        val context = CommitFailingContext { key, value ->
            key == "sign_out_phase" && value == SignOutPhase.CLEANUP_PENDING.name
        }
        val repo = buildRepository(context)
        coEvery { userDao.deleteUser() } throws IllegalStateException("db")

        assertTrue(repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))

        // Signed out with the cleanup pending for this process; the saved phase is still
        // SIGNING_OUT, so after a kill the next start asks the real session.
        assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))
        assertTrue(AccountRepository.isSignOutUnfinished(context))
        AccountRepository.forgetPhaseInMemory()
        assertEquals(SignOutPhase.SIGNING_OUT, AccountRepository.signOutPhase(context))
    }

    @Test
    fun `a cleanup whose end cannot be saved stays pending, refuses account entry, and finishes on a retry`() =
        runBlocking {
            var noneFails = true
            val context = CommitFailingContext { key, value ->
                noneFails && key == "sign_out_phase" && value == SignOutPhase.NONE.name
            }
            val repo = buildRepository(context)
            assertTrue(repo.signOutOfCloud())

            // The user row is removed, but the end of the sign-out is not saved.
            assertFalse(repo.removeSignedOutUserOrMarkPending())
            assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))
            assertTrue(AccountRepository.isSignOutUnfinished(context))
            coVerify { logRepository.saveLog("LOCAL_CLEANUP_PENDING", "PhaseWriteFailed") }

            // No new account while it is pending: a restart would otherwise remove its user row.
            var entered = false
            assertEquals(AccountEntry.SIGN_OUT_UNFINISHED, repo.enterAccount { entered = true })
            assertFalse(entered)

            noneFails = false
            assertEquals(AccountEntry.ENTERED, repo.enterAccount { entered = true })
            assertTrue(entered)
            assertEquals(SignOutPhase.NONE, AccountRepository.signOutPhase(context))
        }

    @Test
    fun `a still-signed-in answer whose NONE cannot be saved leaves the sign-out unfinished`() = runBlocking {
        val context = CommitFailingContext { key, value -> key == "sign_out_phase" && value == SignOutPhase.NONE.name }
        val repo = buildRepository(context)
        coEvery { authRepository.signOut() } throws IllegalStateException("killed")
        runCatching { repo.signOutOfCloud() }
        coEvery { cloudSession.isSignedIn() } returns true

        // The chooser routes only on true: it shows CLEANUP_FAILED instead.
        assertFalse(repo.resolveSignOutPhase())
        assertEquals(SignOutPhase.SIGNING_OUT, AccountRepository.signOutPhase(context))
        var entered = false
        assertEquals(AccountEntry.SIGN_OUT_UNFINISHED, repo.enterAccount { entered = true })
        assertFalse(entered)
    }

    @Test
    fun `removing the signed-out user also forgets them as the participant collected for`() = runBlocking {
        val repo = buildRepository()
        captureState.setUser(outgoingUser("participant@example.com"))
        assertTrue(repo.signOutOfCloud())

        assertTrue(repo.removeSignedOutUserOrMarkPending())

        assertNull(captureState.signedInUser)
    }

    @Test
    fun `a sign-out settled as still signed in asks again for the exports it cancelled`() = runBlocking {
        val repo = buildRepository()
        coEvery { authRepository.signOut() } throws IllegalStateException("killed")
        runCatching { repo.signOutOfCloud() }
        coEvery { cloudSession.isSignedIn() } returns true
        var changingWhenRequeued: Boolean? = null
        repo.requeueExports = { changingWhenRequeued = participantData.changing.value }

        assertTrue(repo.resolveSignOutPhase())

        assertEquals("queued after the account change ended", false, changingWhenRequeued)
    }

    @Test
    fun `a sign-out settled as signed out does not ask for exports again`() = runBlocking {
        val repo = buildRepository()
        coEvery { authRepository.signOut() } throws IllegalStateException("killed")
        runCatching { repo.signOutOfCloud() }
        coEvery { cloudSession.isSignedIn() } returns false

        assertTrue(repo.resolveSignOutPhase())

        assertEquals(0, requeues)
    }

    @Test
    fun `a pending cleanup retried after a restart stops a recording that is still alive`() = runTest {
        val repo = buildRepository()
        val context: Application = ApplicationProvider.getApplicationContext()
        var markedLoggedOut = 0
        repo.markLoggedOut = { markedLoggedOut++ }
        captureState.onCaptureServiceCreated()
        assertTrue(repo.forceSignOutForCredentialExpiry(outgoingUser("participant@example.com")))
        assertEquals(SignOutPhase.CLEANUP_PENDING, AccountRepository.signOutPhase(context))
        // As if the forced sign-out had been cut short before it stopped the recording: the
        // service is alive, and nothing has been sent to it.
        RecordingState.serviceAliveInProcess = true
        while (shadowOf(context).nextStartedService != null) Unit
        markedLoggedOut = 0

        assertFalse(repo.resolveSignOutPhase())

        assertEquals(ConstantSettings.ACTION_STOP_SERVICE, shadowOf(context).nextStartedService?.action)
        assertEquals(1, markedLoggedOut)
    }
}

/** A context whose SharedPreferences commits fail (and save nothing) when [fails] matches a value put. */
private class CommitFailingContext(private val fails: (key: String, value: String?) -> Boolean) :
    ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        FailingPreferences(super.getSharedPreferences(name, mode), fails)
}

private class FailingPreferences(
    private val delegate: SharedPreferences,
    private val fails: (String, String?) -> Boolean
) : SharedPreferences by delegate {
    override fun edit(): SharedPreferences.Editor = FailingEditor(delegate.edit(), fails)
}

private class FailingEditor(
    private val delegate: SharedPreferences.Editor,
    private val fails: (String, String?) -> Boolean
) : SharedPreferences.Editor by delegate {
    private var failing = false

    override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
        if (fails(key, value)) failing = true
        delegate.putString(key, value)
    }

    override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply {
        delegate.putBoolean(key, value)
    }

    override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { delegate.putInt(key, value) }

    override fun remove(key: String): SharedPreferences.Editor = apply { delegate.remove(key) }

    override fun commit(): Boolean = if (failing) false else delegate.commit()
}
