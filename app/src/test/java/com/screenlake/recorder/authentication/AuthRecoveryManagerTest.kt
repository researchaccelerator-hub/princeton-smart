package com.screenlake.recorder.authentication

import android.content.Context
import com.screenlake.data.model.EmailPasswordData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthRecoveryManagerTest {

    private val encryptedCredentialsStore = mockk<CredentialStore>()
    private val cognitoSessionAuthenticator = mockk<CognitoSessionAuthenticator>()
    private val context = mockk<Context>(relaxed = true)

    private val manager = AuthRecoveryManager(encryptedCredentialsStore, cognitoSessionAuthenticator)

    private fun stored(email: String, password: String) = CredentialLoad.Read(EmailPasswordData(email, password))

    @Test
    fun `credentials whose keys cannot be loaded in this start are unavailable, not rejected`() = runTest {
        every { encryptedCredentialsStore.loadCredentials() } returns CredentialLoad.KeysUnavailable

        assertEquals(SignInOutcome.UNAVAILABLE, manager.attemptSilentReauth())
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signInAwsMobileClient(any(), any()) }
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signInAmplify(any(), any()) }
    }

    @Test
    fun `blank stored credentials are rejected without trying to sign in`() = runTest {
        every { encryptedCredentialsStore.loadCredentials() } returns stored("", "")

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth())
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signInAwsMobileClient(any(), any()) }
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signInAmplify(any(), any()) }
    }

    @Test
    fun `signed in when both AWSMobileClient and Amplify sign-in succeed`() = runTest {
        every { encryptedCredentialsStore.loadCredentials() } returns stored("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN

        assertEquals(SignInOutcome.SIGNED_IN, manager.attemptSilentReauth())
    }

    @Test
    fun `rejected when AWSMobileClient sign-in is rejected`() = runTest {
        every { encryptedCredentialsStore.loadCredentials() } returns stored("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.REJECTED
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth())
    }

    @Test
    fun `rejected when Amplify sign-in is rejected`() = runTest {
        every { encryptedCredentialsStore.loadCredentials() } returns stored("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.REJECTED

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth())
    }

    @Test
    fun `an unreachable Cognito is reported as unavailable, not as rejected credentials`() = runTest {
        every { encryptedCredentialsStore.loadCredentials() } returns stored("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.UNAVAILABLE
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.REJECTED

        assertEquals(SignInOutcome.UNAVAILABLE, manager.attemptSilentReauth())
    }
}
