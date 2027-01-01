package com.screenlake.ui.register

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.UserRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RegisterOrLoginViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val userRepository = mockk<UserRepository>()
    private val setup = RegistrationSetup()
    private val accountRepository = mockk<AccountRepository> {
        coEvery { resolveSignOutPhase() } returns true
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { userRepository.userExists() } returns false
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.viewModel(recovery: Boolean = false) = RegisterOrLoginViewModel(
        ApplicationProvider.getApplicationContext(),
        userRepository,
        setup,
        accountRepository
    ).also {
        it.recoveryPending = { recovery }
    }

    @Test
    fun `nothing shows while a registration's setup runs, then the choices do`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        // On the test scheduler, so the order is deterministic.
        setup.launch(backgroundScope) { release.await() }
        val vm = viewModel()

        vm.onShown()
        runCurrent()
        assertEquals(ChooserState.WAITING_FOR_SETUP, vm.state.value.state)

        release.complete(Unit)
        runCurrent()
        assertEquals(ChooserState.SHOW_CHOICES, vm.state.value.state)
    }

    @Test
    fun `a decision made while the screen is stopped stays until it is acted on`() = runTest(dispatcher) {
        coEvery { userRepository.userExists() } returns true
        val vm = viewModel()

        vm.onShown()
        runCurrent()
        // No collector (the screen is stopped): the route is still there when it starts.
        assertEquals(ChooserState.TO_RECORDING, vm.state.value.state)

        vm.onRouted()
        assertEquals(ChooserState.ROUTED, vm.state.value.state)
    }

    @Test
    fun `upload recovery sends the participant to sign in`() = runTest(dispatcher) {
        val vm = viewModel(recovery = true)
        vm.onShown()
        runCurrent()
        assertEquals(ChooserState.TO_LOGIN, vm.state.value.state)
    }

    @Test
    fun `an unfinished sign-out shows Retry instead of the choices or recording, until it is settled`() =
        runTest(dispatcher) {
            coEvery { userRepository.userExists() } returns true
            coEvery { accountRepository.resolveSignOutPhase() } returns false andThen true
            val vm = viewModel()
            vm.onShown()
            runCurrent()
            // The signed-out participant's user row is still there, but routes nowhere.
            assertEquals(ChooserState.CLEANUP_FAILED, vm.state.value.state)

            vm.onRetryCleanup()
            runCurrent()
            coVerify(exactly = 2) { accountRepository.resolveSignOutPhase() }
            assertEquals(ChooserState.TO_RECORDING, vm.state.value.state)
        }

    @Test
    fun `a repeated cleanup failure is a new state, so it is never conflated away`() = runTest(dispatcher) {
        coEvery { accountRepository.resolveSignOutPhase() } returns false
        val vm = viewModel()
        vm.onShown()
        runCurrent()
        val first = vm.state.value
        assertEquals(ChooserUi(ChooserState.CLEANUP_FAILED, cleanupFailures = 1), first)

        vm.onRetryCleanup()
        runCurrent()
        assertEquals(ChooserUi(ChooserState.CLEANUP_FAILED, cleanupFailures = 2), vm.state.value)
        assertNotEquals(first, vm.state.value)
    }

    @Test
    fun `a new view decides once, and again after routing away and back`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onShown()
        runCurrent()
        assertEquals(ChooserState.SHOW_CHOICES, vm.state.value.state)

        // A rotation: the shown choices stay.
        vm.onShown()
        assertEquals(ChooserState.SHOW_CHOICES, vm.state.value.state)

        coEvery { userRepository.userExists() } returns true
        vm.onShown()
        runCurrent()
        assertEquals(ChooserState.SHOW_CHOICES, vm.state.value.state)

        // Routed away and back: decided again.
        vm.onRouted()
        vm.onShown()
        runCurrent()
        assertEquals(ChooserState.TO_RECORDING, vm.state.value.state)
    }

    @Test
    fun `after choosing login or register, coming back decides again`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onShown()
        runCurrent()
        assertEquals(ChooserState.SHOW_CHOICES, vm.state.value.state)

        // The participant taps Login and signs in; Back returns to the chooser.
        vm.onRouted()
        coEvery { userRepository.userExists() } returns true
        vm.onShown()
        runCurrent()

        assertEquals(ChooserState.TO_RECORDING, vm.state.value.state)
    }
}
