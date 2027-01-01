package com.screenlake.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.SignOutPhase
import com.screenlake.data.repository.UserRepository
import com.screenlake.ui.register.RegistrationSetup
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SettingsViewModelTest {

    private val accountRepository = mockk<AccountRepository>(relaxed = true)
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val logRepository = mockk<LogRepository>(relaxed = true)
    private val captureState = CaptureStateRepository()
    private val registrationSetup = RegistrationSetup()
    private val steps = mutableListOf<String>()

    @Before
    fun setUp() {
        coEvery { userRepository.userExists() } returns true
        coEvery { accountRepository.signOutOfCloud() } returns true
        coEvery { userRepository.getUser() } returns UserEntity(email = "a@b.com")
        // Main shares runTest's scheduler, so the pause before leaving runs in virtual time.
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = SettingsViewModel(
        ApplicationProvider.getApplicationContext(),
        accountRepository,
        userRepository,
        logRepository,
        captureState,
        registrationSetup,
        participantData
    ).apply {
        markLoggedIn = { steps += "loggedIn=$it" }
        clearRecordingState = { steps += "clearRecording" }
        stopRecordingIfRunning = { steps += "stopRecording" }
        cancelWaitingExportWork = {
            steps += "cancelWaitingExport"
            cancelledWork
        }
        requeueExportWork = { requeued += RequeueCall(it, participantData.changing.value) }
        signOutPhase = { phase }
    }

    private data class RequeueCall(val work: Set<String>, val duringChange: Boolean)

    private var cancelledWork: Set<String> = emptySet()
    private val requeued = mutableListOf<RequeueCall>()
    private var phase = SignOutPhase.NONE

    private val participantData = ParticipantDataGate()

    @Test
    fun `logout offers the choice, and delete asks to confirm`() {
        val vm = viewModel()

        vm.onLogoutClicked()
        assertEquals(SignOutDialog.CHOICE, vm.state.value.dialog)

        vm.onDeleteDataChosen()
        // Closing the first dialog after the tap does not clear the one that replaced it.
        vm.onDialogDismissed(SignOutDialog.CHOICE)
        assertEquals(SignOutDialog.CONFIRM_DELETE, vm.state.value.dialog)

        vm.onDialogDismissed(SignOutDialog.CONFIRM_DELETE)
        assertNull(vm.state.value.dialog)
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
    }

    @Test
    fun `keeping the data signs out, records whose data it is, and goes to login`() = runTest {
        val user = UserEntity(email = "a@b.com")
        coEvery { userRepository.getUser() } returns user
        val vm = viewModel()

        vm.effects.test {
            vm.onLogoutClicked()
            vm.onKeepDataChosen()
            assertTrue(vm.state.value.signingOut)
            assertNull(vm.state.value.dialog)

            advanceTimeBy(1_000)
            expectNoEvents()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = false), awaitItem())
        }
        coVerify(exactly = 1) { accountRepository.signOutOfCloud() }
        // Recording stops first; the account is signed out only after the data step.
        assertEquals(listOf("clearRecording", "stopRecording", "cancelWaitingExport", "loggedIn=false"), steps)
        coVerify(exactly = 1) { accountRepository.prepareSignOutKeepingData(user) }
        coVerify(exactly = 1) { logRepository.saveLog("MANUAL_LOGOUT_DATA_RETAINED", "") }
        coVerify(exactly = 0) { accountRepository.clearPhone() }
    }

    @Test
    fun `deleting the data clears the phone after signing out and goes to the start screen`() = runTest {
        val vm = viewModel()

        vm.effects.test {
            vm.onLogoutClicked()
            vm.onDeleteDataChosen()
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
        // Fail closed: the data goes before the sign-out.
        coVerifyOrder {
            accountRepository.clearPhone()
            accountRepository.signOutOfCloud()
            accountRepository.removeSignedOutUserOrMarkPending()
        }
        coVerify(exactly = 0) { accountRepository.prepareSignOutKeepingData(any()) }
    }

    @Test
    fun `a failed cloud sign-out keeps the participant and the user row, with Retry`() = runTest {
        coEvery { accountRepository.signOutOfCloud() } returns false
        val vm = viewModel()

        vm.effects.test {
            vm.onLogoutClicked()
            vm.onDeleteDataChosen()
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            expectNoEvents()
        }
        coVerify(exactly = 0) { accountRepository.removeSignedOutUserOrMarkPending() }
        assertEquals(true, vm.state.value.failedSignOutDeletingData)
        assertTrue("the account change has ended", participantData.beginChange())
    }

    @Test
    fun `a user row that cannot be removed after the cloud sign-out still signs out`() = runTest {
        coEvery { accountRepository.removeSignedOutUserOrMarkPending() } returns false
        val vm = viewModel()

        vm.effects.test {
            vm.onLogoutClicked()
            vm.onDeleteDataChosen()
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
        assertNull(vm.state.value.failedSignOutDeletingData)
    }

    @Test
    fun `a cleanup that runs out of time after the cloud sign-out still signs out`() = runTest {
        coEvery { accountRepository.removeSignedOutUserOrMarkPending() } coAnswers {
            kotlinx.coroutines.awaitCancellation()
        }
        val vm = viewModel()

        vm.effects.test {
            vm.onLogoutClicked()
            vm.onDeleteDataChosen()
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
        // Not reported as still signed in: the cleanup is left for the next start.
        assertNull(vm.state.value.failedSignOutDeletingData)
        verify { logRepository.saveLogInBackground("SIGN_OUT_CLEANUP_DEFERRED", "SignOutTimeout") }
    }

    @Test
    fun `an error after the cloud sign-out ends signed out, not in a crash`() = runTest {
        coEvery { accountRepository.signOutOfCloud() } coAnswers {
            phase = SignOutPhase.CLEANUP_PENDING
            true
        }
        coEvery { logRepository.saveLog(any(), any()) } throws IllegalStateException("db")
        val vm = viewModel()

        vm.effects.test {
            vm.onKeepDataChosen()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = false), awaitItem())
        }
        verify { logRepository.saveLogInBackground("SIGN_OUT_CLEANUP_DEFERRED", "IllegalStateException") }
        assertFalse(participantData.changing.value)
    }

    @Test
    fun `an error before the cloud sign-out fails closed, not in a crash`() = runTest {
        val vm = viewModel().apply { clearRecordingState = { throw IllegalStateException("prefs") } }

        vm.onKeepDataChosen()
        advanceUntilIdle()

        assertEquals(false, vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
        verify { logRepository.saveLogInBackground("SIGN_OUT_DATA_STEP_FAILED", "IllegalStateException") }
        assertFalse(participantData.changing.value)
    }

    @Test
    fun `a cloud answer that does not come in time is shown as signed out, for the chooser to settle`() = runTest {
        coEvery { accountRepository.signOutOfCloud() } coAnswers {
            phase = SignOutPhase.SIGNING_OUT
            kotlinx.coroutines.awaitCancellation()
        }
        val vm = viewModel()

        vm.effects.test {
            vm.onKeepDataChosen()
            advanceUntilIdle()
            val effect = awaitItem() as SettingsEffect.SignedOut
            assertEquals(SettingsEffect.SignedOut(deletedData = false, confirmed = false), effect)
            // Not confirmed: through the chooser, which settles the phase, not straight to login.
            assertEquals(SignedOutDestination.CHOOSER, effect.destination)
        }
        assertNull(vm.state.value.failedSignOutDeletingData)
        verify { logRepository.saveLogInBackground("SIGN_OUT_CLEANUP_DEFERRED", "SignOutTimeout") }
    }

    @Test
    fun `uploads a failed sign-out cancelled are asked for again once the change has ended`() = runTest {
        cancelledWork = setOf("upload")
        participantData.tryEnter()
        val vm = viewModel()

        vm.onDeleteConfirmed()
        advanceTimeBy(ParticipantDataGate.WRITER_WAIT_MS + 1)
        runCurrent()

        assertEquals(true, vm.state.value.failedSignOutDeletingData)
        assertEquals(listOf(RequeueCall(setOf("upload"), duringChange = false)), requeued)
    }

    @Test
    fun `a sign-out that signs out does not ask for the cancelled uploads again`() = runTest {
        cancelledWork = setOf("upload")
        val vm = viewModel()

        vm.onKeepDataChosen()
        advanceUntilIdle()

        assertTrue(requeued.isEmpty())
    }

    @Test
    fun `only a confirmed sign-out that kept the data goes straight to login`() {
        assertEquals(
            SignedOutDestination.LOGIN,
            SettingsEffect.SignedOut(deletedData = false, confirmed = true).destination
        )
        assertEquals(
            SignedOutDestination.CHOOSER,
            SettingsEffect.SignedOut(deletedData = false, confirmed = false).destination
        )
        assertEquals(
            SignedOutDestination.CHOOSER,
            SettingsEffect.SignedOut(deletedData = true, confirmed = true).destination
        )
        assertEquals(
            SignedOutDestination.CHOOSER,
            SettingsEffect.SignedOut(deletedData = true, confirmed = false).destination
        )
    }

    @Test
    fun `an error after a confirmed cloud sign-out still counts as confirmed`() = runTest {
        coEvery { accountRepository.signOutOfCloud() } coAnswers {
            phase = SignOutPhase.CLEANUP_PENDING
            true
        }
        coEvery { logRepository.saveLog(any(), any()) } throws IllegalStateException("db")
        val vm = viewModel()

        vm.effects.test {
            vm.onKeepDataChosen()
            advanceUntilIdle()
            assertEquals(SignedOutDestination.LOGIN, (awaitItem() as SettingsEffect.SignedOut).destination)
        }
    }

    @Test
    fun `a second tap while signing out does nothing`() = runTest {
        val vm = viewModel()

        vm.onKeepDataChosen()
        vm.onDeleteConfirmed()
        vm.onLogoutClicked()
        advanceUntilIdle()

        coVerify(exactly = 1) { accountRepository.signOutOfCloud() }
        coVerify(exactly = 0) { accountRepository.clearPhone() }
        assertNull(vm.state.value.dialog)
    }

    @Test
    fun `a failure deleting the data keeps the participant signed in, with Retry`() = runTest {
        coEvery { accountRepository.clearPhone() } throws IllegalStateException("screenshot delete failed")
        val vm = viewModel()

        vm.effects.test {
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            expectNoEvents()
        }
        assertEquals(true, vm.state.value.failedSignOutDeletingData)
        assertFalse(vm.state.value.signingOut)
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
        assertFalse("still marked logged in", "loggedIn=false" in steps)
        // The exception type only, no message.
        verify { logRepository.saveLogInBackground("SIGN_OUT_DATA_STEP_FAILED", "IllegalStateException") }
    }

    @Test
    fun `a failure recording whose data it is keeps the participant signed in`() = runTest {
        coEvery { accountRepository.prepareSignOutKeepingData(any()) } throws
            IllegalStateException("user delete failed")
        val vm = viewModel()

        vm.effects.test {
            vm.onKeepDataChosen()
            advanceUntilIdle()
            expectNoEvents()
        }
        assertEquals(false, vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
    }

    @Test
    fun `Retry runs the same sign-out again, and it can then finish`() = runTest {
        coEvery { accountRepository.clearPhone() } throws IllegalStateException("disk") andThen Unit
        val vm = viewModel()

        vm.effects.test {
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            vm.onRetrySignOut()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
        assertNull(vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 1) { accountRepository.signOutOfCloud() }
    }

    @Test
    fun `a failed lookup of the signed-in participant fails the sign-out closed`() = runTest {
        coEvery { userRepository.getUser() } throws IllegalStateException("db")
        val vm = viewModel()

        vm.onKeepDataChosen()
        advanceUntilIdle()

        assertEquals(false, vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 0) { accountRepository.prepareSignOutKeepingData(any()) }
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
    }

    @Test
    fun `no user row is accepted only when the data's owner is already recorded`() = runTest {
        coEvery { userRepository.userExists() } returns false
        every { accountRepository.hasPendingReauthUser() } returns false
        val vm = viewModel()

        vm.onKeepDataChosen()
        advanceUntilIdle()
        assertEquals(false, vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 0) { accountRepository.prepareSignOutKeepingData(any()) }

        // A retry after a step that deleted the row, with the owner recorded: it goes ahead.
        every { accountRepository.hasPendingReauthUser() } returns true
        vm.effects.test {
            vm.onRetrySignOut()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = false), awaitItem())
        }
        coVerify(exactly = 1) { accountRepository.prepareSignOutKeepingData(null) }
    }

    @Test
    fun `two failures in a row are distinct states, so each shows its error`() = runTest {
        coEvery { accountRepository.clearPhone() } throws IllegalStateException("disk")
        val vm = viewModel()
        val states = mutableListOf<SettingsUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect { states += it } }

        vm.onDeleteConfirmed()
        advanceUntilIdle()
        vm.onRetrySignOut()
        advanceUntilIdle()

        val failures = states.filter { it.failedSignOutDeletingData != null }.map { it.signOutFailures }
        assertEquals(listOf(1, 2), failures)
    }

    @Test
    fun `the data step waits until the recording service has stopped`() = runTest {
        captureState.onCaptureServiceCreated()
        val vm = viewModel()

        vm.effects.test {
            vm.onDeleteConfirmed()
            advanceTimeBy(5_000)
            coVerify(exactly = 0) { accountRepository.clearPhone() }

            captureState.onCaptureServiceDestroyed()
            advanceUntilIdle()
            coVerify(exactly = 1) { accountRepository.clearPhone() }
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
    }

    @Test
    fun `OCR still writing after the service is gone delays the data step`() = runTest {
        captureState.onCaptureServiceCreated()
        captureState.beginCaptureWrite() // OCR
        captureState.onCaptureServiceDestroyed()
        val vm = viewModel()

        vm.onDeleteConfirmed()
        advanceTimeBy(5_000)
        coVerify(exactly = 0) { accountRepository.clearPhone() }

        captureState.endCaptureWrite()
        advanceUntilIdle()
        coVerify(exactly = 1) { accountRepository.clearPhone() }
    }

    @Test
    fun `a Stop joined to an earlier one completes without a timeout`() = runTest {
        // Two Stops, one service: idle comes once, when it is gone, whichever Stop saved.
        captureState.onCaptureServiceCreated()
        captureState.beginCaptureWrite() // the first Stop's save
        val vm = viewModel()

        vm.onKeepDataChosen()
        captureState.endCaptureWrite()
        captureState.onCaptureServiceDestroyed()
        advanceUntilIdle()

        assertNull(vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 1) { accountRepository.prepareSignOutKeepingData(any()) }
    }

    @Test
    fun `a writer of participant data still running delays the data step until it ends`() = runTest {
        participantData.tryEnter() // a zip or upload worker, or an accessibility insert
        val vm = viewModel()

        vm.onDeleteConfirmed()
        advanceTimeBy(5_000)
        coVerify(exactly = 0) { accountRepository.clearPhone() }
        // Meanwhile no writer starts and running ones stop at their next check.
        assertTrue(participantData.changing.value)
        assertFalse(participantData.tryEnter())

        participantData.exit()
        advanceUntilIdle()
        coVerify(exactly = 1) { accountRepository.clearPhone() }
        assertFalse(participantData.changing.value)
    }

    @Test
    fun `a writer that does not finish in time fails the sign-out closed`() = runTest {
        participantData.tryEnter()
        val vm = viewModel()

        vm.onDeleteConfirmed()
        advanceTimeBy(ParticipantDataGate.WRITER_WAIT_MS + 1)
        runCurrent()

        assertEquals(true, vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 0) { accountRepository.clearPhone() }
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
        verify { logRepository.saveLogInBackground("SIGN_OUT_DATA_STEP_FAILED", "WriterTimeout") }
        // Writers can run again; Retry starts a new account change.
        assertFalse(participantData.changing.value)
    }

    @Test
    fun `a forced sign-out in progress makes the manual one fail closed, without touching data`() = runTest {
        participantData.beginChange() // the forced sign-out after repeated credential failures
        val vm = viewModel()

        vm.onDeleteConfirmed()
        advanceUntilIdle()

        assertEquals(true, vm.state.value.failedSignOutDeletingData)
        assertTrue(steps.isEmpty())
        coVerify(exactly = 0) { accountRepository.clearPhone() }
        verify { logRepository.saveLogInBackground("SIGN_OUT_DATA_STEP_FAILED", "AccountChangeInProgress") }
        // The forced sign-out still holds the gate.
        assertTrue(participantData.changing.value)
    }

    @Test
    fun `a recording that does not stop in time fails the sign-out closed, with no cleanup`() = runTest {
        captureState.onCaptureServiceCreated()
        val vm = viewModel()

        vm.onKeepDataChosen()
        advanceTimeBy(SettingsViewModel.STOP_WAIT_MS + 1)
        runCurrent()

        assertEquals(false, vm.state.value.failedSignOutDeletingData)
        coVerify(exactly = 0) { accountRepository.prepareSignOutKeepingData(any()) }
        coVerify(exactly = 0) { accountRepository.signOutOfCloud() }
        verify { logRepository.saveLogInBackground("SIGN_OUT_DATA_STEP_FAILED", "StopTimeout") }
    }

    @Test
    fun `the error shows again on a recreated view, and once per failure on the same view`() {
        val failed = SettingsUiState(failedSignOutDeletingData = true, signOutFailures = 1)

        // Shown on this view: not again for the same failure.
        assertFalse(shouldShowSignOutError(failed, dialogShowing = true, shownFailure = 1))
        // A new view (no dialog, even though this failure was shown on the old one): shown again.
        assertTrue(shouldShowSignOutError(failed, dialogShowing = false, shownFailure = 1))
        // A new failure replaces the dialog.
        assertTrue(shouldShowSignOutError(failed.copy(signOutFailures = 2), dialogShowing = true, shownFailure = 1))
        // No failure: nothing.
        assertFalse(shouldShowSignOutError(SettingsUiState(), dialogShowing = false, shownFailure = 0))
    }

    @Test
    fun `sign-out waits for a registration's setup held before its credential write`() = runTest {
        val release = CompletableDeferred<Unit>()
        registrationSetup.launch(backgroundScope) {
            release.await()
            steps += "setupSavedCredentials"
        }
        val vm = viewModel()

        vm.effects.test {
            vm.onDeleteConfirmed()
            advanceTimeBy(5_000)
            coVerify(exactly = 0) { accountRepository.clearPhone() }
            coVerify(exactly = 0) { accountRepository.signOutOfCloud() }

            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
        // The setup's write came first; the sign-out, after it, is the last word.
        assertEquals("setupSavedCredentials", steps.first())
        coVerify(exactly = 1) { accountRepository.clearPhone() }
    }

    @Test
    fun `closing the error leaves the participant signed in and the screen usable`() = runTest {
        coEvery { accountRepository.prepareSignOutKeepingData(any()) } throws IllegalStateException("db")
        val vm = viewModel()
        vm.onKeepDataChosen()
        advanceUntilIdle()

        vm.onSignOutErrorDismissed()
        vm.onLogoutClicked()

        assertNull(vm.state.value.failedSignOutDeletingData)
        assertEquals(SignOutDialog.CHOICE, vm.state.value.dialog)
    }

    @Test
    fun `changed settings reach the capture service`() {
        val vm = viewModel()

        vm.onUploadOverWifiOnlyChanged(false)
        vm.onUploadWhileChargingOnlyChanged(true)

        assertEquals(false, captureState.settings.value.uploadOverWifi)
        assertEquals(true, captureState.settings.value.uploadOverPower)
    }
}
