package com.screenlake.ui.record

import android.app.Application
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.RunState
import com.screenlake.data.repository.UserRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun viewModel() = RecordViewModel(captureState, userRepository, UnconfinedTestDispatcher())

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
}
