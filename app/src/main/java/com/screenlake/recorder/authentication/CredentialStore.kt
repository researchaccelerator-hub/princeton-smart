package com.screenlake.recorder.authentication

import com.screenlake.data.model.EmailPasswordData

/**
 * Where the participant's email and password are kept on the phone for silent sign-in
 * ([CloudAuthentication.autoSignIn], [AuthRecoveryManager]). Every reader and writer goes through
 * this interface, so the storage behind it can change in one place (AC-1557 step 4.4: a Tink-based
 * store, with a one-time migration from the current [EncryptedCredentialsStore]).
 *
 * Implementations never throw: unreadable or missing credentials read back as empty strings, so
 * silent sign-in falls back to asking the participant to sign in again.
 */
interface CredentialStore {
    /** The stored credentials, or empty strings when there are none or they cannot be read. */
    fun getStoredCredentials(): EmailPasswordData

    /** Replaces the stored credentials. */
    fun storeCredentials(email: String, password: String)

    /** Removes the stored credentials until the next successful login or registration. */
    fun clearCredentials()
}
