package com.screenlake.recorder.authentication

import com.screenlake.data.model.EmailPasswordData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verifyOrder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthRecoveryManagerTest {

    private val credentialStore = mockk<CredentialStore>()
    private val cognitoSessionAuthenticator = mockk<CognitoSessionAuthenticator> {
        every { currentSignOutGeneration() } returns 4L
    }

    private val manager = AuthRecoveryManager(credentialStore, cognitoSessionAuthenticator)

    @Test
    fun `blank stored credentials are rejected without trying to sign in`() = runTest {
        every { credentialStore.getStoredCredentials() } returns EmailPasswordData("", "")

        assertEquals(SignInOutcome.REJECTED, manager.attemptSilentReauth())
        coVerify(exactly = 0) { cognitoSessionAuthenticator.signIn(any(), any(), any()) }
    }

    @Test
    fun `signs in with the stored credentials and returns the outcome`() = runTest {
        every { credentialStore.getStoredCredentials() } returns EmailPasswordData("a@b.com", "pw")
        for (outcome in SignInOutcome.entries) {
            coEvery { cognitoSessionAuthenticator.signIn("a@b.com", "pw", 4L) } returns outcome

            assertEquals(outcome, manager.attemptSilentReauth())
        }
        coVerify(exactly = SignInOutcome.entries.size) { cognitoSessionAuthenticator.signIn("a@b.com", "pw", 4L) }
    }

    @Test
    fun `the sign-out count is read before the credentials and passed to the sign-in`() = runTest {
        every { credentialStore.getStoredCredentials() } returns EmailPasswordData("a@b.com", "pw")
        coEvery { cognitoSessionAuthenticator.signIn(any(), any(), any()) } returns SignInOutcome.SIGNED_IN

        manager.attemptSilentReauth()

        verifyOrder {
            cognitoSessionAuthenticator.currentSignOutGeneration()
            credentialStore.getStoredCredentials()
        }
        coVerify(exactly = 1) { cognitoSessionAuthenticator.signIn("a@b.com", "pw", 4L) }
    }
}
