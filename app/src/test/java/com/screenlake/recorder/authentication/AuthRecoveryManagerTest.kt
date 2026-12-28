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

    private val encryptedCredentialsStore = mockk<EncryptedCredentialsStore>()
    private val cognitoSessionAuthenticator = mockk<CognitoSessionAuthenticator>()
    private val context = mockk<Context>(relaxed = true)

    private val manager = AuthRecoveryManager(encryptedCredentialsStore, cognitoSessionAuthenticator)

    @Test
    fun `blank stored credentials are rejected without trying to sign in`() = runTest {
        every { encryptedCredentialsStore.getStoredCredentials(any()) } returns EmailPasswordData("", "")

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth(context))
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signInAwsMobileClient(any(), any()) }
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signInAmplify(any(), any()) }
    }

    @Test
    fun `signed in when both AWSMobileClient and Amplify sign-in succeed`() = runTest {
        every { encryptedCredentialsStore.getStoredCredentials(any()) } returns EmailPasswordData("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN

        assertEquals(SignInOutcome.SIGNED_IN, manager.attemptSilentReauth(context))
    }

    @Test
    fun `rejected when AWSMobileClient sign-in is rejected`() = runTest {
        every { encryptedCredentialsStore.getStoredCredentials(any()) } returns EmailPasswordData("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.REJECTED
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth(context))
    }

    @Test
    fun `rejected when Amplify sign-in is rejected`() = runTest {
        every { encryptedCredentialsStore.getStoredCredentials(any()) } returns EmailPasswordData("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.SIGNED_IN
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.REJECTED

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth(context))
    }

    @Test
    fun `an unreachable Cognito is reported as unavailable, not as rejected credentials`() = runTest {
        every { encryptedCredentialsStore.getStoredCredentials(any()) } returns EmailPasswordData("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signInAwsMobileClient("a@b.com", "pw") } returns SignInOutcome.UNAVAILABLE
        coEvery { cognitoSessionAuthenticator.signInAmplify("a@b.com", "pw") } returns SignInOutcome.REJECTED

        assertEquals(SignInOutcome.UNAVAILABLE, manager.attemptSilentReauth(context))
    }
}
