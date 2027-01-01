package com.screenlake.ui.register

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.R
import com.screenlake.data.repository.AccountEntry
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/** The first two registration screens' logic: email and invite code, then the password. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RegisterViewModelsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authRepository = mockk<AuthRepository>()
    private val amplifyRepository = mockk<AmplifyRepository>()
    private val accountRepository = mockk<AccountRepository> {
        coEvery { enterAccount(any()) } coAnswers {
            firstArg<suspend () -> Unit>().invoke()
            AccountEntry.ENTERED
        }
    }
    private var heldEmail = ""
    private var heldPassword = ""
    private var heldCode = ""
    private var connected = true
    private val validCode = "1".repeat(com.screenlake.recorder.constants.ResearchConfig.INVITE_CODE_LENGTH)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { amplifyRepository.email } answers { heldEmail }
        every { amplifyRepository.email = any() } answers { heldEmail = firstArg() }
        every { amplifyRepository.password } answers { heldPassword }
        every { amplifyRepository.password = any() } answers { heldPassword = firstArg() }
        every { amplifyRepository.code } answers { heldCode }
        every { amplifyRepository.code = any() } answers { heldCode = firstArg() }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun emailViewModel(taken: suspend (String) -> Boolean = { false }) =
        RegisterEmailViewModel(context, amplifyRepository).apply {
            isConnected = { connected }
            emailTaken = taken
        }

    private fun passwordViewModel() =
        RegisterPasswordViewModel(context, authRepository, amplifyRepository, accountRepository).apply {
            isConnected = { connected }
        }

    // Email and invite code

    @Test
    fun `a valid code, accepted terms and a free email keep both and open the password screen`() = runTest {
        val vm = emailViewModel()

        vm.effects.test {
            vm.onNextClicked(" Participant@Example.com ", validCode, termsAccepted = true)
            assertEquals(RegisterEmailEffect.OpenPassword, awaitItem())
        }
        assertEquals("participant@example.com", heldEmail)
        assertEquals(validCode, heldCode)
    }

    @Test
    fun `the code is checked before anything else`() = runTest {
        val vm = emailViewModel()

        vm.onNextClicked("a@b.com", " ", termsAccepted = true)
        assertEquals(R.string.confirmation_code_cannot_be_empty, vm.state.value.codeError)

        vm.onNextClicked("a@b.com", "12x", termsAccepted = true)
        assertEquals(R.string.code_invalid, vm.state.value.codeError)
        assertEquals("", heldCode)
    }

    @Test
    fun `the code is validated while it is typed`() {
        val vm = emailViewModel()

        vm.onCodeChanged("12")
        assertEquals(R.string.invalid_invite_code, vm.state.value.codeError)
        vm.onCodeChanged(validCode)
        assertNull(vm.state.value.codeError)
    }

    @Test
    fun `terms not accepted ask for them until both boxes are ticked`() {
        val vm = emailViewModel()

        vm.onNextClicked("a@b.com", validCode, termsAccepted = false)
        assertEquals(R.string.accept_terms_above, vm.state.value.nextLabel)

        vm.onTermsChanged(bothAccepted = true)
        assertEquals(R.string.next, vm.state.value.nextLabel)
    }

    @Test
    fun `offline asks for a connection`() {
        connected = false
        val vm = emailViewModel()

        vm.onNextClicked("a@b.com", validCode, termsAccepted = true)

        assertEquals(R.string.connect_to_wifi, vm.state.value.nextLabel)
    }

    @Test
    fun `a registered email is shown as taken and the error clears when the email changes`() = runTest {
        val vm = emailViewModel(taken = { true })

        vm.effects.test {
            vm.onNextClicked("a@b.com", validCode, termsAccepted = true)
            expectNoEvents()
        }
        assertEquals(R.string.email_taken, vm.state.value.emailError)

        vm.onEmailChanged("c@d.com")
        assertNull(vm.state.value.emailError)
    }

    @Test
    fun `an answer for an email the participant has since changed is dropped`() = runTest {
        val answer = CompletableDeferred<Boolean>()
        val vm = emailViewModel(taken = { answer.await() })

        vm.effects.test {
            vm.onNextClicked("a@b.com", validCode, termsAccepted = true)
            assertFalse(vm.state.value.nextEnabled)
            vm.onNextClicked("a@b.com", validCode, termsAccepted = true) // ignored while checking
            vm.onEmailChanged("other@b.com")
            answer.complete(false)

            expectNoEvents()
        }
        assertTrue(vm.state.value.nextEnabled)
        assertEquals("", heldEmail)
    }

    @Test
    fun `an email check that fails unexpectedly lets sign-up continue`() = runTest {
        val vm = emailViewModel(taken = { throw IllegalStateException("bad response") })

        vm.effects.test {
            vm.onNextClicked("a@b.com", validCode, termsAccepted = true)
            assertEquals(RegisterEmailEffect.OpenPassword, awaitItem())
        }
        assertTrue(vm.state.value.nextEnabled)
    }

    @Test
    fun `closing registration during the email check drops its answer`() = runTest {
        val answer = CompletableDeferred<Boolean>()
        val vm = emailViewModel(taken = { answer.await() })

        vm.effects.test {
            vm.onNextClicked("a@b.com", validCode, termsAccepted = true)
            vm.onCloseClicked()
            answer.complete(false)

            expectNoEvents()
        }
        // The shared email is left for whichever registration comes next.
        assertEquals("", heldEmail)
        vm.onNextClicked("a@b.com", validCode, termsAccepted = true)
        assertEquals("", heldEmail)
    }

    // Password

    @Test
    fun `password rules are checked in order`() {
        assertEquals(R.string.password_must_include_a_lower_case, PasswordRules.firstProblem("ABC"))
        assertEquals(R.string.password_must_include_a_upper_case, PasswordRules.firstProblem("abc"))
        assertEquals(R.string.password_must_include_a_number, PasswordRules.firstProblem("Abc"))
        assertEquals(R.string.password_must_include_a_special_character, PasswordRules.firstProblem("Abc1"))
        assertEquals(R.string.password_must_be_8_characters_long, PasswordRules.firstProblem("Ab1!"))
        assertNull(PasswordRules.firstProblem("Abcdef1!"))
    }

    @Test
    fun `no account is created while a sign-out is in progress`() = runTest {
        heldEmail = "a@b.com"
        coEvery { accountRepository.enterAccount(any()) } returns AccountEntry.SIGN_OUT_IN_PROGRESS
        val vm = passwordViewModel()

        vm.effects.test {
            vm.onNextClicked("Abcdef1!", "Abcdef1!")
            assertTrue(awaitItem() is RegisterPasswordEffect.ShowSignUpError)
        }
        coVerify(exactly = 0) { authRepository.signUp(any(), any()) }
    }

    @Test
    fun `a good matching password creates the account and opens the confirm screen`() = runTest {
        heldEmail = "a@b.com"
        coEvery { authRepository.signUp("a@b.com", "Abcdef1!") } returns AuthResult.Success
        val vm = passwordViewModel()

        vm.effects.test {
            vm.onNextClicked(" Abcdef1! ", "Abcdef1!")
            assertEquals(RegisterPasswordEffect.OpenConfirmEmail, awaitItem())
        }
        assertEquals("Abcdef1!", heldPassword)
    }

    @Test
    fun `empty, mismatched or weak passwords are shown on the right field and nothing is created`() {
        val vm = passwordViewModel()

        vm.onNextClicked("", "x")
        assertEquals(R.string.must_not_be_empty, vm.state.value.passwordError)
        vm.onNextClicked("Abcdef1!", "")
        assertEquals(R.string.must_not_be_empty, vm.state.value.confirmationError)
        vm.onNextClicked("Abcdef1!", "Abcdef1?")
        assertEquals(R.string.passwords_must_match, vm.state.value.confirmationError)

        vm.onConfirmationChanged()
        assertNull(vm.state.value.confirmationError)
        // Matching but weak: only the rule is shown, not a mismatch.
        vm.onNextClicked("abcdefgh", "abcdefgh")
        assertEquals(R.string.password_must_include_a_upper_case, vm.state.value.passwordError)
        assertNull(vm.state.value.confirmationError)
        coVerify(exactly = 0) { authRepository.signUp(any(), any()) }
    }

    @Test
    fun `a failed sign-up is shown with a readable message and the button comes back`() = runTest {
        coEvery { authRepository.signUp(any(), any()) } returns
            AuthResult.Failure(RuntimeException("UsernameExistsException: User already exists"))
        val vm = passwordViewModel()

        vm.effects.test {
            vm.onNextClicked("Abcdef1!", "Abcdef1!")
            val effect = awaitItem()
            assertTrue(effect is RegisterPasswordEffect.ShowSignUpError)
            assertTrue(
                (effect as RegisterPasswordEffect.ShowSignUpError).message.contains(
                    context.getString(R.string.signup_account_exists_hint)
                )
            )
        }
        assertEquals(R.string.next, vm.state.value.nextLabel)
    }

    @Test
    fun `a second tap while the account is being created is ignored`() = runTest {
        val answer = CompletableDeferred<AuthResult>()
        coEvery { authRepository.signUp(any(), any()) } coAnswers { answer.await() }
        val vm = passwordViewModel()

        vm.onNextClicked("Abcdef1!", "Abcdef1!")
        assertTrue(vm.state.value.inProgress)
        vm.onNextClicked("Abcdef1!", "Abcdef1!")
        answer.complete(AuthResult.Success)

        coVerify(exactly = 1) { authRepository.signUp(any(), any()) }
        assertFalse(vm.state.value.inProgress)
    }

    @Test
    fun `offline does not create the account`() {
        connected = false
        val vm = passwordViewModel()

        vm.onNextClicked("Abcdef1!", "Abcdef1!")

        assertEquals(R.string.connect_to_wifi, vm.state.value.nextLabel)
        coVerify(exactly = 0) { authRepository.signUp(any(), any()) }
    }
}
