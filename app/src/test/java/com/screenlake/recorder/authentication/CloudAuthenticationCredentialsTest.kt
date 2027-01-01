package com.screenlake.recorder.authentication

import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.lifecycle.MutableLiveData
import com.amplifyframework.auth.AuthException
import com.screenlake.recorder.upload.UploadGateway
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Silent sign-in uses the stored credentials, so a manual login must store the ones that just
 * worked, and a sign-out must remove them so a signed-out participant's password does not stay
 * on the phone.
 */
class CloudAuthenticationCredentialsTest {

    @Before
    fun setUp() {
        // postValue runs at once, so the result is visible without a main looper.
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread() = true
        })
    }

    @After
    fun tearDown() {
        ArchTaskExecutor.getInstance().setDelegate(null)
    }

    private val store = mockk<CredentialStore>(relaxed = true)
    private val authRepository = mockk<AuthRepository>()
    private val uploadGateway = mockk<UploadGateway>(relaxed = true)
    private val cloudAuthentication = CloudAuthentication(
        mockk(relaxed = true),
        store,
        authRepository,
        uploadGateway,
        CoroutineScope(Dispatchers.Unconfined)
    )

    @Test
    fun `a successful login stores the credentials that signed in`() {
        cloudAuthentication.rememberCredentials("participant@example.com", "new-password")

        verify { store.storeCredentials("participant@example.com", "new-password") }
    }

    @Test
    fun `blank credentials are never stored`() {
        cloudAuthentication.rememberCredentials("participant@example.com", "")
        cloudAuthentication.rememberCredentials("", "pw")

        verify(exactly = 0) { store.storeCredentials(any(), any()) }
    }

    @Test
    fun `signing out clears the stored credentials first`() {
        coEvery { authRepository.signOut() } returns AuthResult.Success
        val isLoggedOut = MutableLiveData<Boolean>()

        cloudAuthentication.signOut(isLoggedOut)

        verify { store.clearCredentials() }
        verify { uploadGateway.clearUploadSession() }
        assertEquals(true, isLoggedOut.value)
    }

    @Test
    fun `upload credentials are cleared again once the sign-out finishes`() {
        val signedOut = CompletableDeferred<AuthResult>()
        coEvery { authRepository.signOut() } coAnswers { signedOut.await() }

        cloudAuthentication.signOut(MutableLiveData())
        // Cleared before the sign-out; an upload could load the old session's credentials now.
        verify(exactly = 1) { uploadGateway.clearUploadSession() }

        signedOut.complete(AuthResult.Success)
        verify(exactly = 2) { uploadGateway.clearUploadSession() }
    }

    @Test
    fun `a failed sign-out still clears the credentials but does not report signed out`() {
        coEvery { authRepository.signOut() } returns AuthResult.Failure(AuthException("failed", "retry"))
        val isLoggedOut = MutableLiveData<Boolean>()

        cloudAuthentication.signOut(isLoggedOut)

        verify { store.clearCredentials() }
        assertNull(isLoggedOut.value)
    }
}
