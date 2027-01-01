package com.screenlake.ui.login

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountEntry
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.authentication.SignInResult
import com.screenlake.ui.register.RegistrationSetup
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

/**
 * The login screen's logic. Robolectric for the app's global LiveData and the recovery flag's
 * preferences; everything else is a fake.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LoginViewModelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authRepository = mockk<AuthRepository>()
    private val credentialStore = mockk<CredentialStore>(relaxed = true)
    private val cloudAuthentication = mockk<CloudAuthentication>(relaxed = true)
    private val accountRepository = mockk<AccountRepository>(relaxed = true) {
        coEvery { enterAccount(any()) } coAnswers {
            firstArg<suspend () -> Unit>().invoke()
            AccountEntry.ENTERED
        }
    }
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val logRepository = mockk<LogRepository>(relaxed = true)
    private val amplifyRepository = mockk<AmplifyRepository>()
    private var heldEmail = ""
    private var heldPassword = ""
    private var connected = true
    private var uploadsStarted = 0
    private val reported = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        recoveryPrefs().edit().clear().commit()
        every { amplifyRepository.email } answers { heldEmail }
        every { amplifyRepository.email = any() } answers { heldEmail = firstArg() }
        every { amplifyRepository.password } answers { heldPassword }
        every { amplifyRepository.password = any() } answers { heldPassword = firstArg() }
        coEvery { userRepository.userExists() } returns false
        every { accountRepository.pendingReauthUserDiffersFrom(any()) } returns false
        MainActivity.isLoggedIn.value = false
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun recoveryPrefs() = context.getSharedPreferences("auth_recovery", Context.MODE_PRIVATE)

    private fun viewModel() = LoginViewModel(
        context,
        authRepository,
        credentialStore,
        cloudAuthentication,
        accountRepository,
        userRepository,
        amplifyRepository,
        logRepository,
        registrationSetup
    ).apply {
        isConnected = { connected }
        enqueueUpload = { uploadsStarted++ }
        recordException = { reported += it }
    }

    private fun signInReturns(result: SignInResult) {
        coEvery { authRepository.signIn(any(), any()) } returns result
    }

    private val registrationSetup = RegistrationSetup()

    @Test
    fun `no login while a sign-out is in progress`() = runTest {
        signInReturns(SignInResult.Done("done"))
        coEvery { accountRepository.enterAccount(any()) } returns AccountEntry.SIGN_OUT_IN_PROGRESS
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")
            assertEquals(LoginEffect.ShowMessage(R.string.sign_out_in_progress), awaitItem())
        }
        coVerify(exactly = 0) { authRepository.signIn(any(), any()) }
    }

    @Test
    fun `no login while the last sign-out is unfinished`() = runTest {
        signInReturns(SignInResult.Done("done"))
        coEvery { accountRepository.enterAccount(any()) } returns AccountEntry.SIGN_OUT_UNFINISHED
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")
            assertEquals(LoginEffect.ShowMessage(R.string.sign_out_cleanup_failed), awaitItem())
        }
        coVerify(exactly = 0) { authRepository.signIn(any(), any()) }
    }

    @Test
    fun `a login waits for a registration's setup still running before it signs in`() = runTest {
        signInReturns(SignInResult.Done("done"))
        val setupDone = CompletableDeferred<Unit>()
        val appScope = CoroutineScope(SupervisorJob())
        registrationSetup.launch(appScope) { setupDone.await() }
        val vm = viewModel()

        vm.onLoginClicked("a@b.com", "pw")
        coVerify(exactly = 0) { authRepository.signIn(any(), any()) }

        setupDone.complete(Unit)
        coVerify(timeout = 1_000, exactly = 1) { authRepository.signIn("a@b.com", "pw") }
        appScope.cancel()
    }

    @Test
    fun `an empty email or password is shown on its field and nothing is signed in`() = runTest {
        val vm = viewModel()

        vm.onLoginClicked("", "pw")
        assertEquals(R.string.email_cannot_be_empty, vm.state.value.emailError)

        vm.onLoginClicked("a@b.com", "")
        assertEquals(R.string.password_cannot_be_empty, vm.state.value.passwordError)

        vm.onInputChanged()
        assertNull(vm.state.value.emailError)
        assertNull(vm.state.value.passwordError)
        coVerify(exactly = 0) { authRepository.signIn(any(), any()) }
    }

    @Test
    fun `offline asks for a connection and does not sign in`() = runTest {
        connected = false
        val vm = viewModel()

        vm.onLoginClicked("a@b.com", "pw")

        assertEquals(LoginButton.CONNECT_TO_WIFI, vm.state.value.button)
        coVerify(exactly = 0) { authRepository.signIn(any(), any()) }
    }

    @Test
    fun `a new participant is saved with their credentials and sent home`() = runTest {
        signInReturns(SignInResult.Done("done"))
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")

            assertEquals(LoginEffect.MarkSignedIn, awaitItem())
            assertEquals(LoginEffect.OpenHome, awaitItem())
        }
        coVerify { accountRepository.reconcilePendingReauthUser(match { it.email == "a@b.com" }) }
        coVerify { userRepository.insertUser(match { it.email == "a@b.com" }) }
        verify { credentialStore.storeCredentials("a@b.com", "pw") }
        assertEquals(1, uploadsStarted)
        assertEquals(true, MainActivity.isLoggedIn.value)
        // Finished: the screen is idle, not left disabled.
        assertEquals(LoginButton.LOGIN, vm.state.value.button)
        assertTrue(vm.state.value.navigationEnabled)
        assertEquals("a@b.com", heldEmail)
    }

    @Test
    fun `a refused sign-in says so, lets the participant try again and saves nothing`() = runTest {
        signInReturns(SignInResult.Failure(RuntimeException("NotAuthorizedException")))
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "wrong")
            assertEquals(LoginEffect.ShowLoginFailed, awaitItem())
        }
        assertEquals(LoginButton.LOGIN, vm.state.value.button)
        verify(exactly = 0) { credentialStore.storeCredentials(any(), any()) }
        coVerify { logRepository.saveLog("Exception", any()) }
    }

    @Test
    fun `an unconfirmed account gets a new code and the confirm screen`() = runTest {
        signInReturns(SignInResult.UserNotConfirmed(RuntimeException("UserNotConfirmed")))
        coEvery { authRepository.resendSignUpCode("a@b.com") } returns AuthResult.Success
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")
            assertEquals(LoginEffect.OpenConfirmEmail, awaitItem())
        }
    }

    @Test
    fun `an unconfirmed account whose code cannot be sent is a failed login`() = runTest {
        signInReturns(SignInResult.UserNotConfirmed(RuntimeException("UserNotConfirmed")))
        coEvery { authRepository.resendSignUpCode(any()) } returns AuthResult.Failure(RuntimeException("limit"))
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")
            assertEquals(LoginEffect.ShowLoginFailed, awaitItem())
        }
    }

    @Test
    fun `another sign-in step is not supported and the button comes back`() = runTest {
        signInReturns(SignInResult.NextStep("CONFIRM_SIGN_IN_WITH_NEW_PASSWORD"))
        val vm = viewModel()

        vm.onLoginClicked("a@b.com", "pw")

        assertEquals(LoginButton.LOGIN, vm.state.value.button)
        coVerify { logRepository.saveLog("SIGNIN", "CONFIRM_SIGN_IN_WITH_NEW_PASSWORD") }
    }

    @Test
    fun `an unexpected error is shown and the button comes back`() = runTest {
        val error = IllegalStateException("boom")
        coEvery { authRepository.signIn(any(), any()) } throws error
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")
            assertEquals(LoginEffect.ShowError(error), awaitItem())
        }
        assertEquals(LoginButton.LOGIN, vm.state.value.button)
        assertEquals(listOf<Throwable>(error), reported)
    }

    @Test
    fun `a second tap while signing in is ignored`() = runTest {
        val answer = CompletableDeferred<SignInResult>()
        coEvery { authRepository.signIn(any(), any()) } coAnswers { answer.await() }
        val vm = viewModel()

        vm.onLoginClicked("a@b.com", "pw")
        assertTrue(vm.state.value.inProgress)
        vm.onLoginClicked("a@b.com", "pw")
        answer.complete(SignInResult.NextStep("x"))

        coVerify(exactly = 1) { authRepository.signIn(any(), any()) }
        assertFalse(vm.state.value.inProgress)
    }

    @Test
    fun `another participant's waiting data is confirmed before signing in`() = runTest {
        signInReturns(SignInResult.Done("done"))
        every { accountRepository.pendingReauthUserDiffersFrom("new@b.com") } returns true
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("new@b.com", "pw")
            assertEquals(LoginEffect.MarkSignedIn, awaitItem())
            assertEquals("new@b.com", vm.state.value.confirmDifferentAccount)
            coVerify(exactly = 0) { userRepository.insertUser(any()) }

            vm.onDifferentAccountConfirmed()
            assertEquals(LoginEffect.OpenHome, awaitItem())
        }
        assertNull(vm.state.value.confirmDifferentAccount)
        coVerify { logRepository.saveLog("REAUTH_DIFFERENT_ACCOUNT_CONFIRMED", "") }
        coVerify { userRepository.insertUser(match { it.email == "new@b.com" }) }
    }

    @Test
    fun `the different-account question survives a recreated screen until it is answered`() = runTest {
        signInReturns(SignInResult.Done("done"))
        every { accountRepository.pendingReauthUserDiffersFrom("new@b.com") } returns true
        val vm = viewModel()
        vm.onLoginClicked("new@b.com", "pw")

        // The first screen collects the state and is then destroyed (a configuration change).
        vm.state.test { assertEquals("new@b.com", awaitItem().confirmDifferentAccount) }
        // The recreated screen collects again and still gets the question.
        vm.state.test { assertEquals("new@b.com", awaitItem().confirmDifferentAccount) }

        vm.onDifferentAccountCancelled()
        vm.state.test { assertNull(awaitItem().confirmDifferentAccount) }
        // A second answer (a dialog shown twice) does nothing.
        vm.onDifferentAccountCancelled()
        verify(exactly = 1) { cloudAuthentication.signOut(MainActivity.isLoggedOut) }
    }

    @Test
    fun `the credentials saved are the ones that signed in, even if another screen changed the shared ones`() =
        runTest {
            signInReturns(SignInResult.Done("done"))
            every { accountRepository.pendingReauthUserDiffersFrom("new@b.com") } returns true
            val vm = viewModel()
            vm.onLoginClicked("new@b.com", "login-pw")

            // Registration, opened meanwhile, writes its own email and password to the shared fields.
            heldEmail = "registering@b.com"
            heldPassword = "registration-pw"
            vm.onDifferentAccountConfirmed()

            verify { credentialStore.storeCredentials("new@b.com", "login-pw") }
            verify(exactly = 0) { credentialStore.storeCredentials("registering@b.com", any()) }
            coVerify { userRepository.insertUser(match { it.email == "new@b.com" }) }
        }

    @Test
    fun `a database failure after the different-account question is shown instead of crashing`() = runTest {
        signInReturns(SignInResult.Done("done"))
        every { accountRepository.pendingReauthUserDiffersFrom("new@b.com") } returns true
        val error = IllegalStateException("database closed")
        coEvery { userRepository.insertUser(any()) } throws error
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("new@b.com", "pw")
            assertEquals(LoginEffect.MarkSignedIn, awaitItem())
            vm.onDifferentAccountConfirmed()
            assertEquals(LoginEffect.ShowError(error), awaitItem())
        }
        assertEquals(LoginButton.LOGIN, vm.state.value.button)
        assertTrue(vm.state.value.navigationEnabled)
        assertEquals(listOf<Throwable>(error), reported)
    }

    @Test
    fun `back and reset password are off while a login runs`() = runTest {
        val answer = CompletableDeferred<SignInResult>()
        coEvery { authRepository.signIn(any(), any()) } coAnswers { answer.await() }
        val vm = viewModel()

        vm.onLoginClicked("a@b.com", "pw")
        assertFalse(vm.state.value.navigationEnabled)
        answer.complete(SignInResult.NextStep("x"))
        assertTrue(vm.state.value.navigationEnabled)
    }

    @Test
    fun `cancelling the different-account question signs that account out again`() = runTest {
        signInReturns(SignInResult.Done("done"))
        every { accountRepository.pendingReauthUserDiffersFrom(any()) } returns true
        val vm = viewModel()

        vm.onLoginClicked("new@b.com", "pw")
        vm.onDifferentAccountCancelled()

        coVerify { logRepository.saveLog("REAUTH_DIFFERENT_ACCOUNT_CANCELLED", "") }
        verify { cloudAuthentication.signOut(MainActivity.isLoggedOut) }
        coVerify(exactly = 0) { userRepository.insertUser(any()) }
        verify(exactly = 0) { credentialStore.storeCredentials(any(), any()) }
        assertEquals(LoginButton.LOGIN, vm.state.value.button)
    }

    @Test
    fun `the same participant finishing an interrupted recovery resumes uploads`() = runTest {
        recoveryPrefs().edit().putBoolean("auth_recovery_pending", true).commit()
        signInReturns(SignInResult.Done("done"))
        coEvery { userRepository.userExists() } returns true
        coEvery { userRepository.getUser() } returns UserEntity(email = "A@b.com")
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("a@b.com", "pw")
            assertEquals(LoginEffect.MarkSignedIn, awaitItem())
            assertEquals(LoginEffect.OpenHome, awaitItem())
        }
        assertFalse(recoveryPrefs().getBoolean("auth_recovery_pending", false))
        assertFalse(vm.state.value.inProgress)
        verify { credentialStore.storeCredentials("a@b.com", "pw") }
        assertEquals(1, uploadsStarted)
        coVerify(exactly = 0) { accountRepository.signOutKeepingData(any()) }
    }

    @Test
    fun `a different participant during an interrupted recovery keeps the old data and is asked`() = runTest {
        recoveryPrefs().edit().putBoolean("auth_recovery_pending", true).commit()
        signInReturns(SignInResult.Done("done"))
        val stored = UserEntity(email = "old@b.com")
        var userSaved = true
        coEvery { userRepository.userExists() } answers { userSaved }
        coEvery { userRepository.getUser() } returns stored
        coEvery { accountRepository.signOutKeepingData(stored) } answers { userSaved = false }
        every { accountRepository.pendingReauthUserDiffersFrom("new@b.com") } returns true
        val vm = viewModel()

        vm.effects.test {
            vm.onLoginClicked("new@b.com", "pw")
            assertEquals(LoginEffect.MarkSignedIn, awaitItem())
        }
        assertEquals("new@b.com", vm.state.value.confirmDifferentAccount)
        coVerify { accountRepository.signOutKeepingData(stored) }
    }

    @Test
    fun `the recovery message is shown once when the notification could not be`() = runTest {
        recoveryPrefs().edit().putBoolean("auth_recovery_show_in_app", true).commit()

        viewModel().effects.test { assertEquals(LoginEffect.ShowRecoveryMessage, awaitItem()) }
        viewModel().effects.test { expectNoEvents() }
    }
}
