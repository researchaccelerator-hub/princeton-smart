package com.screenlake.ui.record

import android.app.Application
import app.cash.turbine.test
import com.screenlake.R
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.data.repository.RunState
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.constants.ConstantSettings.RECORD_TRIGGERED
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.utilities.PermissionChecks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RecordViewModelTest {

    private val captureState = CaptureStateRepository()
    private val userRepository = mockk<UserRepository>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // A real repository over a mocked DAO: mocking the final repository class is unreliable
    // across the Robolectric suite.
    private val restrictedAppDao = mockk<RestrictedAppDao>(relaxed = true) {
        every { getAllRestrictedAppsFlow() } returns kotlinx.coroutines.flow.flowOf(emptyList())
        every { getAllRestrictedApps() } returns emptyList()
    }
    private val restrictedApps = RestrictedAppRepository(
        androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        restrictedAppDao,
        captureState,
        UnconfinedTestDispatcher()
    )
    private val permissions = object : PermissionChecks {
        var usageAccess = true
        var accessibility = true
        override fun hasUsageAccess() = usageAccess
        override fun isIgnoringBatteryOptimizations() = true
        override fun isAccessibilityServiceEnabled() = accessibility
    }
    private val commands = mockk<RecordingCommands>(relaxed = true)
    private val logRepository = mockk<LogRepository>(relaxed = true)

    private fun viewModel() = RecordViewModel(
        captureState,
        userRepository,
        restrictedApps,
        permissions,
        commands,
        logRepository,
        UnconfinedTestDispatcher(),
        UnconfinedTestDispatcher()
    ).apply { screenshotsEnabled = { true } }

    private fun userWithCode(code: String?) = UserEntity(email = "a@b.com").apply { emailHash = code }

    @Test
    fun `nothing about the run shows until the service has said`() {
        val state = viewModel().state.value

        assertNull(state.isRunning)
        assertNull(state.isPaused)
        assertNull(state.status)
        assertEquals(ConfirmationCode.Loading, state.confirmationCode)
    }

    @Test
    fun `the status line follows the whole run state`() {
        assertEquals(
            RecordStatus.NOT_RECORDING,
            RecordViewModel.statusFor(RunState(isRunning = false, isPaused = true))
        )
        assertEquals(RecordStatus.RECORDING, RecordViewModel.statusFor(RunState(isRunning = true, isPaused = false)))
        assertEquals(RecordStatus.RECORDING, RecordViewModel.statusFor(RunState(isRunning = true)))
        assertEquals(RecordStatus.PAUSED, RecordViewModel.statusFor(RunState(isRunning = true, isPaused = true)))
    }

    @Test
    fun `a resume replaces the pause countdown with recording`() {
        val vm = viewModel()
        captureState.setRunning(true)
        captureState.setPaused(true)
        captureState.setPausedTimer("4:59")
        assertEquals(RecordStatus.PAUSED, vm.state.value.status)
        assertEquals("4:59", vm.state.value.pausedTimer)

        captureState.setPaused(false)

        assertEquals(RecordStatus.RECORDING, vm.state.value.status)
    }

    @Test
    fun `the upload counters show as reported`() {
        val vm = viewModel()

        captureState.setUploadCounts(uploadedTotal = 12, lastBatch = 3)
        captureState.setNotUploaded(5)

        val upload = vm.state.value.upload
        assertEquals(12, upload.uploadedTotal)
        assertEquals(3, upload.lastBatchUploaded)
        assertEquals(5, upload.notUploaded)
        assertNull(upload.capturedThisRun)
    }

    @Test
    fun `the confirmation code is read on request`() = runTest {
        coEvery { userRepository.userExists() } returns true
        coEvery { userRepository.getUser() } returns UserEntity(email = "a@b.com").apply { emailHash = "1234" }
        val vm = viewModel()

        vm.refreshConfirmationCode()

        assertEquals(ConfirmationCode.Shown("1234"), vm.state.value.confirmationCode)
    }

    @Test
    fun `no user, a blank code or a failed read show the code as not set`() = runTest {
        val vm = viewModel()

        coEvery { userRepository.userExists() } returns false
        vm.refreshConfirmationCode()
        assertEquals(ConfirmationCode.NotSet, vm.state.value.confirmationCode)

        coEvery { userRepository.userExists() } returns true
        coEvery { userRepository.getUser() } returns UserEntity(email = "a@b.com").apply { emailHash = " " }
        vm.refreshConfirmationCode()
        assertEquals(ConfirmationCode.NotSet, vm.state.value.confirmationCode)

        coEvery { userRepository.getUser() } throws IllegalStateException("db")
        vm.refreshConfirmationCode()
        assertEquals(ConfirmationCode.NotSet, vm.state.value.confirmationCode)
    }

    @Test
    fun `the saved restricted apps go to the capture filter`() {
        every { restrictedAppDao.getAllRestrictedApps() } returns listOf(
            RestrictedAppPersistentEntity("Bank", "com.bank", true),
            RestrictedAppPersistentEntity("Notes", "com.notes", false)
        )

        viewModel()

        assertEquals(setOf("Bank"), captureState.userRestrictedAppNames)
    }

    @Test
    fun `holding record without an invite code asks for one and starts nothing`() = runTest {
        coEvery { userRepository.getUser() } returns userWithCode(null)
        val vm = viewModel()

        vm.effects.test {
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.AskForInviteCode, awaitItem())
        }
        verify(exactly = 0) { commands.startAccessibilityOnly() }
    }

    @Test
    fun `holding record without usage access explains it and asks for no consent`() = runTest {
        coEvery { userRepository.getUser() } returns userWithCode("1234")
        permissions.usageAccess = false
        val vm = viewModel()

        vm.effects.test {
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.AskForUsageAccess, awaitItem())
            expectNoEvents()
        }
    }

    @Test
    fun `holding record asks for screen sharing, and the gate lets one dialog open`() = runTest {
        coEvery { userRepository.getUser() } returns userWithCode("1234")
        val vm = viewModel()

        vm.effects.test {
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.AskForScreenCapture, awaitItem())
        }
        // The screen takes the gate right before it opens the dialog; a second one cannot.
        assertTrue(vm.claimScreenCaptureGate())
        assertFalse(vm.claimScreenCaptureGate())
        vm.onScreenCaptureUnavailable()
        assertTrue(vm.claimScreenCaptureGate())
    }

    @Test
    fun `repeated holds during slow lookups ask for consent once`() = runTest {
        val lookup = CompletableDeferred<UserEntity>()
        coEvery { userRepository.getUser() } coAnswers { lookup.await() }
        val vm = viewModel()

        // Two holds while the screen is not collecting (stopped), both waiting on the lookup.
        vm.onRecordHeld(showingStop = false)
        vm.onRecordHeld(showingStop = false)
        lookup.complete(userWithCode("1234"))

        vm.effects.test {
            assertEquals(RecordEffect.AskForScreenCapture, awaitItem())
            expectNoEvents()
        }
        coVerify(exactly = 1) { userRepository.getUser() }
    }

    @Test
    fun `after a denial the next hold asks again, and a failed check ends the hold`() = runTest {
        coEvery { userRepository.getUser() } returns userWithCode("1234")
        val vm = viewModel()

        vm.effects.test {
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.AskForScreenCapture, awaitItem())
            assertTrue(vm.claimScreenCaptureGate())
            vm.onScreenCaptureDenied()
            awaitItem() // "permission denied"

            permissions.usageAccess = false
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.AskForUsageAccess, awaitItem())

            permissions.usageAccess = true
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.AskForScreenCapture, awaitItem())
        }
    }

    @Test
    fun `leaving the screen during the user lookup leaves the consent gate free`() = runTest {
        val lookup = CompletableDeferred<UserEntity>()
        coEvery { userRepository.getUser() } coAnswers { lookup.await() }
        val vm = viewModel()

        vm.onRecordHeld(showingStop = false)
        // The participant has left; the lookup answers with no screen collecting.
        lookup.complete(userWithCode("1234"))

        assertTrue("MainActivity or a later record screen can still ask", captureState.tryStartProjectionPrompt())
    }

    @Test
    fun `an accessibility-only study starts without screen sharing`() = runTest {
        coEvery { userRepository.getUser() } returns userWithCode("1234")
        val vm = viewModel().apply { screenshotsEnabled = { false } }

        vm.effects.test {
            vm.onRecordHeld(showingStop = false)
            assertEquals(RecordEffect.Message(R.string.accessibility_only_service_started), awaitItem())
        }
        verify { commands.startAccessibilityOnly() }
    }

    @Test
    fun `holding record while the service already runs stops it`() = runTest {
        coEvery { userRepository.getUser() } returns userWithCode("1234")
        captureState.setRunning(true)
        val vm = viewModel()

        vm.onRecordHeld(showingStop = false)

        verify { commands.stop(false) }
        coVerify { logRepository.saveLog(RECORD_TRIGGERED, "false") }
    }

    @Test
    fun `allowed consent starts capture, and denied releases the gate and keeps the dialog from reopening`() {
        val vm = viewModel()
        val data = android.content.Intent()

        vm.onScreenCaptureAllowed(-1, data, restartProjection = true)
        verify { commands.startCapture(-1, data, true) }
        assertFalse(captureState.consumeProjectionPromptSuppression())

        assertTrue(captureState.tryStartProjectionPrompt())
        vm.onScreenCaptureDenied()
        assertTrue("the gate is free again", captureState.tryStartProjectionPrompt())
        assertTrue(captureState.consumeProjectionPromptSuppression())
        coVerify { logRepository.saveLog("SCREEN_CAPTURE_DENIED", any()) }
    }

    @Test
    fun `pause needs a recording, resumes when held while paused, and otherwise asks how long`() = runTest {
        val vm = viewModel()

        vm.effects.test {
            vm.onPauseHeld(showingCancel = false)
            assertEquals(RecordEffect.Message(R.string.record_must_be_recording_to_pause), awaitItem())

            captureState.setRunning(true)
            vm.onPauseHeld(showingCancel = false)
            assertEquals(RecordEffect.ChoosePauseLength, awaitItem())
            vm.onPauseLengthChosen(4)
            vm.onPauseConfirmed()

            vm.onPauseHeld(showingCancel = true)
            assertEquals(RecordEffect.Resumed, awaitItem())
        }
        verify { commands.pause() }
        verify { commands.resume() }
    }

    @Test
    fun `an invite code is checked, then saved to the participant and shown`() = runTest {
        val user = userWithCode(null)
        coEvery { userRepository.getUser() } returns user
        coEvery { userRepository.insertUser(any()) } returns Unit
        coEvery { userRepository.userExists() } returns true
        val vm = viewModel()

        vm.effects.test {
            vm.onInviteCodeEntered("")
            assertEquals(RecordEffect.Message(R.string.record_enter_valid_invite_code_toast), awaitItem())
            vm.onInviteCodeEntered("x")
            assertEquals(R.string.invalid_invite_code_toast, (awaitItem() as RecordEffect.Message).text)
            coVerify(exactly = 0) { userRepository.insertUser(any()) }

            val valid = "1".repeat(ResearchConfig.INVITE_CODE_LENGTH)
            vm.onInviteCodeEntered(valid)
            assertEquals(RecordEffect.Message(R.string.record_invite_code_toast, valid), awaitItem())
            coVerify { userRepository.insertUser(match { it.emailHash == valid }) }
            assertEquals(ConfirmationCode.Shown(valid), vm.state.value.confirmationCode)
        }
    }

    @Test
    fun `upload asks the recording service for OCR`() {
        viewModel().onUploadClicked()
        // Posted, as the LiveData was: delivered on the main looper.
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(true, captureState.isOcrRequested)
    }
}
