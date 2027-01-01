package com.screenlake.recorder.upload

import android.content.Context
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import com.amplifyframework.auth.exceptions.InvalidStateException
import com.amplifyframework.auth.exceptions.SessionExpiredException
import com.screenlake.recorder.authentication.AuthRecoveryManager
import com.screenlake.recorder.authentication.SignInOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** How the gateway loads credentials for an upload batch and recovers when it cannot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class S3UploadGatewayCredentialRecoveryTest {

    private val authRecoveryManager = mockk<AuthRecoveryManager>()
    private val context = mockk<Context>(relaxed = true)
    private val credentials = Credentials("AKIDEXAMPLE", "secret", "session-token")

    private fun gateway(online: Boolean = true, load: suspend () -> Credentials) =
        S3UploadGateway(authRecoveryManager).apply {
            isOnline = { online }
            loadCredentials = load
        }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? = runCatching { block() }.exceptionOrNull()

    @Test
    fun `throws CredentialExpiredException when silent reauth fails`() = runTest {
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.REJECTED
        val util = gateway { throw SessionExpiredException() }

        val error = failureOf { util.presignedUploadUrl(context, "/tmp/file.zip", "some/upload/path.zip") }

        assertTrue(error.toString(), error is CredentialExpiredException)
    }

    @Test
    fun `a setup error loading credentials is a configuration failure, with no re-login`() = runTest {
        val util = gateway { throw InvalidStateException("Amplify not configured") }

        val error = failureOf { util.prepareUploadSession(context) }

        assertTrue(error.toString(), error is AwsConfigurationException)
        coVerify(exactly = 0) { authRecoveryManager.attemptSilentReauth() }
    }

    @Test
    fun `a setup error after a re-login is a configuration failure, not expired credentials`() = runTest {
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.SIGNED_IN
        var calls = 0
        val util = gateway {
            if (++calls == 1) throw SessionExpiredException() else throw IllegalArgumentException("invalid region")
        }

        val error = failureOf { util.prepareUploadSession(context) }

        assertTrue(error.toString(), error is AwsConfigurationException)
    }

    /**
     * A session revoked server-side once made the credential call block forever. The call is
     * bounded by a timeout, so a hang ends in the same recovery as a failure.
     */
    @Test
    fun `a credential call that never answers times out instead of hanging`() = runTest {
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.REJECTED
        val util = gateway { awaitCancellation() }

        val error = failureOf { util.presignedUploadUrl(context, "/tmp/file.zip", "some/upload/path.zip") }

        assertTrue(error.toString(), error is CredentialExpiredException)
    }

    @Test
    fun `credentials are loaded once per batch, not once per file`() = runTest {
        var calls = 0
        val util = gateway {
            calls++
            credentials
        }

        util.prepareUploadSession(context)
        repeat(3) { util.presignedUploadUrl(context, "/tmp/file$it.zip", "some/upload/path$it.zip") }

        assertEquals(1, calls)
    }

    @Test
    fun `offline is a temporary failure and does not try a silent re-login`() = runTest {
        val util = gateway(online = false) { throw SessionExpiredException() }

        val error = failureOf { util.prepareUploadSession(context) }

        assertTrue(error.toString(), error is AwsTransientException)
        coVerify(exactly = 0) { authRecoveryManager.attemptSilentReauth() }
    }

    @Test
    fun `a network error loading credentials is a temporary failure and does not try a silent re-login`() = runTest {
        val util = gateway { throw RuntimeException("fetch failed", UnknownHostException("cognito-identity")) }

        val error = failureOf { util.prepareUploadSession(context) }

        assertTrue(error.toString(), error is AwsTransientException)
        coVerify(exactly = 0) { authRecoveryManager.attemptSilentReauth() }
    }

    @Test
    fun `a successful silent re-login recovers the batch`() = runTest {
        var calls = 0
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.SIGNED_IN
        val util = gateway {
            calls++
            if (calls == 1) throw SessionExpiredException()
            credentials
        }

        util.prepareUploadSession(context)

        assertTrue(util.presignedUploadUrl(context, "/tmp/file.zip", "some/upload/path.zip").isNotEmpty())
        assertEquals(2, calls)
    }

    @Test
    fun `an unreachable Cognito during silent re-login is a temporary failure`() = runTest {
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.UNAVAILABLE
        val util = gateway { throw SessionExpiredException() }

        val error = failureOf { util.prepareUploadSession(context) }

        assertTrue(error.toString(), error is AwsTransientException)
    }

    @Test
    fun `a failed prepare does not keep the previous batch's credentials`() = runTest {
        var calls = 0
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.UNAVAILABLE
        val util = gateway {
            calls++
            if (calls == 1) credentials else throw SessionExpiredException()
        }
        util.prepareUploadSession(context)

        assertTrue(failureOf { util.prepareUploadSession(context) } is AwsTransientException)
        // Presigning now has to prepare again instead of reusing the old credentials.
        assertTrue(failureOf { util.presignedUploadUrl(context, "/tmp/f.zip", "k.zip") } is AwsTransientException)
        assertEquals(3, calls)
    }

    @Test
    fun `after sign-out the next upload loads credentials again`() = runTest {
        var calls = 0
        val util = gateway {
            calls++
            credentials
        }
        util.prepareUploadSession(context)

        util.clearUploadSession()
        util.presignedUploadUrl(context, "/tmp/f.zip", "k.zip")

        assertEquals(2, calls)
    }

    @Test
    fun `a credential load still running at sign-out does not restore the old credentials`() = runTest {
        val loaded = CompletableDeferred<Credentials>()
        var calls = 0
        val util = gateway {
            calls++
            if (calls == 1) loaded.await() else Credentials("AKIDNEW", "secret", "token-new")
        }
        val prepare = async { failureOf { util.prepareUploadSession(context) } }
        runCurrent() // the load is now suspended

        util.clearUploadSession()
        loaded.complete(credentials)

        assertTrue(prepare.await().toString(), prepare.await() is AwsTransientException)
        // Nothing was published, so the next upload loads credentials again.
        val url = util.presignedUploadUrl(context, "/tmp/f.zip", "k.zip")
        assertTrue(url.contains("AKIDNEW"))
        assertEquals(2, calls)
    }

    @Test
    fun `credentials loaded between the two sign-out clears are dropped by the second`() = runTest {
        var calls = 0
        val util = gateway {
            calls++
            if (calls == 1) credentials else Credentials("AKIDNEW", "secret", "token-new")
        }
        util.clearUploadSession() // sign-out starts
        util.prepareUploadSession(context) // an upload starts after it, before Amplify signs out

        util.clearUploadSession() // sign-out finished

        val url = util.presignedUploadUrl(context, "/tmp/f.zip", "k.zip")
        assertTrue(url.contains("AKIDNEW"))
        assertEquals(2, calls)
    }

    @Test
    fun `a re-login still running at sign-out does not restore the old credentials`() = runTest {
        val reauthDone = CompletableDeferred<SignInOutcome>()
        coEvery { authRecoveryManager.attemptSilentReauth() } coAnswers { reauthDone.await() }
        val util = gateway { credentials }
        val refresh = async { failureOf { util.refreshUploadSession(context) } }
        runCurrent()

        util.clearUploadSession()
        reauthDone.complete(SignInOutcome.SIGNED_IN)

        assertTrue(refresh.await().toString(), refresh.await() is AwsTransientException)
    }

    @Test
    fun `refreshing after a rejected upload signs in again and loads new credentials`() = runTest {
        var calls = 0
        coEvery { authRecoveryManager.attemptSilentReauth() } returns SignInOutcome.SIGNED_IN
        val util = gateway {
            calls++
            Credentials("AKID$calls", "secret", "token-$calls")
        }
        util.prepareUploadSession(context)

        util.refreshUploadSession(context)
        val url = util.presignedUploadUrl(context, "/tmp/file.zip", "some/upload/path.zip")

        coVerify(exactly = 1) { authRecoveryManager.attemptSilentReauth() }
        assertTrue(url.contains("AKID2"))
    }
}
