package com.screenlake.recorder.authentication

import com.amplifyframework.auth.AuthCategoryBehavior
import com.amplifyframework.auth.AuthException
import com.amplifyframework.auth.cognito.options.AWSCognitoAuthSignInOptions
import com.amplifyframework.auth.cognito.options.AuthFlowType
import com.amplifyframework.auth.options.AuthSignInOptions
import com.amplifyframework.auth.options.AuthSignUpOptions
import com.amplifyframework.auth.result.AuthSignInResult
import com.amplifyframework.auth.result.step.AuthNextSignInStep
import com.amplifyframework.auth.result.step.AuthSignInStep
import com.amplifyframework.core.Action
import com.amplifyframework.core.Consumer
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How Amplify's callbacks map to the results the screens act on. */
class AmplifyAuthRepositoryTest {

    private val auth = mockk<AuthCategoryBehavior>()
    private val repository = AmplifyAuthRepository(auth)

    private fun signInAnswers(step: AuthSignInStep) {
        val nextStep = mockk<AuthNextSignInStep>(relaxed = true)
        every { nextStep.signInStep } returns step
        every { nextStep.toString() } returns "step=$step"
        val result = mockk<AuthSignInResult>()
        every { result.nextStep } returns nextStep
        every { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) } answers {
            arg<Consumer<AuthSignInResult>>(3).accept(result)
        }
    }

    private fun signInFails(error: AuthException) {
        every { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) } answers {
            arg<Consumer<AuthException>>(4).accept(error)
        }
    }

    @Test
    fun `a completed sign-in is Done and uses SRP`() = runBlocking {
        val options = slot<AuthSignInOptions>()
        every { auth.signIn(any(), any(), capture(options), any(), any()) } answers {
            val nextStep = mockk<AuthNextSignInStep>(relaxed = true)
            every { nextStep.signInStep } returns AuthSignInStep.DONE
            val result = mockk<AuthSignInResult>()
            every { result.nextStep } returns nextStep
            arg<Consumer<AuthSignInResult>>(3).accept(result)
        }

        val result = repository.signIn("a@b.com", "pw")

        assertTrue(result is SignInResult.Done)
        assertEquals(AuthFlowType.USER_SRP_AUTH, (options.captured as AWSCognitoAuthSignInOptions).authFlowType)
    }

    @Test
    fun `a sign-in that needs another step is NextStep, not Done`() = runBlocking {
        signInAnswers(AuthSignInStep.CONFIRM_SIGN_IN_WITH_NEW_PASSWORD)

        val result = repository.signIn("a@b.com", "pw")

        assertEquals(SignInResult.NextStep("step=CONFIRM_SIGN_IN_WITH_NEW_PASSWORD"), result)
    }

    @Test
    fun `an unconfirmed account is told apart from other sign-in errors`() = runBlocking {
        val notConfirmed = AuthException.UserNotConfirmedException(RuntimeException("UserNotConfirmed"))
        signInFails(notConfirmed)
        assertEquals(SignInResult.UserNotConfirmed(notConfirmed), repository.signIn("a@b.com", "pw"))

        val other = AuthException("Wrong password", "Try again")
        signInFails(other)
        assertEquals(SignInResult.Failure(other), repository.signIn("a@b.com", "pw"))
    }

    @Test
    fun `sign-up sends the email as the user attribute`() = runBlocking {
        val options = slot<AuthSignUpOptions>()
        every { auth.signUp(any(), any(), capture(options), any(), any()) } answers {
            arg<Consumer<com.amplifyframework.auth.result.AuthSignUpResult>>(3).accept(mockk(relaxed = true))
        }

        assertSame(AuthResult.Success, repository.signUp("a@b.com", "pw"))
        assertEquals("a@b.com", options.captured.userAttributes.single().value)
    }

    @Test
    fun `a failed call returns the error for the screen to show`() = runBlocking {
        val error = AuthException("Code mismatch", "Check the code")
        every { auth.confirmResetPassword(any(), any(), any(), any<Consumer<AuthException>>()) } answers {
            arg<Consumer<AuthException>>(3).accept(error)
        }

        assertEquals(AuthResult.Failure(error), repository.confirmResetPassword("NewPass1!", "123456"))
    }

    @Test
    fun `sign-out succeeds when Amplify does`() = runBlocking {
        every { auth.signOut(any<Action>(), any()) } answers { arg<Action>(0).call() }

        assertSame(AuthResult.Success, repository.signOut())
    }
}
