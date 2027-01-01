package com.screenlake.recorder.authentication

import com.amplifyframework.auth.AuthException
import com.amplifyframework.auth.cognito.exceptions.service.PasswordResetRequiredException
import com.amplifyframework.auth.cognito.exceptions.service.TooManyRequestsException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotFoundException
import com.amplifyframework.auth.exceptions.NotAuthorizedException
import com.amplifyframework.auth.exceptions.UnknownException
import io.mockk.coEvery
import io.mockk.mockk
import java.net.UnknownHostException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** How a sign-in result is sorted into a rejection of the stored credentials or Cognito being unavailable. */
class RealCognitoSessionAuthenticatorTest {

    private val authRepository = mockk<AuthRepository>()
    private val authenticator = RealCognitoSessionAuthenticator(authRepository)

    private suspend fun outcomeOf(result: SignInResult): SignInOutcome {
        coEvery { authRepository.signIn("a@b.com", "pw", any()) } returns result
        return authenticator.signIn("a@b.com", "pw")
    }

    @Test
    fun `a completed sign-in is signed in`() = runTest {
        assertEquals(SignInOutcome.SIGNED_IN, outcomeOf(SignInResult.Done("done")))
    }

    @Test
    fun `another sign-in step or an unconfirmed account is a rejection`() = runTest {
        assertEquals(SignInOutcome.REJECTED, outcomeOf(SignInResult.NextStep("new password")))
        assertEquals(SignInOutcome.REJECTED, outcomeOf(SignInResult.UserNotConfirmed(RuntimeException())))
    }

    @Test
    fun `wrong or retired credentials are a rejection`() = runTest {
        for (error in listOf(
            NotAuthorizedException(),
            UserNotFoundException(null),
            PasswordResetRequiredException(null)
        )) {
            assertEquals(error.javaClass.simpleName, SignInOutcome.REJECTED, outcomeOf(SignInResult.Failure(error)))
        }
    }

    @Test
    fun `offline, throttled or unknown errors are unavailable, not a rejection`() = runTest {
        for (error in listOf(
            UnknownException(cause = UnknownHostException("cognito-idp")),
            TooManyRequestsException(null),
            AuthException("Something else", "Try again")
        )) {
            assertEquals(error.javaClass.simpleName, SignInOutcome.UNAVAILABLE, outcomeOf(SignInResult.Failure(error)))
        }
    }

    @Test
    fun `a sign-in that never answers is unavailable`() = runTest {
        coEvery { authRepository.signIn(any(), any(), any()) } coAnswers { awaitCancellation() }

        assertEquals(SignInOutcome.UNAVAILABLE, authenticator.signIn("a@b.com", "pw"))
    }
}
