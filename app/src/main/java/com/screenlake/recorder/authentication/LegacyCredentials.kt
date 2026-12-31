package com.screenlake.recorder.authentication

import com.screenlake.data.model.EmailPasswordData

/**
 * The credential storage used before 1.56.0 ([EncryptedCredentialsStore]), kept for one release
 * only so [TinkCredentialStore] can move existing credentials across on first use. Remove it, and
 * the `security-crypto` dependency, once 1.56.0 has been out for a release.
 */
interface LegacyCredentials {
    /** Whether the old storage file is still on the phone. */
    fun exists(): Boolean

    /** The old stored credentials, or empty strings when there are none or they cannot be read. */
    fun read(): EmailPasswordData

    /** Deletes the old storage file. */
    fun delete()
}
