package com.screenlake.recorder.authentication

import com.screenlake.data.model.EmailPasswordData
import com.screenlake.data.repository.AmplifyRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
        every { authRepository.currentSignOutGeneration() } returns 7L
        every { credentialStore.getStoredCredentials() } returns EmailPasswordData("a@b.com", "pw")
        coEvery { authRepository.signIn(any(), any(), any()) } returns SignInResult.Done("DONE")

        cloudAuthentication.autoSignIn()

        // The sign-out count is read before the credentials and passed on, so a logout in
        // between makes the sign-in give up.
        verifyOrder {
            authRepository.currentSignOutGeneration()
            credentialStore.getStoredCredentials()
        }
        coVerify { authRepository.signIn("a@b.com", "pw", 7L) }
    }

    @Test
    fun `autoSignIn after a logout that came after its credential read does not sign in`() = runBlocking {
        val auth = mockk<com.amplifyframework.auth.AuthCategoryBehavior>(relaxed = true)
        val repository = AmplifyAuthRepository(auth, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val signOutDone = CompletableDeferred<Unit>()
        every {
            auth.signOut(any<com.amplifyframework.core.Consumer<com.amplifyframework.auth.result.AuthSignOutResult>>())
        } answers {
            firstArg<com.amplifyframework.core.Consumer<com.amplifyframework.auth.result.AuthSignOutResult>>()
                .accept(com.amplifyframework.auth.cognito.result.AWSCognitoAuthSignOutResult.CompleteSignOut)
            signOutDone.complete(Unit)
        }
        // The logout lands between the credential read and the sign-in.
        every { credentialStore.getStoredCredentials() } answers {
            runBlocking { repository.signOut() }
            EmailPasswordData("a@b.com", "pw")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cloud = CloudAuthentication(amplifyRepository, credentialStore, repository, mockk(relaxed = true), scope)

        cloud.autoSignIn()
        signOutDone.await()
        delay(300)

        verify(exactly = 0) { auth.signIn(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `signOut takes its place in the session queue before it returns`() {
        val repository = AmplifyAuthRepository(
            mockk<com.amplifyframework.auth.AuthCategoryBehavior>(relaxed = true),
            CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
        every { credentialStore.clearCredentials() } returns Unit
        // An app scope that has not run anything yet: only an undispatched start reaches the queue.
        val appScope = CoroutineScope(kotlinx.coroutines.test.StandardTestDispatcher())
        val cloud = CloudAuthentication(amplifyRepository, credentialStore, repository, mockk(relaxed = true), appScope)
        val before = repository.currentSignOutGeneration()

        cloud.signOut(androidx.lifecycle.MutableLiveData())

        // A login asked for now sees the new count and is queued after the logout.
        org.junit.Assert.assertEquals(before + 1, repository.currentSignOutGeneration())
    }
}
