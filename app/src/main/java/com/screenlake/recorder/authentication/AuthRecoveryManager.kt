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
     * Signs both SDKs in again with the stored credentials. The result says whether a failure was
     * a rejection ([SignInOutcome.REJECTED], including no stored credentials) or Cognito being
     * unreachable ([SignInOutcome.UNAVAILABLE]), so an offline phone is never treated as a wrong
     * password.
     */
    suspend fun attemptSilentReauth(): SignInOutcome = mutex.withLock {
        val creds = when (val load = credentialStore.loadCredentials()) {
            is CredentialLoad.Read -> load.credentials

            CredentialLoad.KeysUnavailable -> {
                // A passing Keystore problem: the credentials are kept (the store resets them only
                // after failures in several starts), so this is not a rejected sign-in.
                Timber.tag(TAG).w("Stored credentials cannot be read in this start; trying again later.")
                return@withLock SignInOutcome.UNAVAILABLE
            }
        }
        if (creds.email.isBlank() || creds.password.isBlank()) {
            Timber.tag(TAG).w("No stored credentials available for silent reauth.")
            return@withLock SignInOutcome.REJECTED
        }

        val mobileClient = cognitoSessionAuthenticator.signInAwsMobileClient(creds.email, creds.password)
        val amplify = cognitoSessionAuthenticator.signInAmplify(creds.email, creds.password)

        if (mobileClient != SignInOutcome.SIGNED_IN) Timber.tag(TAG).w("AWSMobileClient re-auth failed: $mobileClient.")
        if (amplify != SignInOutcome.SIGNED_IN) Timber.tag(TAG).w("Amplify re-auth failed: $amplify.")

        SignInOutcome.combine(mobileClient, amplify)
    }

    companion object {
        private val TAG = AuthRecoveryManager::class.java.simpleName
    }
}
