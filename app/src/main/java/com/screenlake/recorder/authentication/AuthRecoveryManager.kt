package com.screenlake.recorder.authentication

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

@Singleton
class AuthRecoveryManager @Inject constructor(
    private val credentialStore: CredentialStore,
    private val cognitoSessionAuthenticator: CognitoSessionAuthenticator
) {
    private val mutex = Mutex()

    /**
     * Signs the participant in again with the stored credentials. The result says whether a failure was
     * a rejection ([SignInOutcome.REJECTED], including no stored credentials) or Cognito being
     * unreachable ([SignInOutcome.UNAVAILABLE]), so an offline phone is never treated as a wrong
     * password.
     */
    suspend fun attemptSilentReauth(): SignInOutcome = mutex.withLock {
        // Read before the credentials: a logout after this point makes the sign-in below give up
        // instead of signing the logged-out participant back in with what was read here.
        val generation = cognitoSessionAuthenticator.currentSignOutGeneration()
        val creds = credentialStore.getStoredCredentials()
        if (creds.email.isBlank() || creds.password.isBlank()) {
            Timber.tag(TAG).w("No stored credentials available for silent reauth.")
            return@withLock SignInOutcome.REJECTED
        }

        val outcome = cognitoSessionAuthenticator.signIn(creds.email, creds.password, generation)
        if (outcome != SignInOutcome.SIGNED_IN) Timber.tag(TAG).w("Re-auth failed: $outcome.")
        outcome
    }

    companion object {
        private val TAG = AuthRecoveryManager::class.java.simpleName
    }
}
