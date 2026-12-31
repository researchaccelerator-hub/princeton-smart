package com.screenlake.recorder.authentication

import com.screenlake.data.model.EmailPasswordData
import com.screenlake.data.repository.AmplifyRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test

class CloudAuthenticationAutoSignInTest {

    private val amplifyRepository = mockk<AmplifyRepository>()
    private val credentialStore = mockk<CredentialStore>()
    private val authRepository = mockk<AuthRepository>()
    private val cloudAuthentication = CloudAuthentication(
        amplifyRepository,
        credentialStore,
        authRepository,
        mockk(relaxed = true),
        CoroutineScope(Dispatchers.Unconfined)
    )

    @Test
    fun `autoSignIn signs in with the stored credentials`() {
        every { credentialStore.getStoredCredentials() } returns EmailPasswordData("a@b.com", "pw")
        coEvery { authRepository.signIn(any(), any()) } returns SignInResult.Done("DONE")

        cloudAuthentication.autoSignIn()

        coVerify { authRepository.signIn("a@b.com", "pw") }
    }
}
