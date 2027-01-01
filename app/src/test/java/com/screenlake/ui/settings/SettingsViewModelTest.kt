package com.screenlake.ui.settings

import android.app.Application
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.authentication.CloudAuthentication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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

    private val cloudAuthentication = mockk<CloudAuthentication>(relaxed = true)
    private val accountRepository = mockk<AccountRepository>(relaxed = true)
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val logRepository = mockk<LogRepository>(relaxed = true)
    private val captureState = CaptureStateRepository()
    private val isLoggedOut = MutableLiveData<Boolean>()
    private val steps = mutableListOf<String>()

    @Before
    fun setUp() {
        // Main shares runTest's scheduler, so the pause before leaving runs in virtual time.
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = SettingsViewModel(
        ApplicationProvider.getApplicationContext(),
        cloudAuthentication,
        accountRepository,
        userRepository,
        logRepository,
        captureState
    ).apply {
        isLoggedOut = { this@SettingsViewModelTest.isLoggedOut }
        markLoggedIn = { steps += "loggedIn=$it" }
        clearRecordingState = { steps += "clearRecording" }
        stopRecordingIfRunning = { steps += "stopRecording" }
    }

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
        verify(exactly = 0) { cloudAuthentication.signOut(any()) }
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
        verify(exactly = 1) { cloudAuthentication.signOut(isLoggedOut) }
        assertEquals(listOf("loggedIn=false", "clearRecording", "stopRecording"), steps)
        coVerify(exactly = 1) { accountRepository.signOutKeepingData(user) }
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
        coVerifyOrder {
            cloudAuthentication.signOut(isLoggedOut)
            accountRepository.clearPhone()
        }
        coVerify(exactly = 0) { accountRepository.signOutKeepingData(any()) }
    }

    @Test
    fun `a second tap while signing out does nothing`() = runTest {
        val vm = viewModel()

        vm.onKeepDataChosen()
        vm.onDeleteConfirmed()
        vm.onLogoutClicked()
        advanceUntilIdle()

        verify(exactly = 1) { cloudAuthentication.signOut(any()) }
        coVerify(exactly = 0) { accountRepository.clearPhone() }
        assertNull(vm.state.value.dialog)
    }

    @Test
    fun `a failure clearing the data still leaves the signed-in screens`() = runTest {
        coEvery { accountRepository.clearPhone() } throws IllegalStateException("disk")
        val vm = viewModel()

        vm.effects.test {
            vm.onDeleteConfirmed()
            advanceUntilIdle()
            assertEquals(SettingsEffect.SignedOut(deletedData = true), awaitItem())
        }
        verify { logRepository.saveLogInBackground("Exception", any()) }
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
