package com.screenlake.recorder.authentication

import com.amplifyframework.auth.AuthCategoryBehavior
import com.amplifyframework.auth.AuthException
import com.amplifyframework.auth.cognito.exceptions.invalidstate.SignedInException
import com.amplifyframework.auth.cognito.exceptions.service.PasswordResetRequiredException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotConfirmedException
import com.amplifyframework.auth.cognito.options.AWSCognitoAuthSignInOptions
import com.amplifyframework.auth.cognito.options.AuthFlowType
import com.amplifyframework.auth.cognito.result.AWSCognitoAuthSignOutResult
import com.amplifyframework.auth.exceptions.NotAuthorizedException
import com.amplifyframework.auth.options.AuthSignInOptions
import com.amplifyframework.auth.options.AuthSignUpOptions
import com.amplifyframework.auth.result.AuthSignInResult
import com.amplifyframework.auth.result.AuthSignOutResult
import com.amplifyframework.auth.result.step.AuthNextSignInStep
import com.amplifyframework.auth.result.step.AuthSignInStep
import com.amplifyframework.core.Action
import com.amplifyframework.core.Consumer
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How Amplify's callbacks map to the results the screens act on. */
class AmplifyAuthRepositoryTest {

    private val auth = mockk<AuthCategoryBehavior>()
    private val repository = AmplifyAuthRepository(auth, CoroutineScope(SupervisorJob() + Dispatchers.Default))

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
    fun `a sign-in step the app has no screen for is a clear error, not success`() = runBlocking {
        signInAnswers(AuthSignInStep.CONFIRM_SIGN_IN_WITH_NEW_PASSWORD)

        val result = repository.signIn("a@b.com", "pw")

        val error = (result as SignInResult.Failure).error
        assertEquals(
            AuthSignInStep.CONFIRM_SIGN_IN_WITH_NEW_PASSWORD,
            (error as UnsupportedSignInStepException).step
        )
        // A re-login for uploads treats it as rejected credentials, as before.
        assertTrue(RealCognitoSessionAuthenticator.isRejection(error))
    }

    @Test
    fun `an unconfirmed account answered as a CONFIRM_SIGN_UP step goes to the confirm screen`() = runBlocking {
        signInAnswers(AuthSignInStep.CONFIRM_SIGN_UP)

        val result = repository.signIn("a@b.com", "pw")

        // The result the 1.x UserNotConfirmedException gave, which the login screen routes to
        // the confirm-email screen.
        assertTrue(result.toString(), result is SignInResult.UserNotConfirmed)
        assertTrue((result as SignInResult.UserNotConfirmed).error is UserNotConfirmedException)
    }

    @Test
    fun `a required password reset answered as a step fails as the 1x exception did`() = runBlocking {
        signInAnswers(AuthSignInStep.RESET_PASSWORD)

        val result = repository.signIn("a@b.com", "pw")

        val error = (result as SignInResult.Failure).error
        assertTrue(error.toString(), error is PasswordResetRequiredException)
    }

    @Test
    fun `an unconfirmed account is told apart from other sign-in errors`() = runBlocking {
        val notConfirmed = UserNotConfirmedException(RuntimeException("UserNotConfirmed"))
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
        every { auth.confirmResetPassword(any(), any(), any(), any<Action>(), any()) } answers {
            arg<Consumer<AuthException>>(4).accept(error)
        }

        assertEquals(AuthResult.Failure(error), repository.confirmResetPassword("a@b.com", "NewPass1!", "123456"))
    }

    @Test
    fun `the password reset is confirmed for the email the code was sent to`() = runBlocking {
        every { auth.confirmResetPassword(any(), any(), any(), any<Action>(), any()) } answers {
            arg<Action>(3).call()
        }

        assertSame(AuthResult.Success, repository.confirmResetPassword("a@b.com", "NewPass1!", "123456"))
        verify { auth.confirmResetPassword("a@b.com", "NewPass1!", "123456", any<Action>(), any()) }
    }

    private fun signOutAnswers(result: AuthSignOutResult) {
        every { auth.signOut(any<Consumer<AuthSignOutResult>>()) } answers {
            arg<Consumer<AuthSignOutResult>>(0).accept(result)
        }
    }

    @Test
    fun `sign-out succeeds when Amplify signs out completely`() = runBlocking {
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)

