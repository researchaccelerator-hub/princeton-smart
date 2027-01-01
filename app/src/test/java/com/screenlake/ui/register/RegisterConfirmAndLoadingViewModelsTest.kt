package com.screenlake.ui.register

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModelStore
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.R
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.authentication.SignInResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

/** The last two registration screens' logic: the emailed code, then account setup. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RegisterConfirmAndLoadingViewModelsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authRepository = mockk<AuthRepository>()
    private val amplifyRepository = mockk<AmplifyRepository>(relaxed = true)
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val accountRepository = mockk<AccountRepository>(relaxed = true)
    private val credentialStore = mockk<CredentialStore>(relaxed = true)
    private val registrationSetup = RegistrationSetup()
    private var heldEmail = "new@b.com"

    /** The app's scope; it outlives the loading screen's ViewModel. */
    private var appScope: CoroutineScope? = null

    @Before
    fun setUp() {
        // Main shares runTest's scheduler, so the screens' delays run in virtual time.
        Dispatchers.setMain(StandardTestDispatcher())
        every { amplifyRepository.email } answers { heldEmail }
        coEvery { authRepository.signIn(any(), any()) } returns SignInResult.Done("done")
        every { amplifyRepository.email = any() } answers { heldEmail = firstArg() }
        every { amplifyRepository.code } returns "123456"
        every { amplifyRepository.password } returns "Abcdef1!"
        coEvery { userRepository.userExists() } returns false
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun confirmViewModel() = RegisterConfirmEmailViewModel(context, authRepository, amplifyRepository)

    private fun TestScope.loadingViewModel(): RegisterLoadingViewModel {
        if (appScope == null) appScope = backgroundScope
        return newLoadingViewModel(appScope!!)
    }

    private fun newLoadingViewModel(appScope: CoroutineScope) = RegisterLoadingViewModel(
        context,
        amplifyRepository,
        userRepository,
        accountRepository,
        credentialStore,
        authRepository,
        appScope,
        registrationSetup
    ).apply { deviceUser = { email, code -> UserEntity(email = email, emailHash = code) } }

    // Confirm email

    @Test
    fun `a blank code is shown as badly formatted and nothing is sent`() = runTest {
        val vm = confirmViewModel()

        vm.onConfirmClicked("  ")

        assertEquals(context.getString(R.string.confirmation_failed_badly_formatted_code), vm.state.value.codeError)
        coVerify(exactly = 0) { authRepository.confirmSignUp(any(), any()) }
        vm.onCodeChanged()
        assertNull(vm.state.value.codeError)
    }

    @Test
    fun `a good code confirms the account for the email it was sent to, then opens setup`() = runTest {
        val answer = CompletableDeferred<AuthResult>()
        coEvery { authRepository.confirmSignUp(any(), any()) } coAnswers { answer.await() }
        val vm = confirmViewModel()

        vm.effects.test {
            vm.onConfirmClicked(" 654321 ")
            runCurrent()
            assertEquals(R.string.confirming, vm.state.value.confirmLabel)
            vm.onConfirmClicked("654321") // ignored while confirming
            heldEmail = "changed@b.com" // another screen changes the shared email meanwhile
            answer.complete(AuthResult.Success)
            runCurrent()
            assertEquals(R.string.confirmed, vm.state.value.confirmLabel)

            assertEquals(RegisterConfirmEmailEffect.OpenLoading, awaitItem())
        }
        coVerify(exactly = 1) { authRepository.confirmSignUp("new@b.com", "654321") }
    }

    @Test
    fun `a rejected code shows a readable error and lets the participant try again`() = runTest {
        coEvery { authRepository.confirmSignUp(any(), any()) } returns
            AuthResult.Failure(RuntimeException("CodeMismatchException"))
        val vm = confirmViewModel()

        vm.onConfirmClicked("000000")
        advanceUntilIdle()

        assertNotNull(vm.state.value.codeError)
        assertFalse(vm.state.value.confirmBusy)
    }

    @Test
    fun `a resent code says so for a few seconds, and taps meanwhile are ignored`() = runTest {
        coEvery { authRepository.resendSignUpCode(any()) } returns AuthResult.Success
        val vm = confirmViewModel()

        vm.onResendClicked()
        runCurrent()
        assertEquals(R.string.confirm_email_code_sent, vm.state.value.resendLabel)
        vm.onResendClicked()
        advanceTimeBy(3_001)

        assertEquals(R.string.confirm_email_resend_capitalized, vm.state.value.resendLabel)
        coVerify(exactly = 1) { authRepository.resendSignUpCode("new@b.com") }
    }

    // Setup

    @Test
    fun `setup saves the participant and credentials, signs in, and opens the info screen once`() = runTest {
        val vm = loadingViewModel()

        vm.effects.test {
            vm.start()
            vm.start() // a recreated screen does not set up twice
            advanceTimeBy(3_001)
            assertEquals(RegisterLoadingEffect.OpenInfo, awaitItem())

            // The timeout that follows does not open it again.
            advanceUntilIdle()
            expectNoEvents()
        }
        coVerify(exactly = 1) { accountRepository.reconcilePendingReauthUser(match { it.email == "new@b.com" }) }
        coVerify(exactly = 1) {
            userRepository.insertUser(match { it.email == "new@b.com" && it.emailHash == "123456" })
        }
        verify(exactly = 1) { credentialStore.storeCredentials("new@b.com", "Abcdef1!") }
        coVerify(exactly = 1) { authRepository.signIn("new@b.com", "Abcdef1!") }
        assertTrue(
            PreferenceManager.getDefaultSharedPreferences(
                context
            ).getBoolean(context.getString(R.string.limit_data_usage), false)
        )
    }

    @Test
    fun `an existing participant is not added again`() = runTest {
        coEvery { userRepository.userExists() } returns true
        val vm = loadingViewModel()

        vm.start()
        advanceUntilIdle()

        coVerify(exactly = 0) { userRepository.insertUser(any()) }
    }

    @Test
    fun `a setup that fails still moves on after the timeout instead of crashing`() = runTest {
        coEvery { userRepository.insertUser(any()) } throws IllegalStateException("database closed")
        val vm = loadingViewModel()

        vm.effects.test {
            vm.start()
            advanceTimeBy(9_000)
            expectNoEvents()
            advanceTimeBy(1_001)
            assertEquals(RegisterLoadingEffect.OpenInfo, awaitItem())
        }
    }

    @Test
    fun `setup finishes even after the timeout opened the info screen and the screen was closed`() = runTest {
        // An app scope that is not background work, so advanceUntilIdle runs it to the end.
        val app = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        appScope = app
        val insert = CompletableDeferred<Unit>()
        coEvery { userRepository.insertUser(any()) } coAnswers { insert.await() }
        val vm = loadingViewModel()
        val store = ViewModelStore().apply { put("loading", vm) }

        vm.start()
        advanceTimeBy(10_001)
        // The loading screen leaves the back stack: its ViewModel is cleared.
        store.clear()
        insert.complete(Unit)
        advanceUntilIdle()

        verify(exactly = 1) { credentialStore.storeCredentials("new@b.com", "Abcdef1!") }
        coVerify(exactly = 1) { authRepository.signIn("new@b.com", "Abcdef1!") }
        app.cancel()
    }

    @Test
    fun `a login after registration waits for setup's sign-in to finish`() = runTest {
        val signIn = CompletableDeferred<SignInResult>()
        coEvery { authRepository.signIn("new@b.com", any()) } coAnswers { signIn.await() }
        val vm = loadingViewModel()
        vm.start()
        advanceTimeBy(10_001)
        runCurrent()
        coVerify(exactly = 1) { authRepository.signIn("new@b.com", "Abcdef1!") }

        // The participant goes back and logs in while setup's sign-in is still running.
        val login = launch { registrationSetup.finishOrStop() }
        advanceTimeBy(5_000)
        assertFalse(login.isCompleted)

        signIn.complete(SignInResult.Done("done"))
        runCurrent()
        advanceUntilIdle()
        assertTrue(login.isCompleted)
    }

    @Test
    fun `a failed sign-in after registration logs the error types only`() = runTest {
        val logged = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority >= Log.WARN) logged += message
            }
        }
        Timber.plant(tree)
        try {
            val error = IllegalStateException("new@b.com rejected", ArithmeticException("new@b.com"))
            coEvery { authRepository.signIn(any(), any()) } returns SignInResult.Failure(error)
            val vm = loadingViewModel()

            vm.start()
            advanceTimeBy(2_000)
            runCurrent()

            assertEquals(
                listOf("Sign-in after registration failed: IllegalStateException (cause ArithmeticException)"),
                logged
            )
            assertFalse(logged.any { "new@b.com" in it })
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `a slow setup is overtaken by the timeout and opens the info screen only once`() = runTest {
        val insert = CompletableDeferred<Unit>()
        coEvery { userRepository.insertUser(any()) } coAnswers { insert.await() }
        val vm = loadingViewModel()

        vm.effects.test {
            vm.start()
            advanceTimeBy(10_001)
            assertEquals(RegisterLoadingEffect.OpenInfo, awaitItem())

            insert.complete(Unit)
            // Setup runs in the background scope: runCurrent resumes it (advanceUntilIdle alone
            // would not), so it reaches its own OpenInfo, which must not be sent again.
            runCurrent()
            advanceUntilIdle()
            expectNoEvents()
        }
    }
}