        assertSame(AuthResult.Success, repository.signOut())
    }

    @Test
    fun `sign-out succeeds when only the server-side token revoke fails`() = runBlocking {
        signOutAnswers(mockk<AWSCognitoAuthSignOutResult.PartialSignOut>())

        assertSame(AuthResult.Success, repository.signOut())
    }

    @Test
    fun `sign-out fails when the phone's session could not be cleared`() = runBlocking {
        val error = AuthException("Sign out failed", "Try again")
        val failed = mockk<AWSCognitoAuthSignOutResult.FailedSignOut>()
        every { failed.exception } returns error
        signOutAnswers(failed)

        assertEquals(AuthResult.Failure(error), repository.signOut())
    }

    @Test
    fun `an open session is signed out on the phone and the sign-in is tried once more`() = runBlocking {
        val nextStep = mockk<AuthNextSignInStep>(relaxed = true)
        every { nextStep.signInStep } returns AuthSignInStep.DONE
        val done = mockk<AuthSignInResult>()
        every { done.nextStep } returns nextStep
        var attempts = 0
        every { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) } answers {
            attempts++
            if (attempts == 1) {
                arg<Consumer<AuthException>>(4).accept(SignedInException())
            } else {
                arg<Consumer<AuthSignInResult>>(3).accept(done)
            }
        }
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)

        assertTrue(repository.signIn("a@b.com", "pw") is SignInResult.Done)
        assertEquals(2, attempts)
        verify(exactly = 1) { auth.signOut(any<Consumer<AuthSignOutResult>>()) }
    }

    @Test
    fun `a logout during the open-session retry stops the participant being signed back in`() = runBlocking {
        every { auth.signIn(any(), any(), any(), any(), any()) } answers {
            arg<Consumer<AuthException>>(4).accept(SignedInException())
        }
        // The retry's local sign-out is held until released.
        val retrySignOut = CompletableDeferred<Consumer<AuthSignOutResult>>()
        var signOuts = 0
        every { auth.signOut(any<Consumer<AuthSignOutResult>>()) } answers {
            signOuts++
            if (signOuts == 1) {
                retrySignOut.complete(firstArg())
            } else {
                firstArg<Consumer<AuthSignOutResult>>().accept(AWSCognitoAuthSignOutResult.CompleteSignOut)
            }
        }

        val signIn = async(Dispatchers.Default) { repository.signIn("a@b.com", "pw") }
        val release = retrySignOut.await()
        val logout = async(Dispatchers.Default) { repository.signOut() }
        // The logout waits for the sign-in; let the retry's sign-out finish.
        delay(100)
        release.accept(AWSCognitoAuthSignOutResult.CompleteSignOut)

        val result = signIn.await()
        assertTrue(result.toString(), (result as SignInResult.Failure).error is SignedOutWhileSigningInException)
        assertSame(AuthResult.Success, logout.await())
        // One attempt (refused for the open session), no retry, then the logout's own sign-out.
        verify(exactly = 1) { auth.signIn(any(), any(), any(), any(), any()) }
        assertEquals(2, signOuts)
    }

    @Test
    fun `a logout asked for while Amplify answers the sign-in wins over its success`() = runBlocking {
        val signInCallback = CompletableDeferred<Consumer<AuthSignInResult>>()
        every { auth.signIn(any(), any(), any(), any(), any()) } answers { signInCallback.complete(arg(3)) }
        every { auth.signOut(any<Consumer<AuthSignOutResult>>()) } answers {
            firstArg<Consumer<AuthSignOutResult>>().accept(AWSCognitoAuthSignOutResult.CompleteSignOut)
        }

        // An explicit login (no expected count): Amplify holds its answer.
        val login = async(Dispatchers.Default) { repository.signIn("a@b.com", "pw") }
        val answer = signInCallback.await()
        // The participant logs out meanwhile; it queues behind the sign-in.
        val logout = async(Dispatchers.Default) { repository.signOut() }
        delay(100)

        val done = mockk<AuthNextSignInStep>(relaxed = true)
        every { done.signInStep } returns AuthSignInStep.DONE
        answer.accept(mockk<AuthSignInResult> { every { nextStep } returns done })

        // Not Done, so the login screen does not remember the credentials the logout cleared.
        val result = login.await()
        assertTrue(
            result.toString(),
            result is SignInResult.Failure && result.error is SignedOutWhileSigningInException
        )
        assertSame(AuthResult.Success, logout.await())
        verify(exactly = 1) { auth.signOut(any<Consumer<AuthSignOutResult>>()) }
    }

    @Test
    fun `a sign-in the caller gave up on still holds off a logout until Amplify answers`() = runBlocking {
        // Amplify's sign-in callback is held past the caller's timeout.
        val signInCallback = CompletableDeferred<Consumer<AuthSignInResult>>()
        every { auth.signIn(any(), any(), any(), any(), any()) } answers { signInCallback.complete(arg(3)) }
        var signedOutAfterSignIn = false
        var signInAnswered = false
        every { auth.signOut(any<Consumer<AuthSignOutResult>>()) } answers {
            signedOutAfterSignIn = signInAnswered
            firstArg<Consumer<AuthSignOutResult>>().accept(AWSCognitoAuthSignOutResult.CompleteSignOut)
        }

        // The caller (silent re-login) times out and reports UNAVAILABLE.
        val timedOut = withTimeoutOrNull(200) { repository.signIn("a@b.com", "pw") }
        assertNull(timedOut)
        val answer = signInCallback.await()

        val logout = async(Dispatchers.Default) { repository.signOut() }
        delay(200)
        assertFalse("the logout must wait for the sign-in still running in Amplify", logout.isCompleted)
        verify(exactly = 0) { auth.signOut(any<Consumer<AuthSignOutResult>>()) }

        signInAnswered = true
        val done = mockk<AuthNextSignInStep>(relaxed = true)
        every { done.signInStep } returns AuthSignInStep.DONE
        answer.accept(mockk<AuthSignInResult> { every { nextStep } returns done })

        assertSame(AuthResult.Success, logout.await())
        // The late sign-in finished first, and the logout then signed it out.
        assertTrue(signedOutAfterSignIn)
    }

    @Test
    fun `a sign-in whose caller gave up while it waited for the lock never runs`() = runBlocking {
        // The first sign-in holds the lock: Amplify has not answered it yet.
        val firstCallback = CompletableDeferred<Consumer<AuthSignInResult>>()
        every { auth.signIn("first@b.com", any(), any(), any(), any()) } answers { firstCallback.complete(arg(3)) }
        every { auth.signIn("second@b.com", any(), any(), any(), any()) } answers {
            error("the abandoned sign-in must not reach Amplify")
        }
        val first = async(Dispatchers.Default) { repository.signIn("first@b.com", "pw") }
        val answerFirst = firstCallback.await()

        // A second sign-in queues behind it, and its caller gives up.
        val second = async(Dispatchers.Default) { repository.signIn("second@b.com", "old-pw") }
        delay(100)
        second.cancel()

        val done = mockk<AuthNextSignInStep>(relaxed = true)
        every { done.signInStep } returns AuthSignInStep.DONE
        answerFirst.accept(mockk<AuthSignInResult> { every { nextStep } returns done })
        assertTrue(first.await() is SignInResult.Done)
        delay(200)

        verify(exactly = 0) { auth.signIn("second@b.com", any(), any(), any(), any()) }
    }

    @Test
    fun `a sign-in whose caller was cancelled never runs, even before the caller's wait resumes`() = runBlocking {
        val firstCallback = CompletableDeferred<Consumer<AuthSignInResult>>()
        every { auth.signIn("first@b.com", any(), any(), any(), any()) } answers { firstCallback.complete(arg(3)) }
        every { auth.signIn("second@b.com", any(), any(), any(), any()) } answers {
            error("the cancelled sign-in must not reach Amplify")
        }
        val first = async(Dispatchers.Default) { repository.signIn("first@b.com", "pw") }
        val answerFirst = firstCallback.await()

        // The second caller runs on its own thread, which is then kept busy: its cancelled wait
        // cannot resume (and record that it gave up) until the first sign-in has finished.
        val callerThread = Executors.newSingleThreadExecutor()
        val callerDispatcher = callerThread.asCoroutineDispatcher()
        val second = async(callerDispatcher) { repository.signIn("second@b.com", "old-pw") }
        delay(100)
        val holdCaller = java.util.concurrent.CountDownLatch(1)
        callerThread.execute { holdCaller.await() }
        try {
            second.cancel()

            val done = mockk<AuthNextSignInStep>(relaxed = true)
            every { done.signInStep } returns AuthSignInStep.DONE
            answerFirst.accept(mockk<AuthSignInResult> { every { nextStep } returns done })
            assertTrue(first.await() is SignInResult.Done)
            delay(200)

            verify(exactly = 0) { auth.signIn("second@b.com", any(), any(), any(), any()) }
        } finally {
            // Released however the test ends, so the cancelled caller can finish.
            holdCaller.countDown()
            callerThread.shutdown()
        }
    }

    /**
     * Runs jobs on one thread, but holds back the first one dispatched until the next arrives and
     * runs that one first: the worst order a real dispatcher could pick.
     */
    private class SwapFirstTwoDispatcher : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        private var held: Runnable? = null
        private var swapped = false

        override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(this) {
            when {
                swapped -> executor.execute(block)

                held == null -> held = block

                else -> {
                    swapped = true
                    executor.execute(block)
                    executor.execute(held!!)
                    held = null
                }
            }
        }
    }

    @Test
    fun `a sign-in asked for after a logout runs after it, whichever job is dispatched first`() = runBlocking {
        val dispatcher = SwapFirstTwoDispatcher()
        val repository = AmplifyAuthRepository(auth, CoroutineScope(SupervisorJob() + dispatcher))
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)
        signInAnswers(AuthSignInStep.DONE)

        // The logout's job is dispatched first but held back; the sign-in's job runs first.
        val logout = async(Dispatchers.Default) { repository.signOut() }
        delay(100)
        val signIn = async(Dispatchers.Default) { repository.signIn("a@b.com", "pw") }

        logout.await()
        assertTrue(signIn.await() is SignInResult.Done)
        verifyOrder {
            auth.signOut(any<Consumer<AuthSignOutResult>>())
            auth.signIn("a@b.com", "pw", any(), any(), any())
        }
        dispatcher.executor.shutdown()
    }

    @Test
    fun `a login asked for while a logout is being queued is ordered after it`() = runBlocking {
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)
        signInAnswers(AuthSignInStep.DONE)
        val hooked = AtomicBoolean(false)
        var signIn: Deferred<SignInResult>? = null
        // The window the old code had: the logout has counted itself but not yet taken its place
        // in the queue. A login starts right there.
        repository.afterReserve = {
            if (hooked.compareAndSet(false, true)) {
                signIn = CoroutineScope(Dispatchers.Default).async { repository.signIn("a@b.com", "pw") }
                Thread.sleep(200)
            }
        }

        repository.signOut()

        // It waited for the logout's step, so it is queued after it, saw the new count, and goes ahead.
        assertTrue(signIn!!.await() is SignInResult.Done)
        verifyOrder {
            auth.signOut(any<Consumer<AuthSignOutResult>>())
            auth.signIn("a@b.com", "pw", any(), any(), any())
        }
    }

    @Test
    fun `credentials read before a logout are not used after it`() = runBlocking {
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)
        signInAnswers(AuthSignInStep.DONE)
        // A silent re-login reads the count, then the stored credentials...
        val generation = repository.currentSignOutGeneration()
        // ...and the participant logs out before its sign-in is asked for.
        repository.signOut()

        val result = repository.signIn("a@b.com", "pw", generation)

        assertTrue((result as SignInResult.Failure).error is SignedOutWhileSigningInException)
        verify(exactly = 0) { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) }
        // A login the participant typed has no such check.
        assertTrue(repository.signIn("a@b.com", "pw") is SignInResult.Done)
    }

    @Test
    fun `a sign-in asked for after a logout waits for it and then goes ahead`() = runBlocking {
        val logoutHeld = CompletableDeferred<Consumer<AuthSignOutResult>>()
        every { auth.signOut(any<Consumer<AuthSignOutResult>>()) } answers { logoutHeld.complete(firstArg()) }
        signInAnswers(AuthSignInStep.DONE)

        val logout = async(Dispatchers.Default) { repository.signOut() }
        val release = logoutHeld.await()
        // A new login, asked for after the logout.
        val signIn = async(Dispatchers.Default) { repository.signIn("a@b.com", "pw") }
        release.accept(AWSCognitoAuthSignOutResult.CompleteSignOut)

        logout.await()
        // It started after the logout was asked for, so it is a new login and goes ahead.
        assertTrue(signIn.await() is SignInResult.Done)
    }

    @Test
    fun `an open session that cannot be signed out is not retried`() = runBlocking {
        val error = SignedInException()
        signInFails(error)
        val failed = mockk<AWSCognitoAuthSignOutResult.FailedSignOut>()
        every { failed.exception } returns AuthException("Sign out failed", "Try again")
        signOutAnswers(failed)

        assertEquals(SignInResult.Failure(error), repository.signIn("a@b.com", "pw"))
        verify(exactly = 1) { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) }
    }

    @Test
    fun `a wrong password after the open session is closed is reported as the sign-in error`() = runBlocking {
        val wrongPassword = NotAuthorizedException("Incorrect username or password.", "Check the password")
        var attempts = 0
        every { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) } answers {
            attempts++
            arg<Consumer<AuthException>>(4).accept(if (attempts == 1) SignedInException() else wrongPassword)
        }
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)

        assertEquals(SignInResult.Failure(wrongPassword), repository.signIn("a@b.com", "wrong"))
    }

    @Test
    fun `a second already-signed-in error is returned, not retried again`() = runBlocking {
        val error = SignedInException()
        signInFails(error)
        signOutAnswers(AWSCognitoAuthSignOutResult.CompleteSignOut)

        assertEquals(SignInResult.Failure(error), repository.signIn("a@b.com", "pw"))
        verify(exactly = 2) { auth.signIn(any(), any(), any<AuthSignInOptions>(), any(), any()) }
    }
}
